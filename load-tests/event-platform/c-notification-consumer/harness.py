#!/usr/bin/env python3
"""시나리오 C(EXP-191) 실험 하네스. stack.sh 로 띄운 스택에 부하를 넣고 결과를 건수로 센다.

사용: harness.py <tag> <명령> [인자]   (EV_COMPOSE_FILES, EV_PROFILES 는 스택을 띄울 때와 같게 둔다)

  seed <계정수>                       부하용 계정과 보조 표를 만든다(한 번)
  reset                              inbox, outbox, Mailpit, 보조 표의 요청 시각을 비운다(run 사이)
  load <알림/s> <감사/s> <초> [첫 seq]   100 ms 단위로 outbox 와 감사 로그에 쓴다. 쓴 건수를 출력한다
  wait <알림 기대수> <감사 기대수> <제한초>  outbox 가 비고 inbox 가 기대수에 닿을 때까지 기다린다
  report <알림 기대수>                 Mailpit 에서 직접 센 메일 수, 중복, 누락, 전달 지연과 inbox, DLQ 를 JSON 으로 출력한다
  watch <초> <out.csv>                1초마다 group lag 와 배정되지 않은 partition 수를 적는다
  group                              두 group 의 describe 를 출력한다
  toxic add <지연ms>|remove           SMTP 응답 지연(Toxiproxy, 서버 -> 클라이언트)을 건다/푼다
  probe <초> <rps> [경로]             앱 JVM 2대에 GET 을 번갈아 보내 지연과 오류 수를 출력한다(기본 /api/products)
  prom <start_ms> <end_ms> <식>        Prometheus 구간 질의의 평균, 최대, 마지막 값을 출력한다
  offsets <topic>                    partition 별 log end offset 을 JSON 으로 출력한다
  replay <원본topic> <before.json|-> <횟수> <대상topic> [포함문자열] [reverse]  before 이후(없으면 처음부터)의 record 를 대상 topic 으로 횟수만큼 다시 발행한다. reverse면 역순 발행
  failed <start_ms>                  start 이후 consumer outcome=failed 증가량(consumer 별, JVM 별)을 Prometheus 에서 센다. 중지된 JVM 의 계수도 포함한다
  mailto <주소>                       Mailpit 이 그 주소로 받은 메일 수
  lag0 <제한초>                       두 group 의 lag 합 0, 미배정 partition 0 이 될 때까지 기다린다
  analyze <lag.csv> <event_ms> <members>  event 뒤 처음으로 미배정 0, member 수 일치가 된 시각까지(재분배 시간), lag 최대와 lag 0 시각
원자료(csv, json)는 저장소 밖(ATLAS_EVIDENCE_CACHE)에 둔다. 결론은 건수이고 시간 값은 맥락이다.
"""
import csv
import json
import os
import statistics
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
STACK = os.path.join(ROOT, "load-tests", "evidence", "stack.sh")
MAILPIT = f"http://127.0.0.1:{os.environ.get('EV_MAILPIT_PORT', '28025')}"
TOXI = f"http://127.0.0.1:{os.environ.get('EV_TOXI_PORT', '28474')}"
GROUPS = ("atlas-notification-consumer", "atlas-audit-consumer")
TOPICS = ("atlas.notification.events", "atlas.audit.events", "atlas.notification.events.dlq", "atlas.audit.events.dlq")


def run(args, stdin=None, check=True):
    result = subprocess.run(args, input=stdin, capture_output=True, text=True, cwd=ROOT)
    if check and result.returncode != 0:
        raise SystemExit(f"{' '.join(args[:4])} failed: {result.stderr.strip()[:400]}")
    return result.stdout


def psql(tag, sql, *flags):
    return run(["bash", STACK, "psql", tag, *flags], stdin=sql).strip()


def inbox_psql(tag, sql, *flags):
    """event_inbox 가 있는 DB 에 질의한다. 기본은 앱 DB(postgres). 분리 DB 변형(K-DB, 이슈 #1259)은 EV_INBOX_SERVICE=postgres-c 로 consumer 전용 PostgreSQL 을 가리킨다."""
    service = os.environ.get("EV_INBOX_SERVICE", "postgres")
    if service == "postgres":
        return psql(tag, sql, *flags)
    return run(["bash", STACK, "compose", tag, "exec", "-T", service, "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
                "-U", "atlas", "-d", "atlas", *flags], stdin=sql).strip()


