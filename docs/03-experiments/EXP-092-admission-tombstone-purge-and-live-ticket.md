# EXP-092: tombstone 정리와 live ticket 규칙

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**상태:** 로컬 합성 측정

- 운영 부하/SLA 근거 아님
- 시간 값은 맥락으로만 사용
- 가설·반증 조건: 실행 전 commit(`99e77394`) 등록
- 차이 기록: 아래 "사전 등록과 달라진 점"

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 100k/1M/5M tickets |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Synthetic SQL; no sustained load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제

- 배경: [ADR-0083](../02-decisions/adr/ADR-0083-admission-operational-values-and-lock-failure.md)의 미구현 결정 2건
- 표 증가: `admission_ticket` 행당 약 473 B, 정리 없이 무한 증가(EXP-090)
- slot 독점: 같은 구매자의 Idempotency-Key 변경 join 반복, ticket·K slot 다수 점유
- 피해자 1: 운영자(표 크기, 무제한 증가)
- 피해자 2: 같은 Seller-SKU의 다른 구매자(구매자 1명·bot의 slot 독점)
- 크기 근거: 가정, 실제 구매자 분포·트래픽 0건

## 가설과 반증 조건

- 판정 기준: **개수, buffer 수, 불변식**
- 시간 값: 공유 Mac 맥락
- 판정 종류: 확정/기각/판단 불가

| # | 가설 | 지표와 기대값 | 반증 조건 | 이 결과가 정하는 것 |
|---|---|---|---|---|
| H1 | retention 부분 인덱스 시 buffer가 표 크기와 무관 | A1/A2, N=100k/1M/5M, 최대/최소 ≤ 2 | 비율 > 2 | 마이그레이션 포함 여부 |
| H1-음성 | 인덱스 부재 시 A2 buffer의 표 크기 비례(탐지기 O(표) 증명) | 인덱스 없음, A2, N=100k 대 1M 비율 ≥ 5 | 비율 < 5이면 하네스 무효, H1 초록 무의미 | H1 판정 유효성 |
| H2 | 보호된 오래된 tombstone P의 인덱스 앞쪽 누적 시 읽기의 P 비례 | N=1M, anti-join, P=0/1k/10k/100k, 100k ≥ 20 × 0 | ≤ 5배 | 완화책 필요성 |
| H3 | batch 상한의 잠금 수/WAL/실행 시간 비례 묶음 | 1M, batch 100/500/5000, WAL/행 ≤ 1.5, 시간 비 ≤ 15, 잠긴 행 = batch | 어느 하나 불일치 | 기본 batch·상한 |
| H4 | 정리 인덱스의 만료 UPDATE 추가 비용 | 1,000행 WAL·시간, 인덱스 있음/없음, 각각 ≤ +30% | +30% 초과 | 쓰기 경로 인덱스 가치 |
| H5 | live 검사 문장의 Seller-SKU ticket 수 무관 | buffer, ticket 0/50k/500k, ≤ 8, 비율 ≤ 2 | > 8 또는 비율 > 2 | 잠금 안 검사 비용 허용성 |
| H5-음성 | 인덱스 부재 시 ticket 수 비례 | 인덱스 없음, 50k 대 0 비율 ≥ 20 | < 20이면 하네스 무효 | ADR-0083 비용 실재성 |
| H6 | 규칙(잠금 안 검사 + 부분 인덱스)의 join 지연 추가 비율 | 30 스레드/50k 선적재/900 join, 워밍업 100, n=5, p50 ≤ +10%·p99 ≤ +20% | 초과 또는 대조군 폭 > 10%(판단 불가) | 잠금 안 배치 여부 |
| H6-음성 | 인덱스 없는 규칙의 join 지연 | 같은 조건, p50 ≥ +50% | < +20%이면 인덱스 불필요, 마이그레이션 제외 | V4 필요성 |
| H7 | 규칙의 구매자 동시 join live 2개 차단 | 구매자 1명, Key 16개, 200회, 매 회 live 1, 나머지 409, 그 밖 0 | live ≥ 2 1회 또는 409 외 실패 | 규칙 정확성 |
| H7-음성 | 규칙 부재 시 live ≥ 2(탐지기 반응) | 규칙 끔, 200회, ≥ 95% 회차 live ≥ 2 | < 95%이면 하네스 미작동 | H7 판정 유효성 |
| H7-변이 | 검사 위치를 counter 잠금 앞으로 이동 시 중복 | 소스 임시 변경, 200회, ≥ 1회 live ≥ 2 | 0회이면 검사 위치 구분 불가 | 검사 위치 잠금 뒤 근거 |
| H8 | 유일 부분 인덱스의 경쟁 차단과 기존 중복 생성 실패 | 중복 live 2건 표, `CREATE UNIQUE INDEX`/비유일, 유일 실패·비유일 성공 | 유일도 성공 | 유일 인덱스 채택 여부 |
| H9 | 정리의 주문 ticket 무삭제 | N=1M(5% 주문 연결), batch 전체 비움, 삭제 0건 | 1건 이상 | 보존 계약 정확성 |
| H9-음성 | `NOT EXISTS` 제거 변형의 주문 ticket 삭제 | 같은 데이터, ≥ 1건 삭제 | 0건이면 하네스 미검출 | H9 판정 유효성 |
| H10 | 동시 정리의 중복/오류/교착 부재 | 연결 2개, 같은 후보, 20회, 삭제 합 = 후보 수·오류 0 | 합 ≠ 후보 수 또는 오류 | 다중 인스턴스 안전성(DB lease 필요성) |
| H11 | 정리 중 join 지연 불변 | H6 + 정리 loop(batch 500), n=5, p99 ≤ +20% | 초과 또는 대조군 폭 > 10%(판단 불가) | 정리 batch·주기 |

- 표본: H1~H5는 같은 데이터 5회(buffer 결정적, 반복은 오류 확인용)
- 시간: 최소/중앙/최대 기록
- H6·H11: 조건당 n=5, 조건 순서 무작위
- H7: 200회 0건 시 실패율 상한 3/200 = 1.5%(95%, rule of three)
- H10: 20회 0건 시 상한 3/20 = 15%, **강한 증거 아님**
- H10 확인 대상: 구조(SKIP LOCKED)

## 통제와 교란 요인 계획

