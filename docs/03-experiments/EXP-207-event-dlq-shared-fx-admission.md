# EXP-207 이벤트 DLQ와 공유 FX·만료 cursor 검증

- 상태: 검증 완료
- 날짜: 2026-12-16
- 관련: [ADR-0185](../02-decisions/adr/ADR-0185-event-dlq-shared-fx-and-expiry-cursor.md), [#1308](https://github.com/Neo1228/ATLAS/issues/1308)

## 목적

정산 투영·상품 검색 consumer가 읽을 수 없는 이벤트를 DLQ로 보존하고 계속 처리하는지 실제 Kafka와 Grafana로 확인한다. 같은 변경에서 공유 FX quote와 admission 만료 cursor 동작을 시험으로 검증한다.

## 환경과 조건

- evidence stack: `atlas-ev-dlqdemo`, image `atlas-application:ev-1ca20a8a86ae` (commit `1ca20a8a86`)
- overlay: `load-tests/evidence/compose.dlq.yaml` — 별도 PostgreSQL `atlas_projection`·`atlas_search`, Kafka 1대, 정산 투영과 상품 검색 consumer 활성
- poison message: `printf '{not json\n'`을 `atlas.settlement.ledger-entries`, `atlas.catalog.product-changes` topic에 각 1건 전송
- Grafana: dashboard `atlas-domain-integrity`, panel 4·5, 공식 image renderer `/render/d-solo`, 1500×520, light theme, 시간 범위 `now-3m`~`now`

## 결과

| 항목 | 값 |
|---|---|
| `atlas_settlement_projection_events_dead_lettered_total` | 1 |
| `catalog_search_index_dead_lettered_total` | 1 |
| `catalog_search_index_unreadable_total` | 1 |
| `catalog_search_index_failed_total` | 0 |
| DLQ topic 원문 | `atlas.settlement.ledger-entries.dlq`, `atlas.catalog.product-changes.dlq`에서 각 1건 `{not json` 확인 |
| Grafana capture | `evidence` 브랜치 `pr-1312/settlement-dlq.png`, `pr-1312/catalog-dlq.png` |

캡처 시각은 2026-12-16 08:39:34 KST, 08:39:40 KST다.

| 캡처 | sha256 |
|---|---|
| `evidence/pr-1312/settlement-dlq.png` | `e1f6c6d72b5438d66850136f969497a5f67845e51e8abcd4a2e2c5c2c4e4a26c` |
| `evidence/pr-1312/catalog-dlq.png` | `2561f1fbf10618d77143e7a80da3292ceef350f887494118067e1f4c04a59ae5` |

재현 명령:

```sh
EV_COMPOSE_FILES="$PWD/load-tests/evidence/compose.dlq.yaml" load-tests/evidence/stack.sh up dlqdemo 1ca20a8a86
printf '{not json\n' | load-tests/evidence/stack.sh compose dlqdemo exec -T kafka /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic atlas.settlement.ledger-entries
printf '{not json\n' | load-tests/evidence/stack.sh compose dlqdemo exec -T kafka /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic atlas.catalog.product-changes
RENDER_WIDTH=1500 RENDER_HEIGHT=520 RENDER_THEME=light load-tests/evidence/render-panel.sh atlas-domain-integrity 4 now-3m now settlement-dlq.png
RENDER_WIDTH=1500 RENDER_HEIGHT=520 RENDER_THEME=light load-tests/evidence/render-panel.sh atlas-domain-integrity 5 now-3m now catalog-dlq.png
```

## 시험 근거

- `CachingExchangeRateProviderTest`: 공유 quote를 쓰면 delegate 호출 0회, refresh 성공 시 `saveSuccess`, 실패 시 `saveFailure` 호출
- `AdmissionServiceTest`: 후보 조회 실패·BUSY 뒤에도 다음 tick이 cursor 없이 처음부터 시작
- `ProductChangeEventConsumerIntegrationTest`: 깨진 JSON과 중복·역전 이벤트가 섞여도 최고 version으로 수렴하고 DLQ 발행이 완료돼야 테스트가 통과
- `SettlementEntryEventConsumerTest`: 모르는 schemaVersion·kind는 계속 예외로 정지
- `BaselineSchemaIntegrationTest`: `payment_fx_quote` 포함 table 수 106 검증

## 한계

- DLQ 소비·재처리 운영 API는 없다. DLQ topic 원문을 운영자가 확인하고 재발행한다.
- 이 실험은 정상 이벤트 뒤 poison 이벤트가 있어도 consumer가 멈추지 않는지와 지표·캡처를 검증한다. 대용량 DLQ 부하나 보존 기간 정책은 측정하지 않았다.
- 공유 FX 캐시의 실제 다중 replica 동시 요청은 단위 시험으로 검증했고 부하 측정은 하지 않았다.
