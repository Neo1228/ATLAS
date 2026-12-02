# 동기 복제 손실·정족수 하네스 (EXP-117 C4)

[EXP-117](../../docs/03-experiments/EXP-117-distributed-upgrade-candidates-reproduction.md)의 C4 측정(비동기 손실, 동기 손실 0, 정족수 `ANY 1` 손실 0) 재실행용 스크립트. 원래 작성자 작업 영역에만 있던 `c4.py`, `lat.py`의 저장소 이관과 결과 경로·측정 잠금 경로의 환경 변수 전환

**이 PR에서는 미실행.** 과거 수치의 정본은 EXP-117 표. 이 하네스의 목적은 "다시 측정 가능" 상태 구성이며, 과거 값 검증 대상 아님

## 사전 조건

- Docker와 `pgbench`, Python 3
- EXP-117 측정 환경은 PostgreSQL 18.7. 이 하네스의 `postgres:18` 이미지 사용에 따른 마이너 버전 차이 가능성
- 측정은 호스트 잠금 아래 1회 실행. 이 스크립트의 역할은 부하 생성
- 결과는 `EXP117_OUT` 기록, 미지정 시 저장소 밖 임시 디렉터리 생성과 경로 출력, 결과 디렉터리는 저장소 커밋 대상 제외

## 환경 변수

| 변수 | 필수 | 뜻 |
|---|---|---|
| `EXP117_OUT` | 아니오 | 결과 디렉터리. 없으면 임시 디렉터리 |
| `ATLAS_MEASURE_LOCK` | `lat.py`만 | 호스트 측정 잠금 스크립트 경로. `acquire`, `status`, `release` 하위 명령을 받는 스크립트 |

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

- `c4.py <scenario> <run>`의 시나리오: `async-disc` / `async-load` / `sync-disc` / `sync-load` / `syncapply-load` / `any1`
- `lat.py`는 async / `synchronous_commit=on` / `remote_apply` 3라운드 교차 실행과 `latency.json` 기록
- `c4.py`는 `EXP117_OUT` 아래 시나리오 회차별 JSON과 writer 출력 기록

## 한계

- 컨테이너 이름(`exp117c4`, `c4lat`) 고정. 같은 호스트 동시 2회 실행 금지
- 네트워크 분할은 `docker network disconnect`, primary 장애는 `docker kill`, 승격은 `pg_promote()`로 모사. 호스트 손실과 클라이언트·primary 사이 분할은 미측정
- 과거 원자료와 분석 표는 저장소에 부재. 이 스크립트 재실행 결과와 EXP-117 표의 일치 확인에는 별도 비교 전제
