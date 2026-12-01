# 실제 JVM 2대 결제 capture 중복 재측정 하네스

ADR-0120의 provider phase claim(#798)이 **서로 다른 OS process 두 개**에서 같은 결제
시도의 provider capture를 한 번만 호출하는지 센다. 한 JVM 안의 두 service
instance로 확인한 EXP-129와 달리, 이 하네스는 bootJar 프로세스 두 개가 PostgreSQL
하나를 공유하고 loopback PayPal stub 하나를 함께 호출하는 배포 형태를 만든다.

## 불변식

- 같은 `payment_attempt`의 capture는 `PayPal-Request-Id`가 하나다
- BEFORE(main에서 #798 코드를 revert): 두 인스턴스가 각자 authorize, capture를
  호출해 request ID당 capture 호출이 2건이 될 수 있다.
- AFTER(#798 claim): claim이 살아 있는 동안 두 번째 인스턴스는 provider를 호출하지
  않아 request ID당 capture 호출이 정확히 1건이다.

## 프로세스·포트

| 구성 | 주소 | 비고 |
|---|---|---|
| PostgreSQL 18.6 (container) | `127.0.0.1:18632` | 두 JVM이 공유 |
| Mailpit (container) | `127.0.0.1:18625` HTTP, `18626` SMTP | 가입 메일 확인용 |
| JVM A (bootJar host process) | `127.0.0.1:18681` | actuator 같은 포트 |
| JVM B (bootJar host process) | `127.0.0.1:18682` | 별도 PID |
| PayPal, BOK ECOS stub | `127.0.0.1:18699` | 호출 수 계수 |

두 JVM은 같은 `ATLAS_JWT_SIGNING_SECRET`, 같은 `ATLAS_DB_URL`, 다른
`ATLAS_SERVER_PORT`를 받는다. PayPal은 `PAYPAL_BASE_URL=http://127.0.0.1:18699`,
`ATLAS_PAYPAL_LOCAL_PROXY_ENABLED=true`로 loopback stub만 사용한다. 실 Sandbox와
외부 네트워크는 쓰지 않는다.

## 실행

측정은 호스트 전체 잠금 아래에서만 돌린다. 준비(빌드)는 잠금 전에 끝낼 수 있다.

```bash
load-tests/multi-instance/run.sh prepare
# 잠금 획득 후
load-tests/multi-instance/run.sh before
load-tests/multi-instance/run.sh after
```

JDK 25가 필요하다(`JDK25_HOME` 또는 macOS `java_home -v 25`). 이미 빌드한 jar를 재사용하려면 `ATLAS_JAR_BEFORE`, `ATLAS_JAR_AFTER`에 경로를
지정한다. 작업 디렉터리는 `ATLAS_CAPTURE_WORK`(기본 `~/.cache/atlas-capture-2jvm`)에
만들어지고 jar, 로그, 결과 JSON이 그 아래에 남는다. 결과 JSON은 저장소에 넣지 않는다.

BEFORE jar는 `git archive HEAD`에 #798 코드 diff의 reverse를 적용해 만든다. 저장소
파일은 건드리지 않는다. `run.sh`는 HEAD에 `8a592d24`가 조상인지 확인하고, revert한
트리에 claim 코드가 남아 있으면 중단한다.

## workload

`driver.py`가 판매자 1명, SKU 1개(재고 120), 구매자 1명을 만든 뒤 100회 반복한다.

1. 장바구니에 SKU 1개 담기
2. checkout 생성
3. `POST /api/checkouts/{id}/payment` → PayPal create-order, approval URL, attempt id
4. 같은 checkout의 `GET /payment/return?token=...`을 **barrier로 동시에 두 번**,
   한 번은 `:18681`, 한 번은 `:18682`로 보낸다.

stub 지연은 authorize 50 ms, capture 80 ms로 고정해 두 요청이 겹치는 창을 만든다.
100회가 끝나면 5초 정착 뒤 각 checkout의 최종 상태와 stub의 `/__stats`를 읽는다.

## 지표

`driver.py`가 아래 표를 출력하고 같은 값을 `results-<arm>.json`에 쓴다.

| 지표 | BEFORE | AFTER |
|---|---|---|
| successful operations | 100 | 100 |
| capture calls total | > 100 | 100 |
| calls on expected request IDs | > 100 | 100 |
| IDs with 0 / 1 / ≥2 capture calls | 0 / 소수 / 다수 | 0 / 100 / 0 |
| max capture calls per ID | 2 | 1 |
| extra capture calls | > 0 | 0 |
| unexpected capture request IDs | 0 | 0 |
| final-state violations | 0 | 0 |
| elapsed, load1 before/after | 기록 | 기록 |

기대 request ID는 `UUID.nameUUIDFromBytes(attemptId + ":capture")`로 계산해
`PayPal-Request-Id`와 정확히 비교한다. 합계만 보지 않고 ID별 0/1/2건 분포를 센다.

`driver.py`는 마지막에 `BEFORE REPRODUCED`, `AFTER PASSED`, `INVALID SAMPLE` 등의
판정을 출력한다. `INVALID SAMPLE`이면 수치를 증거로 쓰지 않는다.

## 한계

- stub은 loopback이며 실제 PayPal의 멱등, 샌드박스 동작을 재현하지 않는다. 금전
  효과는 `PayPal-Request-Id` 멱등에 기대고, 이 하네스는 호출 수만 센다.
- 1회 반복이다. 같은 request ID에 2건이 나오는 것은 확률적이므로 BEFORE가 100건이면
  재현 실패로 보고 재실행한다.
- 두 JVM은 같은 호스트, 같은 PostgreSQL을 쓴다. 네트워크 분리, rolling upgrade는
  다루지 않는다.
- 다른 측정 스택이 함께 돌면 load1을 기록하고 12를 넘거나 라벨 스택이 있으면
  오염으로 표시해 1회 재실행한다.
- claim은 capture 단계에서 관측된다. `completeApproval`의 authorize 호출은 같은
  request ID로 중복될 수 있고(ADR-0120 결정 6), stub은 authorize 호출도 별도로 센다.