- 대조군 (가): 변경 0건(규칙 끔, 인덱스 없음)
- 대조군 (나): 음성 대조군(위 `-음성`, `-변이`)
- 대조군 (다): 같은 컨테이너/데이터/부하의 전후 비교
- 반복 방식: 표 재생성 0건, `BEGIN … ROLLBACK`으로 같은 데이터 사용
- 공유 호스트: 실행 전후 `uptime`·`docker stats` 기록, 시간은 맥락
- 통제 불가 교란: "교란 요인" 표 기록
- 교란 후보와 배제: shared buffers(cold는 재시작 직후 1회 별도, 결론은 hit+read 합)
- autovacuum·hint bit: VACUUM 뒤 측정
- 플래너 통계: ANALYZE 뒤 측정
- JIT: 끔
- Hikari 풀 대기·counter 잠금 대기: 분리 0건(EXP-090과 동일)
- GC: JVM 1개 안에서 조건 교대
- harness 버그: 음성 대조군으로 증명
- 내려간 층: 앱 지연에서 PostgreSQL(`EXPLAIN`, `pg_stat_*`, WAL 위치)까지
- 하위 층: 증거 없으면 네트워크·OS로 미이동
- 멈춘 층·이유: 결과에 기록

## 교차 모듈 사실 (코드 읽기, 실행 전)

- 주문 조회(`OrderServiceImpl`): CAMPAIGN 주문마다 `admission.find(campaignId, ticketId)`
- ticket 부재: `TICKET_NOT_FOUND`
- 주문 보존: 영구, 읽기 시간 window의 끝 부재
- 결론: **보존 기간을 reader window보다 길게 잡는 방식 불성립**
- `releaseCheckoutSlot`: 주문 상태에 따라 ticket을 `EXPIRED`(결제 window 만료) 또는 `CHECKOUT_FAILED`로 변경
- `CHECKOUT_FAILED` 사유: 재고 없음, 구매자 취소, 판매 불가
- 귀결: 주문이 가리키는 ticket도 종료 상태
- `purchase_order.ticket_id`: `UNIQUE`(`purchase_order_ticket_unique`), FK 0건
- 주문 생성: `startCheckout` 직후 같은 transaction

## 대안 (초안, 결과로 보강)

| 대안 | 비용 | 위험 | 증거 자리 |
|---|---|---|---|
| 미실시 | 0 | 표 무한 증가(행당 473 B), 구매자별 slot 독점 | H1 비교 |
| 보존 기간만으로 보호 | 최소 | 주문 영구, 기간 보호 안전성 0건 | 위 교차 모듈 사실 |
| soft-delete 표시 | 열 + 쿼리 변경 | 표 감소 0건 | 미해당(논리) |
| archive 테이블로 이동 | 테이블, 이동 문장 | 같은 주문 조회 문제 유지 | 미해당(논리) |
| anti-join 정리(`NOT EXISTS purchase_order`) | SQL 한 문장, 인덱스 1개 | P(보호된 오래된 행)에 비례하는 읽기(H2) | H2, H9 |
| anti-join + "주문이 시작된 ticket" 표시 열 + 인덱스 제외 | 열, backfill, 코드 한 줄 | 표시와 주문의 불일치 가능(표시는 최적화일 뿐 정확성은 anti-join이 지킴) | H2 |
| anti-join + 메모리 cursor | 상태 있는 단일 객체 | 재시작 시 처음부터, 인스턴스별 cursor | H2 |
| live 규칙: 잠금 안 검사 + 부분 인덱스 | 인덱스 1개 + 검사 문장 | 잠금 보유 시간 증가(H5, H6) | H5, H6, H7 |
| live 규칙: DB 유일 부분 인덱스 | 인덱스 1개 | 기존 중복 데이터에서 생성 실패, 위반이 500 | H8 |

- 의사결정 규칙(실행 전 등록)
- (1) H2 확정 + P=100k에서 50,000 buffer 초과 또는 warm 100 ms 초과
- (1) 완화책 2개(표시 열, cursor)를 같은 데이터로 측정
- (1) 선택: O(batch)·표면이 작은 쪽, 아니면 완화책 없이 배포하고 재검토 조건 기록
- (2) live 규칙: H6 확정 시 잠금 안 검사 + 부분 인덱스 기본
- (2) 유일 인덱스: join p50 10% 이상 개선 + H8 마이그레이션 위험 해소 시만 채택
- (3) 음성 대조군 무반응: 해당 가설 판정 "판단 불가"

## 사전 등록과 달라진 점

- **산출물 위치 변경**
- 사전 등록: `load-tests/admission-tombstone/` harness
- 실행 뒤 저장소: 이 문서, ADR-0088, 재현 SQL 1개(`EXP-092-admission-tombstone-purge.sql`), 코드·통합 테스트
- harness(합성 적재 SQL, 단계 스크립트, 계측 Java): 저장소 밖
- harness 방법/변수/명령: 아래 "삭제한 파일의 내용"
- **첫 Part A harness 오류**
- 원인: cutoff를 문장마다 `now()`로 재계산, 5,000,000행 실행 중 표 행이 cutoff 초과
- 증상: "정리할 행 없는 정상 상태"에 후보 수백 행(5M A2a buffer 1,349~1,499, 1M 22~25)
- 발견: 음성 대조군이 아니라 **비정상적으로 큰 정상 상태 값**
- 조치: cutoff를 단계별 고정, 전체 재실행, 아래 표는 두 번째 실행
- **H2 결정 규칙 (1) 발동**: P=100,000에서 500,780 buffer, 완화책 2개 측정 후 MARK 선택
- **H6·H11 크기 주장 보류 결정**
- 근거: 대조군 실행 간 폭이 사전 등록 10% 초과
- 재측정: 같은 조건 12회, 폭 감소 0건
- 결정·재검토 조건: 아래 "EXP-105 종결 결과" G8
- H3 WAL/행 비율 기준: 미준수(아래)
- 시간 표본: H1~H4 조건당 n=5(H3 batch당 n=5, 실행 순서 교차)
- H6: 조건당 5회 × 900 join
- `control-b`(대조군 반복): 첫 실행 뒤 추가 시도, harness만 수정하고 재실행 0건

## 환경

