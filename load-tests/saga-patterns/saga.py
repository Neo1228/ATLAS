#!/usr/bin/env python3
"""EXP-183 saga 패턴 비교 하네스: 같은 합성 saga를 네 패턴으로 실행한다.

saga: RESERVE(location) -> CAPTURE(payment, 5% 거절) -> LEDGER(ledger) -> NOTIFY(notify)
거절이면 RELEASE(location)로 보상한다. 모든 단계 서비스는 별도 database와 별도 process다.

패턴(PATTERN 환경 변수)
  a  DB 오케스트레이션: saga row + lease claim worker, 단계는 HTTP + Idempotency-Key
  b  Kafka command/reply(단순): commit 뒤 직접 produce, 타임아웃 sweeper 재전송, 효과 자연 키만
  c  choreography: 서비스별 outbox relay, 이전 이벤트 구독, 효과 자연 키만, inbox 없음
  d  outbox + inbox 오케스트레이션: 양쪽 outbox relay와 inbox 중복 제거
  c2 (PATTERN=c, C_IDEMPOTENT=1, NOTIFY_KEY=1) choreography + inbox + notify 자연 키(#1259): 중복 제거 마커와 효과를 같은 transaction 에,
     외부 호출(payment capture)은 in-progress 기록 -> 호출 -> completed(Azure Idempotent Consumer 패턴). run.py 가 이름 c2 로 부른다

주입은 CRASH_ROLE/CRASH_POINT/CRASH_AT_S 으로 한 process에 건다(os._exit(137), 정리·commit 없음).
이 파일은 runner 컨테이너 안에서만 실행된다. 호스트 구동은 run.py.
"""
import collections
import hashlib
import http.client
import http.server
import json
import os
import random
import socketserver
import subprocess
import sys
import threading
import time
import uuid

import psycopg
from confluent_kafka import Consumer, KafkaError, KafkaException, Producer

E = os.environ
PATTERN = E.get('PATTERN', 'a')
RUN = E.get('RUN', 'r0')
OUT = E.get('OUT', '/out')
ROLE = E.get('ROLE', 'supervisor')
RATE = float(E.get('RATE', '100'))
DURATION = float(E.get('DURATION', '15'))
PROVIDER_MS = float(E.get('PROVIDER_MS', '20'))
DECLINE_PCT = int(E.get('DECLINE_PCT', '5'))
LEASE_S = float(E.get('LEASE_S', '5'))
SWEEP_S = float(E.get('SWEEP_S', '10'))
CALL_TIMEOUT_S = float(E.get('CALL_TIMEOUT_S', '1.0'))
RESTART_DELAY_S = float(E.get('RESTART_DELAY_S', '2'))
WORKERS = int(E.get('WORKERS', '8'))
CONSUMERS = int(E.get('CONSUMERS', '3'))     # 메시지 패턴의 consumer thread 수(= topic partition 수)
DUP = E.get('DUP', '0') == '1'            # X6: 모든 produce를 2회 전달
CLAIM_FIRST = E.get('CLAIM_FIRST', '1') == '1'   # (a)의 Idempotency-Key를 효과 실행 전에 먼저 점유(경쟁 호출을 key 행 잠금으로 직렬화). 0이면 SELECT 후 효과 실행(구 (a), EXP-183 #1245의 a1)
C_IDEMPOTENT = E.get('C_IDEMPOTENT', '0') == '1'   # (c2) choreography 소비자에 inbox 를 둔다(#1259). 0이면 (c)는 EXP-183과 같이 inbox 없음
NOTIFY_KEY = E.get('NOTIFY_KEY', '0') == '1'       # (c2) notify 효과에 자연 키 (saga, 단계)를 둔다. 0이면 호출마다 효과가 생긴다(EXP-183과 같음)
MERGE_PAYLED = E.get('MERGE_PAYLED', '0') == '1'   # (am) payment 와 ledger 를 한 서비스·한 database 로 합쳐 capture 와 원장 기록을 로컬 ACID 한 transaction 으로 처리(#1259, 경계 비교). 0이면 EXP-183과 같음
ARRIVAL = E.get('ARRIVAL', 'fixed')                # fixed: 등간격(EXP-183과 같음). poisson: 지수 분포 도착 간격(open 모델, #1259)
ARRIVAL_TICK_S = float(E.get('ARRIVAL_TICK_S', '0.05'))   # 부하 생성기 반복 주기(commit 묶음 단위)
ARRIVAL_SEED = int(E.get('ARRIVAL_SEED', '192'))
INBOX_LATE = E.get('INBOX_LATE', '1') == '1'   # (d)의 inbox 삽입을 효과·reply outbox와 같은 transaction 끝으로 둠. 0이면 효과 실행 전 삽입(구 (d), EXP-183 #1245의 d1)
STALE = E.get('STALE', '0') == '1'        # X7: 각 saga의 첫 메시지를 3초 뒤 다시 전달(역전)
SLOW_PROVIDER = E.get('SLOW_PROVIDER', '0') == '1'   # X10: 일부 provider 응답이 timeout보다 늦음
CRASH_ROLE = E.get('CRASH_ROLE', '')
CRASH_POINT = E.get('CRASH_POINT', '')
CRASH_AT_S = float(E.get('CRASH_AT_S', '5'))   # 부하 시작 후 이 시각 이후 첫 도달에서 종료
ARMED = E.get('ARMED', '0') == '1'
OTLP_URL = E.get('OTLP_URL', '')         # 비어 있으면 trace 전송 0건(행렬 run은 항상 비어 있음). 증거 run만 jaeger:4318
# 분산 구성(EXP-192)은 아래 환경 변수로 broker 주소, partition·replication, database 호스트, 서비스 호스트를 바꾼다.
# 기본값은 EXP-183의 단일 broker, 단일 PostgreSQL, 한 컨테이너 구성과 같다.
KAFKA = E.get('KAFKA', 'kafka:9092')
PARTITIONS = int(E.get('PARTITIONS', '3'))
REPLICATION = int(E.get('REPLICATION', '1'))
KEY_MODE = E.get('KEY_MODE', 'saga')       # saga: partition key = saga id(orderId). rand: 메시지마다 임의 key(EXP-192 대조군)
STALE_DELAY_S = float(E.get('STALE_DELAY_S', '3.0'))     # X7: 첫 메시지를 다시 전달하는 지연
STALE_ALL = E.get('STALE_ALL', '0') == '1'      # X7r: 첫 메시지만이 아니라 모든 메시지를 지연 재전달(진행 중인 saga 의 이전 단계 메시지가 뒤늦게 도착)
STALE_JITTER_S = float(E.get('STALE_JITTER_S', '0'))     # X7r: 지연에 더하는 [0, jitter) 균등 난수(재전달이 원 처리와 겹치도록)
SESSION_TIMEOUT_MS = int(E.get('SESSION_TIMEOUT_MS', '6000'))   # EXP-183 기본값. 분산 구성은 CPU 경합 때 가짜 rebalance 를 줄이려 더 길게 둔다
FETCH_WAIT_MS = int(E.get('FETCH_WAIT_MS', '50'))          # consumer 가 빈 partition 에 거는 long poll. 데이터가 있으면 즉시 반환되므로 지연에는 영향이 없고 broker 요청 수만 줄인다
INSTANCE = E.get('INSTANCE', '')           # 같은 role 컨테이너가 여럿일 때 stats 파일 이름 충돌 방지
DSN = {
    'orch': f"host={E.get('PG_HOST_ORCH', 'pg-orch')} dbname=orch user=saga password=saga-local-only",
    'loc': f"host={E.get('PG_HOST_LOC', 'pg-svc')} dbname=loc user=saga password=saga-local-only",
    'pay': f"host={E.get('PG_HOST_PAY', 'pg-svc')} dbname=pay user=saga password=saga-local-only",
    'led': f"host={E.get('PG_HOST_LED', 'pg-svc')} dbname=led user=saga password=saga-local-only",
    'ntf': f"host={E.get('PG_HOST_NTF', 'pg-svc')} dbname=ntf user=saga password=saga-local-only",
}
PORTS = {'location': 9101, 'payment': 9102, 'ledger': 9103, 'notify': 9104}
SVC_DB = {'location': 'loc', 'payment': 'pay', 'ledger': 'led', 'notify': 'ntf'}
TERMINAL = ('COMPLETED', 'COMPENSATED')
STAT = collections.Counter()


