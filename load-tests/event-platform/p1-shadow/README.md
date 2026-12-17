# EDA P1 shadow 검증 하네스

P1 남은 shadow 대사와 장애 주입을 기존 event-platform 시나리오 C(알림·감사) 스택에서 실행한다. 경로별 전체 실측은 이 하네스와 기존 EXP-189(정산 투영), EXP-190(검색 read model) 결과를 함께 사용한다.

## 구성

- `compose.p1.yaml`: 알림·감사 앱 JVM의 DLQ metric poller를 켜고(`PT5S`), Grafana에 `grafana/dashboards/atlas-eda-health.json`을 마운트한다.
- `run.sh`: 스택 기동·seed, duplicate 3,000 replay, 역순 replay, consumer 중지·재개, rebalance, broker pause, poison과 DLQ replay를 실행하고 P1 metric을 출력한다.
- 기존 `harness.py`의 `replay`는 선택 인자 `reverse`로 record 순서를 뒤집는다. `scenario.sh`는 `DUP_REPLAY`, `BROKER_SECS`, `BROKER_STOP_SECS`로 회차 크기를 조정한다.

## 실행

```sh
bash .omp/scripts/measure-lock.sh acquire p1ev 30
TAG=p1ev bash load-tests/event-platform/p1-shadow/run.sh up HEAD
TAG=p1ev bash load-tests/event-platform/p1-shadow/run.sh round
# 같은 스택에서 Grafana panel capture 후
TAG=p1ev bash load-tests/event-platform/p1-shadow/run.sh down
bash .omp/scripts/measure-lock.sh release p1ev
```

원자료는 `$ATLAS_LOCAL/out/p1ev/round`, metric snapshot은 같은 디렉터리의 `p1-metrics.txt`와 `actuator-p1-metrics.txt`에 남는다. 스택·개정 번호·시각·게이트 기록은 [EXP-230](../../../docs/03-experiments/EXP-230-eda-p1-shadow-reconciliation.md)에 기록한다.

## 한계

- 이 하네스의 역순 replay는 처리 완료된 record를 역순으로 다시 보내 중복·순서 역전 내성을 확인한다. 미처리 신규 이벤트의 역순 수렴은 EXP-189 F2와 EXP-190 역전 주입으로 확인했다.
- 정산 투영, 검색 read model, 예약 이벤트의 원자료는 각 기존 실험·통합 시험에 있다. 한 스택에서 네 경로를 동시에 띄우는 측정은 하지 않았다.
