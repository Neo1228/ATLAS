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


def compose(tag, *args):
    return run(["bash", STACK, "compose", tag, *args])


def http(method, url, body=None):
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as response:
        text = response.read().decode()
        return json.loads(text) if text else {}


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
    psql(tag, "DELETE FROM event_inbox; DELETE FROM account_notification_outbox; "
              "UPDATE ev_account SET requested_at = NULL; DELETE FROM ev_run;")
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
        row = psql(tag, "SELECT (SELECT count(*) FROM account_notification_outbox WHERE status='PENDING'),"
                        "(SELECT count(*) FROM event_inbox WHERE consumer='account-notification' AND status='DONE'),"
                        "(SELECT count(*) FROM event_inbox WHERE consumer='domain-audit' AND status='DONE');",
                   "-F", ",").split(",")
        pending, notif_done, audit_done = (int(value) for value in row)
        if pending == 0 and notif_done >= int(notifications) and audit_done >= int(audits):
            print(json.dumps({"drained": True, "seconds": round(time.time() - started, 1), "pending": pending,
                              "notification_done": notif_done, "audit_done": audit_done}))
            return
        time.sleep(1)
    print(json.dumps({"drained": False, "seconds": float(limit), "pending": pending, "notification_done": notif_done,
                      "audit_done": audit_done}))


def cmd_report(tag, expected):
    expected = int(expected)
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
    inbox = psql(tag, "SELECT consumer, status, count(*), sum(attempts) - count(*) FROM event_inbox GROUP BY 1,2 ORDER BY 1,2;",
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
        "topic_end_offsets": {topic: topic_end_offsets(tag, topic) for topic in TOPICS},
    }
    print(json.dumps(result, indent=2, default=str))


def cmd_watch(tag, seconds, out_path):
    end = time.time() + float(seconds)
    with open(out_path, "w", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(["epoch_ms", "group", "total_lag", "partitions", "unassigned_partitions", "members"])
        while time.time() < end:
            for group in GROUPS:
                rows = describe(tag, group)
                unassigned = sum(1 for row in rows if row["member"] in ("-", ""))
                members = len({row["member"] for row in rows if row["member"] not in ("-", "")})
                writer.writerow([int(time.time() * 1000), group, sum(row["lag"] for row in rows), len(rows), unassigned,
                                 members])
            handle.flush()
            time.sleep(0.5)


def cmd_group(tag):
    for group in GROUPS:
        for row in describe(tag, group):
            print(group, row)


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


COMMANDS = {"seed": cmd_seed, "reset": cmd_reset, "load": cmd_load, "wait": cmd_wait, "report": cmd_report,
            "watch": cmd_watch, "group": cmd_group, "toxic": cmd_toxic}

if __name__ == "__main__":
    if len(sys.argv) < 3 or sys.argv[2] not in COMMANDS:
        raise SystemExit(__doc__)
    COMMANDS[sys.argv[2]](sys.argv[1], *sys.argv[3:])
