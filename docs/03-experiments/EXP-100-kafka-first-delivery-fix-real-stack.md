# EXP-100: 실제 스택 첫 전달 순서 수정 검증

- 질문: [EXP-091](EXP-091-kafka-first-delivery-order.md) 수정(덩어리 전송, [ADR-0086](../02-decisions/adr/ADR-0086-relay-chunked-send-for-first-delivery-order.md))의 적용 범위 = DB·lease 없는 메모리 재현기
- 질문: 실제 relay 경로(앱 2대, PostgreSQL 이벤트 로그, lease) 효과, 배출 처리량 변화
- 질문: EXP-091 미설명 "한 batch 안 10건"의 실제 현상·감사 오류 구분
- 상태: 완료(로컬, **계획보다 작은 표본**)
- 사전 등록: 가설, 표본, 판정 규칙 측정 전 커밋, 결과 절 측정 후 추가
- 사전 등록 커밋: `docs(experiment): 첫 전달 순서 수정의 실제 스택 검증 가설·표본·판정 규칙을 측정 전에 기록 (EXP-100)`
- 중단: 계획 팔당 45회 중 **35회(블록 7개)**
- 원자료: 저장소 미보관
- 날짜: 2026-11-25
- 관련: [EXP-091](EXP-091-kafka-first-delivery-order.md), [EXP-089](EXP-089-kafka-outage-repeated.md)
- 관련 ADR: [ADR-0086](../02-decisions/adr/ADR-0086-relay-chunked-send-for-first-delivery-order.md), [ADR-0087](../02-decisions/adr/ADR-0087-consumer-contract-first-delivery-order-and-rebalance.md), [ADR-0082](../02-decisions/adr/ADR-0082-relay-batch-size-and-producer-log.md)

## 문제 한 문장

- `aggregateVersion` 미확인 소비자: broker 20초 정지 후 v1의 v2 늦은 도착 시 상태 역행(원래 관측 3/39 = 7.7%, 재현기 25/360 = 6.9%)
- 수정 확인 범위: 재현기(DB 없음, lease 없음) 0/144
- 미측정: 실제 앱 경로, 처리량, 한 batch 안 10건 이탈

## 가설 (실행 전 기록)

- 공통 조건: broker 20초 정지 `pause20` 1회
- 기준선 비율 p_ref: EXP-091 운영 클래스 수정 전 값 + R2 값 = 25/360 = 6.9%(하한 14/216 = 6.5%)

| 번호 | 가설 | 반증 조건 | 지표, 기대값 | 결정 |
| --- | --- | --- | --- | --- |
| H1 | AFTER, `pause20` n=45 역행 0 | AFTER 역행 ≥ 1 | 위반 시행 수, 기대 0 | 1건 이상 시 ADR-0095 추가 수정 |
| H2 | BEFORE, 기준선 비율 역행 | n=45에서 0건 | 기대 3.1건(45 × 6.9%) | 0건 시 n=60 중단 |
| H3 | 음성 대조군 검출 | 알려진 역행 위반 0 | 합성 키 N개 위반 N | 미검출 시 실험 0 무효 |
| H4 | 두 빌드 불변식 유지 | AFTER 신규 불변식 실패 | 시행별 `passed` | 실패 시 원인 추적 |
| H5 | AFTER 배출 ≥ BEFORE 80% | AFTER 중앙값 < 0.8 × BEFORE | cursor 기울기 비율 0.9~1.1 | 미달 시 chunk 확대 검토 |
| H6 | 10건 = 실제 batch 현상 | 단조 구간 2개 아님 | `batch_event_seq_decreases` 0 | 반증 시 원인 미확정 |
| H7 | 64KB/128KB 유지 | H1, H5 반증 | 레코드 크기 ≤ 추정 417B | H1, H5 반증 시 상수 비교 |

- H2 상세: p ≥ 6.5%에서 0/45 확률 (1−0.065)^45 = 4.9% 이하 = 기준선 미재현 판정
- H4 상세: 누락 0, 예상 밖 0, 파티션 이동 0
- H4 상세: 장애 중 cursor 정지, 제한 시간 안 배출
- H5 상세: 기대 비율 0.9~1.1, 덩어리 왕복 1회→2회에도 DB 읽기·commit 지배 가정
- H6 상세: 앞 시도 꼬리·뒤 시도 머리의 한 producer batch 포함
- H7 상세: payload 길이 + 128B 추정, 상수 변경안 비교 조건

## 설계: 조건

- 스택: 하네스 `load-tests/kafka-outage/` compose(PostgreSQL 18.6, apache/kafka 3.9.1 KRaft, 앱 2대 relay 활성)
- 스택 운용: 스택마다 새 기동, 스택 하나당 `pause20` 5회(EXP-089와 같은 방식)
- 부하: 초당 20 workflow(v1, 1초 뒤 v2), 시행 50초
- 장애: 10초 뒤 broker `docker pause` 20초, 꼬리 20초, 배출 대기 최대 90초
- relay 설정: `RELAY_BATCH_SIZE=500`(위반 설정, EXP-089, EXP-091 R2, `base`와 동일)
- 앱 기본값: send-timeout PT10S, lease PT30S, poll PT0.2S
- 운영 기본 묶음 100: 탐색 조건으로만 유지(아래)
- BEFORE: `origin/main`(3f734147)에서 #660 커밋(d6b4d4ed)의 `atlas-application/src/main` 변경 4개 파일만 되돌려 별도 worktree `bootJar`
- BEFORE 대상 파일: `KafkaReservationEventPublisher`, `ReservationEventConfiguration`, `ReservationEventWorker`, `application.yml` 주석
- AFTER: `origin/main` 그대로 `bootJar`
- jar 구분: 해당 클래스 존재 여부(`CHUNK_BYTES`)
- 짝짓기: 블록(= 새 스택 1개) 단위 BEFORE·AFTER 교차
- 블록 순서: B A A B / A B B A / B A A B / A B B A / B A(18블록, 각 9개)
- 순서 배치 목적: 시간 흐름(호스트 부하 변화)의 한쪽 쏠림 방지
- 시행 수: 팔마다 9블록 × 5회 = 45회(근거 아래)
- 판정 기준: 공유 호스트 시간 값은 맥락용, 개수·불변식만 판정

## 설계: 표본 크기

- H2 검정력 조건: n ≥ ln(0.05)/ln(1−0.065) = 44.6 → 45회
- p = 6.9%이면 42회, 7.7%이면 38회
- AFTER 0/45 95% 상한: rule of three 3/45 = 6.7%
- 동일 비율 6.9% 가정 시 0/45 확률: (1−0.069)^45 = 4.0%
- H1 차이 근거: 정확 이항, 기준선 p = BEFORE 관측값·EXP-091 합산값
- 직접 Fisher 검정: 팔마다 약 140회(기준선 6.5%, 검정력 95%, 한쪽 α = 0.05) 필요, 이 호스트 미실행
- 45회 설계 Fisher 검정력: 약 17%, 결과에 그대로 기록
- 중단 규칙: BEFORE 0/45 시 BEFORE·AFTER 3블록(15회)씩 추가, n = 60 중단
- 0/60 상한 5%, p = 6.5%에서 0/60 확률 1.8%
- 독립 단위: 시행·스택 사이, 스택(블록) 단위 집계 병기

## 설계: 대조군과 층

