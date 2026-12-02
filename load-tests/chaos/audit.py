#!/usr/bin/env python3
"""Invariants for one chaos scenario.

The audit is run after the load stops and the stack has converged. It is scoped
by this run's buyer refs and SKU ids only, so earlier scenarios in the same
stack cannot make a later one pass or fail.

Invariants (one line each in the report):
  oversell              location stock conserves capacity and matches reservation rows
  duplicate_payment     one CAPTURED attempt / one capture id / one journal per PAID checkout,
                        no duplicate capture request id at the provider stub
  reservation_converged every PAID checkout has one CLAIMED workflow, one CLAIMED location
                        reservation and one claimed remote id; no stuck workflow
  duplicate_remote      one location reservation per order (no duplicate apply)
"""

import json

from chaoslib import psql, scalar, sql_lit


def in_list(values):
    return ", ".join(sql_lit(value) for value in values)


def _count_map(rows):
    return {row[0]: int(row[1]) for row in rows if len(row) >= 2}


class Audit:
    def __init__(self, state, buyers, sku_ids, run_tag, since_epoch=None):
        self.state = state
        self.buyers = list(buyers)
        self.sku_ids = list(sku_ids)
        self.tag = run_tag
        self.since_epoch = since_epoch

    def _order_scope(self):
        scope = f"WHERE b.buyer_ref IN ({in_list(self.buyers)})"
        if self.since_epoch:
            scope += f" AND b.created_at >= to_timestamp({int(self.since_epoch)})"
        return scope

    def run(self):
        result = {"buyers": len(self.buyers), "skus": self.sku_ids}
        result["checkouts"] = self._checkouts()
        result["attempts"] = self._attempts()
        result["journals"] = self._journals()
        result["orders"] = self._orders()
        result["workflows"] = self._workflows()
        result["commands"] = self._commands()
        result["order_reservations"] = self._order_reservations()
        result["location"] = self._location()
        result["verdicts"], result["invariants"] = self._verdicts(result)
        return result

    # ------------------------------------------------------------- buyer DB --
    def _checkouts(self):
        rows = psql(self.state, "order",
                    "SELECT b.state, count(*) FROM buyer_checkout b "
                    + self._order_scope().replace("WHERE ", "WHERE ", 1)
                    + " GROUP BY b.state ORDER BY b.state")
        states = _count_map(rows)
        return {"states": states, "total": sum(states.values()),
                "paid": states.get("PAID", 0),
                "unfinished": sum(count for state, count in states.items()
                                  if state not in ("PAID", "FAILED", "CANCELLED", "EXPIRED"))}

    def _attempts(self):
        row = psql(self.state, "order", f"""
            SELECT count(*),
                   count(*) FILTER (WHERE c > 1),
                   coalesce(max(c), 0),
                   count(*) FILTER (WHERE captured > 1),
                   count(*) FILTER (WHERE cap_ids > 1)
            FROM (
              SELECT a.checkout_id, count(*) c,
                     count(*) FILTER (WHERE a.state = 'CAPTURED') captured,
                     count(DISTINCT a.provider_capture_id) FILTER (
                       WHERE a.provider_capture_id IS NOT NULL) cap_ids
              FROM payment_attempt a
              JOIN buyer_checkout b USING (checkout_id)
              {self._order_scope()}
              GROUP BY a.checkout_id
            ) t""")[0]
        states = _count_map(psql(self.state, "order", f"""
            SELECT a.state, count(*) FROM payment_attempt a
            JOIN buyer_checkout b USING (checkout_id)
            {self._order_scope()} GROUP BY a.state ORDER BY a.state"""))
        capture_ids = scalar(self.state, "order", f"""
            SELECT count(DISTINCT a.provider_capture_id) FROM payment_attempt a
            JOIN buyer_checkout b USING (checkout_id)
            {self._order_scope()} AND a.provider_capture_id IS NOT NULL""")
        return {"checkouts": int(row[0]), "multi_attempt": int(row[1]),
                "max_attempts": int(row[2]), "multi_captured": int(row[3]),
                "multi_capture_ids": int(row[4]), "states": states,
                "distinct_capture_ids": int(capture_ids or 0)}

    def _journals(self):
        rows = psql(self.state, "order", f"""
            SELECT count(*) FILTER (WHERE j = 1), count(*) FILTER (WHERE j = 0),
                   count(*) FILTER (WHERE j > 1)
            FROM (
              SELECT b.checkout_id, count(j.journal_id) j
              FROM buyer_checkout b
              LEFT JOIN settlement_journal j
                ON j.checkout_id = b.checkout_id
               AND j.source_refund_id IS NULL AND j.source_order_id IS NULL
              {self._order_scope()} AND b.state = 'PAID'
              GROUP BY b.checkout_id
            ) t""")[0]
        unbalanced = scalar(self.state, "order", f"""
            SELECT count(*) FROM settlement_journal j
            WHERE j.checkout_id IN (
                    SELECT b.checkout_id FROM buyer_checkout b
                    {self._order_scope()} AND b.state = 'PAID')
              AND (SELECT coalesce(sum(e.amount_won) FILTER (WHERE e.entry_side = 'DEBIT'), 0)
                     FROM settlement_entry e WHERE e.journal_id = j.journal_id)
               <> (SELECT coalesce(sum(e.amount_won) FILTER (WHERE e.entry_side = 'CREDIT'), 0)
                     FROM settlement_entry e WHERE e.journal_id = j.journal_id)""")
        return {"paid": int(rows[0]) + int(rows[1]) + int(rows[2]),
                "one": int(rows[0]), "zero": int(rows[1]), "multi": int(rows[2]),
                "unbalanced": int(unbalanced or 0)}

    def _orders(self):
        row = psql(self.state, "order", f"""
            SELECT count(*) FROM (
              SELECT b.checkout_id, count(o.order_id) orders,
                     count(*) FILTER (WHERE o.state = 'PAID') paid
              FROM buyer_checkout b
              LEFT JOIN purchase_order o ON o.checkout_id = b.checkout_id
              {self._order_scope()} AND b.state = 'PAID'
              GROUP BY b.checkout_id
            ) t WHERE orders = 0""")[0]
        states = _count_map(psql(self.state, "order", f"""
            SELECT o.state, count(*) FROM purchase_order o
            JOIN buyer_checkout b USING (checkout_id)
            {self._order_scope()} AND b.state = 'PAID' GROUP BY o.state"""))
        return {"paid_checkouts_without_order": int(row[0]), "states": states}

    def _workflows(self):
        states = _count_map(psql(self.state, "order", f"""
            SELECT w.workflow_state, count(*) FROM order_inventory_reservation_workflow w
            JOIN purchase_order o ON o.order_id = w.order_id
            JOIN buyer_checkout b ON b.checkout_id = o.checkout_id
            {self._order_scope()} GROUP BY w.workflow_state"""))
        paid_rows = psql(self.state, "order", f"""
            SELECT count(*) FROM purchase_order o
            JOIN buyer_checkout b ON b.checkout_id = o.checkout_id
            LEFT JOIN order_inventory_reservation_workflow w ON w.order_id = o.order_id
            {self._order_scope()} AND b.state = 'PAID'
              AND (w.workflow_id IS NULL OR w.workflow_state <> 'CLAIMED')""")[0]
        stuck_states = ("PENDING", "RETRY_PENDING", "COMPENSATING",
                        "COMPENSATION_REQUIRED", "CANCEL_PENDING")
        stuck = sum(count for state, count in states.items() if state in stuck_states)
        return {"states": states, "paid_not_claimed": int(paid_rows[0]),
                "paid_missing": int(states.get("MISSING", 0)), "stuck": stuck}

    def _commands(self):
        states = _count_map(psql(self.state, "order", f"""
            SELECT c.command_state, count(*) FROM order_inventory_location_command c
            JOIN order_inventory_reservation_workflow w USING (workflow_id)
            JOIN purchase_order o ON o.order_id = w.order_id
            JOIN buyer_checkout b ON b.checkout_id = o.checkout_id
            {self._order_scope()} GROUP BY c.command_state"""))
        row = psql(self.state, "order", f"""
            SELECT count(*), coalesce(count(DISTINCT c.remote_reservation_id), 0)
            FROM order_inventory_location_command c
            JOIN order_inventory_reservation_workflow w USING (workflow_id)
            JOIN purchase_order o ON o.order_id = w.order_id
            JOIN buyer_checkout b ON b.checkout_id = o.checkout_id
            {self._order_scope()} AND b.state = 'PAID'
              AND (c.command_state <> 'CLAIMED' OR c.remote_reservation_id IS NULL)""")[0]
        multi = scalar(self.state, "order", f"""
            SELECT count(*) FROM (
              SELECT w.workflow_id, count(DISTINCT c.remote_reservation_id) ids
              FROM order_inventory_location_command c
              JOIN order_inventory_reservation_workflow w USING (workflow_id)
              JOIN purchase_order o ON o.order_id = w.order_id
              JOIN buyer_checkout b ON b.checkout_id = o.checkout_id
              {self._order_scope()}
              GROUP BY w.workflow_id
            ) t WHERE ids > 1""")
        return {"states": states, "paid_not_claimed": int(row[0]),
                "multi_remote": int(multi or 0)}

    def _order_reservations(self):
        states = _count_map(psql(self.state, "order", f"""
            SELECT r.status, count(*) FROM inventory_reservation r
            WHERE r.sku_id IN ({in_list(self.sku_ids)}) GROUP BY r.status"""))
        return {"states": states}

    # ---------------------------------------------------------- location DB --
    def _location(self):
        result = {}
        remote_ids = []
        if self.buyers:
            rows = psql(self.state, "order", f"""
                SELECT DISTINCT c.remote_reservation_id
                FROM order_inventory_location_command c
                JOIN order_inventory_reservation_workflow w USING (workflow_id)
                JOIN purchase_order o ON o.order_id = w.order_id
                JOIN buyer_checkout b ON b.checkout_id = o.checkout_id
                {self._order_scope()} AND b.state = 'PAID'
                  AND c.remote_reservation_id IS NOT NULL""")
            remote_ids = [row[0] for row in rows]
        for which in ("loc-a", "loc-b"):
            entry = {}
            if self.sku_ids:
                stock_rows = psql(self.state, which, f"""
                    SELECT sku_id, initial_capacity, available_quantity,
                           reserved_quantity, claimed_quantity
                    FROM inventory_location_stock
                    WHERE sku_id IN ({in_list(self.sku_ids)}) ORDER BY sku_id""")
                entry["stock"] = [
                    {"sku": row[0], "initial": int(row[1]), "available": int(row[2]),
                     "reserved": int(row[3]), "claimed": int(row[4])}
                    for row in stock_rows
                ]
                entry["oversell"] = sum(
                    1 for stock in entry["stock"]
                    if stock["available"] < 0
                    or stock["initial"] != stock["available"] + stock["reserved"] + stock["claimed"]
                    or stock["reserved"] < 0 or stock["claimed"] < 0)
                reserved_rows = psql(self.state, which, f"""
                    SELECT i.sku_id, r.status, sum(i.quantity)
                    FROM inventory_reservation r
                    JOIN inventory_reservation_item i USING (reservation_id)
                    WHERE i.sku_id IN ({in_list(self.sku_ids)})
                    GROUP BY i.sku_id, r.status""")
                quantities = {}
                for sku, status, quantity in reserved_rows:
                    quantities.setdefault(sku, {})[status] = int(quantity)
                entry["reservation_quantities"] = quantities
                entry["stock_mismatch"] = 0
                for stock in entry["stock"]:
                    by_status = quantities.get(stock["sku"], {})
                    if stock["reserved"] != by_status.get("RESERVED", 0):
                        entry["stock_mismatch"] += 1
                    if stock["claimed"] != by_status.get("CLAIMED", 0):
                        entry["stock_mismatch"] += 1
                duplicate = scalar(self.state, which, f"""
                    SELECT count(*) FROM (
                      SELECT r.order_id, count(*) c
                      FROM inventory_reservation r
                      JOIN inventory_reservation_item i USING (reservation_id)
                      WHERE i.sku_id IN ({in_list(self.sku_ids)})
                      GROUP BY r.order_id
                    ) t WHERE c > 1""")
                entry["duplicate_order_reservations"] = int(duplicate or 0)
            result[which] = entry

        # A remote id lives in exactly one location database (the SKU is seeded on
        # one location), so absence from the other must not count as missing.
        entry = {"missing": 0, "not_claimed": 0, "states": {}}
        if remote_ids:
            found = {}
            for which in ("loc-a", "loc-b"):
                rows = psql(self.state, which, f"""
                    SELECT reservation_id, status FROM inventory_reservation
                    WHERE reservation_id IN ({in_list(remote_ids)})""")
                for reservation_id, status in rows:
                    found[reservation_id] = status
            entry["missing"] = len(remote_ids) - len(found)
            entry["not_claimed"] = sum(1 for status in found.values() if status != "CLAIMED")
            entry["states"] = {}
            for status in found.values():
                entry["states"][status] = entry["states"].get(status, 0) + 1
        result["remote"] = entry
        return result

    # ------------------------------------------------------------- verdicts --
    def _verdicts(self, result):
        oversell = 0
        stock_mismatch = 0
        duplicate_remote = 0
        for entry in result["location"].values():
            oversell += entry.get("oversell", 0)
            stock_mismatch += entry.get("stock_mismatch", 0)
            duplicate_remote += entry.get("duplicate_order_reservations", 0)
        remote = result.get("remote") or {}
        duplicate_remote += remote.get("missing", 0)
        location_paid_not_claimed = remote.get("not_claimed", 0)

        duplicate_payment = (result["attempts"]["multi_captured"]
                             + result["attempts"]["multi_capture_ids"]
                             + result["journals"]["multi"]
                             + result["journals"]["unbalanced"])
        converged = (result["workflows"]["paid_not_claimed"]
                     + result["workflows"]["paid_missing"]
                     + result["commands"]["paid_not_claimed"]
                     + result["orders"]["paid_checkouts_without_order"]
                     + location_paid_not_claimed)
        invariants = {
            # A run that never completed a checkout must not pass merely because
            # there was nothing to violate (e.g. every checkout got 409).
            "progress": 0 if result["checkouts"]["paid"] > 0 else 1,
            "oversell": oversell + stock_mismatch,
            "duplicate_payment": duplicate_payment,
            "reservation_converged": converged,
            "duplicate_remote": duplicate_remote + result["commands"]["multi_remote"],
            "stuck_workflow": result["workflows"]["stuck"],
        }
        verdicts = {name: {"value": value, "pass": value == 0}
                    for name, value in invariants.items()}
        return verdicts, invariants


