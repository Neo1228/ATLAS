# ADR-0042: 고정 노드 스펙 용량 측정 순서

- 상태: Accepted(구현 완료)
- 날짜: 2026-11-18
- 추적: [Issue #342](https://github.com/Neo1228/ATLAS/issues/342)

## 맥락

- EXP-033 원격 GitHub Actions 4 vCPU 러너 체크아웃 부하 약 130 HTTP RPS, 0.49% 드롭 기록
- 결과의 유용성, 세 가지 부족

1. **자원 귀속 불가**: k6 생성기, 애플리케이션, PostgreSQL, Prometheus의 같은 4 vCPU 공유
   - 드롭 원인의 생성기/애플리케이션 판별 불가
2. **DB 신호 부재**: Hikari active max 2/10, pending 0 기록만
   - PostgreSQL CPU, 연결, 버퍼 지표 미저장
3. **개선 비교 불가**: "무엇을 바꾸면 얼마나 좋아지는가"의 동일 조건 두 측정 요건

- 동시에 로컬 개발 장비(11 CPU / 18 GiB) 전부 사용 측정의 재현 불가
- 개발자별 상이한 결과, 수치의 ATLAS 아닌 장비 설명

## 결정

1. **노드 스펙 명시 고정**: `compose.capacity-node.yaml`(로컬 전용 compose override, 저장소 미포함)의 애플리케이션 `cpus: 2.0` / `mem_limit: 2g` 선언
   - PostgreSQL: `cpus: 2.0` / `mem_limit: 2g` / `max_connections=60` / `shared_buffers=256MB`
   - 실험 문서의 이 값 "노드 스펙" 인용
2. **단일 노드 한계 선재현**: 포화 신호 지표 특정 후 확장 논의
   - 포화 신호: 드롭/p95 급증/Hikari pending/PG 연결/버퍼
3. **분산 단계 애플리케이션 replica만 증가**: `compose.capacity-distributed.yaml`(로컬 전용 compose override, 저장소 미포함)의 동일 per-container 스펙 replica 3개
   - nginx round-robin 배치, PostgreSQL 유지, 개선 폭의 "replica 수" 귀속
4. **인스턴스별 scrape**: `observability/prometheus-distributed.yml`의 `app-a`/`app-b`/`app-c` target 등록, `instance_name` 라벨 부착
   - 합산 평균의 포화 은폐
5. **패널 캡처 코드화**: `grafana/dashboards/atlas-capacity.json`, `scripts/capture-grafana-panels.mjs`(로컬 전용) 지표별 window 고정 캡처
   - window, 크기, 해시의 `manifest.json` 기록

## 근거

- **Little's Law**: EXP-033 130.25 RPS 평균 동시성 2.81, p99 기준 15.34
  - 6 VU 예산의 꼬리 지연 감당 불가, 0.49% 드롭 설명
  - 상한의 평균 아닌 꼬리 결정
- **Uber**: 정적 QPS 제한 한계 인정, in-flight 동시성 주 신호
  - capacity recommendation: 사용률–TPC 회귀에 목표 사용률 적용, 코어 수 계산
- **Google SRE Workbook**: 피크 시간 CPU 50% 목표 프로비저닝 구체 사례
  - 보편 법칙 아닌 정책 값, ATLAS 자체 값의 측정 후 결정
- **Facebook**: 처리량 기반 오토스케일의 작은 단계, watchdog 급변 억제
  - 확장은 "크게 한 번" 아닌 "측정하며 조금씩"

## 기각한 대안

| 대안 | 기각 이유 |
| --- | --- |
| 로컬 전체 자원 측정 | 재현 불가, 비교 기준 소실 |
| 처음부터 다중 replica 측정 | 병목 귀속 불가, "빨라졌다"만 잔존 |
| DB 동시 확장 | 앱/DB 효과 구분 불가 |
| 캐시/큐/read replica 선도입 | EXP-032 필요성 근거 부재, 원인 은폐 |
| Hikari pool 확대 | DB 병목 시 대기 이동, 처리량 증가 아님 |
| 스크린샷 수동 첨부 | window, 크기, 버전 소실, 재현 불가 |

## 결과와 한계

- 이 결정의 **측정 방법** 범위 한정, 프로덕션 토폴로지 미확정
- 3 replica는 비교용 실험, 서비스 목표 아님
- 컨테이너 CPU 제한의 cgroup 기반, 호스트 스케줄링 영향 잔존
- `cpus: 2.0`은 2코어 상한, 코어 고정(pinning) 아님
- 캐시 지역성 효과 측정 0건
- 단일 노드 결과의 분산 환경 SLA 일반화 배제

## 검증 상태

- 측정: EXP-033 4 vCPU 러너 약 130 HTTP RPS, 드롭 0.49%, 평균 동시성 2.81, p99 15.34
- 계산: Little's Law 130.25 RPS × 꼬리 지연 15.34, 6 VU 예산
- 가정: `cpus: 2.0`, `mem_limit: 2g`, `max_connections=60`, `shared_buffers=256MB`
- 설계상 제외: 프로덕션 토폴로지, 코어 pinning, 캐시 지역성 효과, 분산 SLA 일반화
- 추가 검증: [#342](https://github.com/Neo1228/ATLAS/issues/342), compose.capacity-node.yaml 측정 순서