def compose(tag, *args):
    return run(["bash", STACK, "compose", tag, *args])


def http(method, url, body=None):
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as response:
        text = response.read().decode()
        try:
            return json.loads(text) if text else {}
        except ValueError:  # Mailpit DELETE 는 평문 "ok" 를 돌려준다
            return {}


def stable_mail_count():
    """수신이 멈출 때까지(3회 연속 같은 총 수) 기다린 뒤 총 수를 돌려준다. 진행 중 페이지 계수 오류를 막는다."""
    previous, same = -1, 0
    while same < 3:
        total = http("GET", f"{MAILPIT}/api/v1/messages?limit=1").get("total", 0)
        same = same + 1 if total == previous else 0
        previous = total
        time.sleep(2)
    return previous


def mail_messages():
    """Mailpit API 로 받은 메일을 전부 읽는다. (수신 주소, 도착 시각) 목록."""
    out, start = [], 0
    while True:
        page = http("GET", f"{MAILPIT}/api/v1/messages?start={start}&limit=500")
        for message in page.get("messages", []):
            out.append((message["To"][0]["Address"], datetime.fromisoformat(message["Created"])))
        start += len(page.get("messages", []))
        if start >= page.get("total", 0) or not page.get("messages"):
            return out


def percentile(values, q):
    if not values:
        return None
    ordered = sorted(values)
    return ordered[min(len(ordered) - 1, int(round(q * (len(ordered) - 1))))]


def describe(tag, group):
    text = compose(tag, "exec", "-T", "kafka-1", "/opt/kafka/bin/kafka-consumer-groups.sh",
                   "--bootstrap-server", "kafka-1:9092", "--describe", "--group", group)
    rows = []
    for line in text.splitlines():
        parts = line.split()
        if len(parts) >= 7 and parts[0] == group and parts[2].isdigit():
            lag = int(parts[5]) if parts[5].isdigit() else 0
            rows.append({"partition": int(parts[2]), "offset": parts[3], "lag": lag, "member": parts[6]})
    return rows


def topic_end_offsets(tag, topic):
    text = compose(tag, "exec", "-T", "kafka-1", "/opt/kafka/bin/kafka-get-offsets.sh",
                   "--bootstrap-server", "kafka-1:9092", "--topic", topic, "--time", "-1")
    return sum(int(line.rsplit(":", 1)[1]) for line in text.splitlines() if line.count(":") == 2)


def cmd_seed(tag, accounts):
    psql(tag, open(os.path.join(HERE, "load.sql")).read())
    psql(tag, f"CALL ev_seed({int(accounts)});")
    print(psql(tag, "SELECT count(*) FROM ev_account;"))


def cmd_reset(tag):
    psql(tag, "DELETE FROM account_notification_outbox; UPDATE ev_account SET requested_at = NULL; DELETE FROM ev_run;")
    inbox_psql(tag, "DELETE FROM event_inbox;")
    http("DELETE", f"{MAILPIT}/api/v1/messages")


def cmd_load(tag, notification_rate, audit_rate, seconds, first_seq="1"):
    started = int(time.time() * 1000)
    psql(tag, f"CALL ev_load({int(notification_rate)}, {int(audit_rate)}, {int(seconds)}, {int(first_seq)});")
    ended = int(time.time() * 1000)
    row = psql(tag, "SELECT notifications, audits FROM ev_run ORDER BY run_id DESC LIMIT 1;", "-F", ",").split(",")
    print(json.dumps({"start_ms": started, "end_ms": ended, "notifications": int(row[0]), "audits": int(row[1])}))


def cmd_wait(tag, notifications, audits, limit):
    started = time.time()
    while time.time() - started < float(limit):
        pending = int(psql(tag, "SELECT count(*) FROM account_notification_outbox WHERE status='PENDING';"))
        row = inbox_psql(tag, "SELECT (SELECT count(*) FROM event_inbox WHERE consumer='account-notification' AND status='DONE'),"
                              "(SELECT count(*) FROM event_inbox WHERE consumer='domain-audit' AND status='DONE');",
                         "-F", ",").split(",")
        notif_done, audit_done = (int(value) for value in row)
        if pending == 0 and notif_done >= int(notifications) and audit_done >= int(audits):
            print(json.dumps({"drained": True, "seconds": round(time.time() - started, 1), "pending": pending,
                              "notification_done": notif_done, "audit_done": audit_done}))
            return
        time.sleep(1)
    print(json.dumps({"drained": False, "seconds": float(limit), "pending": pending, "notification_done": notif_done,
                      "audit_done": audit_done}))