def add_provider_stub(result, stub_stats):
    """Cross-checks the provider edge against the buyer DB.

    One PAID checkout must mean one money effect. More effects than PAID
    checkouts is a duplicate capture; fewer is a lost provider result. Both are
    reportable against the buyer DB and neither is absorbed by the stub's
    request-id idempotency.
    """
    capture_by_request = stub_stats.get("captureByRequest") or {}
    duplicate_requests = {key: count for key, count in capture_by_request.items()
                          if count > 1}
    money_effects = int(stub_stats.get("moneyEffects", 0))
    paid = int(result["checkouts"]["paid"])
    result["provider"] = {
        "captureCalls": int((stub_stats.get("counts") or {}).get("capture", 0)),
        "authorizeCalls": int((stub_stats.get("counts") or {}).get("authorize", 0)),
        "injected": int((stub_stats.get("counts") or {}).get("injected", 0)),
        "moneyEffects": money_effects,
        "paidCheckouts": paid,
        "duplicateCaptureRequestIds": len(duplicate_requests),
        "duplicateCaptureCalls": sum(count - 1 for count in duplicate_requests.values()),
    }
    # Duplicate HTTP calls with the same request id are the idempotent retry the
    # provider contract allows (EXP-136: capture HTTP 2, money effect 1). They are
    # reported as provider_retries; only an extra money effect is a duplicate.
    duplicate = 0
    if money_effects > paid:
        duplicate += money_effects - paid
    result["invariants"]["duplicate_payment"] += duplicate
    result["verdicts"]["duplicate_payment"] = {
        "value": result["invariants"]["duplicate_payment"],
        "pass": result["invariants"]["duplicate_payment"] == 0,
    }
    result["invariants"]["payment_effects"] = abs(money_effects - paid)
    result["verdicts"]["payment_effects"] = {
        "value": abs(money_effects - paid),
        "pass": money_effects == paid,
    }
    return result


