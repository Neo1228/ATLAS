# EXP-118 다중 인스턴스 인증·결제 하네스 (이관본)

EXP-118의 2-JVM 계수에 쓴 구동 스크립트를 저장소로 옮긴 것이다. **원본 이관, 이 PR에서 실행하지 않음.**
측정값과 회차별 원자료(JSON, TSV)는 커밋하지 않았고, 이 디렉터리의 스크립트만으로는 앱 기동, DB 준비를
끝낼 수 없다(아래 "이관하지 않은 것"). 원본 작업 디렉터리는 휘발성이라 저장소에 이 코드만 남는다.

## 파일

| 파일 | 역할 | 대응 칸 |
|---|---|---|
| `auth_burst.py` | 한 주체에 오답 로그인 버스트, `auth_subject_bucket`의 통과 수, CPU, 지연 간격을 낸다 | A-N1, A-N3 |
| `auth_ok.py` | 올바른 비밀번호 버스트, 200/401 수와 버스트 뒤 주체 카운터 | A-ok |
| `auth_cost.py` | 오답 버스트 중 다른 요청(actuator health)의 p50/p99/max | A-cost |
| `auth_crash.py` | 검증 중 인스턴스 SIGKILL, phantom 카운터와 재기동 뒤 해소 여부 | A-crash |
| `checkout_race.py` | 같은 checkout 반환 요청 2건을 barrier로 동시에 보내 결제 결과 역전을 센다 | P-N1, P-N2 |
| `rrproxy.py` | 라운드로빈 HTTP 프록시. 응답에 `X-Backend`를 붙인다 | 공통 |
| `jwt_cell.py` | 프록시 뒤 인스턴스 2대에서 인증 요청 401 수 | J-N2 |
| `paypal_stub.py` | 로컬 PayPal Orders/Payments v2 + FX stub, `PayPal-Request-Id` 멱등, 호출 계수 | P 칸 공통 |

## 환경 변수

| 변수 | 뜻 |
|---|---|
| `ATLAS_REPO` | 저장소 루트. `auth_crash.py`는 이 아래 `load-tests/multi-instance/auth/`에서 `app.sh`, `paypal.env`를 찾는다 |
| `ATLAS_MIA_OUT` | 실험 산출물 루트. `auth_crash.py`는 `$ATLAS_MIA_OUT/pids/app1.pid`, `checkout_race.py`는 `$ATLAS_MIA_OUT/out/`를 쓴다. `app.sh`가 쓰는 산출물 루트와 같은 값을 준다 |
| `MIA_DB_NAME` | 선택. PostgreSQL 데이터베이스 이름(기본 `atlas`) |
| `DOCKER_HOST` | 선택. 없고 `~/.colima/default/docker.sock`이 있으면 그 소켓을 쓴다 |

`ATLAS_MIA_OUT`을 주지 않으면 `~/.cache/atlas-mia`를 쓴다. `ATLAS_REPO`를 주지 않으면 이 파일 기준 세 단계 위를
저장소 루트로 본다.

## 실행 명령

전제: PostgreSQL 컨테이너 `atlasexp-mia-pg`(DB `atlas`), 앱 인스턴스, 아래 포트. 인스턴스는 같은 JWT 서명
비밀과 공유 DB를 써야 하고, A 칸은 `ATLAS_AUTH_THROTTLE_WINDOW=PT<window>S`로 띄운다.

```bash
export ATLAS_REPO=$(git rev-parse --show-toplevel)
export ATLAS_MIA_OUT=${ATLAS_MIA_OUT:-$HOME/atlas-mia}
mkdir -p "$ATLAS_MIA_OUT/out" "$ATLAS_MIA_OUT/pids"

# 라운드로빈 프록시 18100 -> 앱 18101·18102·18103, PayPal stub 18190
python3 "$ATLAS_REPO/load-tests/multi-instance/auth/rrproxy.py" 18100 18101 18102 18103 &
python3 "$ATLAS_REPO/load-tests/multi-instance/auth/paypal_stub.py" --port 18190 &

# A-N1 / A-N3: 오답 로그인 버스트
python3 "$ATLAS_REPO/load-tests/multi-instance/auth/auth_burst.py" \
  --base http://127.0.0.1:18100 --burst 90 --origins 9 --trials 5 --limit 10 --warmup 1 --label A-N1-base

# A-ok: 올바른 비밀번호 버스트
python3 "$ATLAS_REPO/load-tests/multi-instance/auth/auth_ok.py" \
  --base http://127.0.0.1:18100 --burst 15 --trials 5 --label A-ok

# A-cost: 버스트 중 다른 요청 지연
python3 "$ATLAS_REPO/load-tests/multi-instance/auth/auth_cost.py" \
  --base http://127.0.0.1:18100 --probe http://127.0.0.1:18101/actuator/health \
  --burst 90 --origins 9 --trials 5 --warmup 1 --label A-cost

# A-crash: app.sh로 1번 인스턴스를 재기동하며 SIGKILL. ATLAS_JAR는 bootJar 경로
ATLAS_JAR=<bootJar 경로>
python3 "$ATLAS_REPO/load-tests/multi-instance/auth/auth_crash.py" \
  --jar "$ATLAS_JAR" --trials 3 --per 5 --kill-ms 25 --window 60 --label A-crash

# P 칸: 결제 반환 경합 100회
python3 "$ATLAS_REPO/load-tests/multi-instance/auth/checkout_race.py" \
  --base http://127.0.0.1:18100 --stub http://127.0.0.1:18190 --db atlasexp-mia-pg \
  --trials 100 --mode double-return --settle-seconds 10

# J 칸: 인스턴스 간 토큰 수용
python3 "$ATLAS_REPO/load-tests/multi-instance/auth/jwt_cell.py" \
  --base http://127.0.0.1:18100 --requests 20 --trials 3 --label J-N2-ephemeral
```

`checkout_race.py`의 `--mode return-plus-reconcile --offset-ms 50`은 두 번째 모드다. `--jar` 경로는 빌드 산출물
이름에 맞춰 바꾼다.

## 이관하지 않은 것

- `app.sh`, `env.sh`, `pg.sh`, `paypal.env`: 원본 하네스의 앱 기동, 환경, DB 준비 스크립트. `auth_crash.py`는 이 중
  `app.sh`와 `paypal.env`가 이 디렉터리에 있어야 한다. 없으면 A-crash는 기동 단계에서 실패한다.
- `cpu.py`: `auth_burst.py --pids`의 CPU 계측(macOS `proc_pid_rusage`). 없으면 `--pids`를 쓰지 않는 실행만 된다
- 원자료: 회차별 JSON, TSV, 앱 로그. `docs/03-experiments/experiment-checklist.md` 정책에 따라 커밋하지 않는다
  그래서 EXP-118의 2-JVM 호출 수(113/112 등)는 이 저장소만으로 재계산할 수 없고, 스크립트로 다시 재는 것만 가능하다.

## 한계

- 이 PR은 스크립트를 실행하지 않았다. 명령은 원본 스크립트의 인자와 EXP-118 문서의 포트, 부하 조건에서 옮겼다
- 컨테이너 이름 `atlasexp-mia-pg`와 DB `atlas`는 원본 그대로다. 다른 이름을 쓰면 `--db`(checkout_race)나
  `MIA_DB_NAME`으로 바꾼다.