def t(name):
    return f'{RUN}.{name}'


def declines(saga):
    return int(hashlib.md5(saga.encode()).hexdigest(), 16) % 100 < DECLINE_PCT


_LOAD_START = None


def load_start():
    """supervisor가 부하 시작 시각을 파일에 적는다. 없으면 0(기동 직후)."""
    global _LOAD_START
    if _LOAD_START is None:
        try:
            with open(f'{OUT}/start_ts') as handle:
                _LOAD_START = float(handle.read())
        except (OSError, ValueError):
            return 0.0
    return _LOAD_START


def slow(saga):
    """X10: 부하 시작 3~8초 사이에 saga의 10%는 provider 응답이 호출자 timeout보다 늦다."""
    if not SLOW_PROVIDER or int(hashlib.sha1(saga.encode()).hexdigest(), 16) % 10 != 0:
        return False
    return load_start() + 3 <= time.time() < load_start() + 8


_crash_lock = threading.Lock()


def crash(point):
    """주입: 부하 시작 CRASH_AT_S초 뒤 이 process가 point를 처음 지날 때 즉시 종료한다."""
    if ARMED and ROLE == CRASH_ROLE and point == CRASH_POINT and load_start() > 0 \
            and time.time() >= load_start() + CRASH_AT_S:
        with _crash_lock:   # consumer thread 여러 개가 동시에 도달해도 kill_ts를 한 번만 완전하게 쓴다(빈 파일 방지)
            if not os.path.exists(f'{OUT}/kill_ts') or os.path.getsize(f'{OUT}/kill_ts') == 0:
                with open(f'{OUT}/kill_ts', 'w') as handle:
                    handle.write(repr(time.time()))
                    handle.flush()
                    os.fsync(handle.fileno())
            os._exit(137)


def connect(name):
    for _ in range(60):
        try:
            return psycopg.connect(DSN[name], autocommit=False)
        except psycopg.OperationalError:
            time.sleep(0.5)
    raise RuntimeError('db unavailable ' + name)


def q(conn, sql, args=()):
    STAT['stmt'] += 1
    return conn.execute(sql, args)


def commit(conn):
    STAT['tx'] += 1
    conn.commit()


def flush_stats():
    while True:
        time.sleep(1)
        with open(f'{OUT}/stats.{ROLE}.{INSTANCE}.{os.getpid()}.json', 'w') as handle:
            json.dump(dict(STAT), handle)


# ---- 단계 효과 (모든 패턴 공통, 각 단계 서비스가 자기 DB에서 수행) ----------------------------------------------

def step_reserve(conn, saga):
    """location 예약. tombstone이 있으면 거절. 자연 키 saga_id. (결과, 이번 호출이 새 효과인가)"""
    if q(conn, 'SELECT 1 FROM tombstone WHERE saga_id=%s', (saga,)).fetchone():
        commit(conn)
        return 'REJECTED', False
    cur = q(conn, 'INSERT INTO reservation(saga_id,state) VALUES (%s,%s) ON CONFLICT DO NOTHING', (saga, 'RESERVED'))
    new = cur.rowcount == 1
    if new:
        q(conn, 'UPDATE stock SET available=available-1 WHERE id=1')
        q(conn, 'INSERT INTO effect_log(saga_id,kind) VALUES (%s,%s)', (saga, 'reserve'))
    return 'RESERVED', new


def step_release(conn, saga):
    q(conn, 'INSERT INTO tombstone(saga_id) VALUES (%s) ON CONFLICT DO NOTHING', (saga,))
    cur = q(conn, "UPDATE reservation SET state='RELEASED' WHERE saga_id=%s AND state='RESERVED'", (saga,))
    new = cur.rowcount == 1
    if new:
        q(conn, 'UPDATE stock SET available=available+1 WHERE id=1')
        q(conn, 'INSERT INTO effect_log(saga_id,kind) VALUES (%s,%s)', (saga, 'release'))
    return 'RELEASED', new


