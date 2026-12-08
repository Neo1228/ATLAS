# EXP-162: capacity model validation

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `30/s model`, VU `VU 미해당: model only`, S/P `S1/P2`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

## 질문

- Little's law와 cache hit ratio 산식이 기존 실험의 drop과 p95를 설명하는가
- hot SKU, global gate, Kafka 결과를 같은 기호로 비교 가능한가
- 서비스 분리 판단에 필요한 최소 측정 항목은 무엇인가

## 방법

- 새 부하를 실행0건; 기존 EXP의 측정값을 산식에 넣고 예측과 관측을 비교
- 측정값과 가정값을 분리 가정은 `가정` 열에 표시
- 산식 구현은 `load-tests/capacity-model.py`가 소유 출력은 JSON
- 원본 캡처와 JSON은 각 EXP의 evidence 경로를 그대로 사용

## 기호

| 기호 | 의미 |
|---|---|
| `λ` | offered request rate |
| `W` | p95 service time (s) |
| `L` | Little's law 동시 처리 수 |
| `h` | cache hit ratio |
| `P` | DB pool |
| `B` | app instance |

## 검증 1: catalog search cache

### 입력 (catalog)

| 값 | 측정 | 조건 |
|---|---:|---|
| offered | 30/s | EXP-161 |
| cache off p95 | 11.0139s | 100k product |
| cache on p95 | 0.0163s | hit 84.1% |
| VU | 24 | k6 constant-arrival-rate |
| cache off 완료 | 9.9/s | drop 587 |
| cache on 완료 | 30.0/s | drop 0 |

### 산식 (catalog)

```text
L_off = 30 × 11.0139 = 330.4
L_on  = 30 × 0.0163 = 0.49
L_mix = 30 × (0.841 × 0.0163 + 0.159 × 11.0139) = 52.9
DB QPS_on = 30 × (1 - 0.841) = 4.77/s
```

### 관측과 비교

| 항목 | 산식 | 관측 | 판정 |
|---|---:|---:|---|
| cache off `L` | 330.4 | 24 VU로 296 완료, drop 587 | VU 상한 초과, drop 발생 |
| cache on `L` | 0.49 | 24 VU로 901 완료, drop 0 | VU 충분 |
| mixed `L` | 52.9 | cache on에서도 TTL 만료 miss 존재 | 24 VU보다 큼, single-flight 필요 |
| DB QPS | 4.77/s | cache hit 764, miss 144 | hit ratio와 일치 |

- `L_off`가 24 VU보다 13.8배 초과; p95 11초와 drop 587건은 queue가 아니라 VU 부족과 느린 완료의 결과
- cache on의 `L` 0.49는 24 VU에 여유가 초과; 이 여유가 hit ratio 하락과 TTL 만료 burst를 흡수하지는 못
- mixed `L` 52.9는 cache-on 30 rps에서도 cold miss가 동시에 오면 VU 상한을 초과 가능성을 뜻
- cache off의 DB QPS 30/s와 cache on 4.77/s를 비교하면 DB read 감소는 약 6.3배

## 검증 2: hot SKU

### 입력 (hot SKU)

| 값 | 측정 | 조건 |
|---|---:|---|
| offered | 1,000/s | EXP-131 |
| p95 | 2.7s | 단일 SKU, 단일 row |
| 완료 | 772.7/s | drop 4,548 |
| app instance | 1 | 로컬 |

### 산식 (hot SKU)

```text
L = 1,000 × 2.7 = 2,700
capacity = 772.7/s
excess = 1,000 - 772.7 = 227.3/s
```

- `L` 2,700은 pool 크기가 아니라 대기 중 요청 수; drop이 들어오면 queue 길이는 0에 접근
- capacity 772.7/s는 단일 `inventory_pool` row UPDATE lock이 만든 값
- app instance를 2대로 늘려도 같은 row lock이면 capacity는 772.7/s 근처; instance 증설은 첫 lever가 미해당
- global admission gate는 `limit`이 초당이 아니라 동시; `4`를 4 rps로 해석하면 산식이 오류

## 검증 3: 2-replica global gate

### 입력 (global gate)

| 값 | 측정 | 조건 |
|---|---:|---|
| critical admitted | 9,832 | EXP-159 enabled arm |
| critical shed | 3,203 | 15s window |
| global limit | 4 | CRITICAL |
| app replica | 2 | nginx edge |