- 무변경 대조군: 두 빌드 각 `control`(장애 없음) 3회 이상, 위반, 누락, 중복 0
- 음성 대조군(H3) a: 감사 함수 합성 입력(역행, 정상 재전달, 정상)
- 음성 대조군(H3) b: 실제 broker에 v2 다음 v1 직접 적재 후 `outage_audit.py segments` 분류
- 양성 대조군: BEFORE 팔 자체(H2), BEFORE 검출 이후에만 AFTER 0 유효
- 같은 환경 전후: 같은 호스트, 같은 compose, 같은 이미지, 블록 단위 교차
- 포화 부하: 시험 시행으로 relay가 따라잡지 못하는 `RATE`(두 빌드 같은 값)
- 판정 지표: `control` 조건 `samples.csv` cursor 기울기(부하 구간 이벤트/초)
- 처리량 측정 배치: 블록 3개씩(빌드당 9회) 교차
- 정상 부하 비교: 초당 20 workflow, `lag` 중앙값, 95퍼센타일, 장애 후 배출 시간
- 분산 기준: 변동 계수 > 20% 시 결론 "측정 불가"
- H6 1단계: 저장소 밖 EXP-091 원자료, batch를 eventSeq 단조 구간으로 분해
- H6 1단계 성격: 사전 등록 커밋 전 실행한 탐색, 검증력은 2단계 한정
- H6 2단계: `SEGMENTS=1` batch 단위 분류, BEFORE·AFTER 비교
- 분류 도구: `outage_audit.py segments`(재사용 가능)
- 층: relay 시도 기록 → 세그먼트 덤프(producer id, epoch, sequence)
- 하위 층(tcpdump, producer 내부 로그): 증거 지시 시에만
- 탐색 조건: `RELAY_BATCH_SIZE` 미지정(100), BEFORE·AFTER `pause20` 3블록씩(각 15회), 개수만 기록
- 탐색 한계: 0건이면 3/15 = 20% 상한이라 증명 불가

## 사전 위험과 중단 조건

| 위험 | 대응 |
| --- | --- |
| BEFORE 0건, AFTER 0 무의미 | 중단 규칙 n = 60, 0이면 미재현·H1 미판정 |
| BEFORE 비율 6.9% 초과, 우연 큰 값 의존 | 시행·블록 집계 병기, 블록 순서 교차 |
| Docker 호스트 형제 작업 공유 | 라벨 `atlasexp=p4`, 스택 1개(컨테이너 4개) 유지 |
| 앱 시작 실패(jar 경로 VM 밖) | 연기 시험 1회 확인, 문제 시 첫 블록 폐기 |
| 시행 도중 실패(스택, 감사) | 무효 표기, 분모 유지, 사유 기록, 재시도 대체 금지 |

- 공유 대응 세부: 끝에 라벨 0개 확인, 시작·종료 `uptime` 기록

## 계획한 대안 비교

| 대안 | 비용 | 위험 |
| --- | --- | --- |
| 재현기 결과만 신뢰 | 0 | 실제 앱·lease 반례 미검출 |
| 실제 스택 팔당 45회 | 약 2.5시간 | 직접 검정 검정력 약 17% |
| 팔당 140회(Fisher 95%) | 약 8시간 | 공유 호스트 비현실 |

## 계획과 달라진 점

- 계획: 팔당 45회(블록 9개)
- 실제: **팔당 35회(블록 7개)**
- 완료 범위: 블록 순서 B A A B A B B A B A A B A B(앞 14블록, 팔당 7블록)
- 중단 원인: 15번째(BEFORE) 시작 후 호스트 부하(load average 100~200, 형제 작업)
- 중단 세부: 블록당 7분→14분, 요청 예산 소진
- 15번째 블록: 결과 미포함(미완 원자료 로컬 보관)
- 중단 결정 시점: BEFORE 결과 확인 후, 어느 결과든 같은 이유
- 중단 시점 BEFORE: 2건 위반, H2 중단 규칙(0건이면 연장) 미해당
- H1 95% 상한 정정: 3/45 = 6.7%가 아닌 **3/35 = 8.6%**
- 표본 미포함: 연기 시험(통제 1회, 분류 시험 2회)
- 첫 실행 미실행: 포화 부하 처리량(H5 본 측정), 운영 기본 묶음 100 탐색, `control` 장애 없음 반복
- 미실행 항목 실행 위치: 같은 날 아래 "EXP-105 종결 결과"

```mermaid
flowchart LR
    A["BEFORE(#660 이전 코드): pause20 35회 중 2회 역행(5.7%), 역행 키 40"] --> B["수정 적용: 덩어리 전송 + 덩어리 사이 ack 확인(ADR-0086, #660)"]
    B --> C["AFTER(main): pause20 35회 역행 0(95% 상한 3/35 = 8.6%)"]
    C --> D["검증: 불변식 35/35, 처리량 39.9 대 39.9 이벤트/초, 배출 0.27 대 0.28초"]
```

## 결과: 공통 조건

- 환경: 로컬 단일 Docker 호스트(Colima 8 CPU)
- 호스트 부하: 다른 작업 동시 실행, load average 최대 약 200
- 해석: 시간 값은 맥락, 판정은 개수·불변식
- 용어 시행: 한 스택 안 `pause20` 1회(장애 중 relay 실제 시도, 실패)
- 용어 블록: 새로 띄운 스택 1개(시행 5회)

## 결과 1: 첫 전달 역행(H1, H2)

