# JFR·async-profiler 하네스

hot-SKU 부하 중 앱 컨테이너 내부의 CPU를 JFR과 async-profiler로 캡처한다. 합성 그래프는 만들지 않는다.

## 준비

```sh
load-tests/profiling/fetch-async-profiler.sh
```

- async-profiler 4.0 linux-arm64
- 고정 URL과 SHA-256 검증
- 도구 위치: 저장소 밖 ignored 디렉터리, 저장소 바이너리 0건

## 실행

```sh
PROFILE=1 RATES=300 DURATION=60s STOCK=1000000 \
OUT="${OUT:?set OUT to a scratch directory}" \
bash load-tests/run-hot-sku-coordinator.sh
```

- `PROFILE=1`: JFR + async-profiler flamegraph
- `PROFILE_EVENT=cpu|alloc|lock`: async-profiler event. 기본 `cpu`
- JFR: `-XX:StartFlightRecording` profile 설정
- async-profiler: 앱 컨테이너 내부 임시 경로에 복사 후 PID 1에 attach
- 결과: `rate-<n>/flamegraph.html`, `flamegraph.png` 또는 `<event>-flamegraph.html`, `app.jfr`, `jfr-summary.txt`, `jfr-hot-methods.txt`, `jfr-allocation-samples.txt`

## PNG 캡처

```sh
load-tests/profiling/capture-flamegraph.sh \
  "$OUT/rate-300/flamegraph.html" \
  "$OUT/rate-300/flamegraph.png" 1600 1000
```

- Playwright 1.65.2 Docker
- 고정 viewport, full page
- 원본 HTML과 PNG SHA-256를 PR에 기록

## 주의

- async-profiler: 앱 컨테이너 PID 1에 attach
- 다중 인스턴스: 첫 인스턴스만 캡처
- JFR `ExecutionSample` 수와 `ObjectAllocationSample` 수: 실제 `jfr summary`/`jfr print`에서 읽기
- `PROFILE_EVENT=alloc`은 CPU와 같은 실행에서 별도 arm 실행
- 동시에 두 asprof event 적용 0건
- 프로파일 부하: 측정 부하와 같은 창, 별도 합성 workload 0건
- 샘플 수 부족: 결론 대신 재실행

## Stack 분리

```sh
python3 load-tests/profiling/allocation-summary.py "$OUT/rate-300/app.jfr"
python3 load-tests/profiling/allocation-stacks.py "$OUT/rate-300/app.jfr"
```

- `allocation-summary.py`: class·thread별 weighted MB
- `allocation-stacks.py`: thread prefix별 allocation stack과 sample 수
- JFR은 `--stack-depth 64`로 읽기