- 환경: macOS arm64, Colima Docker VM(8 CPU), 다른 에이전트 6개 동시 사용
- load average(1/5/15분): Part A 두 번째 시작 17.8/26.0/39.4, 끝 13.7/16.4/22.2
- load average: Part B/C 시작 17.8/92.6/92.1, 끝 36.0/30.5/42.6
- 해석: **시간은 맥락, 결론은 buffer 수/개수/불변식**
- PostgreSQL: 18.6 image 기본 설정, `jit=off` 고정
- 스키마: V1~V3(전), V4(후)
- 앱: 실제 `AdmissionServiceImpl`, JPA, JdbcTemplate(Hikari 풀 10)

## 결과

### H1: 인덱스와 표 크기 무관 (확정)

- 정리 문장: `NOT EXISTS (purchase_order)` + `FOR UPDATE SKIP LOCKED` + `LIMIT 500`
- 합성 분포: EXPIRED 80%, CHECKOUT_FAILED 10%, SUBMITTED 10%, 90일 균등
- 주문 연결: SUBMITTED 전부, EXPIRED 5%(전체 15%)
- cutoff: 30일
- 표본: 전 칸 n=5(buffer 결정적)
- 표 값: shared hit+read 최소~최대, 시간 최소/중앙/최대(ms)

| 표 크기 | 상태 | 인덱스 없음 buffer | 인덱스 없음 시간 | **V4 인덱스(MARK)** buffer | MARK 시간 |
|---|---|---:|---|---:|---|
| 100,000 | A1 후보 500행 삭제 | 5,248 | 135/365/665 | 4,065~4,577(TI) | 38/49/156(TI) |
| 100,000 | A2 정상(지울 행 없음) | 1,969 | 4.2/5.5/6.8 | **4** | 0.1/0.1/1.7 |
| 1,000,000 | A1 | 25,806 | 920/1,439/1,458 | 4,633~5,145(TI) | 3.5/10.3/51.7(TI) |
| 1,000,000 | A2 | 19,614 | 266/414/614 | **3** | 0.2/0.3/0.5 |
| 5,000,000 | A1 | 120,205 | 7,586/9,608/10,855 | 4,633~5,145(TI) | 8.8/15.9/325(TI) |
| 5,000,000 | A2 | 101,247 | 1,074/1,315/3,097 | **3** | 0.1/0.3/0.5 |

- H1 판정: MARK는 A2 100k에서 5M(50배)로 4에서 3 buffer, 최대/최소 ≤ 2 통과
- A1: batch 500 비례 4,000~5,200 buffer, 표 크기 무관(5M/100k 1.14)
- **음성 대조군 작동**: 인덱스 없음 A2 buffer 100k 1969, 1M 19614, 5M 101247
- 비율: 1M/100k 9.96 ≥ 5, 5M/100k 51, O(표) 탐지 확인
- 인덱스 크기: 부분 인덱스 3.5 MB(100k)/34.8 MB(1M)/173.8 MB(5M)
- 생성 시간(일반 `CREATE INDEX`, 쓰기 차단): 5M 9.0~12.5초, 1M 1.1~2.5초(n=1, 맥락)
- 표 크기: 15/153/791 MB, 인덱스 합 20/207/1,038 MB(행당 약 0.5 KB, EXP-090과 동일)
- cold(재시작 직후 1회, 인덱스 없음 A1): 100k 5,760 buffer·473 ms
- cold: 1M 26318 buffer, 1963 ms, 5M 120717 buffer, 24145 ms
- cold 값: 결론 미사용

### H2: 보호 행 누적과 읽기 비례 (확정)

- 조건: 1M행 표, 정리할 행 없는 정상 상태(A2), 보호된 오래된 행 P개를 인덱스 앞쪽에 추가
- 표본 n=5, 셋을 같은 데이터에서 비교
- TI: `status`만 조건인 인덱스
- CURSOR: TI + 지난 위치 이후 keyset(상태 필요)
- **MARK: `checkout_started_at IS NULL` 조건 인덱스(채택)**

| P | TI buffer | TI 시간(중앙, ms) | CURSOR buffer | **MARK buffer** | MARK 시간(중앙) |
|---:|---:|---:|---:|---:|---:|
| 0 | 3 | 0.1 | 3 | 3 | 0.1 |
| 1,000 | 5,658~6,095 | 4.9 | 11 | 3 | 0.1 |
| 10,000 | 50,053 | 32.7 | 9 | 3 | 0.2 |
| 100,000 | **500,780** | 437.7 | 9 | **3** | 0.2 |

- 반증 조건(≤ 5배) 초과: P=100,000에서 TI가 P=0의 167,000배 buffer
- 결정 규칙 (1)(50,000 buffer 초과) 발동
- 후보 존재(A1p: 보호 행 뒤 500행): MARK 4,590~5,173, P 무관
- 같은 조건 TI: P=100,000에서 505,052~505,635
- CURSOR: O(batch), 위치 상태 필요(재시작·인스턴스별 초기화)
- MARK: 열 1개와 `startCheckout` 값 쓰기 1줄, 상태 0건
- 선택 근거: AGENTS.md의 "숨은 mutable singleton state" 금지
- 한계: P는 "주문이 가리키는 30일 초과 EXPIRED·CHECKOUT_FAILED ticket" 수, 실제 값 미상(가정)
- P=100,000: 큰 가정
- P=10,000: 32.7 ms(중앙), MARK 없이도 긴급성 미미
- 그래도 사전 등록 규칙 준수

### H3: batch 상한의 묶음 (부분 확정)

- 조건: 1M행, 인덱스 있음, `CHECKPOINT` 뒤 실제 commit 1문장
- 순서: `100 500 5000 5000 500 100 …` 교차, batch당 n=5
- 삭제 행 수: 전 실행 batch와 정확히 동일(100/500/5,000)

| batch | 시간 min/중앙/max (ms) | WAL bytes min/중앙/max | WAL/행 중앙 |
|---:|---|---|---:|
| 100 | 31/34/111 | 43,896 / 171,128 / 1,200,688 | 1,711 |
| 500 | 32/56/122 | 186,552 / 198,264 / 1,322,128 | 397 |
| 5,000 | 339/373/597 | 1,540,496 / 1,630,616 / 2,675,896 | 326 |