| 팔 | 시행 | 블록 | 역행 시행 | 역행 키(합) | 누락 | `passed` | 첫 시행 역행 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| BEFORE(#660 이전) | 35 | 7 | **2 (5.7%)** | 40 | 0 | 33/35 | 2/7 |
| AFTER(main) | 35 | 7 | **0** (상한 8.6%) | 0 | 0 | 35/35 | 0/7 |

- 시행 번호별 합: 첫 시행만 BEFORE 2/7, 나머지(2~5번) BEFORE 0/28, AFTER 0/35
- 사후 분할 한계: 확증 불가, Fisher 정확 검정 2/7 대 0/28, p = 0.035, 보정 미실시
- EXP-091 캠페인 2: 첫 9/180 대 이후 32/360, p=0.1225, 첫-run 우위 미재현
- EXP-091 캠페인 3 base: 첫 0/48 대 이후 11/96, p=0.0161, 반대 방향
- 결정: cold producer·"첫 실행만" 일반 원인 미채택, 워밍업 미추가
- 대안: 새 스택별 첫·둘째 `pause20` 짝비교
- 재검토 조건: fresh stack 20개 이상 첫-run 위반률 우위 + 사전등록 Fisher p<0.05
- BEFORE 점 추정 5.7%: EXP-091 6.5~7.6%와 같은 범위
- 정확 이항 95% 구간: 0.7~19%의 넓은 범위
- H2 충족: BEFORE 위반 관측으로 이 스택 검출기 작동 확인
- **실제 스택 단독 비교 = 측정상 null**: BEFORE 2/35 대 AFTER 0/35, 양측 Fisher p=0.49
- AFTER 0/35 rule-of-three 95% 상한 8.6%: BEFORE 5.7% 점추정과 미구분
- EXP-091 재현기 pooled: 수정 전 13/179 대 후 0/179, p=0.0002, 방향 일치
- pooled 대체 불가: 환경 혼합 자료, 실제 스택 단독 p값 대체 배제
- 필요 표본(기준선 p=6.5~6.9%): 약 150~159회/팔, 검정력 95%
- 필요 표본(관측 p=5.7%): 약 182회/팔
- 결정: 실제 스택 효과는 방향 보강 증거만, "확인" 단정 유보
- 재검토 조건: 같은 stack, 조건의 BEFORE, AFTER 각 n≥150 교차
- 재검토 조건: 각 n≥182 교차, 독립 stack
- epoch 증가: 두 팔 모두 장애 중 relay 실패 시도마다 발생, AFTER도 producerId·epoch 2~6
- 수정 성격: epoch 증가 차단이 아닌, 증가의 순서 역행 비전이

## 결과 2: 역행 구간 batch 분류(`SEGMENTS=1`)

| 팔 | 레코드 | batch 미탐 | 같은 batch 낮은 버전 | 다른 producer | 같은 epoch 뒤 batch | 뒤 epoch | batch 내 eventSeq 감소 | batch 내 키 역행 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| BEFORE | 76,539 | 0 | 0 | 20 | 20 | 0 | 0 | 0 |
| AFTER | 74,807 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |

- 역행 2시행 중 블록 06: 20키 전부 같은 producer 뒤 batch(replica 1대 내)
- 블록 07: 20키 전부 다른 producer(두 replica 사이)
- 두 사례 공통: 토픽 판독 단조 구간 파티션당 3개(앞, 첫 실패 시도 일부, 뒤)
- 해석: EXP-091 메커니즘(실패 시도 앞뒤 기록, 재시도 중간 재전송)과 같은 모양
- 보강: 두 replica 겹침 HC 기각 유지, replica 사이 발생 확인

## 결과 3: 불변식(H4)

| 팔 | 누락 | 예상 밖 메시지 | 장애 중 cursor 이동 | 제한 시간 안 배출 | 중복 중앙값 | 배출 시간 중앙값(초) |
| --- | --- | --- | --- | --- | --- | --- |
| BEFORE | 0 | 0 | 0 | 35/35 | 232 | 0.8 |
| AFTER | 0 | 0 | 0 | 35/35 | 164 | 0.9 |

- 중복: AFTER 중앙값 164 대 BEFORE 232, 시행 순서·host load 혼재
- 유의성 검정: 등록 미실시
- 결정: 중복 감소 효과 범위 밖, 코드 이득 미주장
- 대안: 사전등록 같은 부하, 교차 stack 비교
- 재검토 조건: 중복량 의존 의사결정 또는 동일 조건 n≥20/arm 확보
- `passed`: 역행 2건 제외 전부 참, 두 빌드 EXP-089 불변식 위반 0

## 결과 4: 처리량·지연(H5)

| 팔 | 시행 | cursor 기울기 중앙값 | 최소~최대 | 생산 속도 중앙값 | lag 중앙값 | lag 95퍼센타일 | lag 최댓값 | lag 0까지 중앙값(초) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| BEFORE | 35 | 39.9 | 38.3~43.8 | 39.8 | 8 | 692 | 1,296 | 0.27 |
| AFTER | 35 | 39.9 | 21.3~45.2 | 39.8 | 8 | 696 | 1,629 | 0.28 |

- 부하: 초당 40 event, 운영 SLO 대응 미측정·가정 배제
- 관측: relay 부하 추종(기울기 = 생산 속도), 장애 뒤 밀린 이벤트 1초 안 배출
- 두 빌드 값 동일
- 포화 backlog-drain: 아래 "EXP-105 종결 결과" G14에서 측정
- G14 중앙값 비 1.00, 구간 넓어 0.8 미만 배제 불가
- 정상 부하 동일성 의미: 덩어리 왕복의 정상 부하 병목 배제만 시사

## 결과 5: 한 batch 안 10건(H6)

- 방법: 보관 EXP-091 원자료(시행별 세그먼트 덤프·토픽 판독)의 batch 단위 재결합
- 분석 스크립트: 저장소 미업로드("삭제한 파일의 내용")
- 분석 시점: 사전 등록 커밋보다 먼저 실행한 탐색
- archive 규모: `2,788,082` records, `468,193` broker batches
- batch 내 이웃 `eventSeq` 감소: NEG 제외 정확히 10건
- 10건 구성: `R1` 4, `R2` 4, `R2mif1` 2, 모두 `c2A3`
- 정정: EXP-091 `batch 260,925개` = 사전 수정 여섯 mode 합계
- mode 합계: R1 `36,565` + R2 `85,194` + R2mif1 `45,530` + R2chunk `38,343` + R2reset `37,810` + R2b100 `17,483` = `260,925`
- 비율: 10/260,925 = 0.00383%
- 재검산: full archive 재검산으로 10건 재현
- 구조: 10건 모두 한 batch = `eventSeq` 단조 증가 구간 **둘**
- 구간 예: (2694~2751, 11개) 뒤 (2260~2334, 31개)
- 시도 관계: 같은 시행 시도 기록상 모두 연속한 **실패한 시도 안**
- batch 결합: 앞 시도 레코드의 producer 잔존 상태에서 다음 시도 이어 붙인 형태
- 첫 전달 위반: 10건 중 1건만 batch 내 키 역행, 나머지 9건 서로 다른 키로 미해당
- 결정: producer `RecordAccumulator` 내부 batch 결합 시점 thread trace 범위 밖
- 대안: debug/JFR 계측
- 재검토 조건: 두 구간·attempt 관계 파괴 감소 1건 관찰 시 내부 trace 추가

## 결과 6: 음성 대조군·되돌리기 시험

| 대조 | 입력 | 결과 |
| --- | --- | --- |
| 감사 함수 합성 | 키별 `[2,1]`/`[1,2]`/`[1,2,1,2]`/`[2,1,2,1]` | 위반 2건, 재전달 4건 |
| 실제 broker 직접 주입 | 같은 batch 역행 5, 다른 batch 역행 5, 정상 5, 감소 1 | 위반 10건, batch 내 키 역행 5, 감소 1, 정상 0 |
| 장애 없음 `control` | 연기 AFTER n=1, G14b BEFORE·AFTER 각 n=5 | 10/10 누락 0, 중복 0, 역행 0 |
| 되돌리기 시험 | `git revert d6b4d4ed` worktree `bootJar` | `diff -rq` 차이 0건 |

- 직접 주입 상세: 같은 batch 5, 같은 epoch 뒤 batch 5
- 되돌리기 상세: 충돌 = `decision-log.md`뿐, 클래스 디렉터리 수동 비교
- 되돌리기 결과: `com/atlas/application`·`application.yml` 차이 0건
- 되돌리기 판정: revert 1회로 BEFORE와 같은 jar
- 되돌리기 jar `pause20`: 미실행(위 동일성 비교, BEFORE는 실측)

## 결과 7: 상수 결정(H7)

- AFTER 레코드 크기: payload 285~289바이트(표본 400건)
- payload 분포: 288=183 / 287=166 / 289=33 / 286=14 / 285=4
- key: 36바이트
- batch 평균: 약 397바이트/레코드(전 batch 2,057개 8,316건 평균, 헤더 포함)
- 코드 추정: payload + 128 = 약 417바이트, 실제보다 5% 큰 안전 측
- 미측정: 다른 덩어리 크기의 처리량 비용
- 결정: 64KB/128KB 상수 유지
- 근거: 추정 417B의 397B 대비 5% 여유, AFTER 불변식 위반 0
- 대안: chunk/batch 크기 sweep, 현재 목적(순서 회귀)에 비용·호스트 통제 축 미도입
- 재검토 조건: 포화 처리량 AFTER/BEFORE ratio < 0.8 또는 운영 처리량 20% 이상 저하

## 대안 비교

| 대안 | 결과 | 결정 |
| --- | --- | --- |
| 재현기 결과만 신뢰 | AFTER 0/35, BEFORE 2/35, 단독 증거 미약 | 이 실험 보강, 코드 유지 |
| 덩어리 상수 조정 | 추정 417B 대 실측 397B, G14 비 1.00 | 64KB/128KB 유지 |
| 팔당 140회 Fisher 검정력 | 이 호스트 비현실 | 미실시, 한계 기록 |

## 사전 부검과 되돌리기

- 실행: EXP-100 포함 변경 묶음 revert/restore drill, 별도 clean scratch worktree
- `git revert --no-commit e0a2660a`: 깨끗한 적용
- 6개 touched paths: parent commit과 일치(신규 EXP-100 삭제 포함)
- `bash -n`: 통과
- 복원: `git reset --hard HEAD` 후 `git diff --quiet origin/main` 통과
- 하네스 매개변수 restore/cmp drill: 아래 "EXP-105 종결 결과"

## 삭제한 파일의 내용

- 원자료: 시행별 `result.json`/`segments.json`/`topic-run.tsv`/`samples.csv`/`segment-records.tsv`, 앱 로그
- 스크립트: 블록 교차 구동/집계/처리량/보관 원자료 재분석/음성 대조군 주입
- 보관 위치: 저장소 미업로드(`$TMPDIR`·홈 작업 영역만)
- 재현 수단: `run-kafka-outage.sh`, `outage_audit.py` 매개변수
- 블록 명령: `SEGMENTS=1 APP_JAR=<jar> CONDITIONS=pause20 RUNS=5 RELAY_BATCH_SIZE=500 TAG=p4 OUT=<dir> load-tests/kafka-outage/run-kafka-outage.sh`
- 블록 스크립트: `load-tests/kafka-outage/run-kafka-outage.sh`
- 블록 순서: B A A B A B B A B A A B A B 교차
- BEFORE jar: `git show d6b4d4ed -- atlas-application/src/main`을 `git apply -R`, `:atlas-application:bootJar`
- AFTER jar: `origin/main` 그대로
- 집계 열: `first_delivery_violations`(역행 키 수, 위반 시행 = 1 이상), `lost`, `passed`
- 처리량: `samples.csv`(1초 간격 `max_seq`, `cursor_seq`, `lag`)의 부하 시작 5초 뒤~종료 `cursor_seq` 증가량÷시간
- 분류: `outage_audit.py segments` + `kafka-dump-log.sh --print-data-log`
- 분류 입력: batch(baseOffset, count, producerId, epoch)의 레코드 sequence
- 분류 결합: 토픽 판독 TSV와 offset
- H6 재분석: 라운드별 `dumplog.txt` batch 범위 + `*.topic.tsv` 결합, batch 내 이웃 `eventSeq` 감소 집계
- 라운드별 레코드: `c2A1` 232,701 / `c2A2` 236,770 / `c2A3` 301,061
- 라운드별 레코드: `c2B1~3` 234,715 / 245,256 / 236,421
- 라운드별 레코드: `c3` 8라운드 75,958~163,747
- 라운드별 레코드: `main1~3` 127,080~131,290
- 라운드별 레코드: `ctl1` 24,000 / `rsmoke` 4,326
- 모드별 감소: `R1` 4 / `R2` 4 / `R2mif1` 2(모두 `c2A3`)
- 10건 분해 표본: `R1-t13` (2694~2751, 11개)+(2260~2334, 31개)
- 10건 분해 표본: `R1-t20` (2268~2342, 24개)+(2268~2269, 2개)
- 10건 분해 표본: `R2-t10` 파티션 0 (3652~3752, 32개)+(3256~3267, 4개)
- 분해 공통: 모두 2구간
- 도구 캡처: [PR #660의 evidence 브랜치](https://github.com/Neo1228/ATLAS/tree/evidence)(2026-12-01 확인 시 `pr-660/` 미게시, 화면 캡처 0건)

## 이 결과가 증명하는 것과 아닌 것

- 증명: 실제 앱 2대, PostgreSQL, lease 경로의 `pause20` 35회 수정 후 첫 전달 역행 0
- 증명 세부: 불변식 유지, 정상 부하 처리량·배출 시간 수정 전과 동일
- 증명 세부: 수정 전 코드의 같은 하네스 2/35 역행 재현(검출기 작동)
- 증명 세부: batch 안 이탈 10건 = 감사 오류 아닌 실제 broker 로그 현상
- 결정: 포화 relay 처리량 = 아래 G14 backlog-drain 측정으로 종결(중앙값 비 1.00, 구간 넓음)
- 결정: 운영 기본 batch 100 = G14c AFTER n=2만, 100 대 500 차이 크기 미주장
- 대안: 같은 부하 100/500 pair n≥6
- 재검토 조건: 운영 batch 기본값·throughput SLO 변경 시
- 범위 밖: 10분 이상 outage, multi-broker, replication(단일 broker 미평가)
- 범위 재검토 조건: 운영 HA replication factor 3 또는 10분 outage SLO 채택 시
- first-run pattern: EXP-091 재현기·본 탐색 방향 불일치로 일반 원인 미채택
- first-run 재검토 조건: 독립 fresh stack 20개 이상 사전등록 Fisher p<0.05
- EXP-091 denominator 260,925: 여섯 mode 합계로 재현

## 주장 표

| 주장 | 증거 | 확신 |
| --- | --- | --- |
| 실제 스택 수정 후 `pause20` 35회 역행 0 | AFTER 0/35(상한 8.6%), 레코드 74,807 | confirmed(로컬, n 소규모) |
| 수정 전 코드 역행 재현 | BEFORE 2/35(키 40), 두 스택 | confirmed(로컬) |
| 실제 publisher 클래스 재현기 원래 조건 미재현 | before 0/32, 스윕 포함 0/48, after 0/24; 2026-12-02 재실행 before 0/24, 스윕 0/48(load1 5~11), after 0/24 | confirmed(로컬, n 소규모) |
| DB claim 지연·고부하 미재현 | before 0/48, send 간격 1 s 이상 5회 | confirmed(로컬, 오염 조건) |
| `kafka-clients` 4.1.2 미재현 | 4.1.2 0/24, 4.2.2 0/32 별도 집계 | confirmed(로컬, n 소규모) |
| 실제 stack fix effect | Fisher p=0.49, pooled 13/179 대 0/179 p=0.0002 | measured null, pooled 보강 |
| 정상 부하 처리량·배출 동일 | 39.9 대 39.9 이벤트/초, 0.27 대 0.28초 | confirmed(로컬, 맥락) |
| 포화 backlog 배출 처리량 | 초당 250 workflow, 각 n=6, G14 | 중앙값 비 1.003, 0.8 미만 배제 불가 |
| batch 안 10건 실제 현상 | 10건 모두 2구간, 실패 시도 안 | confirmed(보관 원자료, 사후 탐색) |
| EXP-091 denominator 260,925 | six mode 합계 260,925, full archive 468,193 | six-mode subset 재현 |
| 덩어리 64KB·batch 128KB 유지 | 417B 추정 대 397B 실측, G14 | 상수 유지, 다른 크기 미측정 |
| #666/EXP-100 revert/restore | `git revert --no-commit e0a2660a`, 6 files, bash -n | 실행, parameter patch는 아래 |

- 실제 stack effect 상세: rule-of-three 상한 8.6%, 필요 n/arm 약 150~159(p=6.5~6.9%)
- 실제 stack effect 상세: 관측 5.7% 기준 필요 n/arm 약 182
- sunk detail: pooled evidence supportive, substitute 배제
- 10건 상세: producer 내부 로그 미확인
- denominator 상세: all-archive denominator 아님, 10/260,925=0.00383%
- revert 상세: 신규 EXP-100 제거, reset 후 `git diff --quiet origin/main`

## 추가 종결 결정 (EXP-105 inventory)

| 항목 | 실행 결과, 대안 | 종결, 재검토 조건 |
| --- | --- | --- |
| 운영 batch-size 100 | G14c AFTER n=2, 역행 0, 배출 3,108/s | 100 대 500 차이 미주장 |
| 반복 no-fault control | G14b BEFORE·AFTER 각 n=5 | 10/10 누락 0, 중복 0, 역행 0 |
| 첫 장애에서만 현상 | 3/19 대 0/71 p=0.00825, 2/7 대 0/28 Fisher p=0.0353 | 일반 cold-producer 미채택, warm-up 미추가 |
| producer-internal 10건 원인 | 10건 모두 두 monotonic segments, 1건 same-key reversal | broker dump 증거로 internal trace 범위 밖 |
| `segments` harness logic test | 직접 주입 10/10 검출, 정상 키 5/5 0건 | 단위 fixture 미추가 |
| PR/revert 및 harness rollback | #666 revert drill, parameter check 아래 | docs+harness-only rollback |

- 운영 batch 상세: batch 500 AFTER 중앙 4,793/s와 같은 범위, n=2
- no-fault 상세: 별도 추가 실행 미실시
- no-fault 재검토 조건: no-fault invariant failure 1건 또는 throughput 운영 결정 필요 시
- first-run 상세: EXP-091 campaigns 2/3·EXP-100 2/7 대 0/28 방향 불일치
- first-run 재검토 조건: independent stack 20개 이상 first rate>later, prereg Fisher p<0.05
- producer-internal 상세: `kafka-dump-log` batch producerId/epoch/baseSequence + topic offsets
- producer-internal 재검토 조건: 두-segment pattern 파괴 `eventSeq` 감소 1건
- segments 상세: 같은 batch 5, 뒤 batch 5
- segments 사용 범위: 결과 형식 비교용 첫 실행 70 시행만, 이후 포화, control, batch 100 스택 시행에서 `SEGMENTS` 미사용
- segments 결정 근거: 입력 = `kafka-dump-log` 출력, 가짜 입력에 broker 필요, 직접 주입이 경로 전체 검증
- segments 대안: dump-log 출력 샘플 고정 파이썬 단위 시험
- segments 재검토 조건: 직접 주입 10/10 미만, 정상 키 오탐 1건, 분류·토픽 감사 불일치 1건

## EXP-105 종결 결과

- 범위: EXP-100의 "측정하지 않았다" 항목, 같은 하네스(`load-tests/kafka-outage/`)로 종결
- 본문 35+35 시행 값: 불변
- 도구 설치: 0건(Docker Compose 스택, 파이썬 표준 라이브러리만)
- 원자료: 저장소 미업로드

| 항목 | 유형 | 한 줄 결과 |
| --- | --- | --- |
| G14 포화 처리량 | 실행 후 결정 | 중앙값 비 1.003, 구간 0.31~2.39 |
| G14b 반복 무장애 `control` | 실행 | BEFORE, AFTER 각 5/5, 누락, 중복, 역행 0 |
| G14c 운영 기본 batch 100 | 실행+결정 | AFTER n=2 역행 0, 차이 크기 미주장 |
| 첫 시행 편중(G16) | 결정 | 본문 결정 유지, 새 근거 0건 |
| producer 내부 원인 10건 | 결정 | 본문 5절 유지 |
| `segments` 자체 시험 | 결정 | 위 8절 표 |
| 하네스 매개변수 되돌리기 | 실행 | restore `cmp` 일치 |

### G14: 포화 backlog 배출 처리량

- 방법: 하네스에 `FAULT_LENGTH`(조건 공통 장애 길이)·`SAMPLE_INTERVAL`(표본 간격) 매개변수 추가(기본 원래 동작)
- 조건: `pause45`, `FAULT_LENGTH=120`(120초 broker `docker pause`)
- 부하: 초당 250 workflow(이벤트 500/s, 시행당 75,000 이벤트)
- 표본: `SAMPLE_INTERVAL=0.25`, `RELAY_BATCH_SIZE=500`, 스택당 2시행
- 블록 순서: B A A B(첫 캠페인) 뒤 보충 A B A
- 예외: 첫 캠페인 A3 스택 앱 3분 내 healthy 실패(`application not healthy after 3m0s`, compose 기동 실패 1건), 시행 없음, 보충 블록 대체
- 지표: 복구 시점 backlog(lag 약 37,000~64,500 이벤트)의 cursor 첫 이동~lag 2초분 평균 처리량
- 지표 상세: lag 2초분 = 생산 속도의 2배, `samples.csv` `cursor_seq` 증가÷시간, 생산분 포함
- BEFORE jar: #660 main 변경 되돌림
- AFTER: main(본문 동일)

| 팔 | 시행 | 처리량(시행별) | 중앙값 | 최소~최대 | 중복 중앙값 | 첫 전달 역행 |
| --- | --- | --- | --- | --- | --- | --- |
| BEFORE | 6 | 2,816, 1,653, 4,154, 5,406, 7,509, 18,500 | 4,780 | 1,653~18,500 | 284 | 0 |
| AFTER | 6 | 2,035, 2,995, 6,882, 2,666, 8,103, 6,590 | 4,793 | 2,035~8,103 | 206 | 0 |

- 판정(H5 사전 등록): AFTER 중앙값 < 0.8 × BEFORE면 반증
- 중앙값 비: 4,793/4,780 = 1.003, 반증 미해당
- 시행 간 변동: 10배 이상, 공유 호스트, 블록 첫 시행 load1 8~32
- 정확 Mann-Whitney(양측): p = 0.94
- 부트스트랩 95% 구간(20,000회, 팔 내 복원 추출): 0.31~2.39
- 0.8 미만 확률: 0.38
- 민감도 1: 생산기 틱 지연 1초 초과 제외 시 5,406 대 6,736(비 1.25)
- 민감도 2: 읽기 미완료 2시행 제외 시 4,154 대 6,590(비 1.59)
- 제외 기준 공통: 0.8 아래 미달, 구간 광범위
- 결론: 개수 기준 `passed` 12시행 중 10건
- 실패 2시행: `A4` 2번째, `A5` 2번째, `topic_read_complete=false`(감사 도구 토픽 읽기 90초 제한)
- 실패 2시행 값: `lost` `11,514`·`25,993`, 같은 시행 `final_cursor == final_max_seq`
- 실패 2시행 값: `final_lag = 0`, DB 이벤트 `75,000`
- 실패 해석: relay 이벤트 유실 아닌 감사 읽기 완료 전 집계 도구 한계(BEFORE 1건, AFTER 1건)
- 실패 2시행 처리: 처리량 표 포함, 민감도 별도 제외
- 결정(유형 2): 덩어리 전송의 포화 처리량 비해 방향만, 0.8 미만 통계 배제 불가
- 기록: "측정한 12시행에서 0.8 미만 신호 없음"
- 상수: 64KB/128KB 유지
- 미측정: 다른 덩어리 크기 처리량 비용(sweep)
- 미측정 이유: 비 1.00에서 이득 없음, 변동 큰 호스트 sweep 구별력 0
- 대안: 부하 낮은 전용 호스트 BEFORE·AFTER 각 n≥20 교차
- 재검토 조건: 부하 낮은 호스트 AFTER/BEFORE 중앙값 비 < 0.8, 운영 relay 처리량 20% 초과 하락

### G14b: 반복 장애 없음 `control`

- 명령: `RATE=20 CONDITIONS=control RUNS=5`
- 구성: 새 스택 BEFORE jar·AFTER jar 각 5회(시행당 이벤트 2,000, 배출 대기 90초)

| 팔 | 시행 | 누락 | 중복 | 첫 전달 역행 | `passed` | 배출 시간 중앙값(최대) |
| --- | --- | --- | --- | --- | --- | --- |
| BEFORE | 5 | 0 | 0 | 0 | 5/5 | 1.9 (23.7) |
| AFTER | 5 | 0 | 0 | 0 | 5/5 | 1.6 (2.6) |

- 무장애: 두 빌드 모두 누락, 중복, 역행 0, `passed`
- BEFORE 1회 23.7초: 같은 호스트 부하 추정, 시행 순서·load 외 기록 없음, 원인 미주장
- 판정 무관: 해당 배출 시간

### G14c: 운영 기본 batch 100

- 설정: `RELAY_BATCH_SIZE=100`(스택 `relay-env.txt`의 `...RELAY_BATCH_SIZE=100` 확인)
- 나머지: G14와 동일
- AFTER 2시행: 처리량 3,793·2,422 이벤트/s(중앙 3,108)
- AFTER 2시행 값: 중복 200·197, 역행 0, 누락 0, `passed` 2/2
- 비교: batch 500 AFTER 중앙값 4,793/s와 같은 범위
- 한계: n=2, 100 대 500 차이 크기 미주장
- 재검토 조건: 운영 기본 batch 변경·처리량 SLO 결정 시 같은 부하 100/500 각 n≥6 교차

### 되돌리기 드릴(하네스 매개변수)

- 패치: `git diff HEAD -- load-tests/kafka-outage/run-kafka-outage.sh`
- 역방향 적용: 임시 복사본 `git apply --reverse` 결과 `HEAD` 파일과 `cmp` 일치
- 재적용: 현재 파일과 `cmp` 일치(2/2)
- `bash -n`: 통과
- 기본값 동일성: `NETEM_JITTER_MS` 미지정 시 netem 명령 `delay 2000ms 500ms` 전개(문자열 전개 확인)

## 재실행 결과 (2026-11-26)

- 추적: [Issue #707](https://github.com/Neo1228/ATLAS/issues/707)
- 대상: 주장 표 중 근거 로컬 전용 항목
- 커밋 시험: `origin/main` 위 재실행
- 수정 hunk: 하나씩 되돌림·삭제 후 대상 클래스 실행, `git show origin/main:<경로> | cmp` 복원 확인

| 주장 | 다시 실행한 것 | 관측(n) | 판정 |
| --- | --- | --- | --- |
| 커밋 시험 통과 | publisher·consumer 통합 시험(Testcontainers Kafka, PostgreSQL) | 7/7 통과(단위 2, 통합 5) | 재현 |
| 수정의 역행 차단 | #660 `atlas-application/src/main` hunk 4개 파일 되돌림 | publisher 시험 2건 실패, 통합 5건 통과 | 재현 |
| 덩어리 상한·ack 대기 제거 | `chunkBytes + size > CHUNK_BYTES` `false`, `awaitChunk(sends);` 제거 | 같은 2건 실패 | 재현(n=2) |
| 실제 스택 35회·10건 | `run-kafka-outage.sh` compose 스택 각 35회 | 재실행 미실시 | 재현 불가 |
| EXP-091 첫 시행 쏠림 | 초기하 p=0.00825, Fisher p=0.0353 산술 재계산 | 문서와 동일 | 재현(계산만) |
| EXP-091 denominator 260,925 | 원자료 보관본 합계 | 재실행 미실시, 보관본 미발견 | 재현 불가 |

- 커밋 시험 상세: `KafkaReservationEventPublisherTest`, `ReservationEventConsumerKafkaIntegrationTest`, `apache/kafka:3.9.1` + PostgreSQL
- 커밋 시험 값: 실패 0, skipped 0
- 수정 차단 상세: `laterChunksAreSentOnlyAfterEarlierChunksAreAcknowledged`, `aFailedChunkStopsTheBatchBeforeAnyLaterChunkIsSent` 실패
- 수정 차단 한계: 소비자 통합 시험은 생산자 수정 미검증(기준 소비자만)
- 수정 보호 주체: 생산자 단위 시험 2건
- 복원 확인: `cmp` 4개 일치
- 실제 스택 재실행 불가 사유: BEFORE 2/35 비율, 필요 표본 팔당 35회, 호스트 잠금 30분 상한 초과
- 원자료 탐색: `$TMPDIR` `pause20` 검색, EXP-089·EXP-091 요약만 발견
- 확신도: "confirmed(로컬, n 소규모)" 불변
- 문장 수정: 0곳
- 증명 주체 확인: 소비자 통합 시험 아님, 생산자 단위 시험 2건

## 재실행: 실제 publisher 재현기 (EXP-143)

- 추적: [Issue #843](https://github.com/Neo1228/ATLAS/issues/843), 2026-12-01
- 배경: EXP-091 `real` 모드 구동 스크립트 저장소 부재로 "재실행 불가" 기록
- EXP-143: 구동 스크립트 작성, 같은 층 재측정
- 하네스: `load-tests/kafka-outage/real-mode/`(`RealPublisherRepro.java`, `run-real-mode.sh`)
- 재현 대상: 운영 publisher 클래스 호출(`publish(List<ReservationEvent>)`), 클래스 기반 producer 설정
- 재현 대상 세부: 메모리 이벤트 로그, 0.2초 poll, replica 2대
- 재현 대상 세부: lease 30초, 묶음 500
- 재현 대상 세부: 토픽 3 파티션, 복제 1, 초당 20 workflow(v1, 1초 뒤 v2)
- 미재현: PostgreSQL, 앱 JVM, DB cursor·lease 락
- 층 위치: EXP-100 본문 실제 스택(2/35) 아래, EXP-091 `none` 모드(relay 루프 수동 흉내) 위
- before 팔: `d6b4d4ed`(#660) 부모 커밋 두 클래스를 클래스패스 앞 배치
- after 팔: main bootJar 클래스
- 시작 줄 확인: 실제 로드 클래스·producer 설정 출력
- before 설정: `CHUNK_BYTES=false`, `batch.size` 미설정(기본 16KB), `linger.ms=5`
- after 설정: `CHUNK_BYTES=true`, `batch.size=131072`, `linger.ms=1000`

### 재실행 결과 (실제 publisher 클래스 재현기)

- broker: `apache/kafka:3.9.1` 단일 KRaft
- 호스트: load1 3~8(공유 호스트)
- 표본: 시행당 이벤트 2,000
- 시행-단계 정의: 시행 1개가 겪은 장애 1회
- `poll`: relay처럼 현재분(최대 500) 읽어 전송
- `full`: 500건 적립 시만 전송(relay 밀린 상태 묶음)

| 조건 | 팔 | 시행-단계 | 역행 단계 | 역행 키 | 중복 | 누락 | passed |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `pause20`, `poll` | before | 32 | **0** | 0 | 8,530 | 0 | 32/32 |
| `pause20`, `poll` | after | 24 | **0** | 0 | 480 | 0 | 24/24 |
| `pause20`, `full` | before | 16 | 0 | 0 | 4,000 | 0 | 16/16 |
| `kill20` | before | 16 | 0 | 0 | 0 | 0 | 무효 |
| 음성 대조군 v2→v1 주입 | — | 1 | 1 | 5 | 4 | 0 | 5건 검출 |

- `kill20` 상세: `docker kill` 후 20초 `docker start`, 장애 미발생(실패 시도 0, 중복 0)

- pause 스윕(before, `poll`, 조건마다 8 시행-단계)

| pause | 시행-단계 | 역행 | 중복 | 0건 95% 상한 |
| --- | --- | --- | --- | --- |
| 10 s | 8 | 0 | 64 | 37.5% |
| 15 s | 8 | 0 | 64 | 37.5% |
| 18 s | 8 | 0 | 54 | 37.5% |
| 20 s | 8 | 0 | 2,106 | 37.5% |
| 22 s | 8 | 0 | 3,370 | 37.5% |
| 25 s | 8 | 0 | 3,358 | 37.5% |

- 원래 조건 before 32: 역행 0, 95% 상한 3/32 = 9.4%
- 스윕 20초 8단계 합산 before 0/48: 상한 3/48 = 6.25%
- 미재현: 원 캠페인 2/35(5.7%), EXP-091 `real` 모드 11/144(7.6%)
- after 동일 조건 0: before 0으로 대조 미성립
- 검출기: 음성 대조군으로 확인
- after 중복(단계당 20, before 267): 덩어리 전송의 실패 시도 세분화 결과 추정
- 중복 감소 주장: 대조 아님, 수정 효과 미주장
- 10~18초: 실패 시도 거의 0(중복 54~64)
- 20~25초: 실패 증가(중복 2,000~3,400), 순서 역행 0
- 해석: 장애 = 전달 실패·재전송, "부분 만료" 경쟁 미발생
- 음성 대조군: 알려진 역행 5건 중 5건 검출, 위 0은 감사 미검출 아님

### DB claim 지연·고부하 사전 등록 (2026-12-01)

- 배경: 위 실행의 `claim` = 메모리 복사(마이크로초), 호스트 load1 3~8
- 가설: 비재현 원인 = claim 경로·호스트 부하
- 조건: claim 1~5 ms 지연(`u^2` 편향, 중앙값 2 ms, p95 5 ms)
- 조건: CPU 스피너 load1 20~30 상승
- 예상: `before` 팔 첫 전달 역행 1건 이상
- 반증 조건: `before` n=24 시행-단계 역행 0
- 표본: 8 시행 × 3 단계 = 24단계, 0이면 95% 상한 3/24 = 12.5%
- 검정력: 역행 비율 5.7~7.6%에서 1건 이상 확률 82~85%
- 0건 해석: "차이 미검출"·"차이 없음" 구분 불가, 예산 소진 시 0/48(상한 6.25%) 확장
- 판정: `before` ≥ 1이면 `after` 같은 조건 n=24 비교
- 라벨: "DB 지연, 고부하 조건 재현", "원래 20초 조건 재현" 아님 → "원래 조건 재현 아님"
- `before` 0이면 아래 차이 표 두 번째 차이 검사(실패) 기록
- 오염 표시: load1 ≥ 20 규칙상 오염 조건, 모든 행 단계별 load1 병기
- 집계: 원래 조건과 혼합 배제

### client 라이브러리 버전 차이 결과 (2026-12-01)

- 앱 jar `kafka-clients`: 4.2.2
- Gradle 캐시: 4.1.2
- 가설: batch 재배치·epoch 처리 버전 차이
- 실행: 4.1.2 클래스패스 맨 앞, `before` 팔, claim 지연·부하 주입 미적용

| 클라이언트 | 조건 | 시행-단계 | 역행 | 중복 | 누락 |
| --- | --- | ---: | ---: | ---: | ---: |
| `kafka-clients` 4.1.2 | `pause20`, 주입 미적용 | 24 | **0** | 6,316 | 0 |
| `kafka-clients` 4.2.2 (jar 기본) | `pause20`, 주입 미적용 | 32 | **0** | 8,530 | 0 |

- 버전 확인: 시작 줄 `clients=4.1.2`
- 4.1.2: 역행 0, 95% 상한 12.5%
- 결론: 클라이언트 버전 차이 = 비재현 원인 아님
- 합산: 0/56, 버전 상이 조건으로 원래 조건 상한은 4.2.2의 0/32(9.4%)

### DB 지연·고부하 조건 결과 (2026-12-01)

- 대상: 사전 등록 두 번째 차이 검사, `before`(수정 전 클래스)만
- 조건: claim 지연 + CPU 스피너 16개 부하

| 조건 | 시행-단계 | 역행 | 중복 | 누락 | 단계별 load1 | 실패 시도 | `send` 최대 간격 |
| --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| claim 1~5 ms(`u^2`, 중앙값 2 ms) | 24 | **0** | 10,044 | 0 | 38.98, 61.20, 72.00 | 48 | 최대 567 ms, 1 s 이상 0건 |
| claim 5 ms 고정 | 24 | **0** | 9,710 | 0 | 49.78, 71.80, 81.07 | 48 | 최대 1,092 ms, 1 s 이상 5건 |
| 합계 | 48 | **0** (상한 6.25%) | | 0 | | 96 | |

- 반증 조건(24단계 역행 0) 충족
- 가설 판정: "claim 경로·호스트 부하 = 비재현 원인" 지지 미확인
- 라벨: "DB 지연, 고부하 조건 미재현", 원래 20초 조건 재현 아님
- 실패 시도: 두 조건 48건, 10.000~10.032초 종료(모든 batch 동시 만료)
- `send` 간격: 중앙값 0 ms, p95 0 ms
- 1초 이상 간격: 두 번째 조건만 5회, 역행 0
- 해석: 시도 내 v1·v2의 다른 만료 시각 batch 분할 경계 거의 미형성
- 부하 실제: 스피너 16개, load1 39~81(목표 초과)
- 집계: 공유 호스트 오염 조건, 원래 조건 0/32와 혼합 배제
- 남은 차이: PostgreSQL 읽기 트랜잭션·cursor 갱신, 앱 2대 JVM, 스케줄러, 실제 토픽 파티션별 batch 분포

### 실제 2/35·11/144와의 차이

- 차이 1 DB: 실제 relay의 PostgreSQL page 읽기·paging으로 시도 `send` 호출 분산, batch별 만료 시각 어긋남
- 차이 1 재현기: claim = 메모리 복사(마이크로초)
- 차이 1 시험: claim 지연 1~5 ms·5 ms 고정, before 0/48 미재현
- 차이 2 호스트 부하: EXP-091·EXP-100 캠페인 load average 20~30, 이 실행 3~8
- 차이 2 가설: append 지연으로 시도 내 batch 생성 시각 간격 확대, 부분 만료 경쟁 증가
- 차이 2 시험: CPU 스피너 load1 39~81, before 0/48 미재현
- 차이 3 구동 스크립트: EXP-091 `real` 모드 스크립트 저장소 부재
- 차이 3 결과: batch 모양·claim 주기 줄 단위 비교 불가
- 차이 3 한계: 11/144 반박·재현 주장 불가
- 결정: 이 재현기 주장 범위 = "실제 publisher 클래스, 원래 20초 조건 재실행 시 역행 0"
- 원 캠페인 재현 주장: EXP-100 본문(BEFORE 2/35)·EXP-091 `real`(11/144) 유지, 이 실행 대체 배제
- 재검토 조건: load average 20 이상 호스트 재실행
- 재검토 조건: DB page 읽기 지연 흉내 claim 간격 후 before 1건 이상 시 after 같은 조건 비교
- 원자료: 저장소 미보관(실행 출력 로컬, 아래 명령 재생성)

### 재실행 명령 (EXP-143)

```sh
# 클래스패스 준비: :atlas-application:bootJar 한 번(JDK 25 toolchain). before 팔은 #660 부모 커밋 소스를 앞에 놓는다.
ARM=before ROUND=p20a TRIALS=8 PHASES=3 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
ARM=after  ROUND=p20a TRIALS=8 PHASES=3 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# pause 길이 스윕(한 라운드에서 단계마다 다른 길이)
ARM=before ROUND=sweep2 TRIALS=8 PAUSE_SCHEDULE="10,15,18,20,22,25" \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# 500건이 모일 때만 전송하는 묶음 모양
ARM=before ROUND=full20a TRIALS=8 PHASES=2 BATCH_MODE=full \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# 음성 대조군: 브로커에 v2 다음 v1을 5건 직접 주입해 감사가 5건을 세는지 확인
ARM=negctl ROUND=c1 TRIALS=1 PHASES=1 LOAD_SECONDS=10 NEG_KEYS=5 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# DB claim 지연(1~5 ms) + CPU 스피너 16개(오염 조건)
ARM=before ROUND=dbdelay1 TRIALS=8 PHASES=3 CLAIM_LATENCY_MS=1,5 CPU_STRESS=16 SEND_TRACE=1 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# 같은 조건의 고정 5 ms 변이
ARM=before ROUND=dbdelay2 TRIALS=8 PHASES=3 CLAIM_FIXED_MS=5 CPU_STRESS=16 SEND_TRACE=1 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# 다른 kafka-clients(4.1.2)를 클래스패스 앞에 두고 원래 조건
ARM=before ROUND=cl412 TRIALS=8 PHASES=3 KAFKA_CLIENTS_JAR=<kafka-clients-4.1.2.jar 경로> SEND_TRACE=1 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
```

- 도구 캡처: [evidence 브랜치 `pr-660/`](https://github.com/Neo1228/ATLAS/tree/evidence/pr-660)
- 캡처 파일: `pr660-real-publisher.gif`, `steps-before.tsv`, `steps-after.tsv`
- 캡처 파일: `offset-dump.txt`, `dbdelay-summary.txt`(DB 지연, 고부하 조건의 단계별 표·시도 간격)

### 하네스 재실행 검증 (2026-12-02)

- 배경: #843 완료 기준 "원래 20초 조건 결과는 재현/미재현 표기와 무관하게 실행 출력과 일치" 확인
- 범위: 저장소에 커밋된 `load-tests/kafka-outage/real-mode/` 산출물만으로 클린 worktree에서 재실행
- 환경: `origin/main` worktree `test/843-real-mode-repro-verify`, JDK 25 `:atlas-application:bootJar` 1회, Docker 29.5.2(Colima 8 CPU), `apache/kafka:3.9.1` 단일 KRaft
- 조건: 초당 20 workflow(v1, 1초 뒤 v2), 묶음 500, replica 2, 파티션 3, 복제 1, 부하 10초 뒤 `docker pause` 20초
- 호스트 잠금: `measure-lock.sh acquire exp843-real 40`, 실행 중 다른 `atlasexp` 라벨 컨테이너 0개, 종료 뒤 `release`
- 클래스 정체(시작 줄): before `CHUNK_BYTES=false producer={batch.size=null, linger.ms=5}`, after `CHUNK_BYTES=true producer={batch.size=131072, linger.ms=1000}`, `clients=4.2.2`
- 산출물: `run-<arm>.json`(조건, 시작과 종료 load1, 단계별 pause 시각과 길이, 단계별 relay lag 최대, 단계 표, 합계)

| 실행 | 팔 | 시행-단계 | 역행 단계 | 역행 키 | 중복 | 누락 | load1 1분(시작→종료) | 단계별 load1 | 0건 상한 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- | --- | ---: |
| `pause20`(`p20v2`) | before | 24 | 0 | 0 | 9,607 | 0 | 8.4→14.3 | 15.6, 13.0, 14.8 | 12.5% |
| `pause20`(`p20v2`) | after | 24 | 0 | 0 | 3,806 | 0 | 15.3→22.6 | 14.8, 16.6, 21.8 | 12.5% |
| `pause20`(`p20hi`) | before | 24 | 0 | 0 | 7,997 | 0 | 16.7→11.1 | 10.6, 10.1, 9.7 | 12.5% |
| 음성 대조군(`NEG_KEYS=5`) | after | 1 | 1 | 5 | 4 | 0 | 7.7→— | 9.2 | — |

- `p20v2`과 `p20hi`는 같은 조건, 실행 시각과 호스트 부하만 다름
- before 두 실행: 각 0/24, 합계 0/48, 실행당 상한 3/24 = 12.5%
- after 0/24: before가 0이라 수정 효과의 대조 미성립
- 음성 대조군: 알려진 역행 5키를 5/5 검출, 누락 0 → 감사와 토픽 읽기 동작
- 음성 대조군 종료 load1: JSON 이전 실행이라 미기록, 시작 줄 7.71과 단계 줄 9.16만 기록
- relay lag 최대(`max_relay_lag_events`): 20초 단계 before 828~906, after 826~858, 시행 하나가 쌓은 최대 미전송 이벤트 수
- lag 교차 확인: 스윕 10초 418, 15초 638, 18초 744, 20초 816, 22초 894, 25초 1,030, 초당 40 이벤트(v1과 v2)와 pause 길이의 곱과 같은 규모

| pause | 시행-단계 | 역행 | 중복 | load1 1분(단계) |
| --- | ---: | ---: | ---: | --- |
| 10 s | 8 | 0 | 52 | 11.3 |
| 15 s | 8 | 0 | 58 | 9.7 |
| 18 s | 8 | 0 | 58 | 8.7 |
| 20 s | 8 | 0 | 866 | 8.5 |
| 22 s | 8 | 0 | 3,358 | 5.0 |
| 25 s | 8 | 0 | 3,322 | 5.1 |

- 스윕 합계 0/48: 상한 3/48 = 6.25%, load1 5.0~11.3
- pause 타임라인: `pause_ms` 10,328~25,350(설정 10~25초), 20초 단계 20,270~20,923
- 중복 패턴: 10~18초 52~58, 22~25초 3,322~3,358
- 위 표의 이전 스윕(10~18초 54~64, 22초 3,370, 25초 3,358)과 같은 모양
- 20초 중복만 866 대 2,106으로 다름: 두 실행 모두 역행 0, 차이 크기 미주장

- 원 조건 load1 대조: 원 캠페인 `real` 20~30, 이번 before 실행 8~17
- `p20v2` after 3단계 21.8: 수정 후 팔 1단계만 구간에 닿음, before 팔은 구간 미달
- 공유 호스트 load1이 실행 중 5~22로 변해 before 팔로 20~30을 유지한 실행 0건
- 판정: 하네스 재실행 ✓, 원 조건 수치 재현 ✗(before 0/24, 스윕 0/48, load1 구간 미달)
- 새 위반률 주장 없음: 정본은 운영 클래스 11/144, 실제 스택 2/35 유지
- 별도 조건: EXP-100의 claim 지연·고부하 0/48(오염 조건), EXP-091 `none` 모드 0/108(load1 20~36)은 이 표와 합산 제외
- 차이 원인: 위 "실제 2/35·11/144와의 차이" 1~4 유지, 이번 실행은 여기에 before 팔 load1 8~17, n=24와 48(원 캠페인 144), DB와 앱 JVM 부재 추가
- GUI: 이 하네스는 broker와 consumer 콘솔 UI 미기동. 토픽과 오프셋은 감사 consumer와 `steps-<arm>.tsv`로 교차 확인, GUI 캡처 0건
- 원자료: 저장소 미보관, 아래 명령으로 재생성

#### 재실행 검증 명령 (2026-12-02)

```sh
# JDK 25, 클린 worktree. jar는 한 번만 빌드한다.
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock
./gradlew :atlas-application:bootJar -x test --console=plain -q
bash .omp/scripts/measure-lock.sh acquire exp843-real 40

ARM=before ROUND=p20v2 TRIALS=8 PHASES=3 load-tests/kafka-outage/real-mode/run-real-mode.sh
ARM=after  ROUND=p20v2 TRIALS=8 PHASES=3 load-tests/kafka-outage/real-mode/run-real-mode.sh
ARM=before ROUND=p20hi TRIALS=8 PHASES=3 load-tests/kafka-outage/real-mode/run-real-mode.sh
ARM=before ROUND=sweepv TRIALS=8 PAUSE_SCHEDULE="10,15,18,20,22,25" \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
ARM=negctl ROUND=c1 TRIALS=1 PHASES=1 LOAD_SECONDS=10 NEG_KEYS=5 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh

bash .omp/scripts/measure-lock.sh release exp843-real
```

- 확인 절: 시작 줄 `publisher=` 값의 팔 일치 여부, `run-<arm>.json`의 `totals.steps`와 표 시행-단계의 일치 여부