def offsets_or_empty(tag):
    try:
        return {topic: topic_end_offsets(tag, topic) for topic in TOPICS}
    except SystemExit:  # broker 가 내려가 있는 run(기준선 등)에서도 메일 계수는 한다
        return {}


def cmd_report(tag, expected):
    expected = int(expected)
    stable_mail_count()
    messages = mail_messages()
    per_recipient = {}
    first_arrival = {}
    for address, created in messages:
        per_recipient[address] = per_recipient.get(address, 0) + 1
        first_arrival.setdefault(address, created)
    requested = {}
    for line in psql(tag, "SELECT email, extract(epoch FROM requested_at) FROM ev_account WHERE requested_at IS NOT NULL;",
                     "-F", ",").splitlines():
        email, epoch = line.split(",")
        requested[email] = float(epoch)
    delays = [first_arrival[email].timestamp() - requested[email] for email in per_recipient if email in requested]
    duplicates = sum(count - 1 for count in per_recipient.values() if count > 1)
    inbox = inbox_psql(tag, "SELECT consumer, status, count(*), sum(attempts) - count(*) FROM event_inbox GROUP BY 1,2 ORDER BY 1,2;",
                 "-F", ",").splitlines()
    result = {
        "expected_notifications": expected,
        "mails_total": len(messages),
        "recipients_with_mail": len(per_recipient),
        "duplicate_mails": duplicates,
        "missing_mails": max(0, expected - len(per_recipient)),
        "delivery_delay_s": {"p50": percentile(delays, 0.5), "p95": percentile(delays, 0.95),
                             "p99": percentile(delays, 0.99), "max": max(delays) if delays else None,
                             "mean": statistics.fmean(delays) if delays else None},
        "inbox_consumer_status_count_extra_attempts": inbox,
        "topic_end_offsets": offsets_or_empty(tag),
    }
    print(json.dumps(result, indent=2, default=str))