- 시간 비(5,000/500 중앙) 6.6 ≤ 15 통과
- 잠긴 행 = batch(`LIMIT`가 `FOR UPDATE` 후보 묶음)
- **WAL/행 최대/최소 ≤ 1.5 기준 불일치**(중앙 1,711 대 326)
- 원인 설명: `CHECKPOINT` 직후 첫 접촉 full page image, G10에서 분해(batch 500 이상)
- 총 WAL: batch 100에서 5,000으로 약 10배(중앙 171 KB에서 1.63 MB)
- 유지 주장: "batch가 한 transaction의 WAL을 묶음"
- 제외 주장: "행당 일정"
- 기본값 500·상한 5,000(워커 검증): 이 표가 아니라 ADR-0083 사전 결정(EXP-079 관례)
- 이 측정: 그 값의 모순 없음만 확인

### H4: 만료 UPDATE 추가 비용 (확정)

- 문장: 1,000행 WAITING→EXPIRED, 인덱스 있음/없음 순서 교대, n=5
- 인덱스: status만 조건인 TI, MARK는 `checkout_started_at` NULL 새 행 포함의 같은 모양
- 시간 중앙: 72.1 대 72.6 ms(-0.7%)
- WAL 중앙: 6429976 대 6366080 B(+1.0%)
- 기대(각각 ≤ +30%): 통과
- WAL 크기 이유: `admission_ticket_expiry_idx`, FIFO 인덱스 수정

### H5: live 검사와 ticket 수 무관 (확정)

- 방법: `EXPLAIN (ANALYZE, BUFFERS)`, 한 Seller-SKU 종료 ticket 0/50,000/500,000개와 live 50개
- 구매자 조건: 없음/live, 결정적 n=1

| 종료 ticket | 인덱스 있음 buffer | 인덱스 없음 buffer | 인덱스 없음 시간 |
|---:|---:|---:|---:|
| 0 | 2 | 2 | 0.02 ms |
| 50,000 | 1~2 | 1,430 | 4.4~6.0 ms |
| 500,000 | 1~2 | 14,624 | 230~308 ms |

- H5 통과(≤ 8 buffer, 비율 ≤ 2)
- 음성 대조군: 인덱스 없음 50,000에서 1,430 = 인덱스 있음의 약 715~1,430배(≥ 20)
- ADR-0083 우려 "잠금 안 buyer 계수 비용": 인덱스 없이는 실재, 인덱스 있으면 소멸

### H6/H11: join 지연 비용 (크기 주장 보류)

- 조건: Seller-SKU 1개, 30 스레드, 스레드당 30 join(사전 워밍업 4회 폐기)
- 선적재: 같은 Seller-SKU 종료 ticket 50,000, 서로 다른 구매자
- 표본: 조건당 n=5, 조건 순서 무작위
- 공통 환경: 같은 JVM·컨테이너 25회(첫 전체 워밍업 1회 폐기)
- 표 값: 실행 5회 최소/중앙/최대(ms)

| 조건 | p50 | p95 | p99 | 오류 |
|---|---|---|---|---:|
| control(규칙 끔, 인덱스 없음) | 252 / 357 / 424 | 477 / 943 / 1,451 | 727 / 1,352 / 2,298 | 0 |
| **규칙 + V4 인덱스** | 326 / 430 / 774 | 1,046 / 1,855 / 2,143 | 1,679 / 2,683 / 3,750 | 0 |
| 규칙, 인덱스 0건(H6-음성) | 389 / 622 / 711 | 588 / 2,154 / 4,212 | 917 / 3,558 / 8,380 | 0 |
| 유일 인덱스만(검사 없음) | 253 / 337 / 503 | 518 / 1,337 / 2,068 | 729 / 2,040 / 3,351 | 0 |
| 규칙 + 인덱스 + 정리 loop(H11) | 441 / 868 / 1,111 | 785 / 2,210 / 9,957 | 1,235 / 3,609 / 17,058 | 1 |

- **결정: 크기 주장 보류**
- 사전 조건: 대조군 실행 간 폭((최대-최소)/중앙값) > 10% 시 크기 주장 금지
- 대조군 폭: p50 48%, p99 115%
- 중앙값: 규칙+인덱스 p50 +20%, p99 +98%
- 범위 겹침: 규칙+인덱스 p50 최소 326 < 대조군 최대 424
- 부하: load average 17.8~92.6
- 결론: "X% 추가" 주장 0건
- 조건 순서: 실행마다 무작위, 한계는 교란 요인 표
- H6-음성: 인덱스 없는 규칙 p50 중앙 +74%(기대 ≥ +50%), 중앙값 작동·범위 겹침
- **V4 인덱스 필요성 근거: H5의 buffer 결과**
- DB 추가 비용(H5 결정적): 검사 문장 1~2 buffer, 0.02~0.04 ms
- 앱 추가: 문장 1개(왕복 1회)가 counter 잠금 보유 시간에 가산
- 왕복 실제 값: 이 측정에서 분리 0건
- H11: 정리 loop(batch 500, 50 ms 간격, 별도 Seller-SKU 150,000행)와 join 동시 실행
- p99 중앙: 3,609 ms(규칙+인덱스 2,683보다 높음), 대조군 폭 때문에 크기 주장 0건
- 오류 1건: 유형 미기록으로 복원 불가(결정: 복원 0건)
- 재실행: 유형 기록 코드 추가, 12회
- 오류 유형: 전부 풀 대기(`CannotCreateTransactionException`), `lock_timeout`(55P03) 0건(G9)

### H7: 구매자별 live 1개 (확정)

- 조건: 구매자 1명, Idempotency-Key 16개, 16 스레드 동시 join, 200회(회마다 새 구매자)

| 조건 | live=1 회차 | live≥2 회차 | 결과 분포(3,200 join) |
|---|---:|---:|---|
| **규칙 + 인덱스** | **200** | **0** | ok 200, `LIVE_TICKET_LIMIT_REACHED`(409) 3,000, 그 밖 0 |
| 규칙 끔(음성 대조군) | 0 | **200** | ok 3,200 |
| 유일 부분 인덱스만 | 200 | 0 | ok 200, `DataIntegrityViolationException` 3,000 |