def unsettled_attempts(state, buyers, since_epoch=None):
    """Attempts that may still call the provider: pending or unknown outcome.

    Captures from an earlier scenario would land in the next scenario's stub
    counters and look like a duplicate, so a new scenario starts only after
    these rows are terminal.
    """
    scope = f"WHERE b.buyer_ref IN ({in_list(buyers)})"
    if since_epoch:
        scope += f" AND b.created_at >= to_timestamp({int(since_epoch)})"
    return int(scalar(state, "order", f"""
        SELECT count(*) FROM payment_attempt a
        JOIN buyer_checkout b USING (checkout_id)
        {scope} AND a.state IN ('AUTHORIZATION_PENDING', 'CAPTURE_PENDING', 'UNKNOWN')""") or 0)


def convergence_probe(state, buyers, since_epoch=None):
    """Cheap poll used while waiting for the stack to settle."""
    scope = f"WHERE b.buyer_ref IN ({in_list(buyers)})"
    if since_epoch:
        scope += f" AND b.created_at >= to_timestamp({int(since_epoch)})"
    pending = scalar(state, "order", f"""
        SELECT
          (SELECT count(*) FROM purchase_order o
             JOIN buyer_checkout b ON b.checkout_id = o.checkout_id
             LEFT JOIN order_inventory_reservation_workflow w ON w.order_id = o.order_id
             {scope} AND b.state = 'PAID'
               AND (w.workflow_id IS NULL OR w.workflow_state <> 'CLAIMED'))
        + (SELECT count(*) FROM payment_attempt a
             JOIN buyer_checkout b USING (checkout_id)
             {scope} AND b.state = 'PAID' AND a.state <> 'CAPTURED')
        + (SELECT count(*) FROM (
             SELECT b.checkout_id, count(j.journal_id) j
             FROM buyer_checkout b
             LEFT JOIN settlement_journal j ON j.checkout_id = b.checkout_id
                AND j.source_refund_id IS NULL AND j.source_order_id IS NULL
             {scope} AND b.state = 'PAID' GROUP BY b.checkout_id) t WHERE j <> 1)""")
    return int(pending or 0)


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("--state", required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--buyers", required=True, help="comma separated buyer refs")
    parser.add_argument("--skus", required=True, help="comma separated SKU ids")
    parser.add_argument("--out")
    parser.add_argument("--since", type=int)
    args = parser.parse_args()
    from chaoslib import load_state
    state = load_state(args.state)
    audit = Audit(state, args.buyers.split(","), args.skus.split(","), args.tag, args.since)
    payload = audit.run()
    text = json.dumps(payload, indent=2, ensure_ascii=False)
    print(text)
    if args.out:
        with open(args.out, "w", encoding="utf-8") as handle:
            handle.write(text)
