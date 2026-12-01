# pr-660: 실제 publisher 클래스 재현기 캡처 (EXP-143, Issue #843)

[EXP-100](../../docs/03-experiments/EXP-100-kafka-first-delivery-fix-real-stack.md)의 "재실행: 실제 publisher 클래스 재현기" 절과
[Issue #843](https://github.com/Neo1228/ATLAS/issues/843)의 도구 캡처다.

| 파일 | 내용 |
| --- | --- |
| `pr660-real-publisher.gif` | `load-tests/kafka-outage/real-mode/run-real-mode.sh`로 before 팔 pause 20초 시행 2개를 실제로 돌린 화면과 `steps-before.tsv` 출력 |
| `steps-before.tsv` | before 팔 전체 시행-단계(원래 조건 32, 스윕 48, full 16, kill 16). 열: round, trial, phase, condition, violations, duplicates, lost, events, passed |
| `steps-after.tsv` | after 팔 pause 20초 24 시행-단계 |
| `offset-dump.txt` | 음성 대조군(주입한 역행 5건 검출)과 조건별 역행/중복 요약 |

명령과 조건은 EXP-100 해당 절의 "재실행 명령"에 있다. 원자료는 저장소 밖에 두었다(원칙: `.omp/rules/experiment-artifacts.md`).