- 0/200 실패: 실패율 상한 3/200 = 1.5%(95%, rule of three)
- 음성 대조군: 200/200에서 live ≥ 2(기대 ≥ 95%) 작동
- 규칙 부재: 동시 요청 1회로 ticket 16개(실험 스레드 수) 점유
- 유일 인덱스: 중복 차단, 위반은 `DataIntegrityViolationException`
- 현재 `GlobalExceptionHandler`: 409가 아닌 500
- 근거: 핸들러 읽기, HTTP 재현 0건
- **H7-변이(검사를 counter 잠금 앞으로 이동)**
- harness 200회: 실행 제외(통합 테스트 1회로 대체)
- 대체: 통합 테스트(8 스레드 1회) 같은 변이, 테스트 실패 확인(변이 표 M7, n=1)
- 확인하지 못한 것: harness 200회의 중복 발생 여부

### H8: 유일 인덱스와 기존 중복 (확정)

- 조건: 같은 구매자 live ticket 2개 표
- `CREATE UNIQUE INDEX`: `could not create unique index` 실패
- 비유일 인덱스: 성공(n=1, 결정적)
- 규칙 강제 이력: 0건
- 위험: 운영 DB 기존 중복 시 마이그레이션·배포 중단
- 유일 인덱스 미채택 이유 1건

### H9: 주문 ticket 무삭제 (확정)

- 조건: 1M행(주문 150k개), batch 5,000, 끝까지 비움
- 안전 문장: 삭제 566,684행, 사라진 주문 **0개**
- `NOT EXISTS` 제거 변형: 삭제 600,018행, 사라진 주문 **33,334개**(≥ 1 작동)

### H10: 동시 정리 중복·오류 (확정, 약한 증거)

- 조건: 100k행, 연결 2개, 같은 후보를 batch 500으로 비움, 20회
- 변형: `SKIP LOCKED` 유지/제거 각각
- 결과: 20회 전부 삭제 합 = 후보 수(56667~56669), 남은 후보 0, 오류 0, 교착 0
- 실패율 상한: 3/20 = 15%, **강한 증거 아님**
- `SKIP LOCKED` 제거 변형도 통과, 필요 증명 0건
- 유지 이유: admission 기존 코드(`tryLockCounter`) 관례, 다른 인스턴스 대기 없는 풀 사용
- 시간 중앙 995 대 1,458 ms: 맥락

## 교란 요인과 배제

| 요인 | 영향받는 결과 | 배제 방법 | 남은 한계 |
|---|---|---|---|
| shared buffers, OS cache 상태 | A1, A2 시간 | 결론은 hit+read 합, cold는 재시작 직후 1회 별도 기록 | 시간은 warm 위주 |
| autovacuum, hint bit, dead tuple | A2 | 측정 전 `VACUUM (ANALYZE)`, 삭제는 `ROLLBACK` 안 EXPLAIN | EXP-090 첫 판의 오류(같은 transaction 삭제) 회피 |
| 플래너 통계 | 모든 EXPLAIN | `ANALYZE` 뒤 측정 | |
| JIT | EXPLAIN 시간 | `jit=off` | |
| **cutoff 시계 이동** | 5M A2a | 단계별 고정으로 재실행. 두 번째 실행에서 A2a 인덱스 3~4 buffer | 첫 실행 값은 버림 |
| 공유 호스트 부하(load 17~92) | 모든 시간, 특히 H6, H11 | 시간 결론 0건, 대조군 폭 10% 초과 시 크기 주장 보류 규칙 적용 | H6 크기 미주장(결정, G8) |
| 조건 순서, JVM 상태 | H6 | 실행마다 조건 순서 무작위(시드 고정), 전체 워밍업 1회 | 조건별 n=5, 순서 효과 통계 배제 불가 |
| Hikari 풀 대기 vs counter 잠금 대기 | H6 지연 | 분리 0건(EXP-090과 동일) | |
| 합성 분포 | A1, A2, H2 | 분포를 가정으로 표시, 인덱스 없음 대조군으로 O(표) 확인 | 실제 상태 분포, P는 모름 |
| harness 버그 | 전체 | 각 가설에 음성 대조군, 의심스러운 값(5M A2a)을 추적해 원인 발견 | H11 오류 1건은 원인 미확정 |

- 내려간 층: 앱 지연에서 PostgreSQL(`EXPLAIN (ANALYZE, BUFFERS)`, WAL 위치 차)까지
- buffer 수: 모든 결론 설명
- 네트워크/OS/컨테이너 층: 증거 0건
- H6 변동: 호스트 부하 설명, 12회 재측정 블록 시작 load average 20.2~64.0(G8)
- 그 아래 층(호스트 CPU 경합 원인 분해): 미이동
- 결정: 호스트 부하의 폭 생성까지가 질문, 재검토 조건 G8

## 대안 비교 (결과로 확정)

| 대안 | 비용 | 위험 | 증거 | 결론 |
|---|---|---|---|---|
| 미실시 | 0 | 표 행당 약 473 B 무한 증가(EXP-090). 규칙 부재 시 ticket 16개(H7-음성) | H7-음성 | 기각(최강 반론: 운영 규모·증가량 소규모. 그러나 live 규칙 경쟁 재현) |
| 보존 기간만으로 보호 | 최소 | 주문 영구, 기간 보호 안전성 0건 | 코드 읽기 | 기각 |
| soft-delete 표시 | 열+쿼리 | 표 감소 0건 | 논리 | 기각 |
| archive 테이블 | 테이블, 이동 | 같은 주문 조회 문제를 그대로 가짐 | 논리 | 기각 |
| anti-join만(TI) | SQL 하나, 인덱스 1개 | P에 비례하는 읽기 | H2: P=100k에서 500,780 buffer | 기각(P가 작으면 충분하지만 상한이 없음) |
| anti-join + keyset cursor | 위치 상태 | 재시작, 인스턴스별 위치 | H2: 9 buffer | 기각 |
| **anti-join + `checkout_started_at` 열 + 조건 인덱스(MARK)** | 열 1개, backfill, 값 쓰는 한 줄 | 열과 주문의 불일치(안전망 anti-join이 지킴) | H2: 3 buffer | **채택** |
| live 규칙: 잠금 안 검사 + 부분 인덱스 | 인덱스 1개 + 문장 1개 | 잠금 보유 시간 증가(왕복 한 번) | H5, H7, H6은 크기 주장 안 함(G8) | **채택** |
| live 규칙: DB 유일 부분 인덱스 | 인덱스 1개 | 기존 중복 시 배포 실패(H8), 위반이 500 | H7, H8 | 기각(성능 이점은 H6에서 크기를 주장하지 않아 입증하지 못함) |

## 사전 부검 (pre-mortem)

