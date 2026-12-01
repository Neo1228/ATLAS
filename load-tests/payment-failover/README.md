# Payment failover harness

한 구매자의 checkout → PayPal 성공 → 재고 claim → 정산 원장 적용 구간에서
buyer-side PostgreSQL(`order-postgres`)을 정지, 재기동하고, 복구 뒤 불변식을
검사하는 재사용 하네스다. 실험 결과와 정확한 SQL은
`docs/03-experiments/EXP-136-payment-failover-buyer-db-stop.md`에 있다.

## 전제

- JDK 25 (bootJar toolchain)
- `atlas-application/build/libs/atlas-application.jar`
- `atlas-inventory-location/build/libs/atlas-inventory-location.jar`
- Docker와 `postgres:18.6`, `axllent/mailpit:v1.34.0` 이미지
- 하네스는 Gradle을 실행하지 않는다

## 실행

```bash
load-tests/payment-failover/run.sh                         # authorized (기본)
load-tests/payment-failover/run.sh capture-before-ledger
load-tests/payment-failover/run.sh claim-before-commit
KEEP_STACK=1 load-tests/payment-failover/run.sh            # 컨테이너 보존
```

`run.sh`는 새 임시 디렉터리에 `result.json`, `meta.txt`, `app.log`,
`location.log`, `paypal-stub.log`를 쓰고 그 경로를 출력한다. 불변식이 하나라도
실패하거나 흐름이 오류로 끝나면 종료 코드는 0이 아니다.

호스트 전체에서 한 번에 한 측정만 돌린다. 이 하네스는 compose 기동, JVM 기동
전에 measure lock을 잡고 teardown까지 유지한다.

## 구성

```text
host 127.0.0.1
  paypal_stub.py                   성공 전용 PayPal + capture hold + 호출 계수
  atlas-application (JDK 25)       buyer/order/payment/ledger + order-side workflow
  atlas-inventory-location         location 예약 CLAIMED 효과
docker
  order-postgres                   buyer-side DB (정지 대상)
  location-postgres                location 예약·재고
  mailpit                          가입 메일 인증
```

두 JVM을 호스트에서 띄우는 이유는 `PayPalProperties.validateBaseUrl()`가
`127.0.0.1`/`localhost`/`::1`(또는 sandbox 호스트)만 허용하고, 비표준 포트는
loopback proxy 설정을 요구하기 때문이다. compose 서비스 이름으로는 거부된다.

## 정지 지점

| point | 정지 직전 상태 | 무엇을 증명하는가 |
|---|---|---|
| `authorized` | authorization 커밋, capture 요청이 stub에 hold, 재고 claim 완료 | authorization, claim이 DB 정지에서 살아남고 capture 재시도가 money effect 1회로 수렴 |
| `capture-before-ledger` | `CAPTURED` 커밋, 정산 insert transaction 열림 | capture 이후 원장 적용 전 DB 정지에서도 원장 정확히 1건 |
| `claim-before-commit` | location DB는 `CLAIMED`, buyer-side command commit 전 | 원격 claim이 buyer-side 기록 없이 살아남아도 예약 중복, 고아 없이 재사용 |

`capture-before-ledger`와 `claim-before-commit`은 해당 transaction 창을 5초
늘리는 테스트 전용 trigger를 buyer DB에만 설치하고 재기동 뒤 제거한다. 장애
자체는 `docker compose stop -t 2 order-postgres`이며 trigger는 응용 코드를
바꾸지 않는다.

## 범위 밖

네트워크 분할, 패킷 손실, provider timeout/응답 유실, 실제 replica failover,
JVM kill/pause, 다중 인스턴스 claim 경합, location-side 장애, 부하/backpressure는
이 하네스가 검증하지 않는다. 자세한 목록과 이유는 EXP-136에 있다.
