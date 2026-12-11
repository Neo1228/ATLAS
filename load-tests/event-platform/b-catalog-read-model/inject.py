#!/usr/bin/env python3
"""EXP-190 순서 역전·중복 주입. Kafka topic 에 이벤트를 직접 생산한다.

  inject.py <stack-tag> synth <out-expected.tsv> [count=2000]   합성 상품: 최대 version 3~5 이하의 모든 version 을 중복 2건과 함께 무작위 순서로
  inject.py <stack-tag> stale [limit=1000]                       실제 상품: 현재 version 보다 낮은 version 의 반대 상태 이벤트(낡은 이벤트)

두 모드 모두 이벤트를 key=productId 로 보낸다. 순서가 무작위라 같은 key 안에서 높은 version 뒤에 낮은 version 이 온다.
"""
import json, os, random, subprocess, sys, time, uuid

HERE = os.path.dirname(os.path.abspath(__file__))
STACK = os.path.join(HERE, "..", "..", "evidence", "stack.sh")
TOPIC = "atlas.catalog.product-changes"
tag, mode = sys.argv[1], sys.argv[2]
random.seed(190)


def event(pid, version, status, online, name="합성 상품"):
    return json.dumps({"schemaVersion": 1, "eventId": version, "productId": pid, "version": version,
                       "sellerId": str(uuid.UUID(int=1)), "primaryCategoryId": str(uuid.UUID(int=2)), "name": name,
                       "description": "주입 이벤트", "status": status, "onlineAvailable": online,
                       "occurredAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}, ensure_ascii=False)


def produce(lines):
    payload = "\n".join(lines) + "\n"
    subprocess.run(["bash", STACK, "compose", tag, "exec", "-T", "kafka-1", "/opt/kafka/bin/kafka-console-producer.sh",
                    "--bootstrap-server", "kafka-1:9092", "--topic", TOPIC, "--property", "parse.key=true",
                    "--property", "key.separator=|"], input=payload, text=True, check=True, capture_output=True)


def state(v):
    return ("ACTIVE" if v % 2 == 1 else "INACTIVE"), (v % 3 != 0)


if mode == "synth":
    out, count = sys.argv[3], int(sys.argv[4]) if len(sys.argv) > 4 else 2000
    events, expected = [], []
    for _ in range(count):
        pid = str(uuid.UUID(int=random.getrandbits(128), version=4))
        top = random.choice([3, 4, 5])
        versions = list(range(1, top + 1)) + random.sample(range(1, top + 1), 2)  # 중복 2건
        for v in versions:
            events.append((pid, v))
        status, online = state(top)
        expected.append(f"{pid}\t{top}\t{status}\t{'t' if online else 'f'}")
    random.shuffle(events)
    produce([f"{pid}|{event(pid, v, *state(v), name=f'합성 상품 v{v}')}" for pid, v in events])
    open(out, "w").write("\n".join(expected) + "\n")
    print(f"INJECT synth products={count} events={len(events)} expected_file={out}")
elif mode == "stale":
    limit = int(sys.argv[3]) if len(sys.argv) > 3 else 1000
    rows = subprocess.run(["bash", STACK, "compose", tag, "exec", "-T", "postgres", "psql", "-XAt", "-F", "\t", "-U", "atlas",
                           "-d", "atlas", "-c",
                           "SELECT p.product_id, p.version, p.status, COALESCE(c.available, FALSE), p.seller_id, "
                           "p.primary_category_id, p.name FROM product p LEFT JOIN product_channel_availability c ON "
                           "c.product_id = p.product_id AND c.sales_channel = 'ONLINE_STORE' WHERE p.name LIKE '%핫셋%' "
                           f"ORDER BY p.product_id LIMIT {limit}"], check=True, capture_output=True, text=True).stdout
    lines = []
    for r in rows.strip().split("\n"):
        pid, ver, status, online, seller, cat, name = r.split("\t")
        flipped = "INACTIVE" if status == "ACTIVE" else "ACTIVE"
        lines.append(f"{pid}|" + json.dumps({"schemaVersion": 1, "eventId": 0, "productId": pid, "version": int(ver) - 1,
                     "sellerId": seller, "primaryCategoryId": cat, "name": name + " 낡은 이벤트", "description": "낡은 이벤트",
                     "status": flipped, "onlineAvailable": online != "t",
                     "occurredAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}, ensure_ascii=False))
    produce(lines)
    print(f"INJECT stale events={len(lines)}")
