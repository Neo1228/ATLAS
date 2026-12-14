# 실제 JVM 2대 capture 중복 재측정 하네스

- 대상: ADR-0120의 provider phase claim(#798)
- 범위: **서로 다른 OS process 두 개**에서 같은 결제 시도의 provider capture 1회 호출 여부
- 차이: 한 JVM 안의 두 service instance 확인(EXP-129)과 달리 bootJar 프로세스 2개가 PostgreSQL 1개를 공유
- 형태: 두 프로세스가 loopback PayPal stub 1개를 함께 호출하는 배포 형태

## 불변식

- 같은 `payment_attempt`의 capture는 `PayPal-Request-Id` 1개
- BEFORE(main에서 #798 코드 revert): 두 인스턴스가 각자 authorize, capture를 호출
- BEFORE 결과: request ID당 capture 호출 2건 가능성
- AFTER(#798 claim): claim 생존 중 두 번째 인스턴스는 provider 미호출, request ID당 capture 호출 정확히 1건

## 프로세스·포트

| 구성 | 주소 | 비고 |
|---|---|---|
| PostgreSQL 18.6 (container) | `127.0.0.1:18632` | 두 JVM이 공유 |
| Mailpit (container) | `127.0.0.1:18625` HTTP, `18626` SMTP | 가입 메일 확인용 |
| JVM A (bootJar host process) | `127.0.0.1:18681` | actuator 같은 포트 |
| JVM B (bootJar host process) | `127.0.0.1:18682` | 별도 PID |
| PayPal, BOK ECOS stub | `127.0.0.1:18699` | 호출 수 계수 |

- 공통 설정: 두 JVM에 같은 `ATLAS_JWT_SIGNING_SECRET`, 같은 `ATLAS_DB_URL`, 다른 `ATLAS_SERVER_PORT`
- PayPal 설정: `PAYPAL_BASE_URL=http://127.0.0.1:18699`, `ATLAS_PAYPAL_LOCAL_PROXY_ENABLED=true`
- 배제: 실 Sandbox와 외부 네트워크

## 실행

- 측정: 호스트 전체 잠금 아래에서만 실행
- 준비: 잠금 전 빌드 완료

```bash
load-tests/multi-instance/run.sh prepare
# 잠금 획득 후
load-tests/multi-instance/run.sh before
load-tests/multi-instance/run.sh after
```

- JDK: 25 필요(`JDK25_HOME` 또는 macOS `java_home -v 25`)
- jar 재사용: `ATLAS_JAR_BEFORE`, `ATLAS_JAR_AFTER`에 경로 지정
- 작업 디렉터리: `ATLAS_CAPTURE_WORK`(기본 `$ATLAS_LOCAL/cache/capture-2jvm`)에 jar, 로그, 결과 JSON 생성
- 결과 JSON: 저장소 미포함
- BEFORE jar: `git archive HEAD`에 #798 코드 diff의 reverse 적용, 저장소 파일 무변경
- 중단 조건: `run.sh`가 HEAD에 `8a592d24`의 조상 여부 확인, revert한 트리에 claim 코드 잔존 시 중단

## workload

- 생성: `driver.py`가 판매자 1명, SKU 1개(재고 120), 구매자 1명을 만들고 100회 반복

1. 장바구니에 SKU 1개 담기
2. checkout 생성
3. `POST /api/checkouts/{id}/payment` → PayPal create-order, approval URL, attempt id
4. 같은 checkout의 `GET /payment/return?token=...`을 **barrier로 동시에 두 번**, 한 번은 `:18681`, 한 번은 `:18682`로 전송

- 지연 고정: stub authorize 50 ms, capture 80 ms로 두 요청의 겹침 window 생성
- 수집: 100회 종료와 5초 정착 뒤 각 checkout의 최종 상태와 stub의 `/__stats` 판독

## 지표

- 출력: `driver.py`가 아래 표를 출력하고 같은 값을 `results-<arm>.json`에 기록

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

- 기대 ID: `UUID.nameUUIDFromBytes(attemptId + ":capture")` 계산 뒤 `PayPal-Request-Id`와 정확 비교
- 분포: 합계만 아니라 ID별 0/1/2건 분포 집계
- 판정: `driver.py`가 `BEFORE REPRODUCED`, `AFTER PASSED`, `INVALID SAMPLE` 등 출력
- 무효: `INVALID SAMPLE` 시 수치를 증거로 미사용

## 한계

- stub은 loopback, 실제 PayPal의 멱등·샌드박스 동작 미재현, 금전 효과는 `PayPal-Request-Id` 멱등 의존, 이 하네스는 호출 수만 집계
- 1회 반복, 같은 request ID의 2건 발생은 확률적, BEFORE 100건 시 재현 실패로 보고 재실행
- 두 JVM은 같은 호스트, 같은 PostgreSQL 사용, 네트워크 분리와 rolling upgrade 미처리
- 다른 측정 스택 동시 실행 시 load1 기록, 12 초과 또는 라벨 스택 존재 시 오염 표시 후 1회 재실행
- claim 관측 단계: capture
- `completeApproval`의 authorize 호출: 같은 request ID로 중복 가능(ADR-0120 결정 6)
- stub: authorize 호출도 별도 집계