| 실패 시나리오 | 탐지 | 완화 |
|---|---|---|
| 정리가 주문이 가리키는 ticket을 지워 주문 조회가 404로 전환 | 통합 테스트(M1, M2 변이로 실패 확인), 주문 조회 `TICKET_NOT_FOUND` | `NOT EXISTS`와 `checkout_started_at` 이중 보호 |
| 정리가 느려져 `lock_timeout` 5초에 걸림 | `atlas.admission.tombstone.purged` 감소, 경고 로그 | batch 상한 5,000, 실패는 다음 주기 |
| V4의 큰 표 쓰기 차단 | 배포 시간 | 5M 인덱스당 5~12초. 큰 DB는 `CONCURRENTLY` 선행 인덱스 시 `IF NOT EXISTS` 생략 |
| live 규칙의 정상 구매자 차단(재진입) | 409 `LIVE_TICKET_LIMIT_REACHED` 비율 | `ATLAS_ADMISSION_MAX_LIVE_TICKETS_PER_BUYER=0`으로 비활성. 이전 ticket 종료 뒤 재join 가능(통합 테스트) |
| 규칙이 잠금 보유 시간을 늘려 처리량이 줄어듦 | join p99, 503 비율 | 속성 0. H6의 크기를 주장하지 않으므로 운영에서 p99 확인 필요(재검토 조건은 G8) |
| 같은 Idempotency-Key 재요청의 삭제 뒤 새 ticket 생성 | 문서 | key 유효 기간 = retention(기본 30일), ADR-0088 기록 |

## 되돌리기 시연 (실제 실행)

- 이전 jar(`origin/main` `82345acd`)·새 jar: 각각 `bootJar`, 같은 PostgreSQL 18.6 컨테이너 순차 기동
- 연결: `ATLAS_DB_URL`, 기동 완료: `Started AtlasApplication` 로그

1. 이전 jar의 빈 DB 생성: Flyway `1,2,3 성공`
1. 오래된 종료 ticket 3개 삽입(주문 없음 2, 주문 있음 1)
1. 새 jar + `ATLAS_ADMISSION_TOMBSTONE_PURGE_ENABLED=false`(간격 PT2S): Flyway `1,2,3,4 성공`
1. 12초 뒤 ticket 3개 유지, 새 열 1개, 인덱스 2개
1. backfill: 주문이 가리키는 ticket 1개에 `checkout_started_at`(시드가 V4보다 앞, 기대 결과)
1. 같은 DB, 새 jar, 속성 기본값(켬): 12초 뒤 ticket 1개(주문 ticket의 순번 3만 잔존)
1. **이전 jar를 V4 DB에 재기동**: 기동 완료, Flyway 경고 `Schema "public" has a version (4) that is newer than the latest available migration`만 발생, 계속 동작(n=1)

- 롤백: `ATLAS_ADMISSION_TOMBSTONE_PURGE_ENABLED=false`, `ATLAS_ADMISSION_MAX_LIVE_TICKETS_PER_BUYER=0`, 또는 이전 jar 재배포
- V4: 데이터·제약 변경 0건, rollback 0건
- **삭제 ticket 복구 불가**(정리 활성 뒤 롤백 복구 0건)
- 미시연: 큰 표 `CONCURRENTLY` 경로, 두 인스턴스 실제 앱 동시 정리

## 변이 검증 (새 테스트가 깨지는지)

- 변이 절차: 소스 1곳 수정, 해당 통합 테스트 실행, 원본 복원, `cmp` 동일 확인(7건 전부 복원 일치)

| # | 변이 | 실패한 테스트 |
|---|---|---|
| M1 | 정리 문장의 `NOT EXISTS (purchase_order)` 제거 | `purgeDeletesOnlyOld…` |
| M2 | `checkout_started_at IS NULL` 조건 제거 | `purgeDeletesOnlyOld…` |
| M3 | batch 상한 무시(limit×100) | `purgeNeverDeletesMoreThanTheBatchLimit` |
| M4 | 상태 조건 제거 | `purgeDeletesOnlyOld…` |
| M5 | retention 방향 뒤집기 | 두 테스트 |
| M6 | live 검사를 끔 | `concurrentJoinsByOneBuyer…`, `replayingTheSameIdempotencyKey…` |
| M7 | live 검사를 counter 잠금 앞으로 이동 | `concurrentJoinsByOneBuyerCreateExactlyOneLiveTicket` |

- M2 검출 근거: 테스트 데이터의 `checkout_started_at` 보유·주문 없는 행(`checkoutStarted`)
- M7: 8 스레드 1회, 경쟁 상시 검출 아님(재현은 200/200 음성 대조군이 아니라 테스트 1회)
- 새 테스트 5건: `AdmissionLiveTicketIntegrationTest` 3, `AdmissionTombstonePurgeIntegrationTest` 2
- 삭제 테스트: 0건
- 두 클래스: 각각 컨테이너 1개(기존 admission 통합 테스트 패턴)

## 삭제한 파일의 내용 (저장소에 두지 않은 harness)

- 저장소: 재현 SQL 1개만
- 나머지: 실험용 로컬 스크립트, 방법은 아래

