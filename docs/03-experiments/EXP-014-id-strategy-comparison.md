# EXP-014: PostgreSQL 식별자 전략 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- **상태**: 실측 완료(2026-11-03)
- **결정**: 소유자 결정으로 UUIDv7 기본 ID 채택
- JPA/Testcontainers 통합 검사
  - Seller/Campaign/Ticket/Order 생성 ID와 PaymentAttempt.order_id의 UUID version 7 확인
- **범위**: 로컬 DB/인덱스 비교, 운영 부하·처리 용량 측정 제외

## 목적과 범위

- 비교 대상
  - (A) UUIDv4 기본/공개 ID
  - (B) UUIDv7 기본/공개 ID
  - (C) BIGINT identity 기본 키 + 고유 UUIDv7 공개 ID
- PostgreSQL 18 UUID 생성기 사용
- 각 설계 공통: 부모 100,000개(256-byte payload) / 자식 200,000개(64-byte payload) / 동일 결정론적 자식 참조 분포
- 자식 `parent_id` 인덱스 동일, 자식 외래 키는 설계별 기본 키 참조
- UUIDv4/UUIDv7/payload/BIGINT 키: 삽입 전 공유 seed 테이블에서 1회 준비
- BIGINT 값: `seed.ord` (1..100,000), `OVERRIDING SYSTEM VALUE`로 `GENERATED ALWAYS AS IDENTITY` 열 삽입
- 측정 제외: UUID·identity sequence 생성 비용
- 측정 포함: 기본 키 저장/인덱스 작업, C의 UUIDv7 공개 ID 고유 인덱스 기록
- 세 논리 데이터셋: seed 순서 번호로 정렬 정합

측정 항목:

- 삽입: 전략별 5회, 무작위 순서, 부모/자식 INSERT 시간(ms)과 rows/s, 원시 값과 전략별 중앙값 보존
- 조회: 공개 ID 2,000개와 연결 자식 행 집합 기반 query, 무작위 순서 5회, 경과 시간/반환 행 수/속도/중앙값 보존
- 공통 sample: `ord % 50 = 3`인 ID 2,000개, 1회 혼합 후 세 변형 재사용
- Query plan: 공개 ID 조회와 child foreign-key join에 `EXPLAIN (ANALYZE, BUFFERS, TIMING)` 실행
- 크기: 마지막 삽입 뒤 여섯 부모/자식 테이블 `ANALYZE`, heap/index/전체 크기(바이트) 기록
- 측정 경계
  - seed 생성, foreign-key index/table 설정, `ANALYZE`: 삽입 시간 제외
  - index 유지와 foreign-key 검사: INSERT 측정 포함

## 환경·데이터·workload

- OS/호스트: macOS 27.2, arm64, 하드웨어 CPU 11개, RAM 18 GiB
- Docker Engine 29.5.2: CPU 4개, 9.69 GiB
- PostgreSQL 컨테이너: 별도 자원 한도 미설정
- 동시 실행: `data-lake-lab` 컨테이너, 활동 확인 없음으로 CPU/IO 경합 여부 미확정
- PostgreSQL: 18.6 (Debian 18.6-1.pgdg13+2) / `shared_buffers=128MB` / `effective_cache_size=4GB` / `max_parallel_workers_per_gather=2` / `synchronous_commit=on` / `track_io_timing=off`
- 데이터베이스: 격리된 `atlas_id_bench`, 기존 `atlas` DB 연결·변경 부재, SQL 전체 실행 시간 약 30초
- 데이터셋
  - 전략별 부모 100,000개 × 256-byte payload
  - 자식 200,000개 × 64-byte payload
  - 삽입 5회, 집합 기반 조회/조인 5회

- 로컬 PostgreSQL 18 인스턴스 사용
- 다음 명령: 별도 데이터베이스 생성, `atlas` 연결/삭제/수정 부재
- `createdb` 이름 중복 시 중단, 일회용 실험 DB 여부 확인
- 중요 데이터 DB 재사용 금지, 저장소 루트에서 실행

