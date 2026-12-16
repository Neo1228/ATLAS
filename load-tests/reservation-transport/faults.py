"""Fault-only contracts on a fresh local stack, never interleaved with timed arms."""
import json
import threading
import xml.etree.ElementTree as ET
from collections import Counter
from concurrent.futures import ThreadPoolExecutor

from analyze import (
    LOCATION,
    POST,
    SELLER,
    Violation,
    events,
    inventory,
    protocols,
    require,
    rows,
)
from stack import INVENTORY_TOKEN, ROOT, TOKEN, command, local, until

APPLICATION = ("RemoteLocationClientTest", "RemoteLocationClientCellGuardTest",
               "LocationReservationControllerTest", "LocationReservationServiceIntegrationTest",
               "ReservationEventTriggerIntegrationTest")
LOCATION_CASES = ("InventoryLocationHttp2Test", "InventoryReservationIntegrationTest")
URL = "/api/internal/order-inventory/reservations"


def junit(directory):
    # Pick fresh suite XML only. Exercising the real repositories is not the same as
    # accepting an empty Gradle report or a stale pass left in build/.
    for module, classes in [("Atlas-application", APPLICATION), ("Atlas-inventory-location", LOCATION_CASES)]:
        argv = ["./gradlew", "--no-daemon", ":" + module + ":test", "--rerun"]
        for name in classes:
            argv.extend(["--tests", "*" + name])
        command(argv, timeout=1800)
        for name in classes:
            xmls = list((ROOT / module / "build/test-results/test").glob("TEST-*." + name + ".xml"))
            require(len(xmls) == 1, f"missing or duplicate XML: {name}")
            suite = ET.parse(xmls[0]).getroot()
            require(len(suite.findall("testcase")) > 0 and all(int(suite.get(field, "0")) == 0
                    for field in ("failures", "errors", "skipped")), f"JUnit issue in {name}", Violation)
            # No request/stdout dump in the evidence tree.
            for elem in list(suite):
                if elem.tag in ("system-out", "system-err", "properties"):
                    suite.remove(elem)
            for test in suite.findall("testcase"):
                for child in list(test):
                    if child.tag in ("system-out", "system-err", "properties"):
                        test.remove(child)
            ET.ElementTree(suite).write(directory / xmls[0].name, encoding="utf-8", xml_declaration=True)


def issue(stack, port, i, *, altered=False):
    run = stack.meta["runId"]
    order = run[:8] + "-0000-4000-8000-" + f"{i:012d}"
    body = {"orderId": order, "allocations": [{"fulfillmentLocationId": LOCATION, "items": [
        {"sellerId": SELLER, "skuId": "hot-coordinator-" + run, "quantity": 2 if altered else 1}]}]}
    headers = {"Content-Type": "application/json", "X-Atlas-Service-Token": stack.env[TOKEN],
               "Idempotency-Key": f"{run}-i{i}"}
    status, reply = local(port, URL, headers=headers, method="POST", body=json.dumps(body).encode())
    return status, json.loads(reply).get("workflowId")


def await_state(stack, port, workflow, expected):
    def done():
        status, body = local(port, f"{URL}/{workflow}/status", headers={"X-Atlas-Service-Token": stack.env[TOKEN]})
        return status == 200 and json.loads(body)["status"] in expected
    until(done, 100, "status failed to converge", error=Violation)