- **합성 적재(`gen.sql`, psql 변수 n)**: V1~V3 스키마, `session_replication_role=replica`로 FK 차단, `admission_ticket` n행
- `created_at`: `now()-90일`~`now()` 균등, `expires_at`: `created_at+2분`
- 상태: `g % 10 < 8` EXPIRED, `= 8` CHECKOUT_FAILED, `= 9` CHECKOUT_SUBMITTED
- `sku_id='sku-'||(g%200)`, `buyer_ref='buyer-'||g`, `idempotency_key='key-'||g`
- 주문(`purchase_order`): SUBMITTED 전부와 `sequence % 20 = 0` EXPIRED에 1개씩(전체 15%)
- **Part A 단계 스크립트(`run-purge-plan.sh`)**: 컨테이너 `postgres:18.6`(label `atlasexp=h2`)
- `probe` DB: V1~V3, 단계마다 `CREATE DATABASE … TEMPLATE probe`
- 측정: `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`을 `BEGIN … ROLLBACK` 안에서 실행
- 기록: `Execution Time`, 최상위 `Shared Hit/Read Blocks`, 사용 인덱스 이름 1줄
- 단계 `sizes`: 100k/1M/5M, 인덱스 없음/인덱스/정상 상태/MARK 순서, 조건마다 n=5
- 단계 `h2`: 1M 복제본에 P=0/1k/10k/100k, TI/CURSOR/MARK
- 단계 `h3`: batch 100/500/5000 교차, 실제 commit, 사전 `CHECKPOINT`, `pg_current_wal_lsn()` 차이/삭제 행 수
- 단계 `h4`: 1,000행 만료 UPDATE, 인덱스 있음/없음 순서 교체
- 단계 `h8`·`h9`: `h9`는 정리 loop `DO` 블록 batch별 commit, `NOT EXISTS` 제거 변형은 음성 대조군
- 단계 `h10`: 연결 2개 동시, 20회
- cutoff: 단계별 1회 계산
- 명령: `TAG=h2 run-purge-plan.sh $TMPDIR/출력`(환경 변수 `SIZES`, `REPS`, `BASE_N`, `STEPS`)
- 결과: `단계 DB 변형 반복 ms hit read 인덱스` TSV(`results.tsv`), 표는 최소/중앙/최대·buffer 범위
- **계측 Java(`LiveTicketProbeExperiment`)**: `atlas-application/src/test/java/com/atlas/experiment/`에 임시 복사, Gradle 1회 실행 후 삭제
- 조립: 실제 `AdmissionServiceImpl` + `AdmissionLimits`(`maxLiveTicketsPerBuyer` 0 또는 1)
- 조건: control(규칙 끔·인덱스 없음); 규칙+V4; 규칙+인덱스 0건; 유일 부분 인덱스만; 규칙+인덱스+정리 loop
- 인덱스: 조건마다 `DROP/CREATE INDEX`, 조건 순서는 고정 시드 무작위
- 실행 1회: 새 Seller-SKU, 종료 ticket 50,000개 `INSERT … generate_series`, `ANALYZE`
- 실행 1회: 30 스레드 × 4회 워밍업(폐기), 30 스레드 × 30 join 시간 측정, `VACUUM`
- 경쟁 단계: 구매자 1명; 키 상이; 16 스레드; `CountDownLatch` 동시 출발; 구매자별 live ticket 계수
- 환경 변수: `PROBE_RUNS=5 PROBE_PRELOAD=50000 PROBE_RACES=200 PROBE_PARTS=check,perf,race`
- **되돌리기 시연 스크립트**: "되돌리기 시연" 5단계를 `java -jar`·`docker exec psql`로 자동화
- **로컬 원자료**: Part A 두 번째 `results.tsv` 279줄, Part B/C `probe.txt`는 `$TMPDIR`에만 보관
- 저장소: 미반영, 위 표가 정본

## 한계

- 환경: 단일 호스트, 공유 VM, 합성 데이터
- 스키마: 실제 `purchase_order` V1, 데이터는 합성
- 미상: P, 구매자 행동, 운영 규모
- H6·H11: 크기 주장 0건, "규칙이 join을 X% 느리게 한다/아니다" 미주장(G8)
- H10: 표본 소규모
- 운영 게이트: 정리 활성 운영 DB의 실제 속도·WAL 영향(운영 DB 접근 승인 필요, 합성 데이터만 측정)

## 주장표

| 주장 | 근거 | 확신 |
|---|---|---|
| V4 인덱스 시 정리 문장은 표 크기 무관: 3~4 buffer, 4,000~5,200(후보 500행) | H1 표, 100k, 1M, 5M, n=5 | 확정(로컬, 합성) |
| 인덱스가 없으면 정상 상태 정리가 O(표)(음성 대조군) | 1,969 → 19,614 → 101,247 buffer | 확정(로컬) |
| 영영 못 지우는 오래된 행이 쌓이면 `status`만 조건인 인덱스는 O(P) | P=100k에서 500,780 buffer | 확정(로컬, P는 가정) |
| `checkout_started_at` 조건 인덱스의 P 무관 | P=100k에서 3 buffer | 확정(로컬) |
| batch가 삭제 행 수를 정확히 묶고 시간이 batch에 비례 | H3 | 확정(WAL/행 일정은 기각) |
| 정리의 주문 ticket 무삭제 | H9 566,684 삭제, 0 소실, 통합 테스트, 변이 M1/M2 | 확정(로컬) |
| 두 인스턴스 동시 정리의 중복·오류 0건 | H10 20/20 | 로컬만(상한 15%) |
| live 검사 문장은 인덱스로 1~2 buffer | H5 | 확정(결정적) |
| 규칙의 구매자 동시 join live 1개 제한 | H7 200/200, 상한 1.5% | 확정(로컬) |
| 규칙이 없으면 같은 경쟁에서 live≥2 | H7-음성 200/200 | 확정(로컬) |
| 규칙이 join p50/p99에 더하는 비율 | H6, G8 | 주장 보류(결정): 폭 48%/206%, 중앙값 p50 1.02/p99 1.05, 범위 0.72~2.59 |
| 정리의 join 지연 무증가 | H11, G9 | 주장 보류(결정). 오류 유형은 풀 대기, `lock_timeout` 0건(12회) |
| 유일 인덱스는 기존 중복 시 생성 실패 | H8 n=1 | 확정(결정적) |
| 속성을 끄면 정리가 멈추고 V4가 남아도 이전 jar가 동작 | 되돌리기 시연 n=1 | 로컬만 |
| 통합 테스트의 규칙·정리 변이 검출 | 변이 7건 모두 실패, 복원 일치 | 확정 |
| 실제 운영 규모·구매자 행동 효과 | 0건 | 외부 입력 필요, V1은 로컬 합성 결과만 근거. 재검토: 운영 DB 행 수/상태 분포 |

## 재현

- `EXP-092-admission-tombstone-purge.sql`: H1·H2 핵심 비교(인덱스 없음/V4/조건 없는 인덱스) 1회 산출
- 검증: 300,000행 직접 실행
- shared buffer 최상위: 인덱스 없음 A1 10962, V4 A1 4520+7, V4 A2 2+1, 조건 없는 인덱스 A2 30040+638
- 나머지: "삭제한 파일의 내용"의 방법

## EXP-105 종결 결과

| 항목 | 유형 | 결과 |
| --- | --- | --- |
| G8 H6 대조군 폭 | 실행함 후 결정(2) | 아래 |
| G9 H11 오류 유형 | 실행 1회 | 아래 |
| G10 H3 WAL 분해 | 실행 1회 | 아래 |

