# EDA P1 shadow 검증 하네스

P1 남은 shadow 대사와 장애 주입을 기존 event-platform 시나리오 C(알림, 감사) 스택에서 실행한다. 경로별 전체 실측은 이 하네스와 기존 EXP-189(정산 투영), EXP-190(검색 read model) 결과를 함께 사용한다.

## 구성

- `compose.p1.yaml`: 알림, 감사 앱 JVM DLQ metric poller 활성화(`PT5S`), Grafana `grafana/dashboards/atlas-eda-health.json` 마운트
- `run.sh`: 스택 기동, seed, duplicate 3,000 replay, 역순 replay, consumer 중지, 재개, rebalance, broker pause, poison, DLQ replay 실행, P1 metric 출력
- 기존 `harness.py` `replay`: 선택 인자 `reverse`로 record 순서 역전
- 기존 `scenario.sh`: `DUP_REPLAY`, `BROKER_SECS`, `BROKER_STOP_SECS` 환경 변수로 회차 크기 조정

## 실행

```sh
bash .omp/scripts/measure-lock.sh acquire p1ev 30
TAG=p1ev bash load-tests/event-platform/p1-shadow/run.sh up HEAD
TAG=p1ev bash load-tests/event-platform/p1-shadow/run.sh round
# 같은 스택에서 Grafana panel capture 후
TAG=p1ev bash load-tests/event-platform/p1-shadow/run.sh down
bash .omp/scripts/measure-lock.sh release p1ev
```

원자료는 `$ATLAS_LOCAL/out/p1ev/round`, metric snapshot은 같은 디렉터리의 `p1-metrics.txt`와 `actuator-p1-metrics.txt`에 남는다. 스택, 개정 번호, 시각, 게이트 기록은 [EXP-230](../../../docs/03-experiments/EXP-230-eda-p1-shadow-reconciliation.md)에 기록한다.

## 한계

- 역순 replay: 처리 완료 record 역순 재전송 시험, 미처리 신규 이벤트 역순 수렴은 EXP-189 F2와 EXP-190 역전 주입 담당
- 정산 투영, 검색 read model, 예약 이벤트 원자료: 각 기존 실험, 통합 시험 보관, 네 경로 동시 단일 스택 측정 0건