def cmd_watch(tag, seconds, out_path):
    # group 마다 별도 스레드가 쉬지 않고 describe 한다(직렬 호출은 표본 간격이 10~15초였음, #1255 재이행 2차). 간격 = describe 한 번의 시간.
    import threading
    end = time.time() + float(seconds)
    lock = threading.Lock()
    with open(out_path, "w", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(["epoch_ms", "group", "total_lag", "partitions", "unassigned_partitions", "members"])

        def loop(group):
            while time.time() < end:
                rows = describe(tag, group)
                unassigned = sum(1 for row in rows if row["member"] in ("-", ""))
                members = len({row["member"] for row in rows if row["member"] not in ("-", "")})
                with lock:
                    writer.writerow([int(time.time() * 1000), group, sum(row["lag"] for row in rows), len(rows), unassigned,
                                     members])
                    handle.flush()

        threads = [threading.Thread(target=loop, args=(group,), daemon=True) for group in GROUPS]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()


def cmd_group(tag):
    for group in GROUPS:
        for row in describe(tag, group):
            print(group, row)


def cmd_lag0(tag, limit):
    """두 group 의 lag 합이 0 이고 미배정 partition 이 없을 때까지 기다린다(#1257). DB worker 경로에서 쌓인 감사 행은 relay 를 켜면 cursor 가 처음부터 읽어 감사 topic 에 한꺼번에 올라가므로, Kafka 경로 run 전에 비운다."""
    started = time.time()
    while time.time() - started < float(limit):
        rows = [row for group in GROUPS for row in describe(tag, group)]
        lag = sum(row["lag"] for row in rows)
        unassigned = sum(1 for row in rows if row["member"] in ("-", ""))
        if rows and lag == 0 and unassigned == 0:
            print(json.dumps({"lag0": True, "seconds": round(time.time() - started, 1), "partitions": len(rows)}))
            return
        time.sleep(2)
    print(json.dumps({"lag0": False, "seconds": float(limit), "lag": lag, "unassigned": unassigned}))


def cmd_toxic(tag, action, latency="0"):
    base = f"{TOXI}/proxies/smtp/toxics"
    if action == "add":
        http("POST", base, {"name": "provider-delay", "type": "latency", "stream": "downstream", "toxicity": 1.0,
                            "attributes": {"latency": int(latency), "jitter": 0}})
    else:
        try:
            http("DELETE", f"{base}/provider-delay")
        except urllib.error.HTTPError as error:
            if error.code != 404:
                raise


def partition_offsets(tag, topic):
    text = compose(tag, "exec", "-T", "kafka-1", "/opt/kafka/bin/kafka-get-offsets.sh",
                   "--bootstrap-server", "kafka-1:9092", "--topic", topic, "--time", "-1")
    result = {}
    for line in text.splitlines():
        parts = line.split(":")
        if len(parts) == 3 and parts[1].isdigit():
            result[int(parts[1])] = int(parts[2])
    return result


def cmd_offsets(tag, topic):
    print(json.dumps(partition_offsets(tag, topic)))


def cmd_replay(tag, topic, before_path, times, target, contains="", order="forward"):
    before = {} if before_path == "-" else {int(k): v for k, v in json.load(open(before_path)).items()}
    end = partition_offsets(tag, topic)
    lines = []
    for partition, finish in sorted(end.items()):
        start = before.get(partition, 0)
        if finish <= start:
            continue
        text = compose(tag, "exec", "-T", "kafka-1", "/opt/kafka/bin/kafka-console-consumer.sh",
                       "--bootstrap-server", "kafka-1:9092", "--topic", topic, "--partition", str(partition),
                       "--offset", str(start), "--max-messages", str(finish - start), "--timeout-ms", "15000",
                       "--property", "print.key=true", "--property", "key.separator=|")
        lines += [line for line in text.splitlines() if "|" in line and contains in line]
    if order == "reverse":
        lines.reverse()
    payload = "\n".join(lines) + "\n"
    for _ in range(int(times)):
        run(["bash", STACK, "compose", tag, "exec", "-T", "kafka-1", "/opt/kafka/bin/kafka-console-producer.sh",
             "--bootstrap-server", "kafka-1:9092", "--topic", target, "--property", "parse.key=true",
             "--property", "key.separator=|"], stdin=payload)
    print(json.dumps({"replayed_records": len(lines), "times": int(times), "target": target, "order": order}))


def cmd_mailto(tag, address):
    query = urllib.parse.urlencode({"query": f"to:{address}"})
    print(http("GET", f"{MAILPIT}/api/v1/search?{query}").get("messages_count", 0))


def cmd_rebalance(tag, event_ms):
    """event 뒤 살아 있는 consumer JVM 의 'partitions assigned' 로그 시각(ms 단위)으로 재분배 완료 시각을 구한다."""
    event = int(event_ms)
    since = datetime.fromtimestamp(event / 1000 - 1).astimezone().isoformat()
    names = run(["docker", "ps", "--filter", f"label=atlasexp={tag}", "--filter", "name=consumer-", "--format",
                 "{{.Names}}"]).split()
    last, count = None, 0
    for name in names:
        text = subprocess.run(["docker", "logs", "--timestamps", "--since", since, name], capture_output=True,
                              text=True).stdout
        for line in text.splitlines():
            if "partitions assigned: [" not in line or "partitions assigned: []" in line:
                continue
            stamp = datetime.fromisoformat(line.split(" ", 1)[0][:26] + "+00:00").timestamp() * 1000
            if stamp >= event:
                count += 1
                last = stamp if last is None else max(last, stamp)
    print(json.dumps({"assigned_lines_after_event": count,
                      "last_assignment_s_after_event": None if last is None else round((last - event) / 1000, 1)}))


def cmd_probe(tag, seconds, rps, path="/api/products"):
    ports = [os.environ.get("EV_APP_PORT", "28180"), os.environ.get("EV_APP2_PORT", "28182")]
    latencies, errors, sent = [], 0, 0
    end = time.time() + float(seconds)
    interval = 1.0 / float(rps)
    next_at = time.time()
    while time.time() < end:
        port = ports[sent % len(ports)]
        started = time.perf_counter()
        try:
            urllib.request.urlopen(f"http://127.0.0.1:{port}{path}", timeout=10).read()
            latencies.append((time.perf_counter() - started) * 1000)
        except Exception:  # noqa: BLE001 - 오류는 건수로 센다
            errors += 1
        sent += 1
        next_at += interval
        time.sleep(max(0, next_at - time.time()))
    print(json.dumps({"sent": sent, "errors": errors, "ms": {"p50": percentile(latencies, 0.5),
                      "p95": percentile(latencies, 0.95), "p99": percentile(latencies, 0.99),
                      "max": max(latencies) if latencies else None}}))


def cmd_prom(tag, start_ms, end_ms, expr):
    port = os.environ.get("EV_PROM_PORT", "29090")
    query = urllib.parse.urlencode({"query": expr, "start": int(start_ms) / 1000, "end": int(end_ms) / 1000, "step": 5})
    data = http("GET", f"http://127.0.0.1:{port}/api/v1/query_range?{query}")
    out = []
    for series in data["data"]["result"]:
        values = [float(point[1]) for point in series["values"] if point[1] != "NaN"]
        if values:
            out.append({"metric": series["metric"], "mean": statistics.fmean(values), "max": max(values),
                        "last": values[-1]})
    print(json.dumps(out, indent=1))


def prom_instant(expr, at_s=None):
    port = os.environ.get("EV_PROM_PORT", "29090")
    params = {"query": expr}
    if at_s is not None:
        params["time"] = at_s
    data = http("GET", f"http://127.0.0.1:{port}/api/v1/query?{urllib.parse.urlencode(params)}")
    return data["data"]["result"]


def cmd_failed(tag, start_ms):
    """start 이후 outcome=failed 증가량. 계수는 JVM 마다 따로 있고 중지된 JVM 의 계수는 구간 최댓값으로 읽는다."""
    start_s = int(start_ms) / 1000
    window = int(time.time() - start_s) + 10
    base = {(r["metric"].get("instance"), r["metric"].get("consumer")): float(r["value"][1])
            for r in prom_instant('atlas_notification_consumer_outcomes_total{outcome="failed"}', start_s)}
    out, total = {}, 0
    for r in prom_instant(f'max_over_time(atlas_notification_consumer_outcomes_total{{outcome="failed"}}[{window}s])'):
        key = (r["metric"].get("instance"), r["metric"].get("consumer"))
        added = int(round(float(r["value"][1]) - base.get(key, 0.0)))
        out.setdefault(key[1], {})[key[0]] = added
        total += added
    print(json.dumps({"failed_added": total, "by_consumer": out}))


def cmd_analyze(tag, csv_path, event_ms, members):
    event_ms, members = int(event_ms), int(members)
    rows = [row for row in csv.DictReader(open(csv_path))]
    out = {}
    for group in GROUPS:
        samples = [(int(r["epoch_ms"]), int(r["total_lag"]), int(r["unassigned_partitions"]), int(r["members"]))
                   for r in rows if r["group"] == group]
        after = [s_ for s_ in samples if s_[0] >= event_ms]
        saw_disruption = False
        recovered = None
        for ts, lag, unassigned, count in after:
            if unassigned > 0 or count != members:
                saw_disruption = True
            if saw_disruption and unassigned == 0 and count == members:
                recovered = (ts - event_ms) / 1000
                break
        peak_ts, peak_lag = max(((ts, lag) for ts, lag, _, _ in samples), key=lambda x: x[1], default=(None, 0))
        zero_ts = next((ts for ts, lag, _, _ in samples if peak_ts and ts > peak_ts and lag == 0), None)
        out[group] = {"reassign_seconds_after_event": recovered, "peak_lag": peak_lag,
                      "peak_at_s_after_event": None if peak_ts is None else (peak_ts - event_ms) / 1000,
                      "lag_zero_s_after_event": None if zero_ts is None else (zero_ts - event_ms) / 1000}
    print(json.dumps(out, indent=1))


COMMANDS = {"seed": cmd_seed, "reset": cmd_reset, "load": cmd_load, "wait": cmd_wait, "report": cmd_report,
            "watch": cmd_watch, "group": cmd_group, "toxic": cmd_toxic, "probe": cmd_probe, "prom": cmd_prom,
            "analyze": cmd_analyze, "offsets": cmd_offsets, "replay": cmd_replay, "mailto": cmd_mailto,
            "rebalance": cmd_rebalance, "failed": cmd_failed, "lag0": cmd_lag0}

if __name__ == "__main__":
    if len(sys.argv) < 3 or sys.argv[2] not in COMMANDS:
        raise SystemExit(__doc__)
    COMMANDS[sys.argv[2]](sys.argv[1], *sys.argv[3:])