### G8: 대조군 폭 축소와 H6 재측정

- 재실행 표기: G8/G9 12회 계측(약 57분, 240블록)은 이전 에이전트 실행
- 이 에이전트: 원시 출력을 같은 분석 스크립트로 재집계, 표 값 재현 확인(`cmp` 일치)
- 계측 재실행: 0건, local-only(이전 에이전트 보고)
- G10: 이전 에이전트의 SQL 출력을 이 에이전트가 재분석, SQL 재실행 0건, local-only

- 인덱스 조건 `control+index` 추가, 같은 실행 안에서 `rule+index`와 짝
- 실행 12회, 회당 조건 5개(`control`/`control+index`/`rule+index`/`rule+index+purge`/`rule-noindex`) 4블록 교대
- 블록당 join 150건; 30 스레드; 선적재 50k; 풀 10; 조건당 실행당 600 join
- 블록 시작 load average: 20.2~64.0(맥락)

| 지표 | 값 |
| --- | --- |
| `control` p50 실행 간 최소/중앙/최대(ms), 폭 | 302 / 741 / 1,828, 206% |
| `control+index` p50 실행 간 최소/중앙/최대(ms), 폭 | 369 / 729 / 2,405, 279% |
| 쌍 비율 `rule+index / control+index` p50, 중앙(최소~최대), 1 초과 실행 | 1.02 (0.72~2.59), 6/12 |
| 같은 쌍 p95 | 1.04 (0.51~2.17), 6/12 |
| 같은 쌍 p99 | 1.05 (0.51~1.58), 7/12 |
| 원래 H6 대조(`rule+index / control` 인덱스 없음) p50, p99 | 1.09 (0.48~2.41), 1.24 (0.66~2.02) |
| 인덱스 없는 규칙 `rule-noindex / control` p50, p99 (음성 대조군) | 1.56 (0.65~3.67), 1.72 (0.87~4.60), 1 초과 10/12 |

- 해석: 사전 반증 조건(대조군 폭 ≤ 10%) 미충족(폭 206~279%)
- 쌍 비율 중앙값 1.02~1.05, 1 초과 실행 6/12·7/12, 규칙 증가 미관측
- 범위 0.5~2.6배, "+10% 이하" 증명 0건
- 음성 대조군(인덱스 없는 규칙): 10/12에서 1 초과, 검출기 반응
- 결정(유형 2): join 지연 비율 주장 0건
- 규칙 DB 비용: H5(검사 문장 1~2 buffer, 결정적)만 주장
- 대안: 코어 고정 전용 호스트 재측정
- 재검토: 대조군 폭 ≤ 10%·n≥10 호스트, 또는 운영 join p99가 규칙 배포 뒤 20% 초과 상승

### G9: 정리 loop를 켠 join의 오류 유형

- 12회 실행 오류 유형 기록
- join 오류: `rule-noindex` 10건, `rule+index` 6건, `control+index` 2건, `rule+index+purge` 1건
- 유형: 전부 `CannotCreateTransactionException`(SQLState 없음, 풀 10·스레드 30의 연결 획득 실패)
- 정리 loop 없는 조건에서도 같은 유형
- `lock_timeout`(55P03): 조건당 약 7,200 join 중 0건(규칙 3: 상한 약 0.04%)
- 정리 loop 조건: 876회 호출, 438,000행 삭제, 오류 1건
- 가설(오류 유형 `lock_timeout`) 반증, 실제는 풀 대기
- 정리와 join 지연 무관 주장: G8과 같은 이유로 0건(결정)

### G10: WAL 행당 비율 분해 (cold/warm)

- 조건: 1M행, 인덱스 있음, `autovacuum=off`, `jit=off`
- 비교: `CHECKPOINT` 직후 첫 실행("cold")과 이후 실행("warm"), batch 100/500/5,000 각 n=5
- 분해: `pg_get_wal_stats`(전체 이미지 FPI·그 밖의 레코드)

| 측정 직전 상태 | batch | WAL/행 중앙(최소~최대) | 최대/최소 | FPI 비중 중앙 | FPI 제외 WAL/행 중앙 |
| --- | --- | --- | --- | --- | --- |
| cold | 100 | 12,010 (677~12,067) | 17.8 | 0.97 | 340 |
| cold | 500 | 399 (373~2,654) | 7.1 | 0.71 | 109 |
| cold | 5,000 | 326 (310~328) | 1.06 | 0.65 | 109 |
| warm | 100 | 2,215 (113~2,216) | 19.7 | 0.86 | 283 |
| warm | 500 | 128 (113~533) | 4.7 | 0.12 | 109 |
| warm | 5,000 | 116 (114~117) | 1.03 | 0.03 | 108 |

- cold: 측정 직전 매번 `CHECKPOINT`
- warm: `CHECKPOINT` 뒤 같은 후보 50,000행 `DELETE`/`ROLLBACK` 1회로 페이지 로드
- 순서: batch 교대

- 결과: WAL/행 실행 간 변동의 원인은 FPI
- FPI 비중 중앙: batch 100 cold/warm 0.86~0.97, batch 5,000 warm 0.03
- FPI 제외 레코드: batch 500·5,000에서 행당 108~109 B 일정, batch 100은 283~340 B
- "첫 접촉 full page image" 가설: batch 500 이상 확인
- batch 100 FPI 제외 값의 크기: 미분해
- 결정: batch 100은 기본값 500·상한 5,000 밖, 운영 미사용
- 재검토: batch 기본값 500 미만 변경 시
- 사전 기준 "WAL/행 최대/최소 ≤ 1.5": 전체 batch 합산 시 불일치(최대/최소 107배)
- "행당 일정" 주장: 0건

## 검증 상태

- 측정: H1~H11 로컬 합성 표 n=5, 정리 566,684행, 두 인스턴스 20/20
- 계산: 0/200 실패율 상한 3/200 = 1.5%(95%, rule of three)
- 가정: P(오래된 행 비율)와 구매자 행동 — 합성 데이터, 운영 분포 아님
- 설계상 제외: H7-변이 harness 200회 — 통합 테스트 1회(n=1)와 변이 M7로 대체
- 운영 게이트: 정리 활성 운영 DB의 실제 속도 / WAL 영향 — 운영 DB 접근 승인 필요량
