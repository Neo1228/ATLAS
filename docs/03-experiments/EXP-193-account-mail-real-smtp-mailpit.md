# EXP-193: 계정 인증·재설정 메일의 실제 SMTP 발송 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 상태: ✓ 완료
- 날짜: 2026-12-14
- 관련:
  - [Issue #1271](https://github.com/Neo1228/ATLAS/issues/1271)
  - [ADR-0027](../02-decisions/adr/ADR-0027-account-jwt-authentication.md), [ADR-0102](../02-decisions/adr/ADR-0102-account-notification-outbox-and-audit-stream.md)
  - [EXP-101](EXP-101-account-authentication-promise-matrix.md) H9, D-084

**결론: 로컬 Mailpit(실제 SMTP 수신 서버)로 가입 인증 메일 1통과 비밀번호 재설정 메일 1통이 모두 도착했고, 인증 token으로 `verify-email`(204) 뒤 로그인이 401에서 200으로 바뀌었다. D-084의 "SMTP 연동 검증 0건"이 해소된다.**

## 트래픽 가정

- 기능 검증 1회 실행이라 부하 측정 아님: rate `-`, VU `-`
- 요청 수: 가입 1, 로그인 2, 이메일 인증 1, 재설정 요청 1(총 5건)

## 질문

- 메일 발송이 mock이 아니라 실제 SMTP 프로토콜로 전달되는가
- 받은 token으로 인증이 완료되고 login 허용 상태가 바뀌는가

## 가설

- H1: 가입 직후 인증 메일이 Mailpit에 10초 안에 도착하고 수신자·발신자가 설정값과 일치
- H2: 도착한 token으로 `POST /api/auth/verify-email`이 204를 반환하고 그 전에는 로그인 401, 후에는 200
- H3: 재설정 요청이 200을 반환하고 두 번째 메일이 도착

## 조건

- 앱: `atlas-application.jar`(bootJar, JDK 25), 로컬 프로세스 1개, 알림 outbox 기본 경로
- DB: PostgreSQL 18.6(Docker, 포트 55432)
- SMTP: Mailpit v1.34.0(Docker, SMTP 51025, 웹 58025), `SPRING_MAIL_HOST=127.0.0.1`, `SPRING_MAIL_PORT=51025`, `ATLAS_ACCOUNT_MAIL_FROM=atlas@example.test`
- 호스트 load average 4.78(실행 직전), 측정 목적 부하 실험 아님

## 결과

| 단계 | 결과 |
|---|---|
| 가입 `POST /api/auth/signup` | 202 |
| 인증 전 로그인 | 401 |
| 인증 메일 도착 | 1초 안에 1통, 발신 `atlas@example.test`, 수신 `smtp-check@example.test`, 제목 `Verify your ATLAS account` |
| `POST /api/auth/verify-email` | 204(token 64자) |
| 인증 후 로그인 | 200, access token 발급 |
| `POST /api/auth/password-reset/request` | 200, 재설정 메일 1통 도착(제목 `Reset your ATLAS password`) |

## GUI

![Mailpit 수신함](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1272/mailpit-1272.png)

Mailpit 웹 화면(`capture-url.sh`, 1600×700). 수신함에 메일 2통. 화면의 token은 폐기한 일회용 로컬 DB의 값

## 해석

- H1, H2, H3 모두 충족. 알림 outbox 기본 경로가 SMTP 수신 서버까지 메일을 전달
- EXP-101 H9의 외부 차단(`127.0.0.1:25` 연결 거부)은 SMTP 서버 부재가 원인이었고 서버를 띄우면 해소

## 한계

- 외부 메일 공급자(실제 도메인, SPF·DKIM), 스팸 분류, 지연 평준화는 검증 0건
- 단일 실행이며 메일 지연은 1초 단위 폴링 관측(1초 안)
- SMTP 장애 때 동작은 [EXP-113](EXP-113-account-notification-delivery-and-audit-stream.md)과 [EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md) 범위

## 검증

- 실행 스크립트는 저장소에 넣지 않고 결과 표만 기록(재현: 위 조건으로 앱과 Mailpit 기동 후 표의 API를 순서대로 호출)
