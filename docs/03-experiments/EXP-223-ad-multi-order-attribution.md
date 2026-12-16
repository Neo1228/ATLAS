# EXP-223 다주문 광고 전환의 귀속·보정 대조와 잠금 비용

- 상태: **실행하지 않음**. 구현한 시험의 재현 절차다. 빌드, 통합 검증, 서버 기동, 부하, 장애 주입, 재기동, 성능 측정 결과는 없다.
- 작성: 2026-12-16 · [#1338](https://github.com/Neo1228/ATLAS/issues/1338) · [구현 계획과 판정표](../plans/issue-1338-ad-multi-order-attribution.md) · [운영 절차](../operations-guide.md)
- 근거: [FR-028~030](../01-requirements/requirements-index.md), [ADR-0175](../02-decisions/adr/ADR-0175-ad-click-attribution-token-reconciliation.md), [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md), [ADR-0186](../02-decisions/adr/ADR-0186-ad-dispute-allocation-and-daily-snapshot.md). 기존 [EXP-198](EXP-198-ad-click-token-reconciliation.md)과 [EXP-205](EXP-205-ad-conversion-adjustment.md)는 같은 토큰의 다주문 대조가 아니다.

## 검증할 문제

광고 성과에 합산한 주문과 환불을 차감할 때 참조하는 주문이 달라질 수 있다. 기준 코드 `5d9d63ac`의 자동 대조는 여러 주문을 더해도 첫 주문 ID만 남긴다. 명시 요청과 보정은 한 주문을 조회한다. 실제 발생 빈도나 운영 손실액은 모른다.

가설은 세 가지다. 같은 광고의 주문 A·B가 보이면 기존 자동 경로만 B까지 합산한다. 예약을 잠그기 전에 읽은 주문 목록은 대기 중 낡을 수 있다. 잠금 뒤 단일 토큰 재조회가 이를 줄이더라도 단일 주문의 응답 비용이 크게 늘 수 있다.

- 기준선 A `legacy`: 명시는 지정 주문, 자동은 기존 다주문 합계. 동일 바이너리에 공통 계측·클릭 잠금·재전송 처리가 있으므로 변경 전 바이너리와의 절대 성능 비교가 아니다.
- 후보 B `single-order`: 잠금 뒤 최신 클릭과 적격 주문을 재조회한다. 결제 기준 시각, 동률이면 UUID 문자열 순으로 첫 주문을 고르고 그 주문의 적격 항목 전부를 저장한다. 요청 주문이 다르면 409다.
- 전환이 확정된 뒤 보인 주문은 선택을 바꾸지 않는다. 전체 반복 구매를 집계해야 한다면 후보를 기각한다. 다중 주문 원장과 주문별 손실 상한을 별도로 설계해야 한다.

## 고정 입력과 독립 판정

아래는 모두 **추정 실험 조건과 기대값**이다. 외부 결제는 호출하지 않는다. 실제 광고 서비스로 입찰·낙찰·노출·클릭을 만들며 각 주문은 별개 checkout의 결제 완료 DB 상태부터 시작한다. 따라서 실제 결제 승인부터 이벤트 생성까지의 경과 시간은 측정하지 않는다.

1. UTC 2026-12-01 00:00:00에 1원 과금 노출과 클릭을 차례로 접수한다. 같은 토큰의 A(1초 뒤 10,000원 × 2 + 5,000원), B(2초 뒤 7,000원), 다른 판매자 D(8,000원)를 만든다. A·B만 있는 부하 시험에서도 같은 기준을 쓴다.
2. B 명시 요청은 후보에서 409, A와 자동은 별개 입찰로 각각 A의 2개 항목과 25,000,000,000 micro-won을 남겨야 한다. B 전액 환불·A 보류 환불·미확정 분쟁은 순액을 바꾸지 않는다.
3. A 첫 SKU 한 개 환불 완료 시 15,000원, 확정 분쟁 3,000원은 두 항목에 2,000원과 1,000원으로 나뉘어 12,000원이 된다. 주문·항목 ID, 출처별 음수 전표, 원 전환과 순액, 광고주 통계 응답까지 대조한다. 출처가 다르면 순액이 같아도 실패다. 마감 뒤에는 당시 스냅숏 불변을 별개로 확인한다.
4. 분쟁 확정 뒤 환불이 늦게 도착해 이전 배분이 달라지면 `ALLOCATION_DRIFT`로 보류한다. 재배분에 성공한 사례로 세지 않는다. 적격 주문의 시각 근거는 `purchase_order.updated_at`이지 불변 결제 원시 시각이 아니다. 실제 운영 복구·배송 경로에서 값이 달라지는지 별도 검증하지 못하면 채택하지 않는다.

[통합 시험](../../Atlas-application/src/test/java/com/atlas/ad/AdAttributionRaceIntegrationTest.java)은 경합 중 주문 커밋, 뒤늦은 주문, 시간 경계, 만료, 재전송, 두 번째 항목 오류, 잠금 초과, 컨텍스트 재생성, 과거 혼합 행을 다룬다. [단위 시험](../../Atlas-ad/src/test/java/com/atlas/ad/service/impl/AdAttributionSelectionTest.java)은 순서·동률·곱셈과 덧셈 오버플로를 분리한다.

## 환경과 실행

[계획의 실행 명령](../plans/issue-1338-ad-multi-order-attribution.md#실행-명령과-산출물) 순서로 진행한다. 합성 부하는 기본 비활성이다. JDK 25, PostgreSQL 18.6 Testcontainers, Hikari 상한 32, 스케줄러·빈도 제한·외부 결제 중지, 고정 Clock, 예약 TTL 300,000ms, 입찰 기한 10,000ms를 양쪽에 똑같이 적용한다. Redis 7.4는 기존 통합 시험에만 필요하다.

다음은 부하만 다시 실행할 때의 예다. Docker를 쓸 수 있는 로컬에서만 실행하고, 실험별로 빈 출력 디렉터리를 사용한다. 기존 CSV를 덮어쓰지 않는다. 원격 서버와 운영 DB에 연결하지 않는다.

```bash
set -euo pipefail
export JAVA_HOME=/opt/homebrew/opt/openjdk@25
export ATLAS_TEST_FORKS=1
unset ATLAS_TEST_SHARD ATLAS_DB_SLOW_QUERY_THRESHOLD_MS
export ATLAS_OUT="$PWD/.local/out/issue-1338/$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$ATLAS_OUT"
git rev-parse HEAD > "$ATLAS_OUT/revision.txt"
"$JAVA_HOME/bin/java" -version > "$ATLAS_OUT/jdk.txt" 2>&1
docker info --format '{{.ServerVersion}} {{.NCPU}} {{.MemTotal}}' > "$ATLAS_OUT/docker.txt"
ATLAS_1338_LOAD=1 ./gradlew :Atlas-application:test --rerun-tasks \
  --tests 'com.atlas.ad.AdAttributionLoadTest' --console=plain | tee "$ATLAS_OUT/load.log"
```

### 표본과 순서

[부하 시험](../../Atlas-application/src/test/java/com/atlas/ad/AdAttributionLoadTest.java)은 AB, BA, AB, BA 4쌍을 만든다. 위치마다 별도 DB 복제본과 새 앱 컨텍스트를 사용한다. JVM과 PostgreSQL 서버는 공유하므로 완전 독립 시행으로 보지 않는다.

- 밀도 1·2·20건, 무매칭(8일 경과) 각각 명시 작업 스레드 1·8개 조건을 둔다. 조건별 100입찰 웜업을 빼고 100입찰씩 10회다. 100건 중 80건 명시 요청을 끝낸 후 나머지 20건은 자동 대조 한 번으로 처리한다. 무매칭은 100건 전부 자동이다. 자동 호출 한 번의 시간을 여러 독립 지연 표본으로 복제하지 않는다. 자동은 단일 작업자여서 스레드 수에 따른 자동 처리량 비교로 쓰지 않는다.
- 경합은 별도 입찰과 두 연결에서 명시 선점, 자동 선점 각 100회다. 먼저 실행한 트랜잭션의 커밋을 미루고 상대가 실제로 `pg_blocking_pids`에 나타나는지 확인한다. 대기를 확인하지 못하면 미완료다. 선점 호출 지연은 외부 커밋 대기를 제외하므로 경합 지연을 밀도별 지연과 합치지 않는다.
- 주문 번호는 논리 입력에서 유도한다. 무작위 입찰·항목 ID나 원문 토큰은 CSV에 쓰지 않는다. 따로 수집할 값은 호스트·VM·컨테이너 CPU/메모리 한도, 백그라운드 작업, 캐시·체크포인트, 측정 중 GC와 생성기 포화다. 다른 부하 시험과 겹치면 해당 쌍을 무효로 한다.

### 산출물과 판정

| 파일 | 읽는 법 |
|---|---|
| `cases.csv` | 쌍·위치·시나리오·입력 해시로 대조한다. 주문 일치, 금액, 항목별 독립 기대값, 다른 주문 항목 수, 과금, 종료 여부를 기록한다. 기준선 다주문 자동은 `canonical=false`가 반례이며 `expected_outcome=true`라도 채택 가능한 결과가 아니다. |
| `timings.csv` | 서비스 호출별 지연(ns), 해당 스레드 SQL 문 수, 결과를 남긴다. 시드·판정 쿼리는 제외한다. |
| `summary.csv` | 성공 호출만 최근접 순위 p50·p95·p99, 전체 오류·미완료, 잠금 대기·보유 추정 합, 그룹 GC 경과를 분리한다. 잠금 대기는 SQL 왕복 포함, 보유는 트랜잭션 종료 콜백까지다. 같은 트랜잭션의 보유 구간은 중첩되므로 벽시계 시간과 다르다. |
| `pairs.csv` | 단일 주문 명시 요청의 스레드 수별 p95와 후보/기준 비율. 4쌍 중 3쌍 이상 1.20 초과면 비용 경보다(추정 기준). |

한 쌍이라도 입력이 다르거나 후보의 금액·소속·전표 오류, 미완료, 예상 밖 거절·5xx가 있으면 채택을 보류한다. 실행이 중단된 CSV는 증거로 채택하지 않는다. 비용 경보 시 대표 SQL의 `EXPLAIN (ANALYZE, BUFFERS)`와 락 보유 구간을 비교한 뒤 재설계한다. 4쌍은 탐색용이며 개선률·운영 용량의 근거가 아니다. [실험 점검표](experiment-checklist.md)의 독립 반복·생성기 분리·표본 조건을 충족하기 전에는 절대 성능을 주장하지 않는다.

## 결과와 한계

**실행하지 않음**. 회차별 실패·미완료·원금 오차·출처 불일치·대기와 p95는 모두 미측정이다. 운영 혼합 건수, 기존 자료 보정 승인, 결제 기준 시각의 불변성, 멀티 인스턴스 혼재 시 쓰기 정지 절차도 미확인이다. 다음 회차에 실제 SHA, 조건, 원자료 경로, 반례와 채택·기각 이유를 이 절에 추가한다.