def step_capture(conn, saga):
    """provider 이중 서비스(Request-Id=saga)가 먼저 commit, 그 뒤 로컬 기록. 둘 사이가 X3."""
    time.sleep(PROVIDER_MS / 1000.0)
    result = 'DECLINED' if declines(saga) else 'CAPTURED'
    cur = q(conn, 'INSERT INTO provider_capture(idem_key,result,calls) VALUES (%s,%s,1) '
                  'ON CONFLICT (idem_key) DO UPDATE SET calls=provider_capture.calls+1 RETURNING result,(xmax=0)',
            (saga, result))
    result, inserted = cur.fetchone()
    if inserted and result == 'CAPTURED':
        q(conn, 'INSERT INTO effect_log(saga_id,kind) VALUES (%s,%s)', (saga, 'capture'))
    commit(conn)                                   # provider 쪽 효과 확정
    if slow(saga):
        time.sleep(3.0)                            # X10: 응답이 호출자 timeout보다 늦다
    crash('X3')                                    # provider는 capture했지만 로컬 기록 전
    cur = q(conn, 'INSERT INTO payment(saga_id,result) VALUES (%s,%s) ON CONFLICT DO NOTHING', (saga, result))
    return result, cur.rowcount == 1


def step_ledger(conn, saga):
    cur = q(conn, 'INSERT INTO ledger_entry(saga_id,kind) VALUES (%s,%s) ON CONFLICT DO NOTHING', (saga, 'capture'))
    new = cur.rowcount == 1
    if new:
        q(conn, 'INSERT INTO effect_log(saga_id,kind) VALUES (%s,%s)', (saga, 'ledger'))
    return 'POSTED', new


def step_notify(conn, saga):
    """기본은 자연 키가 없는 효과: 카운터 증가, 호출마다 효과가 생긴다. NOTIFY_KEY=1(c2)이면 (saga, 단계) 자연 키를 먼저 삽입하고 이미 있으면 효과 0건."""
    if NOTIFY_KEY and q(conn, "INSERT INTO notify_key(saga_id,step) VALUES (%s,'notify') ON CONFLICT DO NOTHING", (saga,)).rowcount == 0:
        return 'NOTIFIED', False
    q(conn, 'UPDATE notify_counter SET n=n+1 WHERE id=1')
    q(conn, 'INSERT INTO effect_log(saga_id,kind) VALUES (%s,%s)', (saga, 'notify'))
    return 'NOTIFIED', True


STEPS = {
    ('location', 'reserve'): step_reserve, ('location', 'release'): step_release,
    ('payment', 'capture'): step_capture, ('ledger', 'post'): step_ledger, ('notify', 'notify'): step_notify,
}
if MERGE_PAYLED:
    _capture_only = STEPS[('payment', 'capture')]

    def step_capture_and_ledger(conn, saga):
        """(am) capture 결과가 CAPTURED 이면 같은 database, 같은 transaction 에서 원장 항목까지 기록한다. 둘 사이에 중간 상태가 없다."""
        result, new = _capture_only(conn, saga)
        if result == 'CAPTURED':
            step_ledger(conn, saga)
        return result, new

    STEPS[('payment', 'capture')] = step_capture_and_ledger
# ---- trace(증거 run 전용): saga id에서 trace id를 정해 process가 달라도 한 trace로 묶는다 ---------------------------

_spans = collections.deque()


def trace_ids(saga):
    digest = hashlib.md5(saga.encode()).hexdigest()
    return digest, hashlib.md5((saga + 'root').encode()).hexdigest()[:16]


def emit_span(service, saga, name, start, end, attrs, root=False):
    trace, root_id = trace_ids(saga)
    attributes = [{'key': k, 'value': {'stringValue': str(v)}} for k, v in attrs.items()]
    _spans.append((service, {'traceId': trace, 'spanId': root_id if root else uuid.uuid4().hex[:16],
                             **({} if root else {'parentSpanId': root_id}), 'name': name, 'kind': 1,
                             'startTimeUnixNano': str(int(start * 1e9)), 'endTimeUnixNano': str(int(end * 1e9)),
                             'attributes': attributes}))


def send_spans_forever():
    host, _, port = OTLP_URL.partition(':')
    while True:
        time.sleep(0.5)
        batch = collections.defaultdict(list)
        while _spans:
            service, span = _spans.popleft()
            batch[service].append(span)
        if not batch:
            continue
        body = json.dumps({'resourceSpans': [
            {'resource': {'attributes': [{'key': 'service.name', 'value': {'stringValue': service}}]},
             'scopeSpans': [{'scope': {'name': 'exp183-saga-harness'}, 'spans': spans}]} for service, spans in batch.items()]})
        try:
            conn = http.client.HTTPConnection(host, int(port or 4318), timeout=5)
            conn.request('POST', '/v1/traces', body, {'Content-Type': 'application/json'})
            conn.getresponse().read()
            conn.close()
        except OSError:
            pass


def traced(service, step, fn):
    def wrapper(conn, saga):
        start = time.time()
        try:
            out = fn(conn, saga)
        except Exception as error:
            emit_span(service, saga, step, start, time.time(), {'pattern': PATTERN, 'error': type(error).__name__})
            raise
        emit_span(service, saga, step, start, time.time(), {'pattern': PATTERN, 'result': out[0], 'new_effect': out[1]})
        return out
    return wrapper


if OTLP_URL and ROLE != 'supervisor':
    STEPS = {key: traced(key[0], key[1], fn) for key, fn in STEPS.items()}
    threading.Thread(target=send_spans_forever, daemon=True).start()

# 단계 효과 직후(commit 전) 이름 -> X2 주입 지점
AFTER_EFFECT = {('location', 'reserve'): 'X2'}


# ---- Kafka 공통 ---------------------------------------------------------------------------------------------

_producer = None
_plock = threading.Lock()


def producer():
    global _producer
    with _plock:
        if _producer is None:
            _producer = Producer({'bootstrap.servers': KAFKA, 'acks': 'all', 'enable.idempotence': True,
                                  'linger.ms': 5, 'message.timeout.ms': 120000})
        return _producer


