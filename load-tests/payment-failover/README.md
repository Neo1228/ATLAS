> RETIRED: PayPal stub removed. Use the real PayPal sandbox; this document records stub-era measurements and cannot be rerun as written. See [REAL_PROVIDER](../../REAL_PROVIDER.md)

# Payment failover harness

- 구간: 한 구매자의 checkout, PayPal 성공, 재고 claim, 정산 원장 적용
- 대상: buyer-side PostgreSQL(`order-postgres`) 정지·재기동, 복구 뒤 불변식 검사
- 용도: 재사용 하네스
- 실험 결과와 정확한 SQL: `docs/03-experiments/EXP-136-payment-failover-buyer-db-stop.md`

## 전제

- JDK 25 (bootJar toolchain)
- `atlas-application/build/libs/atlas-application.jar`
- `atlas-inventory-location/build/libs/atlas-inventory-location.jar`
- Docker와 `postgres:18.6`, `axllent/mailpit:v1.34.0` 이미지
- 하네스의 Gradle 실행 0

## 실행

```bash
load-tests/payment-failover/run.sh                         # authorized (기본)
load-tests/payment-failover/run.sh capture-before-ledger
load-tests/payment-failover/run.sh claim-before-commit
KEEP_STACK=1 load-tests/payment-failover/run.sh            # 컨테이너 보존
```

- `run.sh`의 새 임시 디렉터리 출력: `result.json`/`meta.txt`/`app.log`/`location.log`/`paypal-stub.log`
- 출력 경로: 동일 디렉터리
- 불변식 실패 또는 흐름 오류 종료 시 종료 코드 != 0

- 호스트 전체에서 동시 측정 1건 제한
- compose·JVM 기동 전 measure lock 획득, teardown까지 유지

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

- 두 JVM의 호스트 기동 이유: `PayPalProperties.validateBaseUrl()`의 `127.0.0.1`/`localhost`/`::1`(또는 sandbox 호스트) 허용
- 비표준 포트는 loopback proxy 설정 필수
- compose 서비스 이름은 거부

## 정지 지점

| point | 정지 직전 상태 | 무엇을 증명하는가 |
|---|---|---|
| `authorized` | authorization 커밋, capture 요청이 stub에 hold, 재고 claim 완료 | authorization·claim의 정지 생존, capture 재시도 effect 1회 수렴 |
| `capture-before-ledger` | `CAPTURED` 커밋, 정산 insert transaction 열림 | capture 이후 원장 적용 전 DB 정지에서도 원장 정확히 1건 |
| `claim-before-commit` | location DB는 `CLAIMED`, buyer-side command commit 전 | 원격 claim이 buyer-side 기록 없이 살아남아도 예약 중복, 고아 없이 재사용 |

- `capture-before-ledger`와 `claim-before-commit`은 해당 transaction window 5초 연장 테스트 전용 trigger를 buyer DB에만 설치, 재기동 뒤 제거
- 장애 자체: `docker compose stop -t 2 order-postgres`
- trigger의 응용 코드 변경 0

## 범위 밖

- 네트워크 분할
- 패킷 손실
- provider timeout/응답 유실
- 실제 replica failover
- JVM kill/pause
- 다중 인스턴스 claim 경합
- location-side 장애
- 부하/backpressure

- 위 항목은 이 하네스 검증 범위 밖
- 상세 목록과 이유: EXP-136