def exercise(stack, case):
    run = stack.meta["runId"]
    port = stack.port("app", 8080)
    status, _ = local(stack.port("location", 8090), POST.removesuffix("/reservations") +
                      f"/stock/{SELLER}/hot-coordinator-{run}",
                      headers={"X-Atlas-Service-Token": stack.env[INVENTORY_TOKEN], "Content-Type": "application/json"},
                      method="PUT", body=json.dumps({"sellerId": SELLER, "initialCapacity": 1}).encode())
    require(status == 200, "isolated seed failed")
    if case == "restart":
        # Scratch DB only, never Flyway. Sequence increments survive rollback.
        # Force precisely the gap between location commit and owner finalization;
        # process restart must leave and reclaim the original lease.
        stack.sql("""CREATE SEQUENCE audit_write_attempt;
          CREATE FUNCTION audit_cancel_first_write() RETURNS trigger LANGUAGE plpgsql AS $$
          BEGIN
            IF nextval('audit_write_attempt') = 1 THEN
              RAISE EXCEPTION 'synthetic owner write rollback';
            END IF;
            RETURN NEW;
          END; $$;
          CREATE TRIGGER audit_cancel_first_write BEFORE UPDATE OF workflow_state
          ON order_inventory_reservation_workflow FOR EACH ROW WHEN (NEW.workflow_state='RESERVED')
          EXECUTE FUNCTION audit_cancel_first_write();""")
    if case in ("race", "exhaustion"):
        barrier = threading.Barrier(2)

        def post(i):
            barrier.wait(timeout=5)
            return issue(stack, port, i)
        with ThreadPoolExecutor(max_workers=2) as pool:
            result = list(pool.map(post, (0, 0 if case == "race" else 1)))
    else:
        result = [issue(stack, port, 0)]
    require(all(code in (200, 201, 202, 409) and wid for code, wid in result),
            "unexpected reservation response", Violation)
    if case == "normal":
        require(result[0][0] == 202, "expected asynchronous acceptance", Violation)
    if case == "restart":
        until(lambda: stack.sql("SELECT is_called FROM audit_write_attempt;") == "t", 30,
              "owner write fault did not run", error=Violation)
        require(stack.sql("SELECT count(*) FROM inventory_reservation WHERE status='RESERVED';", "location") == "1"
                and stack.sql("SELECT count(*) FROM order_inventory_reservation_workflow "
                              "WHERE workflow_state='PENDING' AND lease_token IS NOT NULL;") == "1",
                "did not reach lease recovery window", Violation)
        stack.compose("restart", "--timeout", "5", "app")
        stack.management = stack.port("app", 8081)
        stack.ready()
        port = stack.port("app", 8080)
    for _, workflow in result:
        await_state(stack, port, workflow, {"RESERVED", "FAILED"})
    if case == "race":
        status, current = issue(stack, port, 0)
        require(status == 200 and all(w == current for _, w in result),
                "replay did not return the same completed workflow", Violation)
        require(issue(stack, port, 0, altered=True)[0] == 409, "changed payload accepted", Violation)
    stack.export(run)
    history = events(rows(stack.dir / "events.csv"), float("inf"))
    inv = inventory(rows(stack.dir / "inventory.csv"), history, run, stock=1)
    counts = Counter(w["state"] for w in history.values())
    expected = Counter(RESERVED=1, FAILED=1) if case == "exhaustion" else Counter(RESERVED=1)
    require(counts == expected and inv["reserved"] == 1, "incorrect terminal effects", Violation)
    if case == "restart":
        require(stack.sql("SELECT last_value FROM audit_write_attempt;") == "2",
                "first rollback or recovery was missing", Violation)
        boots = {r["boot"] for r in rows(stack.dir / "app.csv")}
        require(len(boots) == 2, "restart evidence absent")
    # The negative control must genuinely speak HTTP/1.1 when B cannot negotiate.
    expected_proto = "HTTP/2.0" if stack.meta["arm"] == "B" and case != "fallback" else "HTTP/1.1"
    log = (stack.dir / "reservation.log").read_text().splitlines()
    signals = protocols(log, expected_proto, history, 0, float("inf"))
    if case == "restart":
        require(sum(signals["protocols"].values()) >= 2, "recovered without a real remote replay", Violation)
    return {"case": case, "outcomes": dict(counts), "inventory": inv, "access": signals, "inputCodes": [c for c, _ in result]}
