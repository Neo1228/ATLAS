# 2026-12 VU 미기록 5개 확인

- 대상: EXP-071, EXP-118, EXP-142, EXP-154, EXP-160
- 정본: [traffic-scenario-inventory.md](traffic-scenario-inventory.md)
- 원칙: k6 VU로 환산할 수 없는 단위는 `VU 미해당`과 실제 실행 단위를 기록

## 결과

| 문서 | 기존 | 확정 | 근거 |
|---|---|---|---|
| EXP-071 | VU 미기록 | VU 미해당: harness not in repo | 본문 11행, 코드 미업로드 |
| EXP-118 | VU 미기록 | VU 미해당: 90 burst threads / 100 races | `auth_burst.py` burst 90, `checkout_race.py` trials 100 |
| EXP-142 | VU 미기록 | VU 미해당: 3 SQL sessions | 쓰기/마감/표본 각 1 세션 |
| EXP-154 | VU 미기록 | preAllocated 300 / max 3,000 | `run-hot-sku-coordinator.sh` 기본값, `PRE_VUS` 미지정 |
| EXP-160 | VU 미기록 | VU 미해당: 64 client threads | `LOAD_THREADS` 기본 64 |

## 해석

- EXP-071은 harness 부재로 같은 조건 재측정이 불가; VU 수치를 새로 생성 0건
- EXP-118과 EXP-142는 VU가 미해당 thread/session 수; k6 VU와 비교 0건
- EXP-154는 `PRE_VUS` 미지정 실행의 기본값; runtime override가 있었다면 REPRO 명령에 명시
- EXP-160은 Python client thread 64; k6 VU 미해당
- `VU 미해당`은 capacity 0 미해당; 실행 단위가 다르다는 뜻

## 재측정 대안

| 문서 | 대안 |
|---|---|
| EXP-071 | harness 이관 뒤 같은 50/s, 64 threads로 재측정 |
| EXP-118 | Python thread 수를 유지하고 VU 대신 burst 수로 비교 |
| EXP-142 | SQL session 3개 고정, VU 표기 제거 |
| EXP-154 | `PRE_VUS=300 MAX_VUS=3000` 명시 재실행 |
| EXP-160 | `LOAD_THREADS=64` 명시 재실행 |

## 검증

```sh
python3 load-tests/traffic-inventory_check.py
```
