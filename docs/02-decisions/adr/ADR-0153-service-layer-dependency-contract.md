# ADR-0153: Service 계층 의존 계약

- 상태: Accepted
- 날짜: 2026-12-08
- 관련 결정: [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md), [ADR-0152](ADR-0152-layered-provider-and-service-naming.md)
- 추적: [Issue #1127](https://github.com/Neo1228/ATLAS/issues/1127)

## 문제

| 문제 | 영향 |
|---|---|
| controller의 repository 직접 의존 | HTTP 계층이 SQL·영속 구현에 결합 |
| service interface의 repository 의존 | 계약이 구현 세부를 노출 |
| repository의 controller 의존 | 순환 의존 위험 |
| repository의 service impl 의존 | 구현 결합 |
| application service의 도메인 repository 의존 | 모듈 경계 우회 |
| provider의 application service impl 의존 | adapter 계층 역전 |

## 결정

| 계층 | 허용 의존 | 금지 의존 |
|---|---|---|
| Controller | service interface, dto, exception | repository, persistence, service.impl |
| Service interface | dto, model, exception | repository, persistence, service.impl, controller |
| Service implementation | service interface, repository interface, dto, model | controller, provider 구현 |
| Repository | model, persistence projection, service store interface | controller, service impl |
| Provider | domain port, dto, framework client | application service impl |
| Application service | domain service interface, application dto, provider interface | domain repository |

## 명명 계약

| 대상 | 규칙 |
|---|---|
| service 계약 | 역할 이름, `*Service` 허용 |
| service 구현 | 계약 이름 + `Impl` |
| repository | `*Repository` |
| controller | `*Controller` |
| provider | 기술 또는 역할 이름 |
| transaction | service implementation method |

## Service interface

| 허용 | 설명 |
|---|---|
| dto.request | 입력 계약 |
| dto.response | 출력 계약 |
| model | 상태, 값 타입 |
| exception | 계약 오류 |
| 다른 service interface | 상위 orchestration 계약 |

| 금지 | 이유 |
|---|---|
| repository | 구현 세부 노출 |
| persistence | DB row 노출 |
| service.impl | 구현 결합 |
| controller | 역방향 의존 |

## Service implementation

| 허용 | 설명 |
|---|---|
| 자기 service interface | 계약 구현 |
| repository interface | 영속화 |
| domain service interface | 다른 domain 호출 |
| transaction annotation | transaction 경계 |
| provider interface | 외부 시스템 |

| 금지 | 이유 |
|---|---|
| controller | 역방향 의존 |
| application service | 계층 역전 |
| provider concrete | 교체 불가 |

## Controller

| 허용 | 설명 |
|---|---|
| service interface | use case 호출 |
| request dto | binding |
| response dto | mapping |
| validation annotation | 입력 검증 |

| 금지 | 이유 |
|---|---|
| repository | SQL 결합 |
| persistence | row 결합 |
| service.impl | 구현 결합 |
| transaction annotation | service 경계 침범 |

## Repository

| 허용 | 설명 |
|---|---|
| model | 상태·값 |
| projection | DB row |
| store interface | 계약 구현 |
| SQL | persistence |

| 금지 | 이유 |
|---|---|
| controller | 역방향 의존 |
| service impl | 구현 결합 |
| transaction propagation 재정의 | 경계 혼란 |
| business validation | 계층 침범 |

## Application

| 허용 | 설명 |
|---|---|
| domain service interface | use case |
| application dto | HTTP |
| provider interface | 외부 adapter |
| scheduler | worker |

| 금지 | 이유 |
|---|---|
| domain repository | 모듈 경계 우회 |
| domain persistence | 내부 노출 |
| service impl | 구현 결합 |
| provider concrete | 교체 불가 |

## Provider

| 허용 | 설명 |
|---|---|
| domain port | 계약 구현 |
| external client | 기술 adapter |
| dto | 계약 값 |

| 금지 | 이유 |
|---|---|
| application service impl | 역방향 의존 |
| controller | HTTP 결합 |
| repository | 업무 영속화 |

## 예외

| 예외 | 조건 |
|---|---|
| Repository가 store interface 구현 | service package의 계약 interface |
| Application이 application repository 사용 | application 소유 projection |
| Application service concrete | application orchestration |
| 내부 policy record | public value type, no behavior dependency |
| Config가 구현 class 조립 | Spring wiring |

## Test matrix

| test | 대상 |
|---|---|
| ServiceLayerBoundaryTest | controller 의존 |
| ServiceLayerBoundaryTest | service interface 의존 |
| ServiceLayerBoundaryTest | repository 의존 |
| ServiceLayerBoundaryTest | provider 의존 |
| ServiceLayerBoundaryTest | application repository 의존 |
| ServiceLayerBoundaryTest | transaction 의존 |
| ModuleBoundaryTest | module 의존 |
| ProviderLayerContractTest | provider 위치 |
| layout-audit | naming |

## 검증 명령

| 명령 | 목적 |
|---|---|
| `./gradlew :atlas-application:test --tests '*ServiceLayerBoundaryTest'` | 계층 계약 |
| `./gradlew :atlas-application:test --tests '*ModuleBoundaryTest'` | 모듈 경계 |
| `./gradlew :atlas-application:test --tests '*ProviderLayerContractTest'` | provider |
| `python3 .omp/scripts/layout-audit.py HEAD --repo .` | naming |
| `./gradlew clean check` | 전체 |

## Rollback

| 조건 | 조치 |
|---|---|
| 계약 위반 | 이전 import 복원 |
| repository contract | interface 위치 재검토 |
| false positive | predicate 예외 추가 |
| module cycle | service interface로 우회 |
| test flake | rule scope 축소 |

## 비목표

- 새로운 DI framework
- port/adapter 계층 추가
- 모든 class의 interface 분리
- repository abstraction 교체
- controller DTO 통합
- module 분리
- 성능 개선 주장
- API 변경

## 결과

- 계층 의존이 test로 고정
- controller와 repository 결합 방지
- service interface와 impl 경계 유지
- application의 domain repository 접근 방지
- provider와 application 구현 결합 방지

## 의존 matrix

| 호출자 | service interface | service impl | repository | controller | provider |
|---|---|---|---|---|---|
| controller | 허용 | 금지 | 금지 | 금지 | 금지 |
| service interface | 허용 | 금지 | 금지 | 금지 | 금지 |
| service impl | 허용 | 내부 helper 허용 | 허용 | 금지 | interface만 |
| repository | store interface 허용 | 금지 | 허용 | 금지 | 금지 |
| provider | domain port 허용 | 금지 | 금지 | 금지 | 허용 |
| application service | 허용 | 금지 | domain 금지 | 금지 | interface만 |

## 검증 detail

| 대상 | 검사 |
|---|---|
| Controller → Repository | import·type 의존 0건 |
| Controller → service.impl | import·type 의존 0건 |
| Service interface → Repository | import·type 의존 0건 |
| Service interface → service.impl | import·type 의존 0건 |
| Repository → Controller | import·type 의존 0건 |
| Repository → service.impl | import·type 의존 0건 |
| Provider → Repository | import·type 의존 0건 |
| Provider → service.impl | import·type 의존 0건 |
| Application service → domain repository | import·type 의존 0건 |
| Application service → provider concrete | import·type 의존 0건 |
| Controller transaction | annotation 0건 |
| Domain service interface → application | import·type 의존 0건 |

## 운영

| 항목 | 기준 |
|---|---|
| 신규 controller | service interface만 주입 |
| 신규 service | interface와 impl 분리 |
| 신규 repository | store interface 구현 |
| 신규 provider | domain port 구현 |
| 신규 application service | domain repository 직접 접근 0건 |
| transaction | service impl method |
| DTO | controller binding |
| exception | service contract |
| metric | provider adapter |
| test | boundary test |

## 예외 승인

| 예외 | 승인 조건 |
|---|---|
| application repository | application 소유 projection |
| internal helper | 같은 service.impl package |
| policy record | public value type |
| config class | Spring assembly |
| provider concrete | application wiring only |
| repository store interface | domain contract |
| test fixture | test source set |
| migration class | schema 관리 |
| worker | application scheduler |
| metric adapter | application monitoring |

## 후속

| 후속 | 목적 |
|---|---|
| CI boundary test | 계약 회귀 방지 |
| module graph | 순환 의존 감시 |
| naming audit | Interface·Impl 일관성 |
| package audit | provider 위치 |
| transaction audit | 경계 확인 |
| dependency report | import 변화 |
| review checklist | PR 확인 |
| ADR link | 설계 근거 |
| rollback guide | 장애 복구 |
| test ownership | 실패 원인 추적 |

## 한계

| 한계 | 내용 |
|---|---|
| static test | runtime DI graph 전체 검증 0건 |
| reflection | framework proxy 제외 |
| dynamic proxy | @Transactional proxy 제외 |
| generated code | build generated class 제외 |
| module boundary | Gradle dependency graph 별도 |
| performance | 계층 test 성능 주장 0건 |
| external client | provider network mock |
| DB | integration test 별도 |
| security | authorization 별도 |
| deployment | runtime topology 별도 |

## Checklist

| 번호 | 항목 |
|---|---|
| 1 | controller dependency |
| 2 | service interface dependency |
| 3 | service impl dependency |
| 4 | repository dependency |
| 5 | provider dependency |
| 6 | application dependency |
| 7 | transaction annotation |
| 8 | DTO placement |
| 9 | exception placement |
| 10 | model placement |
| 11 | persistence placement |
| 12 | provider package |
| 13 | interface naming |
| 14 | impl naming |
| 15 | repository naming |
| 16 | controller naming |
| 17 | worker placement |
| 18 | scheduler placement |
| 19 | module boundary |
| 20 | test placement |
| 21 | fixture placement |
| 22 | migration placement |
| 23 | config placement |
| 24 | security placement |
| 25 | exception mapping |
| 26 | response mapping |
| 27 | request validation |
| 28 | idempotency |
| 29 | transaction boundary |
| 30 | rollback |
| 31 | retry |
| 32 | lock |
| 33 | metric |
| 34 | log |
| 35 | audit |
| 36 | flag |
| 37 | provider timeout |
| 38 | provider circuit |
| 39 | provider retry |
| 40 | provider evidence |
| 41 | application adapter |
| 42 | application scheduler |
| 43 | application worker |
| 44 | application repository |
| 45 | application projection |
| 46 | domain service |
| 47 | domain repository |
| 48 | domain store |
| 49 | domain model |
| 50 | domain exception |
| 51 | boundary test |
| 52 | module test |
| 53 | layout audit |
| 54 | checkstyle |
| 55 | markdown lint |
| 56 | diff review |
| 57 | PR body |
| 58 | issue link |
| 59 | ADR link |
| 60 | rollback note |
| 61 | risk note |
| 62 | follow-up |
| 63 | review owner |
| 64 | CI status |
| 65 | merge order |
| 66 | branch cleanup |
| 67 | worktree cleanup |
| 78 | metric name |
| 68 | artifact cleanup |
| 69 | evidence path |
| 70 | deployment note |
| 71 | flag default |
| 72 | security note |
| 73 | performance note |
| 74 | capacity note |
| 75 | limitation |
| 76 | final verification |