## 재현 방법

> [!WARNING]
> Run from repository root. The SQL script checks `current_database() == 'atlas_id_bench'` and resets only schema `exp014_id_strategy`; confirm the database name before cleanup

```sh
createdb --template=template0 --encoding=UTF8 atlas_id_bench
psql -X -v ON_ERROR_STOP=1 -d atlas_id_bench \
  -f docs/03-experiments/EXP-014-id-strategy-comparison.sql
```

- SQL: `current_database()`가 `atlas_id_bench`가 아니면 즉시 실패
- 해당 DB의 `exp014_id_strategy` 스키마만 삭제 후 재생성
- 실행 후: 확인용 스키마 유지
- 사후 삭제: DB 이름 재확인 후 해당 스키마만 삭제
- 기록: SQL 출력 / CPU / RAM / OS / 저장 장치 / PostgreSQL 설정 / 동일 호스트 부하 여부

## 결과

### INSERT 측정

- 각 셀: 5회 원시 측정값, 처리량은 합산 삽입 행 수/초
- 시간: 생성/설정/커밋 제외, 인덱스 기록과 외래 키 확인 포함

| 전략 | Parent insert ms (5회; p50) | Child insert ms (5회; p50) | Combined rows/s (5회; p50) |
|---|---|---|---|
| UUIDv4 PK | 240.37/212.64/314.33/210.22/203.38; 212.64 | 1385.83/1326.48/1739.80/1499.05/1386.34; 1450.46 | 184479.5/194917.1/146047.2/175936.7/188712.8; 184479.5 |
| UUIDv7 PK | 191.31/156.35/263.94/269.21/211.49; 211.49 | 1609.83/1389.81/1972.41/1365.64/1321.92; 1389.81 | 166561.2/194030.0/134146.9/183503.1/195642.1; 183503.1 |
| BIGINT PK + UUIDv7 public ID | 302.58/298.30/385.07/227.06/248.72; 298.30 | 1379.64/1517.54/1531.44/1211.70/1873.28; 1517.54 | 178335.3/165213.2/156534.9/208512.3/141375.8; 165213.2 |

### 저장 공간

| 전략 | Parent heap / indexes / total (bytes) | Child heap / indexes / total (bytes) | Combined total (bytes) |
|---|---|---|---:|
| UUIDv4 PK | 31514624 / 4407296 / 35954688 | 25206784 / 10797056 / 36036608 | 71991296 |
| UUIDv7 PK | 31514624 / 3178496 / 34725888 | 25206784 / 10747904 / 35987456 | 70713344 |
| BIGINT PK + UUIDv7 public ID | 32768000 / 5439488 / 38240256 | 23412736 / 9347072 / 32792576 | 71032832 |

### 집합 기반 공개 ID 조회 및 자식 조인

| 전략 | 5회 raw ms | p50 ms | p50 rows/s |
|---|---|---:|---:|
| UUIDv4 PK | 25.25/23.28/20.27/11.98/13.37 | 20.27 | 197,345.7 |
| UUIDv7 PK | 29.56/17.80/11.11/16.26/18.69 | 17.80 | 224,681.2 |
| BIGINT PK + UUIDv7 public ID | 23.19/20.12/11.25/18.77/17.84 | 18.77 | 213,094.7 |

- `EXPLAIN` 계획: 실행 출력에 포함
- 실행 계획기: 2,000개 키 집합에 부모 테이블 순차 스캔 사용
- 따라서 이 시간: 키별 단건 조회 지연 측정값 아님

## 근거 보강

