# 동기 복제 손실·정족수 하네스 (EXP-117 C4)

[EXP-117](../../docs/03-experiments/EXP-117-distributed-upgrade-candidates-reproduction.md)의 C4 측정(비동기 손실, 동기 손실 0, 정족수 `ANY 1` 손실 0)을 다시 돌리기 위한 스크립트다. 원래 작성자 작업 영역에만 있던 `c4.py`·`lat.py`를 저장소로 옮기고, 결과 경로와 측정 잠금 경로를 환경 변수로 바꿨다.

**이 PR에서는 실행하지 않았다.** 과거 수치는 EXP-117의 표가 정본이며, 이 하네스는 "다시 측정할 수 있게" 만드는 것이지 과거 값을 검증하지 않는다.

## 사전 조건

- Docker와 `pgbench`, Python 3.
- EXP-117은 PostgreSQL 18.7에서 쟀다. 이 하네스는 `postgres:18` 이미지를 쓰므로 마이너 버전이 다를 수 있다.
- 측정은 호스트 잠금 아래에서 한 번만 돌린다. 이 스크립트는 부하를 만든다.
- 결과는 `EXP117_OUT`에 쓴다. 지정하지 않으면 저장소 밖 임시 디렉터리를 만들고 경로를 출력한다. 결과 디렉터리는 저장소에 커밋하지 않는다.

## 환경 변수

| 변수 | 필수 | 뜻 |
|---|---|---|
| `EXP117_OUT` | 아니오 | 결과 디렉터리. 없으면 임시 디렉터리 |
| `ATLAS_MEASURE_LOCK` | `lat.py`만 | 호스트 측정 잠금 스크립트 경로. `acquire`·`status`·`release` 하위 명령을 받는 스크립트 |

## 실행

```sh
export ATLAS_MEASURE_LOCK=/path/to/measure-lock.sh
"$ATLAS_MEASURE_LOCK" acquire exp117c4 40
python3 load-tests/replication/c4.py async-disc 1
python3 load-tests/replication/c4.py sync-disc 1
python3 load-tests/replication/c4.py sync-load 1
python3 load-tests/replication/lat.py
"$ATLAS_MEASURE_LOCK" release exp117c4
```

- `c4.py <scenario> <run>`의 시나리오: `async-disc`, `async-load`, `sync-disc`, `sync-load`, `syncapply-load`, `any1`.
- `lat.py`는 async / `synchronous_commit=on` / `remote_apply`를 3라운드 교차 실행하고 `latency.json`을 남긴다.
- `c4.py`는 `EXP117_OUT` 아래에 시나리오·회차별 JSON과 writer 출력을 남긴다.

## 한계

- 컨테이너 이름(`exp117c4`, `c4lat`)이 고정되어 있다. 같은 호스트에서 두 번 동시에 돌리지 않는다.
- 네트워크 분할은 `docker network disconnect`, primary 장애는 `docker kill`, 승격은 `pg_promote()`로 흉내 낸다. 호스트 손실과 클라이언트·primary 사이 분할은 재지 않는다.
- 과거 원자료와 분석 표는 저장소에 없다. 이 스크립트를 다시 돌린 결과가 EXP-117의 표와 같은지 확인하려면 별도 비교가 필요하다.