- global gate는 두 app이 하나의 Redis sorted set을 공유
- `limit=4`는 두 app 합계 동시 4건 `limit × replica = 8`이 미해당
- 15초 admitted 9,832는 rate가 아니라 window 누적 `9,832 / 15 = 655/s`로 rps를 만들지만, 이 값은 gate 대기와 요청 시간이 섞인 결과
- gate의 capacity는 `limit / W_p95`로 계산 `W`를 모르면 admitted/s를 capacity로 쓰지 0건

## 검증 4: Kafka pause20

### 입력 (Kafka)

| 값 | 측정 | 조건 |
|---|---:|---|
| DB event | 2,000 | EXP-155 |
| topic distinct | 2,000 | pause 20s |
| lost | 0 | relay 재개 |
| duplicate | 108 | 재연결 구간 |

### 산식 (Kafka)

```text
K = 2,000 / 20 = 100 events/s
duplicate_ratio = 108 / 2,000 = 5.4%
```

- Kafka event rate는 100/s; broker partition 수와 consumer 수는 이 실험에 기록되지 않았; `미측정`으로 기록
- duplicate 108건은 at-least-once 계약의 결과; consumer idempotency가 없으면 업무 중복이
- relay lag는 `produced_at`과 `sent_at` 차이로 봐야  DB event 수만으로 lag를 판단0건

## 검증 5: PayPal capture 중복

### 입력 (PayPal)

| 값 | 측정 | 조건 |
|---|---:|---|
| BEFORE capture | 196 | 2 JVM, 100 checkout |
| AFTER capture | 100 | 같은 조건 |
| 중복 ID | 96 → 0 | request ID |

- 중복 96건은 2 JVM이 같은 checkout에 동시에 capture를 호출한 결과
- AFTER 100건은 checkout당 1건 provider 호출은 DB transaction 밖이고, attempt unique key가 중복을 차단
- 이 실험은 처리량 실험이 미해당; capacity 산식에 capture/s를 넣지 0건

## GUI 근거

### search p95

![Search p95 by edge](../../load-tests/evidence/exp161/artifacts/search-p95.png)

- cache-on 구간 p95 1초 미만, cache-off 구간 7~11초
- Little's law의 `L_off` 330.4와 관측 drop 587건을 같이 읽는 근거

### global gate admitted/rejected

![Global admitted and rejected](../../load-tests/evidence/exp159/artifacts/global-admitted-rejected.png)

- enabled arm에서 global admitted와 rejected가 동시에 표시
- `limit=4`가 초당 4건이 아니라 동시 4건임을 보여 주는 운영 화면

## 산식 검증 결과

| 산식 | 예측 | 관측 | 판정 |
|---|---|---|---|
| cache off `L` | 330.4 | 24 VU, drop 587 | 설명 |
| cache on `L` | 0.49 | drop 0 | 설명 |
| DB QPS cache on | 4.77/s | miss 144 / 30s | 설명 |
| hot SKU capacity | 772.7/s | 772.7/s | 기준값 |
| global limit | 동시 4 | 2 replica 공유 | 설명 |
| Kafka duplicate ratio | at-least-once | 5.4% | 설명 |

## 한계

- 기존 실험의 dataset과 host 조건이 서로 상이; 같은 표에 넣어도 절대 성능 비교가 미해당
- cache mixed `L`은 hit/miss p95 가중 평균 실제 분포는 bimodal이고 p95 하나로 tail을 모두 설명하지 못
- global gate의 `W_p95`는 이 실험에 0건; `limit/W` capacity 계산은 미측정
- Kafka partition, byte rate, broker disk는 미측정
- PayPal sandbox latency 분포는 운영과 상이
- 서비스 분리 판단은 이 표만으로 확정0건; 데이터 소유권, transaction, 실패 격리, 운영 비용을 ADR-0160 표로 함께 검토

## 재현

```sh
python3 load-tests/capacity-model.py \
  --offered 30 --p95-ms 11013.9 --hit-ratio 0.841 \
  --app-instances 2 --json
```

- `capacity-model.py`는 외부 의존성 0건
- 입력하지 않은 값은 출력에서 `null` 임의 기본값을 넣지 0건
