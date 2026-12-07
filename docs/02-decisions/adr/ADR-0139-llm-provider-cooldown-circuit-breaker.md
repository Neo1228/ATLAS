# ADR-0139: LLM provider cooldown circuit

- 상태: 채택
- 날짜: 2026-12-07
- 관련:
  - [ADR-0138](ADR-0138-multi-provider-llm-failover.md)
  - [#1102](https://github.com/Neo1228/ATLAS/issues/1102)

## 맥락

다중 공급자 failover는 매 요청마다 설정 순서대로 공급자를 호출한다. 공급자 하나가 장기간 5xx나 timeout을 내면 요청마다 죽은 공급자를 먼저 호출하고, 성공한 fallback보다 앞에서 지연과 비용을 만든다. 인증 오류는 공급자 장애가 아니므로 circuit 대상이 아니다.

## 결정

- 공급자별 연속 실패 횟수 집계
- `UNAVAILABLE`·`TIMEOUT`만 실패 집계
- 임계(`failure-threshold`, 기본 3) 도달 시 `cooldown`(기본 30초) 동안 공급자 skip
- cooldown 만료 뒤 probe 1회
  - 성공: circuit close, 실패 횟수 0
  - 실패: cooldown 재시작
- `INVALID_RESPONSE`(401·403 포함)는 공급자가 응답한 것이므로 circuit close, probe 해제
- 모든 공급자 cooldown: `UNAVAILABLE` 실패
- 설정: `atlas.llm.circuit-breaker.enabled`, `failure-threshold`, `cooldown`
- metric outcome에 `circuit_open` 추가, 기존 `atlas.llm.provider.*` tag 유지

## 결과

- 장기 장애 공급자 skip: 성공 fallback 지연 감소
- 공급자 회복: probe 1회로 복귀
- 인증 오류: circuit 미개방, key 오류의 공급자 장애 오인 0
- 기본값 `enabled=true`; 단일 공급자도 3회 실패 뒤 cooldown 동안 빠른 실패
- circuit 상태: 공급자 수만큼 메모리 보관, 인스턴스별이며 공유 0

## 대안

- 매 요청 재시도: 장기 장애에서 지연·비용 증가
- 인증 오류까지 circuit 실패: key 오류가 회복 뒤에도 cooldown 연장, 오진
- 프로세스 밖 공유 circuit: Redis 등 새 인프라 필요, 이 기능 범위 외