- 주장/결정: 이 작업부하에서 UUIDv7 PK의 부모 PK 인덱스가 UUIDv4보다 27.9% 작고 부모 삽입 중앙값은 사실상 동일, 소유자 결정 UUIDv7 채택의 측정 근거
- 측정 환경/표본: macOS 27.2 arm64 11 CPU/18GiB, Docker Engine `29.5.2` 4 CPU/9.69GiB, PostgreSQL `18.6` `shared_buffers=128MB`; 부모 100,000 / 자식 200,000, 삽입 / 조회 각 5회 무작위 순서
- 가정/가설: ID 생성 / 커밋 비용 제외, 단일 세션 비동시, 자식 참조 분포 동일 — 물리 저장 / 인덱스 비용 차이가 삽입 시간 차이를 지배한다는 가설
- 공식/재계산: 부모 인덱스 `(4,407,296 − 3,178,496) / 4,407,296 = 27.9%`; 합산 저장 `(71,991,296 − 70,713,344) / 71,991,296 = 1.8%`; 합산 처리량 `(184,479.5 − 183,503.1) / 184,479.5 = 0.5%`
- 신뢰도/한계: 5회 원시 편차 큼, `data-lake-lab` 동시 실행으로 자원 경합 여부 미확정, 단건 조회 / 동시 부하 / WAL/checkpoint / 실제 JPA 생명주기 측정 0건
- 참조: [capacity-model](../02-decisions/capacity-model.md) §1 단위 / §4 TPC, [capacity-claim-register](../02-decisions/capacity-claim-register.md)

## 해석과 한계

- 이 실행의 UUIDv7 부모 PK 인덱스: UUIDv4보다 **27.9% 축소**
- 부모 삽입 중앙값: 211.49 ms 대 212.64 ms, 사실상 동일
- 합산 초당 행 수 중앙값: UUIDv4 184479.5 대 UUIDv7 183503.1, 차이 미미
- BIGINT+UUIDv7 공개 ID: 자식 외래 키 인덱스 축소, 부모 PK와 공개 ID 고유 인덱스 동시 요구
- 합산 저장 공간: UUIDv4보다 1.3% 작음, UUIDv7보다 0.5% 큼
- 합산 삽입 처리량 중앙값: 두 UUID PK보다 미달
- 조건: 행 수 100k, 단일 세션, 비동시 작업 부하, 커밋과 ID 생성 비용 제외
- 5회 측정 원시 시간 편차 큼, 별도 Docker 작업 부하로 자원 경합 여부 불확실
- 이 작업 부하의 UUIDv7: 부모 PK 인덱스 크기 이점, 삽입 결과 UUIDv4와 유사
- BIGINT 하이브리드: 전체 저장 공간/처리량의 뚜렷한 우위 부재
- 소유자: 결과와 제약 검토 후 UUIDv7 PK/공개 UUID ID 선택
- 이 측정: 운영 환경 성능 입증·보장 범위 외
- 측정 0건
  - 애플리케이션/ORM ID 생성 비용, 키별 단건 조회 분포
  - 동시 부하, 더 큰 작업 집합
  - 지속적 WAL/checkpoint, 실제 ATLAS 엔티티/JPA 생명주기
- 출처 메모: [Decision Log ADR-0007](../00-governance/decision-log.md)
  - PostgreSQL 18 및 Hibernate 7.4 UUIDv7 계약
  - Atkinson의 UUID 인덱스 비교(다른 작업 부하), Snowflake 키 너비/공개 ID 절충
  - 외부 자료: ATLAS 측정 근거 아님, ATLAS 측정은 EXP-014뿐

## 검증 상태

- 측정: 전략 3종, 부모 100,000, 자식 200,000, 삽입과 조회 각 5회, 저장 공간
- 계산: 부모 인덱스 4,407,296 → 3,178,496 B = 27.9% 축소, 합산 저장 1.8%, 처리량 차이 0.5%
- 가정: ID 생성과 커밋 비용 제외, 단일 세션 비동시, 자식 참조 분포 동일
- 설계상 제외: 애플리케이션/ORM ID 생성 비용, 키별 단건 조회, 동시 부하, WAL/checkpoint, JPA 생명주기
- 운영 게이트: 운영 성능 입증은 범위 외, capacity-model §7 참조
