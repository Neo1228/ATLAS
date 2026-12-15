# EXP-204 금융 무결성 대시보드 검증

- 상태: 검증 완료
- 날짜: 2026-12-16
- 관련: [결제·정산·광고 정합성 설계 검토](../02-decisions/transaction-integrity-design.md), [ADR-0100](../02-decisions/adr/ADR-0100-settlement-ledger-guards.md), [ADR-0052](../02-decisions/adr/ADR-0052-settlement-fee-reserve-payout.md)

## 목적

- 원장 의미 불변식 점검과 음수 seller payable 위험 gauge가 실제 Grafana 패널에서 값으로 보이는지 확인한다.
- 설계 검토 문서의 서술을 추상 설명이 아니라 실행한 시나리오의 수치와 GUI 캡처로 뒷받침한다.

## 환경과 조건

- evidence stack tag: `ev-dominteg-1306`
- 앱 이미지: `atlas-application:ev-4a22fd290082` (commit `4a22fd29`)
- overlay: `load-tests/evidence/compose.domain-integrity.yaml` — ledger audit를 2초 뒤 시작해 5초 주기로 돌리고, payout risk metric 주기를 5초로 줄인다.
- 대시보드: `grafana/dashboards/atlas-domain-integrity.json` (`uid=atlas-domain-integrity`)
- Grafana 공식 image renderer `/render/d-solo` 경로로 1800×520 PNG를 생성했다. 전체 화면 캡처나 합성 이미지는 사용하지 않았다.
- 측정은 부하 테스트가 아니라 지표 표시 검증이다. 시각 창은 값이 있는 구간만 남기도록 `now-55s`부터 `now`까지로 잘랐다.

## 시나리오

`load-tests/evidence/seed.domain-integrity.sql`로 두 장부 상태를 넣는다. 모든 분개는 DB의 대차·append-only 가드를 통과한다.

1. **음수 seller payable**: seller에 1,000원 capture 전표(clearing debit 1,000, payable credit 1,000)와 1,500원 refund 전표(clearing credit 1,500, payable debit 1,500)를 기록한다. refund reservation은 `POSTED` 1,500원으로 맞춘다. seller payable은 `1,000 - 1,500 = -500`원이다.
2. **의미 불변식 위반**: `gross_amount_won=2`, fee 0 분개에 clearing debit 1과 platform fee credit 1을 기록한다. 대차 합계는 같지만 clearing 금액이 capture 금액과 다르다.

## 실행 결과

시나리오 삽입 뒤 actuator에서 확인한 값이다.

| 지표 | 값 |
|---|---:|
| `settlement_ledger_audit_violations{check="CAPTURE_SPLIT_MISMATCH"}` | 1 |
| 나머지 원장 점검 17개 | 0 |
| `settlement_payout_negative_payable_seller_count` | 1 |
| `settlement_payout_negative_payable_amount_won` | 500 |
| `settlement_refund_pending_reservation_count` | 0 |

## 캡처

| 패널 | URL | 크기 | sha256 | 캡처 시각 |
|---|---|---|---|---:|
| 원장 불변식 위반(비영 점검) | [ledger-violation.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1307/ledger-violation.png) | 1800×520 | `35a5e770f39d3da0a3883d90ab377b153d4d505045f8451f3af39df8daa1998e` | 2026-12-16 00:59:22 KST |
| 음수 seller payable 금액 | [negative-payable-exposure.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1307/negative-payable-exposure.png) | 1800×520 | `f33a3745eb321aa3f40f6b4672206b5ecd605ae64202aeb5998a7fbff1d6424c` | 2026-12-16 00:59:27 KST |
| 음수 seller payable 판매자 수 | [negative-payable-sellers.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1307/negative-payable-sellers.png) | 1800×520 | `197080268da76cd9b0cf60bcc5ca19468774ad93b0aaaee404fea551c7a38edd` | 2026-12-16 00:59:33 KST |

![원장 불변식 위반](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1307/ledger-violation.png)
![음수 seller payable 금액](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1307/negative-payable-exposure.png)
![음수 seller payable 판매자 수](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1307/negative-payable-sellers.png)

## 재현 명령

```sh
cd <worktree under $HOME>
EV_COMPOSE_FILES="$PWD/load-tests/evidence/compose.domain-integrity.yaml" \
  load-tests/evidence/stack.sh up ev-dominteg-1306 4a22fd29
load-tests/evidence/stack.sh psql ev-dominteg-1306 \
  < load-tests/evidence/seed.domain-integrity.sql
sleep 12
curl -fsS http://127.0.0.1:28181/actuator/prometheus \
  | grep -E 'settlement_(ledger_audit_violations|payout_negative_payable)'
RENDER_WIDTH=1800 RENDER_HEIGHT=520 RENDER_THEME=light \
  load-tests/evidence/render-panel.sh atlas-domain-integrity 1 now-55s now out/ledger-violation.png
RENDER_WIDTH=1800 RENDER_HEIGHT=520 RENDER_THEME=light \
  load-tests/evidence/render-panel.sh atlas-domain-integrity 2 now-55s now out/negative-payable-exposure.png
RENDER_WIDTH=1800 RENDER_HEIGHT=520 RENDER_THEME=light \
  load-tests/evidence/render-panel.sh atlas-domain-integrity 3 now-55s now out/negative-payable-sellers.png
load-tests/evidence/stack.sh down ev-dominteg-1306
```

## 해석과 한계

- `CAPTURE_SPLIT_MISMATCH=1`은 DB 대차 제약이 아니라 별도 의미 점검이 잡아낸다. 대차 제약만으로는 capture 금액과 clearing 금액의 불일치를 알 수 없다는 사례다.
- 음수 payable 위험 gauge는 판매자·계정 라벨을 싣지 않는다. Grafana 패널도 합계와 판매자 수만 보여준다.
- 이 실험은 대시보드 표시와 점검 SQL 동작 확인이다. 운영 크기에서 audit 주기·비용이나 실제 정산 처리량을 측정하지 않았다.
- 시나리오는 증거용 DB row 삽입이다. 실제 주문·환불 흐름 전체를 재현한 거래 실험은 기존 [EXP-179](EXP-179-refund-money-invariants.md)와 통합 시험이 담당한다.