def message_key(saga):
    """partition key. 기본은 saga id(orderId)라 같은 topic 안에서 한 saga의 메시지가 한 partition 순서로 간다."""
    return saga.encode() if KEY_MODE == 'saga' else uuid.uuid4().hex.encode()


def produce(topic, key, payload):
    body = json.dumps(payload, separators=(',', ':')).encode()
    p = producer()
    copies = 2 if DUP else 1
    for _ in range(copies):
        STAT['msg'] += 1
        STAT['bytes'] += len(body)
        p.produce(t(topic), key=message_key(key), value=body)
    if STALE and (payload.get('first') or STALE_ALL):
        def later(topic=topic, key=key, body=body):
            time.sleep(STALE_DELAY_S + random.random() * STALE_JITTER_S)
            producer().produce(t(topic), key=message_key(key), value=body)
        threading.Thread(target=later, daemon=True).start()
    p.poll(0)


def consumer(group, topics):
    c = Consumer({'bootstrap.servers': KAFKA, 'group.id': t(group), 'enable.auto.commit': False,
                  'auto.offset.reset': 'earliest', 'session.timeout.ms': SESSION_TIMEOUT_MS,
                  'heartbeat.interval.ms': SESSION_TIMEOUT_MS // 3, 'fetch.wait.max.ms': FETCH_WAIT_MS})
    c.subscribe([t(x) for x in topics])
    return c


def consume_loop(c, handle):
    while True:
        msg = c.poll(0.2)
        if msg is None or msg.error():
            continue
        handle(json.loads(msg.value()))
        try:
            c.commit(msg, asynchronous=False)
        except KafkaException as error:
            # rebalance 로 member 가 밀려난 commit 실패. 효과는 이미 반영됐고 offset 만 남으므로 새 담당 consumer 가 같은 메시지를
            # 다시 받는다(at-least-once). process 를 죽이면 재시작이 또 rebalance 를 일으켜 연쇄한다(EXP-192 분산 구성에서 확인).
            if error.args[0].code() not in (KafkaError.UNKNOWN_MEMBER_ID, KafkaError.ILLEGAL_GENERATION,
                                           KafkaError.REBALANCE_IN_PROGRESS):
                raise
            STAT['commit_lost'] += 1


def relay_loop(conn_name):
    """outbox -> Kafka. 전송 확인 뒤에만 sent 표시(at-least-once)."""
    conn = connect(conn_name)
    while True:
        # 같은 service 의 컨테이너가 둘 이상이면 relay 도 둘이다. 둘 다 같은 미전송 행을 읽으면 이중 전송이 되므로
        # FOR UPDATE SKIP LOCKED 로 batch 를 나눠 가진다(전송 확인 뒤 sent 표시와 같은 transaction 에서 해제). 단일 instance 는 EXP-183 과 같다.
        rows = q(conn, 'SELECT id,topic,key,payload FROM outbox WHERE NOT sent ORDER BY id LIMIT 200 FOR UPDATE SKIP LOCKED').fetchall()
        if not rows:
            commit(conn)
            time.sleep(0.05)
            continue
        crash('X1')                              # outbox commit 뒤, 전송 전
        for _, topic, key, payload in rows:
            produce(topic, key, json.loads(payload))
        producer().flush(30)
        q(conn, 'UPDATE outbox SET sent=true WHERE id = ANY(%s)', ([r[0] for r in rows],))
        commit(conn)


def outbox_add(conn, topic, saga, payload):
    q(conn, 'INSERT INTO outbox(topic,key,payload) VALUES (%s,%s,%s)', (topic, saga, json.dumps(payload)))


# ---- 단계 서비스 ---------------------------------------------------------------------------------------------

def run_http_service(service):
    """패턴 a: HTTP 단계 서비스. Idempotency-Key 테이블이 inbox 역할을 한다."""
    local = threading.local()

    def db():
        if not hasattr(local, 'conn'):
            local.conn = connect(SVC_DB[service])
        return local.conn

    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def log_message(self, *args):
            pass

        def do_POST(self):
            step = self.path.strip('/')
            body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            saga, key = body['saga'], self.headers['Idempotency-Key']
            conn = db()
            try:
                if CLAIM_FIRST:
                    # a2: key를 먼저 삽입한다. 같은 key를 쥔 다른 transaction이 있으면 그쪽 commit까지 여기서 기다린다.
                    claimed = q(conn, "INSERT INTO idempotency(key,result) VALUES (%s,'') ON CONFLICT DO NOTHING", (key,)).rowcount == 1
                    row = None if claimed else q(conn, 'SELECT result FROM idempotency WHERE key=%s', (key,)).fetchone()
                    if row and row[0] == '':   # provider 중간 commit이 빈 점유를 확정한 경우: 단계를 다시 실행(provider는 멱등 키로 재생)
                        row = None
                else:
                    row = q(conn, 'SELECT result FROM idempotency WHERE key=%s', (key,)).fetchone()
                if row:
                    commit(conn)
                    out = row[0]
                else:
                    out, _ = STEPS[(service, step)](conn, saga)
                    if CLAIM_FIRST:
                        q(conn, 'UPDATE idempotency SET result=%s WHERE key=%s', (out, key))
                    else:
                        q(conn, 'INSERT INTO idempotency(key,result) VALUES (%s,%s) ON CONFLICT DO NOTHING', (key, out))
                    point = AFTER_EFFECT.get((service, step))
                    commit(conn)
                    if point:
                        crash(point)             # 효과 commit 뒤, 응답 전
            except Exception:
                conn.rollback()
                self.send_response(500)
                self.send_header('Content-Length', '0')
                self.end_headers()
                return
            data = json.dumps({'result': out}).encode()
            self.send_response(200)
            self.send_header('Content-Length', str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
        daemon_threads = True
        request_queue_size = 256

    Server(('0.0.0.0', PORTS[service]), Handler).serve_forever()


def idempotent_gate(conn, service, step, inbox_id):
    """(c2) Azure Idempotent Consumer: 중복이면 True(이미 처리했으니 건너뜀).
    - 외부 호출 단계(payment capture, provider 가 별도 commit): in-progress 마커를 먼저 commit -> 호출 -> 호출 뒤 completed. in-progress 가 남아 있으면 이전 시도가
      일부만 끝났을 수 있으므로 단계를 다시 실행한다(provider 는 Request-Id 로 재생, 로컬 효과는 자연 키)
    - 그 밖의 단계: 마커 삽입을 효과·outbox 와 같은 transaction 에 둔다(고유 제약이 동시 중복의 중재자: 먼저 쥔 transaction 의 commit 까지 기다린 뒤 충돌로 중복 판정)"""
    if (service, step) == ('payment', 'capture'):
        row = q(conn, 'SELECT state FROM inbox WHERE msg_id=%s', (inbox_id,)).fetchone()
        if row and row[0] == 'DONE':
            commit(conn)
            STAT['dup_skipped'] += 1
            return True
        if row:
            STAT['inprogress_redo'] += 1
        else:
            q(conn, "INSERT INTO inbox(msg_id,state) VALUES (%s,'IN_PROGRESS') ON CONFLICT DO NOTHING", (inbox_id,))
        commit(conn)
        return False
    if q(conn, "INSERT INTO inbox(msg_id,state) VALUES (%s,'DONE') ON CONFLICT DO NOTHING", (inbox_id,)).rowcount == 0:
        commit(conn)
        STAT['dup_skipped'] += 1
        return True
    return False


def run_message_service(service):
    """패턴 b, c, d: Kafka 소비 서비스. partition 수(3)만큼 consumer thread를 둔다."""
    inbox = PATTERN == 'd'
    inbox_late = inbox and INBOX_LATE
    c_idem = PATTERN == 'c' and C_IDEMPOTENT
    outbox = PATTERN in ('c', 'd')
    if outbox:
        threading.Thread(target=relay_loop, args=(SVC_DB[service],), daemon=True).start()
    if PATTERN == 'c':
        routes = {'location': {'ev.placed': ('reserve', 'ev.reserved'), 'ev.declined': ('release', 'ev.released')},
                  'payment': {'ev.reserved': ('capture', None)},
                  'ledger': {'ev.captured': ('post', 'ev.ledgered')},
                  'notify': {'ev.ledgered': ('notify', 'ev.notified')}}[service]
        topics = list(routes)
    else:
        routes = None
        topics = [f'cmd.{service}']
    def make_handle(conn):
      return lambda msg: handle(conn, msg)

    def handle(conn, msg):
        saga = msg['saga']
        if PATTERN == 'c':
            # 토픽은 메시지에 없으므로 type으로 구분한다. type은 이벤트 이름이다.
            step, out_topic = routes[msg['type']]
        else:
            step, out_topic = msg['type'], 'reply'
        inbox_id = f'{saga}:{msg["type"]}'
        try:
            if c_idem:
                if idempotent_gate(conn, service, step, inbox_id):
                    return
            elif inbox_late:
                # d2: 확인만 한다. 삽입은 아래 최종 commit에서 한다(단계 안의 provider 중간 commit이 inbox를 확정하지 않도록).
                if q(conn, 'SELECT 1 FROM inbox WHERE msg_id=%s', (inbox_id,)).fetchone():
                    commit(conn)
                    STAT['dup_skipped'] += 1
                    return
            elif inbox and q(conn, 'INSERT INTO inbox(msg_id) VALUES (%s) ON CONFLICT DO NOTHING', (inbox_id,)).rowcount == 0:
                commit(conn)
                STAT['dup_skipped'] += 1
                return
            result, new = STEPS[(service, step)](conn, saga)
            outs = []
            if PATTERN == 'c':
                if service == 'payment':
                    out_topic = 'ev.declined' if result == 'DECLINED' else 'ev.captured'
                if new:
                    outs.append((out_topic, {'saga': saga, 'type': out_topic}))
            else:
                outs.append(('reply', {'saga': saga, 'type': result}))
            if outbox:
                for topic, payload in outs:
                    outbox_add(conn, topic, saga, payload)
            if inbox_late:
                q(conn, 'INSERT INTO inbox(msg_id) VALUES (%s) ON CONFLICT DO NOTHING', (inbox_id,))
            if c_idem and (service, step) == ('payment', 'capture'):
                q(conn, "UPDATE inbox SET state='DONE' WHERE msg_id=%s", (inbox_id,))
            point = AFTER_EFFECT.get((service, step))
            commit(conn)
            if point:
                crash(point)
            if service == 'payment' and PATTERN == 'c':
                crash('X4')                      # capture 기록 뒤, 다음 이벤트 발송 전
            if not outbox:
                for topic, payload in outs:
                    produce(topic, saga, payload)
                producer().poll(0)
        except psycopg.Error:
            conn.rollback()
            time.sleep(0.2)
            raise

    def worker():
        conn = connect(SVC_DB[service])
        consume_loop(consumer(f'svc.{service}', topics), make_handle(conn))

    for _ in range(CONSUMERS - 1):
        threading.Thread(target=worker, daemon=True).start()
    worker()


# ---- 오케스트레이터 -------------------------------------------------------------------------------------------

NEXT = {  # 패턴 b, d: 상태 -> 다음 command
    'RESERVING': ('location', 'reserve'), 'CAPTURING': ('payment', 'capture'), 'POSTING': ('ledger', 'post'),
    'NOTIFYING': ('notify', 'notify'), 'RELEASING': ('location', 'release'),
}
REPLY = {  # (현재 상태, reply type) -> 다음 상태
    ('RESERVING', 'RESERVED'): 'CAPTURING', ('CAPTURING', 'CAPTURED'): 'POSTING', ('CAPTURING', 'DECLINED'): 'RELEASING',
    ('POSTING', 'POSTED'): 'NOTIFYING', ('NOTIFYING', 'NOTIFIED'): 'COMPLETED', ('RELEASING', 'RELEASED'): 'COMPENSATED',
}


def cmd_payload(saga, state, first=False):
    service, step = NEXT[state]
    payload = {'saga': saga, 'type': step}
    if first:
        payload['first'] = True
    return service, payload


def run_message_orchestrator():
    inbox = PATTERN == 'd'
    outbox = PATTERN == 'd'
    if outbox:
        threading.Thread(target=relay_loop, args=('orch',), daemon=True).start()

    def send(service, saga, payload, own):
        if outbox:
            outbox_add(own, f'cmd.{service}', saga, payload)
        else:
            return (f'cmd.{service}', saga, payload)

    def poll_new():
        c2 = connect('orch')
        while True:
            now = time.time()
            rows = q(c2, "UPDATE saga SET state='RESERVING',last_cmd_at=%s WHERE id IN (SELECT id FROM saga WHERE state='NEW' "
                         "ORDER BY created_at LIMIT 100 FOR UPDATE SKIP LOCKED) RETURNING id", (now,)).fetchall()
            pending = []
            for (saga,) in rows:
                service, payload = cmd_payload(saga, 'RESERVING', first=True)
                pending.append(send(service, saga, payload, c2))
            commit(c2)
            if rows:
                crash('X1')                      # 상태 commit 뒤, command 발송 전
            for item in pending:
                if item:
                    produce(*item)
            producer().poll(0)
            if not rows:
                time.sleep(0.05)

    def sweep():
        c3 = connect('orch')
        while True:
            time.sleep(1.0)
            cutoff = time.time() - SWEEP_S
            rows = q(c3, "SELECT id,state FROM saga WHERE state IN ('RESERVING','CAPTURING','POSTING','NOTIFYING','RELEASING') "
                         "AND last_cmd_at < %s LIMIT 500", (cutoff,)).fetchall()
            pending = []
            for saga, state in rows:
                q(c3, 'UPDATE saga SET last_cmd_at=%s WHERE id=%s AND state=%s', (time.time(), saga, state))
                service, payload = cmd_payload(saga, state)
                pending.append(send(service, saga, payload, c3))
                STAT['resend'] += 1
            commit(c3)
            for item in pending:
                if item:
                    produce(*item)
            producer().poll(0)

    threading.Thread(target=poll_new, daemon=True).start()
    threading.Thread(target=sweep, daemon=True).start()

    def handle(conn, msg):
        saga, typ = msg['saga'], msg['type']
        if inbox and q(conn, 'INSERT INTO inbox(msg_id) VALUES (%s) ON CONFLICT DO NOTHING', (f'{saga}:{typ}',)).rowcount == 0:
            commit(conn)
            STAT['dup_skipped'] += 1
            return
        row = q(conn, 'SELECT state FROM saga WHERE id=%s FOR UPDATE', (saga,)).fetchone()
        state = row[0] if row else None
        nxt = REPLY.get((state, typ))
        if nxt is None:                           # 이미 지난 reply 또는 순서 역전: 상태 CAS 실패로 무시
            commit(conn)
            STAT['stale_ignored'] += 1
            return
        if nxt in TERMINAL:
            crash('X5')                           # 마지막 reply 수신 뒤, 종료 표시 전
            q(conn, 'UPDATE saga SET state=%s,terminal_at=%s WHERE id=%s', (nxt, time.time(), saga))
            commit(conn)
            return
        q(conn, 'UPDATE saga SET state=%s,last_cmd_at=%s WHERE id=%s', (nxt, time.time(), saga))
        service, payload = cmd_payload(saga, nxt)
        pending = send(service, saga, payload, conn)
        commit(conn)
        if nxt == 'POSTING':
            crash('X4')                           # capture 기록 뒤, ledger 발송 전
        if pending:
            produce(*pending)
            producer().poll(0)

    def worker():
        conn = connect('orch')
        consume_loop(consumer('orch', ['reply']), lambda msg: handle(conn, msg))

    for _ in range(CONSUMERS - 1):
        threading.Thread(target=worker, daemon=True).start()
    worker()


def run_db_orchestrator():
    """패턴 a: saga row를 lease로 claim하고 단계 서비스를 HTTP로 호출한다."""
    stop = threading.Event()

    def call(local, service, step, saga):
        key = f'{saga}:{step}'
        conns = local.__dict__.setdefault('http', {})
        for attempt in range(2):
            try:
                c = conns.get(service)
                if c is None:
                    c = conns[service] = http.client.HTTPConnection(E.get('SVC_HOST_' + service.upper(), '127.0.0.1'), PORTS[service], timeout=CALL_TIMEOUT_S)
                c.request('POST', '/' + step, json.dumps({'saga': saga}), {'Content-Type': 'application/json',
                                                                             'Idempotency-Key': key})
                r = c.getresponse()
                data = r.read()
                if r.status != 200:
                    raise OSError('status %d' % r.status)
                return json.loads(data)['result']
            except (OSError, http.client.HTTPException):
                conns.pop(service, None)
                if attempt:
                    raise
        raise OSError('unreachable')

    def persist(conn, saga, expect, to, terminal=False):
        q(conn, 'UPDATE saga SET state=%s,terminal_at=%s,attempt=0 WHERE id=%s AND state=%s',
          (to, time.time() if terminal else None, saga, expect))
        commit(conn)

    def run_one(local, conn, saga, state):
        while state not in TERMINAL:
            if state == 'NEW':
                call(local, 'location', 'reserve', saga)
                persist(conn, saga, 'NEW', 'RESERVED')
                state = 'RESERVED'
                crash('X1')                       # 상태 commit 뒤, 다음 호출 전
            elif state == 'RESERVED':
                result = call(local, 'payment', 'capture', saga)
                nxt = 'DECLINED' if result == 'DECLINED' else ('LEDGERED' if MERGE_PAYLED else 'CAPTURED')
                persist(conn, saga, 'RESERVED', nxt)
                state = nxt
                if nxt != 'DECLINED':
                    crash('X4')                   # capture 기록 뒤, ledger 호출 전
            elif state == 'CAPTURED':
                call(local, 'ledger', 'post', saga)
                persist(conn, saga, 'CAPTURED', 'LEDGERED')
                state = 'LEDGERED'
            elif state == 'LEDGERED':
                call(local, 'notify', 'notify', saga)
                crash('X5')                       # 마지막 단계 성공 뒤, 종료 표시 전
                persist(conn, saga, 'LEDGERED', 'COMPLETED', terminal=True)
                state = 'COMPLETED'
            elif state == 'DECLINED':
                call(local, 'location', 'release', saga)
                persist(conn, saga, 'DECLINED', 'COMPENSATED', terminal=True)
                state = 'COMPENSATED'

    def worker():
        local = threading.local()
        conn = connect('orch')
        while not stop.is_set():
            now = time.time()
            row = q(conn, 'UPDATE saga SET lease_until=%s,attempt=attempt+1 WHERE id=(SELECT id FROM saga WHERE '
                          'state NOT IN (\'COMPLETED\',\'COMPENSATED\') AND lease_until<%s ORDER BY created_at '
                          'LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING id,state,attempt', (now + LEASE_S, now)).fetchone()
            commit(conn)
            if row is None:
                time.sleep(0.05)
                continue
            saga, state, attempt = row
            try:
                run_one(local, conn, saga, state)
            except (OSError, http.client.HTTPException, psycopg.Error):
                conn.rollback()
                backoff = min(0.5 * 2 ** (attempt - 1), 4.0)
                q(conn, 'UPDATE saga SET lease_until=%s WHERE id=%s', (time.time() + backoff, saga))
                commit(conn)
                STAT['retry'] += 1

    for _ in range(WORKERS):
        threading.Thread(target=worker, daemon=True).start()
    while True:
        time.sleep(3600)


# ---- choreography의 order 서비스, client --------------------------------------------------------------------

def run_order_choreography():
    conn = connect('orch')
    threading.Thread(target=relay_loop, args=('orch',), daemon=True).start()
    c = consumer('order', ['ev.notified', 'ev.released'])

    def handle(msg):
        saga, typ = msg['saga'], msg['type']
        target = 'COMPLETED' if typ == 'ev.notified' else 'COMPENSATED'
        crash('X5')
        cur = q(conn, "UPDATE saga SET state=%s,terminal_at=%s WHERE id=%s AND state NOT IN ('COMPLETED','COMPENSATED')",
                (target, time.time(), saga))
        commit(conn)
        if cur.rowcount == 0:
            STAT['stale_ignored'] += 1

    consume_loop(c, handle)


def run_client():
    conn = connect('orch')
    while not os.path.exists(f'{OUT}/start_ts') or os.path.getsize(f'{OUT}/start_ts') == 0:
        time.sleep(0.05)                          # 분산 구성: 구동기가 start_ts를 쓸 때까지 대기(supervise 구성은 이미 존재)
    start = time.time()
    n = 0

    def inject(created):
        saga = uuid.uuid4().hex
        q(conn, "INSERT INTO saga(id,state,created_at,lease_until) VALUES (%s,'NEW',%s,0)", (saga, created))
        if PATTERN == 'c':
            outbox_add(conn, 'ev.placed', saga, {'saga': saga, 'type': 'ev.placed', 'first': True})

    if ARRIVAL == 'poisson':
        # open 모델: 도착은 완료와 무관하게 지수 분포 간격(평균 1/RATE). created_at 은 생성기가 늦어도 "도착해야 했던 시각"으로 적어
        # 생성기 지연이 응답 시간에서 빠지지 않게 한다(coordinated omission 방지). 가장 늦은 도착 지연은 gen_lag 파일에 남긴다.
        rng = random.Random(ARRIVAL_SEED)
        next_t = rng.expovariate(RATE)
        lag_max = 0.0
        while next_t < DURATION:
            now = time.time() - start
            if next_t > now:
                time.sleep(min(next_t - now, ARRIVAL_TICK_S))
                continue
            while next_t < DURATION and next_t <= now:
                lag_max = max(lag_max, now - next_t)
                inject(start + next_t)
                n += 1
                next_t += rng.expovariate(RATE)
            commit(conn)
        with open(f'{OUT}/gen_lag', 'w') as handle:
            handle.write(repr(lag_max))
    else:
        while time.time() - start < DURATION:
            due = int((time.time() - start) * RATE) - n
            for _ in range(max(due, 0)):
                inject(time.time())
                n += 1
            commit(conn)
            time.sleep(0.05)
    with open(f'{OUT}/offered', 'w') as handle:
        handle.write(str(n))


# ---- supervisor -------------------------------------------------------------------------------------------

def roles():
    if PATTERN == 'a':
        return ['orch', 'location', 'payment', 'ledger', 'notify']
    if PATTERN == 'c':
        return ['order', 'location', 'payment', 'ledger', 'notify']
    return ['orch', 'location', 'payment', 'ledger', 'notify']


def run_role():
    threading.Thread(target=flush_stats, daemon=True).start()
    if ROLE == 'client':
        run_client()
        return
    if ROLE == 'orch':
        (run_db_orchestrator if PATTERN == 'a' else run_message_orchestrator)()
    elif ROLE == 'order':
        run_order_choreography()
    else:
        (run_http_service if PATTERN == 'a' else run_message_service)(ROLE)


def ensure_topics():
    """consumer가 아직 없는 topic을 구독하면 assignment에서 빠질 수 있어 run 시작 전에 모두 만든다."""
    from confluent_kafka.admin import AdminClient, NewTopic
    if PATTERN == 'a':
        return
    names = ['ev.placed', 'ev.reserved', 'ev.captured', 'ev.declined', 'ev.released', 'ev.ledgered', 'ev.notified'] \
        if PATTERN == 'c' else ['cmd.location', 'cmd.payment', 'cmd.ledger', 'cmd.notify', 'reply']
    admin = AdminClient({'bootstrap.servers': KAFKA})
    for future in admin.create_topics([NewTopic(t(n), num_partitions=PARTITIONS, replication_factor=REPLICATION) for n in names]).values():
        try:
            future.result(30)
        except Exception as error:
            if 'TOPIC_ALREADY_EXISTS' not in str(error):
                raise


def supervise():
    ensure_topics()
    procs = {}
    armed_first = {r: True for r in roles()}

    def spawn(role, armed):
        env = dict(E, ROLE=role, ARMED='1' if armed else '0')
        return subprocess.Popen([sys.executable, __file__, 'role'], env=env)

    for role in roles():
        procs[role] = spawn(role, armed_first[role] and role == CRASH_ROLE)
    time.sleep(float(E.get('SETTLE_S', '6')))      # 서비스 기동, consumer group 안정화
    with open(f'{OUT}/start_ts', 'w') as handle:
        handle.write(repr(time.time()))
    client = subprocess.Popen([sys.executable, __file__, 'role'], env=dict(E, ROLE='client', ARMED='0'))
    stop_at = None
    while True:
        for role, p in list(procs.items()):
            code = p.poll()
            if code is not None:
                if code == 137:
                    time.sleep(RESTART_DELAY_S)
                    procs[role] = spawn(role, False)
                else:
                    print('role exited', role, code, flush=True)
                    procs[role] = spawn(role, False)
        if os.path.exists(f'{OUT}/stop'):
            for p in procs.values():
                p.kill()
            client.kill()
            return
        time.sleep(0.2)


# ---- 관리 명령(runner 컨테이너 안에서 run.py가 호출) ---------------------------------------------------------

def admin_init():
    for name in ('loc', 'pay', 'led', 'ntf'):      # 서비스마다 database 호스트가 다를 수 있다(EXP-192)
        root = psycopg.connect(DSN[name].replace(f'dbname={name}', 'dbname=postgres'), autocommit=True)
        if not root.execute('SELECT 1 FROM pg_database WHERE datname=%s', (name,)).fetchone():
            root.execute(f'CREATE DATABASE {name}')
        root.close()
    schema = open(os.path.join(os.path.dirname(__file__), 'schema.sql')).read()
    for name in DSN:
        conn = connect(name)
        conn.execute(schema)
        conn.commit()
        conn.close()
    print('init ok')


def admin_reset():
    for name in DSN:
        conn = connect(name)
        conn.execute('TRUNCATE saga, outbox, inbox, idempotency, reservation, tombstone, effect_log, provider_capture, '
                     'payment, ledger_entry, notify_key RESTART IDENTITY')
        conn.execute('DELETE FROM stock')
        conn.execute('INSERT INTO stock VALUES (1, 100000000)')
        conn.execute('DELETE FROM notify_counter')
        conn.execute('INSERT INTO notify_counter VALUES (1, 0)')
        conn.commit()
        conn.close()
    print('reset ok')


def admin_evidence():
    conn = connect('orch')
    conn.execute('INSERT INTO evidence_saga SELECT %s,%s,id,created_at,terminal_at,state,%s,%s FROM saga',
                 (E['PATTERN'], E['SCENARIO'], float(E['KILL_TS']), float(E['START_TS'])))
    conn.commit()
    if OTLP_URL:
        threading.Thread(target=send_spans_forever, daemon=True).start()
        # saga 전체 구간을 root span으로 보낸다(단계 span의 parent)
        now = time.time()
        for saga, state, created, terminal in conn.execute('SELECT id,state,created_at,terminal_at FROM saga').fetchall():
            emit_span('saga-lifecycle', saga, 'saga', created, terminal or now,
                      {'pattern': E['PATTERN'], 'scenario': E['SCENARIO'], 'state': state}, root=True)
        while _spans:
            time.sleep(0.2)                         # 전송 thread가 비울 때까지
        time.sleep(1)
    print('evidence ok')


def admin_topics():
    """분산 구성: 구동기가 run마다 한 번 topic을 만든다(supervise가 없으므로)."""
    ensure_topics()
    print('topics ok')


def admin_cleanup():
    """run이 끝나면 이 run의 topic을 지운다. RF 3, partition 12 topic이 run마다 쌓이면 broker가 포화된다."""
    from confluent_kafka.admin import AdminClient
    admin = AdminClient({'bootstrap.servers': KAFKA})
    names = [n for n in admin.list_topics(timeout=30).topics if n.startswith(f'{RUN}.')]
    if names:
        for future in admin.delete_topics(names, operation_timeout=30).values():
            try:
                future.result(30)
            except Exception as error:
                print('delete failed', error)
    print('cleanup', len(names))


def admin_pending():
    conn = connect('orch')
    n = conn.execute("SELECT count(*) FROM saga WHERE state NOT IN ('COMPLETED','COMPENSATED')").fetchone()[0]
    total = conn.execute('SELECT count(*) FROM saga').fetchone()[0]
    print(json.dumps({'pending': n, 'total': total}))


def admin_collect():
    result = {'sagas': [], 'effects': {}, 'provider_replayed': 0, 'stock': None}
    conn = connect('orch')
    result['sagas'] = [list(r) for r in conn.execute('SELECT id,state,created_at,terminal_at FROM saga').fetchall()]
    for name in ('loc', 'pay', 'led', 'ntf'):
        c = connect(name)
        for saga, kind, n in c.execute('SELECT saga_id,kind,count(*) FROM effect_log GROUP BY 1,2').fetchall():
            result['effects'].setdefault(saga, {})[kind] = n
        if name == 'pay':
            result['provider_replayed'] = c.execute('SELECT coalesce(sum(calls-1),0) FROM provider_capture').fetchone()[0]
        if name == 'loc':
            result['stock'] = c.execute('SELECT available FROM stock').fetchone()[0]
            result['stock_start'] = 100000000
        if name == 'ntf':
            result['notify_counter'] = c.execute('SELECT n FROM notify_counter').fetchone()[0]
        c.close()
    stats = collections.Counter()
    for name in os.listdir(OUT):
        if name.startswith('stats.'):
            with open(os.path.join(OUT, name)) as handle:
                try:
                    stats.update(json.load(handle))
                except ValueError:
                    pass
    result['stats'] = dict(stats)
    print(json.dumps(result))


if __name__ == '__main__':
    mode = sys.argv[1] if len(sys.argv) > 1 else 'supervise'
    if mode == 'role':
        run_role()
    elif mode == 'init':
        admin_init()
    elif mode == 'reset':
        admin_reset()
    elif mode == 'topics':
        admin_topics()
    elif mode == 'cleanup':
        admin_cleanup()
    elif mode == 'pending':
        admin_pending()
    elif mode == 'evidence':
        admin_evidence()
    elif mode == 'collect':
        admin_collect()
    else:
        supervise()
