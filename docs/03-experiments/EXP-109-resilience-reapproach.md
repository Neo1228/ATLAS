# EXP-109: 회로 차단·timeout·적응형 동시 한도 재판단

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `location 20/s`, VU `VU 미해당: 1,498 Sandbox calls`, S/P `-`

- 상태: ✓ 완료(실제 Sandbox 지연 1,498호출; 용량 제한 가짜 서버; 단일 호스트; 칸당 n=2~3)
- 가설·반증 조건: 첫 측정 실행 전 커밋 고정
- 보강 두 건: 해당 칸 측정 전 커밋
- 범위 제외 칸: `한계`에 이유 병기
- 날짜: 2026-11-26
- 관련: [#706](https://github.com/Neo1228/ATLAS/issues/706), [EXP-108](EXP-108-dependency-slowness-thread-saturation.md), [ADR-0098](../02-decisions/adr/ADR-0098-paypal-call-bulkhead-opt-in.md)
- 참고: [ADR-0055](../02-decisions/adr/ADR-0055-extreme-load-boundaries-and-infra-gates.md), [EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md), [ADR-0084](../02-decisions/adr/ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | location 20/s |
| VU/thread | VU 미해당: 1,498 Sandbox calls |
| duration | - |
| dataset | 1,498 Sandbox calls |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | No load run; real Sandbox calls only |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제

- 선행: EXP-108의 옵트인 동시 상한(`PayPalCallBulkhead`) 결정
- 확인 대상 (a): 문턱 근거 = 용량 제한 없는 가짜 서버, 인위적 지연
- 확인 대상 (a'): 실제 Sandbox 지연 분포, 평상시 동시 호출 수
- 확인 대상 (b): breaker 진동 재현 0건
- 확인 대상 (c): 구매자 결제 경로 부하 미경유
- 확인 대상 (d): 위치 서비스 20/s(이 실험 3c에서 측정)
- 확인 대상 (e): read timeout 단축(이 실험 A2에서 측정)
- 이 실험: 외부 사례 열람, 실제 지연 분포 기반 가짜 서버 정합, 보호 6종 비교, 최소 설계 선택

## 외부 사례 조사 (측정 전)

- 범위: 중국, 인도, 글로벌 3갈래, 페이지 직접 열람과 문장 추출
- 검증 수준 `직접 열람`: 본문 열람
- 검증 수준 `프록시 열람(직접 403, 프록시 경유)`: `fetch-doc.py` 프록시 열람
- 검증 수준 `부분 열람`: 부분 열람
- 검증 수준 `검색 스니펫만`: 본문 미열람, 인용 0건
- 검증 수준 `차단(403)`: 미열람
- 열지 않은 출처: 인용 0건
- NPCI 회람 PDF: npci.org.in 직접 403, 같은 URL 프록시(HTTP 200) 열람
- 사본 경로: NPCI 원문, npci.org.in 직접 수신 0건

| # | 지역 | 출처 | 검증 수준 | URL |
|---|---|---|---|---|
| R1 | 중국 | Sentinel wiki 熔断降级 (circuit breaking, zh) | 직접 열람 | <https://raw.githubusercontent.com/wiki/alibaba/Sentinel/%E7%86%94%E6%96%AD%E9%99%8D%E7%BA%A7.md> |
| R2 | 중국 | Sentinel official site 'Circuit breaking' (en) | 직접 열람 | <https://sentinelguard.io/en-us/docs/circuit-breaking.html> |
| R3 | 중국 | Sentinel AbstractCircuitBreaker.java (half-open) | 직접 열람 | <https://raw.githubusercontent.com/alibaba/Sentinel/master/sentinel-core/src/main/java/com/alibaba/csp/sentinel/slots/block/degrade/circuitbreaker/AbstractCircuitBreaker.java> |
| R4 | 중국 | Sentinel wiki 流量控制 (flow control, zh) | 직접 열람 | <https://raw.githubusercontent.com/wiki/alibaba/Sentinel/%E6%B5%81%E9%87%8F%E6%8E%A7%E5%88%B6.md> |
| R5 | 중국 | Sentinel wiki 系统自适应限流 (system adaptive, zh) | 직접 열람 | <https://raw.githubusercontent.com/wiki/alibaba/Sentinel/%E7%B3%BB%E7%BB%9F%E8%87%AA%E9%80%82%E5%BA%94%E9%99%90%E6%B5%81.md> |
| R6 | 중국 | Dubbo 为服务调用指定 timeout (zh) | 직접 열람 | <https://cn.dubbo.apache.org/zh-cn/overview/mannual/java-sdk/tasks/framework/timeout/> |
| R7 | 중국 | Dubbo 集群容错 (retries / failfast, zh) | 직접 열람 | <https://cn.dubbo.apache.org/zh-cn/overview/mannual/java-sdk/tasks/framework/fault-tolerent-strategy/> |
| R8 | 중국 | Dubbo 内置并发控制 (executes / actives, zh) | 직접 열람 | <https://cn.dubbo.apache.org/zh-cn/overview/mannual/java-sdk/tasks/rate-limit/concurrency-control/> |
| R9 | 중국 | Dubbo 自适应限流 (adaptive concurrency, zh) | 직접 열람 | <https://cn.dubbo.apache.org/zh-cn/overview/mannual/java-sdk/tasks/rate-limit/adaptive-concurrency-control/> |
| R10 | 중국 | Dubbo 动态调整超时 (Dubbo-Admin rule) | 직접 열람 | <https://cn.dubbo.apache.org/zh-cn/overview/mannual/java-sdk/tasks/traffic-management/timeout/> |
| R11 | 중국 | Netflix/Hystrix README 'Hystrix Status' | 직접 열람 | <https://raw.githubusercontent.com/Netflix/Hystrix/master/README.md> |
| R12 | 중국 | 美团点评智能支付核心交易系统的可用性实践 | 직접 열람 | <https://tech.meituan.com/2018/04/19/trade-high-availability-in-action.html> |
| R13 | 중국 | 阿里云 AHAS 配置熔断规则 (circuit breaking) | 직접 열람 | <https://help.aliyun.com/zh/ahas/user-guide/configure-circuit-breaking-rules> |
| R14 | 중국 | 阿里云 AHAS 应用防护规则选型 | 직접 열람 | <https://help.aliyun.com/zh/ahas/user-guide/scenarios-of-application-protection-rules> |
| R15 | 중국 | 蚂蚁 SOFARPC 自动故障剔除 (single-node) | 직접 열람 | <https://www.sofastack.tech/projects/sofa-rpc/fault-tolerance> |
| R16 | 중국 | 蚂蚁 技术风口上的限流 (Ant Mesh adaptive) | 직접 열람 | <https://www.sofastack.tech/blog/restricted-flow-on-the-technology-windfall> |
| R17 | 중국 | 京东云 稳定性建设之弹性设计 | 직접 열람 | <https://developer.jdcloud.com/article/3308> |
| R18 | 중국 | 微信支付 V2 查询订单 (orderquery) | 직접 열람 | <https://pay.weixin.qq.com/doc/v2/merchant/4011941128> |
| R19 | 중국 | 微信支付 V2 统一下单 (error handling) | 직접 열람 | <https://pay.weixin.qq.com/doc/v2/merchant/4011935214> |
| R20 | 중국 | 微信支付 V2 付款码支付 (micropay) | 직접 열람 | <https://pay.weixin.qq.com/doc/v2/partner/4011941293> |
| R21 | 중국 | 微信支付 付款码支付 常见问题 | 직접 열람 | <https://pay.weixin.qq.com/doc/global/v3/zh/4012355014> |
| R22 | 중국 | 微信支付 APIv3 开发指引 支付下单 | 직접 열람 | <https://pay.weixin.qq.com/doc/v3/partner/4012088031> |
| R23 | 중국 | 支付宝 当面付接入注意事项 | 직접 열람 | <https://opendocs.alipay.com/open/194/105322> |
| R24 | 중국 | 支付宝 alipay.trade.pay 接口文档 | 직접 열람 | <https://opendocs.alipay.com/open/02ekfp> |
| R25 | 중국 | 支付宝 轮询机制 소개 (search snippets only) | 검색 스니펫만 | <https://opendocs.alipay.com/support/01rfnt> |
| R26 | 인도 | NPCI UPI Consolidated Circular v1.0, 18 Sep 2026 | 프록시 열람(직접 403, 프록시 경유) | <https://www.npci.org.in/uploads/UPI_Consolidated_Circular_0641e910f7.pdf> |
| R27 | 인도 | DD News: NPCI check transaction API limit (29/04/25) | 직접 열람 | <https://ddnews.gov.in/en/npci-directs-banks-to-limit-check-transaction-api-usage-to-avoid-upi-outage/> |
| R28 | 인도 | NPCI UPI Procedural Guidelines (mirror, yashada.org) | 직접 열람 | <https://yashada.org/yashada_2019/pdfs/e_library_cit/edpri_UPI_Procedural_Guidelines.pdf> |
| R29 | 인도 | NPCI OC-128A (deemed-debit codes), 3 Jul 2026 | 차단(403) | <https://www.npci.org.in/uploads/UPI_OC_128_A_Addendum_to_OC_128_Extension_of_additional_response_codes_under_Deemed_Debit_for_mandate_execution_3b1e59eab2.pdf> |
| R30 | 인도 | NPCI NETC OC-007 Transaction Re-initiation | 차단(403) | <https://www.npci.org.in/uploads/NETC_OC_007_Guidelines_for_Transaction_Re_initiation_b00d25cbf5.pdf> |
| R31 | 인도 | Slicker: UPI error BT (secondary) | 직접 열람 | <https://www.slickerhq.com/payment-failed/upi/bt> |
| R32 | 인도 | zyroai: UPI error codes list (secondary) | 부분 열람 | <https://zyroai.com/upi-error-codes> |
| R33 | 인도 | RBI DPSS.CO.PD No.629/02.01.014, 20 Sep 2019 | 직접 열람 | <https://littdb.sfo2.cdn.digitaloceanspaces.com/litt/IN/RBI/notifications/RBI_11693.html> |
| R34 | 인도 | Hyperswitch Auth-Rate Routing | 직접 열람 | <https://docs.hyperswitch.io/integration-guide/workflows/intelligent-routing/routing-strategies/auth-rate-based-routing> |
| R35 | 인도 | Hyperswitch Volume-Based Routing | 직접 열람 | <https://docs.hyperswitch.io/integration-guide/workflows/intelligent-routing/routing-strategies/volume-based-routing> |
| R36 | 인도 | Juspay Dynamic Routing doc | 직접 열람 | <https://juspay.io/in/docs/resources/docs/dynamic-routing/dynamic-routing> |
| R37 | 인도 | Juspay Order Status API: 'API Latency Guideline' | 직접 열람 | <https://juspay.io/in/docs/ec-api/docs/base-integration/order-status-api> |
| R38 | 인도 | Juspay transaction-status resource | 직접 열람 | <https://juspay.io/in/docs/ec-api/docs/resources/transaction-status> |
| R39 | 인도 | Juspay Outages (description) | 직접 열람 | <https://juspay.io/outages/docs/outages/description> |
| R40 | 인도 | Razorpay docs: Late Payment Authorisations | 직접 열람 | <https://razorpay.com/docs/payments/payments/late-authorisation> |
| R41 | 인도 | Razorpay Learn: Payment Timeout vs Late Authorisation | 직접 열람 | <https://razorpay.com/learn/payment-timeout/> |
| R42 | 인도 | Razorpay Engineering: Detecting downtimes (2021) | 프록시 열람(직접 403, 프록시 경유) | <https://engineering.razorpay.com/detecting-downtimes-to-improve-payments-experience-3bc2814152c> |
| R43 | 인도 | PhonePe Tech Blog: Living on the 'Edge' | 직접 열람 | <https://tech.phonepe.com/living-on-the-edge> |
| R44 | 인도 | Flipkart Tech: Proxies for resilience (Phantom) | 프록시 열람(직접 403, 프록시 경유) | <https://blog.flipkart.tech/proxies-for-resilience-and-fault-tolerance-in-distributed-soa-8a849bcf4873> |
| R45 | 인도 | Dream11 Tech: Break circuits, save Kong (2021) | 직접 열람 | <https://tech.dream11.in/blog/2021-06-21_Break-circuits--save-Kong----3680d88a0639> |
| R46 | 인도 | Lenskart blog: Circuit breakers, the saviour | 프록시 열람(직접 403, 프록시 경유) | <https://blog.lenskart.com/circuit-breakers-the-saviour-at-lenskart-7490bbc1ae3> |
| R47 | 인도 | Pratilipi Tales: Evolution of a Payment Worker Engine | 프록시 열람(직접 403, 프록시 경유) | <https://tales.pratilipi.com/evolution-of-a-payment-worker-engine-solving-for-scale-reliability-and-isolation-4a51fec0381a> |
| R48 | 글로벌 | Amazon Builders' Library: Timeouts, retries, backoff | 직접 열람 | <https://aws.amazon.com/builders-library/timeouts-retries-and-backoff-with-jitter/> |
| R49 | 글로벌 | Amazon Builders' Library: Using load shedding | 직접 열람 | <https://aws.amazon.com/builders-library/using-load-shedding-to-avoid-overload/> |
| R50 | 글로벌 | Amazon Builders' Library: Avoiding fallback | 직접 열람 | <https://aws.amazon.com/builders-library/avoiding-fallback-in-distributed-systems/> |
| R51 | 글로벌 | Amazon Builders' Library: Implementing health checks | 직접 열람 | <https://aws.amazon.com/builders-library/implementing-health-checks/> |
| R52 | 글로벌 | Google SRE book ch.21 Handling Overload | 직접 열람 | <https://sre.google/sre-book/handling-overload/> |
| R53 | 글로벌 | Google SRE book ch.22 Cascading Failures | 직접 열람 | <https://sre.google/sre-book/addressing-cascading-failures/> |
| R54 | 글로벌 | Netflix/concurrency-limits README | 직접 열람 | <https://github.com/Netflix/concurrency-limits> |
| R55 | 글로벌 | Netflix Tech Blog: Performance Under Load | 프록시 열람(직접 403, 프록시 경유) | <https://netflixtechblog.medium.com/performance-under-load-3e6fa9a60581> |
| R56 | 글로벌 | Envoy: Circuit breaking | 직접 열람 | <https://www.envoyproxy.io/docs/envoy/latest/intro/arch_overview/upstream/circuit_breaking> |
| R57 | 글로벌 | Envoy: Outlier detection | 직접 열람 | <https://www.envoyproxy.io/docs/envoy/latest/intro/arch_overview/upstream/outlier> |
| R58 | 글로벌 | Envoy: Adaptive concurrency filter | 직접 열람 | <https://www.envoyproxy.io/docs/envoy/latest/configuration/http/http_filters/adaptive_concurrency_filter> |
| R59 | 글로벌 | Resilience4j CircuitBreaker docs | 직접 열람 | <https://resilience4j.readme.io/docs/circuitbreaker> |
| R60 | 글로벌 | Resilience4j Bulkhead docs | 직접 열람 | <https://resilience4j.readme.io/docs/bulkhead> |
| R61 | 글로벌 | Resilience4j: Comparison to Netflix Hystrix | 직접 열람 | <https://resilience4j.readme.io/docs/comparison-to-netflix-hystrix> |
| R62 | 글로벌 | Zalando Engineering: Thundering herd of breakers (2026-10) | 직접 열람 | <https://engineering.zalando.com/posts/2026/10/thundering-herd-of-circuit-breakers.html> |
| R63 | 글로벌 | Zalando Skipper docs: filters (fadeIn, admissionControl) | 직접 열람 | <https://opensource.zalando.com/skipper/reference/filters/> |
| R64 | 글로벌 | Azure Architecture Center: Circuit Breaker pattern | 직접 열람 | <https://learn.microsoft.com/en-us/azure/architecture/patterns/circuit-breaker> |
| R65 | 글로벌 | Azure Architecture Center: Bulkhead pattern | 직접 열람 | <https://learn.microsoft.com/en-us/azure/architecture/patterns/bulkhead> |
| R66 | 글로벌 | Stripe: Scaling your API with rate limiters | 직접 열람 | <https://stripe.com/blog/rate-limiters> |
| R67 | 글로벌 | Uber: Cinnamon load shedder | 프록시 열람(직접 403, 프록시 경유) | <https://www.uber.com/ug/en/blog/cinnamon-using-century-old-tech-to-build-a-mean-load-shedder> |
| R68 | 글로벌 | gRPC guide: Deadlines | 직접 열람 | <https://grpc.io/docs/guides/deadlines/> |
| R69 | 글로벌 | gRPC guide: Retry | 직접 열람 | <https://grpc.io/docs/guides/retry/> |
| R70 | 글로벌 | gRPC guide: Request hedging | 직접 열람 | <https://grpc.io/docs/guides/request-hedging/> |
| R71 | 글로벌 | Martin Fowler: CircuitBreaker bliki | 직접 열람 | <https://martinfowler.com/bliki/CircuitBreaker.html> |
| R72 | 글로벌 | Nygard, Release It! 2nd ed., publisher excerpt | 직접 열람 | <https://media.pragprog.com/titles/mnee/mnee-antipatterns.pdf> |

- 차단·미열람: NPCI OC-128A(스니펫만, 직접 403), NPCI NETC OC-007(403)
- 미열람: 알리페이 轮询机制 소개(자바스크립트 껍데기, 스니펫만), 京东 InfoQ(85바이트 stub)
- 미열람: Dubbo 적응형 한도 설계(404), Uber 추측 URL(406, 404)
- Netflix 블로그: 직접 URL 403, 프록시 열람
- 지역별 검증 수준 개수: 위 표 `검증 수준` 열 집계

### 핵심 진술 (원문 그대로, 출처는 위 표의 이름)

```text
Amazon Builders' Library, Timeouts, retries, and backoff with jitter:
"we choose an acceptable rate of false timeouts (such as 0.1%). Then, we look at the corresponding latency percentile on the downstream service (p99.9 in this example)."
"This approach doesn't work in cases where clients have substantial network latency, such as over the internet."
"circuit breakers introduce modal behavior into systems that can be difficult to test, and can introduce significant addition time to recovery."

Zalando Engineering, Thundering herd of circuit breakers:
"The circuit breaker in the client stays open for hours, blocking roughly 95% of requests."

Resilience4j CircuitBreaker:
"If only 9 calls have been recorded the CircuitBreaker will not transition to open even if all 9 calls have failed." (minimumNumberOfCalls 10일 때)

Envoy circuit breaking:
"Cluster maximum requests: The maximum number of requests that can be outstanding to all hosts in a cluster at any given time."

Google SRE book, Handling Overload:
"Clients can continue to issue requests to the backend until requests is K times as large as accepts."
"Once that cutoff is reached, the client begins to self-regulate and new requests are rejected locally"

Netflix concurrency-limits README:
"For large and complex distributed systems it's impossible to know all the hard resources."
"Limit = Average RPS * Average Latency"

美团点评 결제 시스템 가용성 글:
"统计这个接口99%的响应时间是多少，设置的超时时间在这个基础上加50%。如果接口依赖第三方，而第三方的波动比较大，也可以按照95%的响应时间。"

Juspay Order Status API 문서:
"The recommended timeouts are based on TP99.9 data, though edge cases (0.01% of requests) may still exceed these limits" (TP99.9 594.42 ms, TP99.99 1431.42 ms)

NPCI UPI 통합 회람(읽기 전용 프록시 경유):
"The PSPs shall request for status only after 60 seconds of the initiation/ authentication of the original transaction."
```

### 조사 결론과 미결 지점

- 정적 호출 측 상한: 업계 기본 수단
- Envoy circuit breaking: 연결, 대기, 동시 요청의 고정 상한
- Resilience4j `SemaphoreBulkhead`: 고정 `maxConcurrentCalls`
- Sentinel 동시성 제어, AHAS 격리 규칙: 느린 제3자 호출에서 업무 스레드 풀 보호
- AHAS breaker 용도: "弱依赖降级"
- PayPal: 결제 경로의 강한 의존성, 대체 응답 0건
- 적응형 한도 근거: Netflix, Envoy, Uber, Hystrix 후속 권고. 공통 주장 "수동 고정 한도는 낡음"
- 변동 큰 제3자 결제 제공자 하나의 적응형 한도 시험: 출처 0건
- 중국 적응형 한도(Sentinel, Dubbo, 蚂蚁 Mesh): 수신측 보호 또는 제공자 다노드 전제
- timeout 근거: 지연 백분위
- 美团(결제): P99 + 50%, 변동 큰 제3자는 P95
- AWS: 허용 거짓 timeout 비율(0.1%)의 백분위(p99.9), 인터넷 지연 큰 호출에는 부적합
- Juspay: 주문 상태 API TP99.9 594 ms에서 1000 ms, TP99.99 1431 ms에서 2000 ms
- 인터넷 너머 제3자 결제 API 단일 값: 출처 0건, 이 실험 3a가 측정
- timeout 성격: 실패가 아니라 모름
- 알리페이: "不能简单的推断为付款失败"
- 위챗페이: SYSTEMERROR 뒤 조회
- Razorpay: timeout 뒤 Failed 처리 결제의 이후 승인(late authorisation), 전체 0.5% 미만
- NPCI 회람: 상태 조회 60초 뒤부터 최대 3회
- DD News(2차 출처): 조회 폭주로 5시간 UPI 장애
- ATLAS 설계 접점: UNKNOWN, 복구 worker 재조회, 멱등 키, 조회 빈도 상한 필수
- 글로벌 출처 중 결제 상태 조회 직접 다룬 글: 0건
- breaker 진동 직접 증거: Zalando 1건
- Zalando 관측: 클라이언트 breaker 수시간 열림, 요청 약 95% 차단
- Zalando 기제: 드문 half-open 시험의 건강 판정, 닫힘, 풀린 트래픽의 timeout, 재개방
- AWS 권고: breaker의 modal behavior, 복구 시간 증가, 로컬 재시도 토큰 버킷
- Sentinel half-open: 시험 호출 1개, 고정 복구 시간, 진동 논의 부재(진동 추론은 조사자 표시)
- 점진 복구 장치: Skipper `fadeIn`, SRE 적응형 throttle, Dubbo 탐색 비율
- 추가 장치: SOFARPC 가중치 복구, Hyperswitch 탐색 비율
- 인도 출처의 breaker 진동 실측: 0건

## 이 실험이 닫으려는 EXP-108의 열린 물음

| # | EXP-108의 열린 물음 | 이 실험의 닫는 방법 | 못 닫는 경우의 처리 |
|---|---|---|---|
| a | 가짜 서버 지연 인위적, 평상시 동시 호출 수 미지 | 3a: n≥200, 시간대 3개 이상, ≤3 req/s. 3b: 표본 지연 추출. 3d: λ × 지연 대조 | 운영 PayPal 측정 불가. not confirmed 기록, 재검토 조건 |
| b | breaker 진동 미재현 | 3b: 고정 worker·대기열 가짜 서버, `cap`(용량 저하)와 `flap`(깜빡임) | 미발생 시 미발생 기록, 반증 조건 표 반영 |
| c | 웹훅 검증 경로만 부하 경유 | 구매자 checkout, payment POST. 실제 앱, PostgreSQL | 같은 `PayPalCallBulkhead.call` 지점 경유, 부하 미경유 기록(실제 경로 아님) |
| d | 위치 서비스 20/s, 결함 미수정 | 3c: 10, 20, 40 호출/s, 읽기 2 s, 제한 가짜 서버. 증거 시에만 구현 | 미정당화 시 수치 재검토 조건 |
| e | read timeout 단축 열린 물음 | A2: 실측 분위 timeout 적용, 정상 UNKNOWN 비율·복구 부하 측정 | - |

## 코드 읽기 결과 (기준 커밋 `63be23da`)

- PayPal HTTP 호출 전부: `PayPalRestClient`의 `PayPalCallBulkhead.call`/`run` 한 지점 경유
- 경유 연산 1: 생성, 조회, authorize, capture
- 경유 연산 2: void, refund, 환불 조회, 웹훅 검증
- 실험 arm 진입점: 위 한 지점, 모든 연산에 동일 보호
- 구매자 요청 스레드의 첫 PayPal 접점: `POST /api/buyers/{ref}/cart/checkout`(PayPal 호출 0건) 뒤 `POST /api/checkouts/{id}/payment`
- 결제 호출 선행: FX 스냅샷 없으면 환율 API(캐시 60 s, 실패 뒤 15 s 억제), 그 뒤 PayPal create order
- 이 실험 환율 공급자: 가짜 서버
- OAuth 토큰: `OAuth2AuthorizedClientManager` 캐시, `PayPalRestClient.api()` 안에서 요청 스레드 호출
- 토큰 요청: 읽기 timeout 범위
- UNKNOWN 복구 worker: `payment_recovery_job` 처리, 같은 `PayPalRestClient` 경유
- worker 호출: 요청 스레드 아님, 어떤 arm도 거절 0건
- 복구 호출: 장애 중 계속 발생, 가짜 서버 부하(`payment_recovery_job` 건수·가짜 서버 호출 수 집계)

## 측정 방법 (사전 등록)

### 3a 실제 Sandbox 지연

- 도구: 로컬 전용 파이썬 클라이언트(저장소 미포함)
- 자격 증명: `.env로컬 산출물`에서 프로세스 안에서만 읽기, 출력·기록 0건
- 연결: 1개 재사용(keep-alive), 호출 간격 최소 1/3 s(≤3 req/s), 순차 실행
- 연산 5종: OAuth 토큰 발급, create order(`intent=AUTHORIZE`, 구매자 미승인), get order
- 연산 5종(계속): 미승인 주문 authorize(422 `ORDER_NOT_APPROVED` 정상), 가짜 서명 웹훅 검증
- 제외 연산: authorize 성공, capture, refund
- 제외 이유: 브라우저 승인 필요(`load-tests/paypal-real-fault` Playwright), 호출 비용
- 표본: 연산당 시간대 4개 × 75 = 300(n ≥ 200, 시간대 ≥ 3)
- 시간대 간격: 약 23분
- 기록 열: 시각; 상태 코드; 지연; 예외; load1
- 보고: p50/p90/p99/p99.9/max(nearest-rank), 5xx, 예외
- 보고(계속): 10 s 초과 건수, 총 호출 수
- 시간대 1(20:38~20:44): 사전 등록 전 열람 1회(create order 11.14 s 1건)
- 3a 성격: 서술 측정, 가설 검정 아님

### 3b 용량 제한 가짜 서버

- 서버: 파이썬 asyncio 1개(저장소 미포함)
- 서버 역할 1: PayPal(토큰, 생성, 조회, 웹훅 검증)
- 서버 역할 2: 환율(`/v1/latest`), 위치 서비스
- PayPal·위치 서버: 고정 worker 수, 유한 대기열
- 서비스 시간: 3a 표본 복원 추출 × ±5% 균등 잡음(모수 적합 대신 경험 분포, 꼬리 모양 가정 0건, 표본 최댓값 너머 꼬리 미모사)
- 대기열 만원: 즉시 503
- 클라이언트 이탈: 대기 요청 폐기(`dead_queue=drop`, 호출 로그 `dropped_dead`)
- 제어: worker 수, 대기열 길이, 지연 배수(`mult`), 오류 비율
- 모드: `ok`, `hang`(연결 수락 후 무응답), `refuse`(수신 소켓 닫기)
- 제어(계속): 위치 서버 고정 서비스 시간
- 앱: bootJar(기준 커밋)에 실험 arm 1클래스 추가 jar(저장소 미포함)
- 칸 자원: 새 JVM(`-Xms1g -Xmx1g`), 새 PostgreSQL 데이터베이스(시드 복사)
- 의존성: 환율, PayPal, 위치 모두 가짜 서버
- 시드: Seller 1, 상품 1, SKU 1, 구매자 180명(이메일 인증 완료)
- 재고: 1,000,000
- 부하 1: 구매자 세션 8/s, 세션마다 다른 구매자, 멱등 키
- 부하 2: `cart PUT`, `checkout POST`, `payment POST`
- 부하(계속): `GET /api/products?limit=20` 20/s, 40 s
- 장애 구간: 5 s 시작, 25 s 종료(20 s)
- 칸 뒤 표집: 20 s 추가(복구 worker 호출, 복구 시간)
- 장애 시나리오 1: `step`(배수 8, 용량 사실상 무제한)
- 장애 시나리오 1(계속): `cap`(worker 16에서 4, 대기열 64, 대기 지연 상승)
- 장애 시나리오 2: `hang`(연결 수락 후 무응답), `flap`(5 s 간격 배수 8과 1 두 번 반복)
- 장애 시나리오 3: `brown`(오류 30% + 배수 3), `refuse`(연결 거부), `none`(장애 없음, 실제 지연 분포)
- 지표 1: Tomcat busy(Micrometer 1 Hz), 카탈로그 저하 비율 D, p95
- D 정의: 지연 1 s 초과 또는 비2xx, 장애 시작 + 3 s~장애 끝
- 지표 2: 결제 POST 결과(`AUTHORIZATION_PENDING` 성공, `UNKNOWN`, 503)
- 지표 2(계속): 가짜 서버 호출 수, 중도 이탈 수, 큐 대기 p95
- 지표 3: arm 상태 전이 로그(진동 횟수)
- 지표 3(계속): arm 카운터(수락/거절/성공/실패/느린 호출)
- 지표 4: doomed thread-seconds(예외 종료 호출 지속 시간 합), `payment_attempt` 상태, `payment_recovery_job` 건수
- 지표 5: 복구 초(장애 끝 뒤 결제 성공 90% 이상 회복)
- 호스트 규약: 측정 칸은 `measure-lock.sh` 보유 구간에만 실행, 칸마다 `status`(load, 다른 라벨 컨테이너) 기록
- 오염 기준: 시작 load1 > 12 또는 다른 스택 겹침, 별도 표시
- 컨테이너: 잠금 보유 구간에만 기동
- 결론 근거: 건수·불변식, 시간 값은 맥락
- 하네스 확인: 측정 전 `A0 step`, `A4 cap`, 위치 칸 smoke 각 1회, 지표 확인
- smoke 값: 표 미포함
- smoke 예외: A0 step 1회(호스트 잠금 미보유, load1 11.8~12.2), 장애 구간 D 0.69
- smoke 예외 관측: 결제 UNKNOWN 다수, 탐지기 반응 확인, 어떤 판정에도 미사용

### Arm 정의 (요청 스레드 호출만, worker 제외, 거절은 전송 전)

| arm | 정의 |
|---|---|
| A0 | 보호 없음, 읽기 timeout 10 s(현재 기본) |
| A1 | 정적 동시 상한(EXP-108 `PayPalCallBulkhead`), 상한 10, 20, 30 |
| A2 | 3a create order p99 올림 정수 초, 최소 3 s, 전 연산 공통 |
| A3 | 최근 완료 10개, 예외·2 s 이상 나쁨, 50% 이상 OPEN, 5 s 거절, 시험 3개 |
| A4 | A3 열림 + 33/67/100 단계, 단계 5 s, 나쁜 완료 3건 시 재개방 |
| A5 | AIMD 초기 20, 최소 2, 최대 40, 나쁨 시 × 0.9, 좋음 시 + 1/한도 |
| A6 | 조합: A1 상한 20 선확인, A4 breaker 적용 |

- A2 T2 = 전체 시간대 create order p99 올림 정수 초, 최소 3 s, 연산별 timeout 미지원이라 단일 값
- A2 비교: 다른 연산 p99보다 작으면 표에 기재
- A3 상세: 최근 완료 10개(COUNT_BASED), 예외 또는 2 s 이상 = 나쁨
- A3 전이: 10개 충족·나쁜 비율 50% 이상 = OPEN, 5 s 전부 거절, 이후 시험 3개, 나쁜 비율 50% 미만 = CLOSED
- A4 상세: 단계마다 최소 5 s, 나쁜 완료 3건 이상 또는 완료 3건 이상·나쁜 비율 50% 이상 = 재개방, 첫 단계 시험 3개
- A5 형태: Netflix `AIMDLimit`
- A5 상세: 나쁜 완료 시 × 0.9(1 s 1회), 좋은 완료·시작 in-flight ≥ 한도/2 시 + 1/한도, 한도 이상 거절
- H2 상세: 예측 8 × 평균 지연 ≈ 11, A1-20 거절 0(3/3), A1-10 거절 ≥ 1(2/3)
- 실험 구현: 한 클래스(`PayPalCallBulkhead`, 시스템 속성 `exp.arm`), 저장소 미포함
- 증거 선택 arm: 계층 규칙에 맞춰 재구현

## 가설과 반증 조건 (측정 실행 전 등록)

- 판정 규칙: 칸마다 n = 3, 비율 판정 3개 중 2개 이상
- 오염 칸: 별도 열 표시, 전체·오염 제외 두 집계
- 장애 구간 D: 장애 시작 + 3 s~장애 끝 카탈로그 저하 비율

| # | 가설 | 반증 조건 | 지표 |
|---|---|---|---|
| H1 | Sandbox 4연산 p99 ≤ 4 s, 10 s 초과 1% 미만 | p99 > 4 s 또는 10 s 초과 3건 이상(n=300) | 3a 백분위, 초과 건수 |
| H2 | in-flight ≈ 8 × 지연 ±25%, 최댓값 < 20 | A0 평균 예측 밖 2회 이상 또는 A1-20 거절 | arm 카운터, 표집기 |
| H3 | A3는 `cap` 20 s에 OPEN ≥ 3회(2/3) | OPEN ≤ 2회 2회 이상 | 상태 전이 로그, 초당 도착 |
| H4 | A4 OPEN ≤ A3, 복구 초 30% 이내 | A4 OPEN 초과 2회 이상 또는 복구 1.3배 초과 2회 이상 | OPEN 전이 수, 복구 초 |
| H5 | A3·A4 첫 열림 7 s 이후, 그 전 busy ≥ 38 | 7 s 이내 2회 이상 또는 첫 10 s busy < 38 | 첫 열림 시각, busy |
| H6 | A1-20 `step`, `cap`, `hang` D < 0.05(각 2/3) | D ≥ 0.20 2회 이상 | D, 가짜 서버 도달 수 |
| H7 | A2가 A0보다 우수: `step` D < 0.05(A0 ≥ 0.20), `none` UNKNOWN 2% 이하 | `none` UNKNOWN 5% 초과 1회 또는 `step` D ≥ 0.20 2회 | UNKNOWN 건수, D |
| H8 | A5 `cap` doomed 스레드 s 30% 이상 감소, D < 0.05, 한도 하강·회복 | 70% 초과 2회 또는 D ≥ 0.05 2회 또는 `none` 거절 | arm 카운터, 한도 로그 |
| H9 | 위치 10·20/s D < 0.05, 40/s D ≥ 0.20 | 20/s D ≥ 0.20 2회 또는 40/s D < 0.20 2회 | D, busy, 위치 스레드 |
| H10 | 탐지기 유효: `none` A0 D < 0.05, `step` busy ≥ 38 | `none` D ≥ 0.05 1회 | D, busy |

### 사전 등록 원문 (H1~H10)

- H1 등록: create order, get order, 토큰, 웹훅 p99 4 s 이하
- H1 등록(계속): 10 s 초과 1% 미만
- H1 반증: p99 > 4 s 또는 10 s 초과 3건 이상(n=300)
- H2 등록: 8 × 평균 지연 ≈ 11 ±25%, 최댓값 20 미만, 상한 20 거절 0(3/3)
- H2 등록(계속): 상한 10 거절 ≥ 1건(2/3)
- H2 반증: A0 평균 ±25% 밖 2회 이상, A1-20 거절 1회 이상
- H3 등록: `cap` 20 s OPEN ≥ 3회(3회 중 2회)
- H3 반증: OPEN 2회 이하 2회 이상
- H4 등록: A4 OPEN ≤ A3, 복구 초 30% 이내
- H4 반증: OPEN 초과 2회 이상, 복구 1.3배 초과 2회 이상
- H5 등록: 첫 열림 7 s 이후, 그 전 busy 38 이상
- H5 반증: 7 s 이내 2회 이상, 첫 10 s busy 38 미만
- H6 등록: `step`, `cap`, `hang` D 0.05 미만(각 2/3)
- H6 반증: D 0.20 이상 2회 이상
- H7 등록: `step` D 0.05 미만(A0 0.20 이상), `none` UNKNOWN 2% 이하
- H7 반증: `none` UNKNOWN 5% 초과 1회, `step` D 0.20 이상 2회
- H8 등록: doomed 스레드 s 30% 이상 감소, D 0.05 미만
- H8 반증: 70% 초과 2회, D 0.05 이상 2회, `none` 거절
- H9 등록: 위치 10/s, 20/s D 0.05 미만, 40/s D 0.20 이상
- H9 반증: 20/s D 0.20 이상 2회, 40/s D 0.20 미만 2회
- H10 등록: `none` A0 D 0.05 미만, `step` busy 38 이상
- H10 반증: `none` D 0.05 이상 1회

### 사전 등록 원문 (H11~H14)

- H11 등록: 위치 상한 20(`LocationCallBulkhead`)이 40/s에서 카탈로그 보호(D 0.05 미만, 2/3)
- H11 등록(계속): 20/s와 장애 없음(`LOCctlc20`) 거절 0
- H11 반증: 40/s D 0.20 이상 2회, 20/s 거절
- H12 등록: λ = 12/s 상한 20 거절 0, λ = 16/s 상한 20 거절 1건 이상(2/3)
- H12 등록(계속): 상한 30 거절 0(3/3), 16/s 예측 19.9, 12/s 예측 14.9
- H12 반증: 평균 ±25% 밖 2회, 16/s 상한 20 거절 0, 상한 30 거절
- H13 등록: brownout A0 D 0.05 미만(8 × 3.9 ≈ 31 < 40), 보호 arm 이득 0
- H13 반증: A0 D 0.05 이상 2회, 보호 arm 성공 증가
- H14 등록: in-flight 최댓값 10 미만, D 0.05 미만(3/3)
- H14 반증: in-flight 20 이상, D 0.05 이상 1회
- 보강 커밋: 2026-11-26 21:20, 2026-11-26 23:36, 판정 표본 n = 3
- 선행 근거: EXP-108의 `PayPalCallBulkhead`, EXP-108 A4의 3 s 고정, EXP-108 H4a의 busy 38
- ADR-0055: 33/67/100 점진 복구, A4 단계 기준
- NPCI 회람 번호: NPCI/UPI/CC/01, RBI/2019-20/67(TAT harmonisation)

### 사전 등록 수치 조건

- 실험 조건: 상한 후보 10, 20, 30
- 시간대 회차: 1, 2, 3, 4
- 인용 문서 번호: RBI/2019-20/67, DPSS.CO.PD No.629/02.01.014/2019-20
- 인용 문서 번호(계속): NPCI/UPI/CC/01
- 결제 결과 코드: 200, 503, UNKNOWN
- 복구 단계: 33%, 67%, 100%
- 시드: Seller 1, 상품 1
- 시드 SKU: SKU 1(재고 1,000,000)
- 시드 인원: 구매자 180명
- 거절 수(A1-10): 186, 170, 172
- 거절 수(A5): 167, 186, 176
- 최댓값(A0r16): 27, 25, 25
- 분위 기준: P95, P99, P99.9
- 꼬리 시간대: 1, 2
- 확정 시험: n = 1, 결정적 확인
- 상한 10, 20 비교: 평상시 거절 여부
- 상한 20 유지, 상한 30은 16/s 대안
- 상한 20 판정: 3 시나리오 D = 0
- ADR-0055: 진동 경고 근거
- 직접 요청 403, 프록시 200
- worker 16에서 4, 대기열 64
- 복구 단계 100% 유지
- 시간대 6 s window 표집
- 표본 n = 300, 시간대 4
- busy 35, 38 비교
- 거절 186건(A1-10)
- 거절 124건(A1-20)
- 반복 회차: 1, 2, 3
- 시험 n: 1, 3
- 직접 요청 403
- 포화 응답 503
- worker 6, 16 비교

### 사전 등록 보강 (2026-11-26 21:20, A2 측정 전)

- 근거: 3a 시간대 1~2(n = 150/연산) 열람
- create order 지연: 이봉 분포
- 꼬리: 2 s 초과 5건 중 2건이 3, 5, 10 s 초과(11.1 s, 12.5 s)
- 나머지 3건: 2~3 s, 사이 값 0건
- 함의: T2(create order p99 올림)가 시간대 누적 시 10 s 이상 개연성
- 그 경우: A2는 현재 10 s보다 긴 timeout, "백분위 축소 timeout" 불성립
- 처리: 결과 은폐 없이 두 arm 동시 측정
- A2: 위 규칙 그대로(전체 시간대 create order p99 올림, 최소 3 s)
- A2 규칙 10 s 이상: 그 값 사용, "백분위 규칙이 10 s보다 짧은 값 미제시" 기록
- A2b: 읽기 timeout 3 s 고정(비꼬리 최댓값 웹훅 검증 2.90 s 직상 정수 초, EXP-108 A4 동일)
- A2b 성격: 규칙 아닌 선택값, 이름에 표기
- H7 보강: A2b `none` UNKNOWN 비율 = 모델 3 s 초과 비율(create order 1.3%)과 A0 차이 1 %p 이내
- H7 보강 반증: 차이 1 %p 초과 2회 이상이면 3 s는 정상 응답 절단
- A2b `step` D < 0.05(2/3) 예측 근거: λ, h = 8 × 3 = 24 < 40
- H2/H7 해석: 모델 10 s 초과 확률 1.3%, A0도 `none`에서 UNKNOWN 생성, UNKNOWN 비율은 A0 대비 차이로 판독
- 가짜 서버 지연 모델: 3a 시간대 1~2 표본(연산당 150건)
- 시간대 3~4: 모델 미포함, H1 모델 검증에만 사용

### 위치 서비스 상한 정당화 규칙 (3c)

- 조건 (1): 계약 안 도착률(ADR-0084 버스트 30 세션/s 이하, 세션당 위치 호출 1건 이상)의 어떤 점에서 D ≥ 0.20(2/3 이상)
- 20/s D < 0.05, 40/s만 포화: 포화 문턱 λ, h = 40 = 위치 호출 20/s < 버스트 30 세션/s, 세션당 호출 1건 이상이면 정당화
- 조건 (2): 요청 스레드만 집계, worker(`LocationReservationServiceImpl.recoverDue`, `LocationRestockServiceImpl`) 제외
- 거절 분류: 전송 전 `definitely-not-sent`, 기존 복구 경로 수렴

### 보강 3 (2026-11-26 23:36, 위치·크기·brownout)

- 대상 칸 1: `LOC20c20`, `LOC40c20`, `LOCctlc20`, `Z5`
- 대상 칸 2: `brown`, `refuse`, A6 `cap`
- 대상 칸 3: `none`, A2 `cap`
- 시점: 이 커밋 뒤 실행(근거는 결과 표 칸 시작 시각)

| # | 가설 | 반증 조건 | 지표 |
|---|---|---|---|
| H11 | 위치 상한 20, 40/s 보호(D < 0.05, 2/3) | 40/s D ≥ 0.20 2회 또는 20/s·평상시 거절 | D, 서버 수신, 거절 계수기 |
| H12 | in-flight = λ × 1.24 s ±25%, 12/s 거절 0, 16/s 거절 | 평균 ±25% 밖 2회 또는 16/s 거절 0 또는 상한 30 거절 | in-flight 평균·최댓값, 거절 수 |
| H13 | brownout A0 D < 0.05, 보호 arm 이득 0 | A0 D ≥ 0.05 2회 또는 보호 arm 성공 증가 | D, 결제 성공 수, 거절 수 |
| H14 | 거부 전 arm 포화 0건, in-flight < 10 | in-flight ≥ 20 또는 D ≥ 0.05 1회 | in-flight, D |

### 위치 서비스 호출 수 코드 읽기 (위치 칸 측정 전)

- `CartCheckoutServiceImpl.remoteCandidates`(`:440-465`): 장바구니 Seller의 활성 location마다 SKU마다 `availableStock` 순차 호출(위치 endpoint 설정 배포만)
- 이어서: child order마다 `reserve`, 결제 직전 `claim`, 요청 스레드
- 최소 세션(location 1, SKU 1) 위치 호출: 3건(가용 조회, 예약, claim)
- ADR-0084 지속 10 세션/s = 위치 호출 30건/s
- 위치 호출 1건이 읽기 상한 2 s = λ, h = 60 > 포화 문턱 40
- 함의: H9의 20/s D < 0.05 성립에도 계약 범위 세션 도착률이 위치 호출 20/s 초과
- 판정: 정당화 규칙 (1)은 20/s 비포화만으로 미흡
- 필요 측정점: 30/s 이상
- 측정 칸: 40/s(포화 예측), 20/s(경계)
- 30/s: 처음 시간 예산으로 제외, 사용자 요청으로 마지막 보강 묶음에서 측정

### 설계 선택 규칙 (측정 뒤 적용)

- 기본: 현재 옵트인 상한 유지, 다른 것 불변
- 대체 arm 승리 조건 (가): `step`, `cap`, `hang` 중 2곳 이상 D < 0.05
- 조건 (나): `none` 대조 거절 0, UNKNOWN 증가 ≤ 2%
- 조건 (다): A1-20 대비 doomed 스레드 s 또는 복구 초 30% 이상 우월
- 새 의존성(Resilience4j): ADR 대안 비교, 직접 구현이 작으면 직접 구현
- 기본값: 동작 불변(0 = 꺼짐)
- 0 아닌 기본값: 3a·3b 정상 in-flight 최댓값 대비 최소 2배 여유 증거 필수
- 대상: 요청 스레드 호출만, 거절은 전송 전
- 결제 모듈: Micrometer 비의존(평범한 훅)

## 대안

| 대안 | 평가 |
|---|---|
| 측정 없이 Resilience4j 도입 | 새 의존성, 근거 0건. 기각 |
| 가짜 서버만으로 결론 | EXP-108 한계 반복. 3a로 지연 분포 실제 정합 |
| 실제 Sandbox 부하 | 속도 한도·계정 위험. 3a ≤ 3 req/s, 포화는 가짜 서버만 |

## 한계 (실행 전 인지)

- 실제 Sandbox 지연 ≠ 운영 지연, 운영 PayPal 이 환경에서 측정 불가
- 3a 연산: 승인 없이 가능한 5종
- authorize 성공, capture, refund 실제 지연: 운영 게이트(Sandbox 가맹점 카드 처리 활성 승인 필요)
- 호스트 공유: 시간 값은 맥락
- 구매자 승인 필요 경로(authorize, capture, return): 부하 미경유

## 결과

- 실행: 2026-11-26 20:38~2026-11-27 03:23 KST
- 호스트: Apple Silicon Mac(Colima VM) 1대, 호스트 잠금(`measure-lock.sh`) 구간만
- 앱: 기준 커밋 bootJar + 실험 arm 1클래스(위치 상한 칸은 이 PR 운영 코드 jar)
- 스택: PostgreSQL 18.7, JDK 25
- 칸 자원: 새 JVM, 새 데이터베이스(시드 복사), 컨테이너는 잠금 구간만
- 규모: 총 153칸(구매자 경로 123, 위치 30), 전부 n=3
- 마지막 보강 묶음: 크기 산정, brownout, 거부, A6
- 마지막 보강 묶음(계속): A2 `cap`, 위치 30/s, 부족 반복
- 마지막 보강 시각: 2026-11-27 02:19~03:23
- 후속 보강(03:39~04:00): A3 brownout, A1-20 12/s, 위치 상한 평상시 40/s(거절 계수기)
- 후속 보강(계속): 장애 40/s 양성 대조, n=3, 위치 상한 칸은 이 값 사용

### 3a 실제 Sandbox 지연 (1,498호출, n = 299~300)

| 연산 | n | 시간대 | p50 | p90 | p99 | p99.9 | max | 5xx, 예외 | >3 s | >5 s | >10 s |
|---|---|---|---|---|---|---|---|---|---|---|---|
| OAuth 토큰 | 300 | 4 | 0.68 | 0.97 | 1.51 | 1.89 | 1.89 | 1 | 0 | 0 | 0 |
| create order | 300 | 4 | 1.19 | 1.49 | 2.10 | 12.53 | 12.53 | 1 | 2 | 2 | 2 |
| get order | 299 | 4 | 0.78 | 0.99 | 1.51 | 1.68 | 1.68 | 0 | 0 | 0 | 0 |
| authorize(미승인 주문, 422 정상) | 299 | 4 | 0.89 | 1.13 | 1.89 | 2.16 | 2.16 | 0 | 0 | 0 | 0 |
| 웹훅 검증(가짜 서명) | 300 | 4 | 0.68 | 1.01 | 1.49 | 2.90 | 2.90 | 0 | 0 | 0 | 0 |

| 시간대 | 시작 | 호출 수 | create order p50 | p99 | max | >10 s | load1 범위 |
|---|---|---|---|---|---|---|---|
| w1 | 20:38 | 375 | 1.27 | 11.14 | 11.14 | 1 | 4.8~8.3 |
| w2 | 21:06 | 375 | 1.28 | 12.53 | 12.53 | 1 | 4.3~7.4 |
| w3 | 21:35 | 373 | 1.27 | 1.87 | 1.87 | 0 | 6.2~13.2 |
| w4 | 22:03 | 375 | 1.10 | 1.59 | 1.59 | 0 | 2.6~4.5 |

- 시간대: 20:38, 21:06, 21:35
- 시간대(계속): 22:03 시작, 각 약 5분
- 호출 간격: 최소 1/3 s(≤3 req/s)
- 총 호출: 1,498(연산 5종)
- 5xx: 토큰 1건(시간대 1, 503)
- 5xx(계속): create order 1건(시간대 3, 503, 0.21 s)
- 시간 초과 예외: 0건
- 지연 분포: 대부분 1~2 s
- 10 s 초과: create order만 시간대 1·2에 각 1건(11.14 s, 12.53 s)
- 시간대 3·4 5 s 초과: 0건
- 보강 근거 표본: 시간대 1~2(n = 150), create order p99 11.14 s, T2 규칙 12 s
- 시간대 3~4 합산 n = 300: p99 2.10 s, p99.9 12.53 s
- 해석: 상한 꼬리 2건(0.67%)이 p99 규칙 값 결정
- 표본 한계: 이 크기로 p99·p99.9 구분 불가
- 운영 게이트 연산(authorize 성공, capture, refund): 시도 호출·오류는 `삭제한 파일의 내용`

### 3b 구매자 결제 경로, 용량 제한 가짜 서버

- D: 장애 시작 + 3 s~장애 끝, 의존성 미사용 카탈로그 요청 중 지연 > 1 s 또는 비2xx 비율
- PayPal in-flight 최댓값: 요청 스레드 동시 대기 호출 수(arm 카운터, 1 Hz)
- Tomcat busy 열: 앞 24칸 안팎 `-`(지표 미생성, 실행 중간 `mbeanregistry` 활성으로 수정, 그 칸 busy는 PayPal in-flight·D로 갈음)
- 결제 POST: 장애 구간(20 s, 약 160건) 응답 `AUTHORIZATION_PENDING`(성공)/`UNKNOWN`/503, 반복 3개는 `/` 연결
- 거절 수·doomed 스레드 s(예외 종료 호출의 스레드 점유 시간): arm 카운터
- 도달 호출: 가짜 서버가 장애 구간에 받은 PayPal 호출 수
- 복구 s: 장애 끝 뒤 결제 성공 90% 이상 도달 시각
- 칸 값: 반복 순서대로 `/` 연결(n = 반복 수)

#### 시나리오 `none`

| arm | n | D(장애구간) | Tomcat busy 최댓값 | PayPal in-flight 최댓값(요청 스레드) | 결제 POST 장애구간 성공/UNKNOWN/503 | 거절 수(전체) | OPEN 전이(장애구간) | 첫 열림 s | doomed 스레드 s | 가짜 서버 장애구간 도달 호출 | 복구 s | 전체 UNKNOWN/결제 | load1 시작 | 오염 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A0 | 3 | 0/0/0 | 13/13/14 | 13/13/13 | 157/3/0/159/1/0/158/2/0 | 0/0/0 | 0/0/0 | -/-/- | 50/10/40 | 162/161/161 | 0/0/0 | 0/325/0/324/0/325 | 5.2/4.4/3.1 | 아니오/아니오/아니오 |
| A1-10 | 3 | 0/0/0 | 11/12/11 | 10/10/10 | 123/37/0/127/33/0/126/34/0 | 63/74/49 | 0/0/0 | -/-/- | 50/70/40 | 134/137/136 | 9/-/3 | 50/325/65/325/32/324 | 4/4.1/3.6 | 아니오/아니오/아니오 |
| A1-20 | 3 | 0/0/0 | 16/14/14 | 14/15/12 | 160/0/0/153/7/0/159/1/0 | 0/0/0 | 0/0/0 | -/-/- | 10/100/30 | 160/162/162 | 0/0/0 | 0/324/1/324/0/325 | 6.1/4.5/4.5 | 아니오/아니오/아니오 |
| A2 | 3 | 0/0/0 | 15/12/15 | 14/12/14 | 160/0/0/160/0/0/158/2/0 | 0/0/0 | 0/0/0 | -/-/- | 48/12/24 | 164/163/163 | 0/0/0 | 3/324/1/325/1/324 | 4.7/3.2/3.6 | 아니오/아니오/아니오 |
| A2b | 3 | 0/0/0 | 13/13/14 | 12/12/13 | 159/1/0/157/3/0/156/4/0 | 0/0/0 | 0/0/0 | -/-/- | 9/15/21 | 160/163/163 | 0/0/0 | 0/325/0/325/0/324 | 4.2/4.7/4.5 | 예(claims)/예(claims)/아니오 |
| A5 | 3 | 0/0/0 | 13/14/13 | 13/13/11 | 158/2/0/158/2/0/160/0/0 | 0/0/0 | 0/0/0 | -/-/- | 40/60/30 | 161/162/160 | 0/0/0 | 0/325/1/325/0/324 | 4.2/5.2/5.6 | 예(claims)/예(claims)/아니오 |
| A6 | 3 | 0/0/0 | 14/13/13 | 14/11/13 | 157/3/0/160/0/0/157/3/0 | 0/0/0 | 0/0/0 | -/-/- | 70/0/50 | 161/160/161 | 0/0/0 | 3/324/0/324/0/324 | 5.1/6.1/4.2 | 아니오/아니오/아니오 |

#### 시나리오 `nonebig`

| arm | n | D(장애구간) | Tomcat busy 최댓값 | PayPal in-flight 최댓값(요청 스레드) | 결제 POST 장애구간 성공/UNKNOWN/503 | 거절 수(전체) | OPEN 전이(장애구간) | 첫 열림 s | doomed 스레드 s | 가짜 서버 장애구간 도달 호출 | 복구 s | 전체 UNKNOWN/결제 | load1 시작 | 오염 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A0r12 | 3 | 0/0/0 | 18/20/20 | 16/18/20 | 239/1/0/239/1/0/236/4/0 | 0/0/0 | 0/0/0 | -/-/- | 20/50/80 | 240/242/242 | 0/0/0 | 1/485/2/485/3/485 | 3.2/3.1/3.2 | 아니오/아니오/아니오 |
| A1-20r12 | 3 | 0/0/0 | 19/22/20 | 19/20/20 | 237/3/0/225/15/0/233/7/0 | 0/10/3 | 0/0/0 | -/-/- | 50/120/50 | 241/235/241 | 0/0/0 | 1/485/7/484/1/484 | 3.4/4.8/3.4 | 아니오/아니오/아니오 |
| A0r16 | 3 | 0/0/0 | 27/24/27 | 27/25/25 | 312/8/0/314/6/0/316/4/0 | 0/0/0 | 0/0/0 | -/-/- | 120/120/110 | 322/322/322 | 0/0/0 | 4/645/6/644/5/645 | 3.1/4.8/3.1 | 아니오/아니오/아니오 |
| A1-20r16 | 3 | 0/0/0 | 21/21/21 | 20/20/20 | 264/56/0/272/48/0/287/33/0 | 78/76/59 | 0/0/0 | -/-/- | 70/60/40 | 275/279/296 | 1/0/0 | 73/644/67/645/48/645 | 4.4/2.5/3.8 | 아니오/아니오/아니오 |
| A1-30r16 | 3 | 0/0/0 | 25/25/24 | 24/25/23 | 316/4/0/314/6/0/317/3/0 | 0/0/0 | 0/0/0 | -/-/- | 130/70/60 | 322/322/322 | 0/0/0 | 7/645/3/645/2/645 | 4.8/4/2.9 | 아니오/아니오/아니오 |

#### 시나리오 `step`

| arm | n | D(장애구간) | Tomcat busy 최댓값 | PayPal in-flight 최댓값(요청 스레드) | 결제 POST 장애구간 성공/UNKNOWN/503 | 거절 수(전체) | OPEN 전이(장애구간) | 첫 열림 s | doomed 스레드 s | 가짜 서버 장애구간 도달 호출 | 복구 s | 전체 UNKNOWN/결제 | load1 시작 | 오염 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A0 | 3 | 0.712/0.718/0.719 | -/-/40 | 40/40/40 | 68/39/0/75/45/0/64/45/0 | 0/0/0 | 0/0/0 | -/-/- | 440.2/480.3/490.2 | 96/89/91 | 0/0/0 | 31/300/27/299/37/299 | 5.7/4.3/3 | 아니오/아니오/아니오 |
| A1-10 | 3 | 0/0/0 | 12/12/11 | 10/10/10 | 10/150/0/14/146/0/15/145/0 | 186/170/172 | 0/0/0 | -/-/- | 170.1/110/120.1 | 27/24/26 | -/-/6 | 187/324/169/324/175/325 | 3.1/3.5/3.3 | 아니오/아니오/아니오 |
| A1-20 | 3 | 0/0/0 | 21/22/22 | 20/20/20 | 34/126/0/21/139/0/24/136/0 | 124/118/115 | 0/0/0 | -/-/- | 240.1/320.1/280.1 | 56/51/49 | 4/1/1 | 131/325/132/325/128/325 | 4.3/3.5/3 | 아니오/아니오/아니오 |
| A2 | 3 | 0.704/0.657/0.73 | 40/40/40 | 40/40/40 | 87/12/0/113/13/0/84/6/0 | 0/0/0 | 0/0/0 | -/-/- | 156/168.1/84 | 88/92/89 | 0/1/0 | 1/298/4/296/1/298 | 4.6/4.1/3.9 | 아니오/아니오/아니오 |
| A2b | 3 | 0/0/0 | 25/26/25 | 24/25/24 | 0/160/0/0/160/0/0/160/0 | 0/0/0 | 0/0/0 | -/-/- | 483.4/483.4/498.4 | 163/160/165 | 0/0/0 | 145/325/144/325/153/325 | 5/4.8/3.4 | 아니오/아니오/아니오 |
| A3 | 3 | 0.158/0.142/0.117 | -/-/- | 40/40/40 | 23/128/0/30/125/0/24/132/0 | 203/193/191 | 1/1/1 | 10.1/9/8.8 | 240.2/170.1/260.1 | 49/48/48 | 13/11/11 | 217/315/198/319/202/321 | 4.2/4.1/4.1 | 아니오/아니오/아니오 |
| A4 | 3 | 0.023/0.132/0.012 | -/-/40 | 40/40/40 | 26/134/0/27/130/0/28/132/0 | 212/213/209 | 1/1/1 | 6.8/8.7/6.4 | 200.1/200.1/180.1 | 46/48/46 | -/-/- | 218/325/218/322/215/325 | 3.2/3.4/3.3 | 아니오/아니오/아니오 |
| A5 | 3 | 0/0/0 | -/-/19 | 17/16/18 | 15/145/0/19/141/0/17/143/0 | 167/186/176 | 0/0/0 | -/-/- | 140/120/150.1 | 29/33/32 | 13/-/11 | 163/324/186/325/174/324 | 9.1/3.9/4.3 | 아니오/아니오/아니오 |
| A6 | 3 | 0/0/0 | 21/21/21 | 20/20/20 | 17/143/0/15/145/0/15/145/0 | 238/233/238 | 1/1/1 | 8.7/8.1/8 | 100/100.1/120.1 | 26/26/26 | -/-/- | 226/325/236/325/236/325 | 3.3/3.3/3.4 | 아니오/아니오/아니오 |

#### 시나리오 `cap`

| arm | n | D(장애구간) | Tomcat busy 최댓값 | PayPal in-flight 최댓값(요청 스레드) | 결제 POST 장애구간 성공/UNKNOWN/503 | 거절 수(전체) | OPEN 전이(장애구간) | 첫 열림 s | doomed 스레드 s | 가짜 서버 장애구간 도달 호출 | 복구 s | 전체 UNKNOWN/결제 | load1 시작 | 오염 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A0 | 3 | 0.565/0.517/0.553 | -/-/40 | 40/40/40 | 82/26/0/114/8/0/80/29/0 | 0/0/0 | 0/0/0 | -/-/- | 280.1/100.1/350.2 | 103/109/101 | 0/0/0 | 14/302/2/308/19/302 | 19.5/4.1/3.9 | 예(load1 19.5)/아니오/아니오 |
| A1-20 | 3 | 0/0/0 | 21/22/21 | 20/20/20 | 72/88/0/74/86/0/72/88/0 | 90/91/93 | 0/0/0 | -/-/- | 20/20/30 | 75/76/74 | 1/1/1 | 82/324/79/325/75/325 | 7.5/4.4/4 | 아니오/아니오/아니오 |
| A2 | 3 | 0.476/0.519/0.521 | 40/40/40 | 40/40/40 | 122/1/0/110/13/0/113/2/0 | 0/0/0 | 0/0/0 | -/-/- | 36/192.1/48 | 111/97/103 | 0/1/0 | 0/308/6/300/2/303 | 4.6/4/3.3 | 아니오/아니오/아니오 |
| A2b | 3 | 0/0/0 | 26/25/25 | 25/25/24 | 16/144/0/14/146/0/15/145/0 | 0/0/0 | 0/0/0 | -/-/- | 441.6/441.4/447.4 | 163/164/164 | 0/0/0 | 132/325/134/325/135/325 | 4.6/3/3.5 | 아니오/아니오/아니오 |
| A3 | 3 | 0/0/0 | -/-/24 | 20/31/24 | 28/132/0/28/132/0/66/94/0 | 139/147/102 | 2/2/2 | 3.3/4.6/3.6 | 30/150.1/30 | 34/43/71 | 2/4/2 | 125/325/143/324/87/324 | 4.7/4.2/3.7 | 아니오/아니오/아니오 |
| A4 | 3 | 0/0/0 | -/-/- | 26/29/18 | 22/138/0/34/126/0/55/105/0 | 178/175/159 | 2/2/2 | 4/4.4/3.4 | 130.1/70/50 | 37/40/59 | 11/11/11 | 180/324/164/325/148/324 | 2.4/2.9/4.6 | 아니오/아니오/아니오 |
| A5 | 3 | 0/0/0 | -/-/18 | 17/15/18 | 63/97/0/67/93/0/97/63/0 | 120/115/74 | 0/0/0 | -/-/- | 40/10/10 | 68/71/101 | 11/8/5 | 110/325/99/324/58/325 | 3.1/3.6/2.4 | 아니오/아니오/아니오 |
| A6 | 3 | 0/0/0 | 20/20/16 | 19/19/18 | 59/101/0/58/102/0/33/127/0 | 167/163/137 | 2/2/1 | 3.5/3.7/3.9 | 40/40/30 | 64/62/41 | 13/12/4 | 151/325/146/325/119/325 | 3.2/3.7/3.3 | 아니오/아니오/아니오 |

#### 시나리오 `hang`

| arm | n | D(장애구간) | Tomcat busy 최댓값 | PayPal in-flight 최댓값(요청 스레드) | 결제 POST 장애구간 성공/UNKNOWN/503 | 거절 수(전체) | OPEN 전이(장애구간) | 첫 열림 s | doomed 스레드 s | 가짜 서버 장애구간 도달 호출 | 복구 s | 전체 UNKNOWN/결제 | load1 시작 | 오염 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A0 | 3 | 0.725/0.686/0.738 | 40/40/40 | 40/40/40 | 22/80/0/25/80/0/21/81/0 | 0/0/0 | 0/0/0 | -/-/- | 810.3/820.4/840.3 | 81/81/80 | 0/0/0 | 65/291/71/293/69/291 | 5.1/4.3/4.6 | 아니오/아니오/아니오 |
| A1-20 | 3 | 0/0/0 | 22/22/21 | 20/20/20 | 0/160/0/0/160/0/0/160/0 | 122/121/122 | 0/0/0 | -/-/- | 430.1/430.1/410.2 | 42/42/41 | 0/0/0 | 157/325/156/324/145/325 | 3.6/3.6/3.1 | 아니오/아니오/아니오 |
| A4 | 3 | 0.195/0.211/0.199 | 40/40/40 | 40/40/40 | 0/149/0/0/149/0/0/149/0 | 220/215/218 | 1/1/1 | 10.5/10.5/10.4 | 430.1/470.2/430.2 | 44/48/44 | -/-/- | 247/313/252/314/246/313 | 4.2/4.1/3.4 | 예(claims)/예(claims)/아니오 |
| A5 | 3 | 0/0/0 | 21/20/21 | 20/18/20 | 0/160/0/0/160/0/0/160/0 | 139/135/140 | 0/0/0 | -/-/- | 330.1/340.1/350.1 | 33/34/33 | 2/1/2 | 164/325/149/324/160/325 | 3.8/4.3/2.9 | 아니오/아니오/아니오 |

#### 시나리오 `flap`

| arm | n | D(장애구간) | Tomcat busy 최댓값 | PayPal in-flight 최댓값(요청 스레드) | 결제 POST 장애구간 성공/UNKNOWN/503 | 거절 수(전체) | OPEN 전이(장애구간) | 첫 열림 s | doomed 스레드 s | 가짜 서버 장애구간 도달 호출 | 복구 s | 전체 UNKNOWN/결제 | load1 시작 | 오염 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A0 | 3 | 0.517/0.628/0.607 | 40/40/40 | 40/40/40 | 97/35/0/68/36/0/98/33/0 | 0/0/0 | 0/0/0 | -/-/- | 390.2/380.1/380.2 | 110/103/112 | 0/0/0 | 19/310/18/306/19/308 | 3.6/2.9/4.7 | 아니오/아니오/아니오 |
| A3 | 3 | 0.072/0.147/0.138 | 40/40/40 | 40/40/40 | 30/129/0/21/133/0/27/128/0 | 178/195/183 | 1/1/1 | 8/9.3/9 | 170.1/270.1/210.1 | 48/51/48 | 9/12/10 | 179/324/205/319/197/320 | 5/3.5/4.4 | 예(claims)/아니오/아니오 |
| A4 | 3 | 0.103/0.104/0.157 | 40/40/40 | 40/40/40 | 32/125/0/30/128/0/28/127/0 | 212/216/215 | 1/1/1 | 8.6/8.5/9.4 | 180.1/190.1/210.1 | 54/50/50 | -/-/- | 212/321/217/323/220/320 | 5/5.8/5.3 | 예(claims)/예(claims)/아니오 |

#### 시나리오 `brown`

| arm | n | D(장애구간) | Tomcat busy 최댓값 | PayPal in-flight 최댓값(요청 스레드) | 결제 POST 장애구간 성공/UNKNOWN/503 | 거절 수(전체) | OPEN 전이(장애구간) | 첫 열림 s | doomed 스레드 s | 가짜 서버 장애구간 도달 호출 | 복구 s | 전체 UNKNOWN/결제 | load1 시작 | 오염 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A0 | 3 | 0/0/0 | 33/33/37 | 31/30/36 | 105/55/0/108/52/0/103/57/0 | 0/0/0 | 0/0/0 | -/-/- | 40.1/50.1/70.1 | 164/161/163 | 0/0/0 | 49/324/39/325/51/321 | 3.8/3/2.6 | 아니오/아니오/아니오 |
| A1-20 | 3 | 0/0/0 | 20/21/21 | 20/20/20 | 89/71/0/96/64/0/87/73/0 | 35/22/55 | 0/0/0 | -/-/- | 50.1/20.1/20.1 | 132/145/117 | 2/1/3 | 71/325/55/325/73/324 | 3.8/3.1/3.7 | 아니오/아니오/아니오 |
| A3 | 3 | 0/0/0 | 15/11/11 | 14/9/10 | 20/140/0/14/146/0/13/147/0 | 195/197/216 | 2/2/2 | 2.8/1.9/1.8 | 10/20/20 | 36/26/24 | 9/8/10 | 186/325/183/324/203/325 | 3.5/4.1/4.3 | 아니오/아니오/아니오 |
| A4 | 3 | 0/0/0 | 16/13/15 | 15/8/15 | 17/143/0/9/151/0/21/139/0 | 220/227/225 | 2/2/2 | 2.5/1.3/2.6 | 30/10/0 | 30/20/32 | -/-/- | 216/324/221/324/213/325 | 3.3/3.5/2.9 | 아니오/아니오/아니오 |
| A5 | 3 | 0/0/0 | 16/15/15 | 15/14/15 | 43/117/0/39/121/0/45/115/0 | 169/170/154 | 0/0/0 | -/-/- | 50/30.1/20 | 63/60/66 | -/-/- | 168/325/177/325/159/325 | 4/3.2/3.4 | 아니오/아니오/아니오 |

#### 시나리오 `refuse`

| arm | n | D(장애구간) | Tomcat busy 최댓값 | PayPal in-flight 최댓값(요청 스레드) | 결제 POST 장애구간 성공/UNKNOWN/503 | 거절 수(전체) | OPEN 전이(장애구간) | 첫 열림 s | doomed 스레드 s | 가짜 서버 장애구간 도달 호출 | 복구 s | 전체 UNKNOWN/결제 | load1 시작 | 오염 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A0 | 3 | 0/0/0 | 7/2/10 | 8/8/10 | 0/160/0/0/160/0/0/160/0 | 0/0/0 | 0/0/0 | -/-/- | 20.2/20.3/20.3 | 0/0/0 | 0/0/3 | 146/324/146/325/161/324 | 6.3/3.9/3.8 | 아니오/아니오/아니오 |
| A1-20 | 3 | 0/0/0 | 5/7/6 | 9/10/6 | 0/160/0/0/160/0/0/160/0 | 0/0/0 | 0/0/0 | -/-/- | 0.2/40.3/10.4 | 0/0/0 | 3/0/- | 171/325/142/325/282/325 | 3.4/4.3/2.4 | 아니오/아니오/아니오 |
| A4 | 3 | 0/0/0 | 9/6/13 | 4/1/4 | 0/160/0/0/160/0/0/160/0 | 213/213/213 | 4/4/4 | 0.5/0.5/0.6 | 0/20/20 | 0/0/0 | 13/13/13 | 219/325/223/325/214/325 | 8.2/3.5/3.2 | 아니오/아니오/아니오 |

#### 위치 서비스 `locslow`

| arm | n | D(장애구간) | 위치 POST 장애구간 2xx/503/기타 | 위치 POST p50 ms | 카탈로그 p95 ms | 가짜 위치 서버 max in-flight | load1 시작 | 오염 |
|---|---|---|---|---|---|---|---|---|
| LOC10 | 3 | 0/0/0 | 200/0/0/200/0/0/200/0/0 | 2013/2014/2014 | 8/9/10 | 0/0/0 | 5.3/4.9/3.6 | 예(claims)/예(claims)/아니오 |
| LOC20 | 3 | 0/0/0 | 400/0/0/400/0/0/401/0/0 | 2086/2090/2089 | 165/169/173 | 0/0/0 | 3.2/3.1/2.8 | 아니오/아니오/아니오 |
| LOC30 | 3 | 0.993/0.993/0.99 | 510/0/0/510/0/0/510/0/0 | 4342/4341/4341 | 4585/4581/4564 | 0/0/0 | 4.1/3.3/3.8 | 아니오/아니오/아니오 |
| LOC40 | 3 | 1/1/1 | 530/0/0/530/0/0/530/0/0 | 5621/5607/5628 | 6953/6951/6993 | 0/0/0 | 6.1/4.4/3.8 | 아니오/아니오/아니오 |
| LOC30c20 | 3 | 0/0/0 | 600/0/0/600/0/0/601/0/0 | 9/9/9 | 6/6/6 | 0/1/0 | 5.1/3.6/3.3 | 아니오/아니오/아니오 |
| LOC20c20 | 3 | 0/0/0 | 400/0/0/400/0/0/399/0/0 | 2008/2010/25 | 8/9/9 | 0/0/0 | 5.2/4.7/3.1 | 아니오/아니오/아니오 |
| LOC40c20 | 3 | 0/0/0 | 800/0/0/800/0/0/800/0/0 | 9/9/9 | 6/6/8 | 0/0/0 | 2.7/3.9/4.2 | 아니오/아니오/아니오 |

#### 위치 서비스 `none`

| arm | n | D(장애구간) | 위치 POST 장애구간 2xx/503/기타 | 위치 POST p50 ms | 카탈로그 p95 ms | 가짜 위치 서버 max in-flight | load1 시작 | 오염 |
|---|---|---|---|---|---|---|---|---|
| LOCctl | 3 | 0/0/0 | 800/0/0/800/0/0/800/0/0 | 9/9/9 | 6/8/6 | 0/0/0 | 4.1/5.6/4.5 | 아니오/아니오/아니오 |
| LOCctlc20 | 3 | 0/0/0 | 800/0/0/800/0/0/800/0/0 | 9/9/9 | 6/5/6 | 0/0/0 | 3.2/4.6/4.8 | 아니오/아니오/아니오 |

### 오염 칸

- 기준: 시작 load1 > 12 또는 다른 에이전트 라벨 컨테이너(`claims`) 겹침(이 호스트의 상시 유휴 `pool110` 제외)
- 오염 칸 1: `A0 cap` 1회(load1 19.5), `A2b none` 1·2회, `A3 flap` 1회
- 오염 칸 2: `A4 flap` 1~2회, `A4 hang` 1~2회
- 오염 칸 2(계속): `A5 none` 1·2회
- 오염 칸 3: `LOC10 locslow` 1·2회(`claims` 겹침)
- 판정 영향: 같은 칸 비오염 반복과 방향 동일, 판정 변경 0건
- 표기: `오염` 열
- 나머지 칸 시작 load1: 2.4~9.1

### 사전 등록 규칙 평가

| 가설 | 판정 | 근거(개수) |
|---|---|---|
| H1 실제 지연 p99 ≤ 4 s, 10 s 초과 < 1% | 지지 | p99 1.49~2.10 s, 10 s 초과 2/300(0.67%), 시간대 1·2 |
| H2 in-flight ≈ 도착률 × 평균 지연, 상한 20 무영향, 10은 영향 | 지지 | 예측 9.9, 평균 9.6~11.8, A1-10 거절 49~74 |
| H3 A3 `cap` 진동(OPEN ≥ 3회, 2/3) | 반증 | OPEN 2/2/2회, `flap`·`step` 1회 |
| H4 A4 OPEN ≤ A3, 복구 30% 이내 | 반증 | OPEN 2 대 2, 복구 A4 11/11/11 s 대 A3 2/4/2 s(1.3배 초과 3/3) |
| H5 첫 열림 7 s 이후, 그 전 포화 | 부분 반증 | A3 10.1/9.0/8.8, A4 `hang` 10.5/10.5/10.4, A4 `step` 6.8/8.7/6.4 |
| H6 상한 20, `step`, `cap`, `hang` D < 0.05 | 지지 | D = 0 3/3, in-flight 20, 도달 49~56/74~76/41~42 |
| H7 백분위 timeout(A2 = 12 s) > 10 s | 반증 | 규칙 12 s, `step` D 0.66~0.73, `cap` D 0.48~0.52(A0 0.51~0.57) |
| H7 보강: A2b UNKNOWN 증가 ≤ 1 %p, step D < 0.05 | 지지(비용) | UNKNOWN 1/3/4 대 3/1/2, step UNKNOWN 160/160, D = 0 |
| H8 A5 `cap` doomed 스레드 s 30% 이상 감소 | 반증 | doomed s 20 대 23.3(14%), 한도 5~7에서 18 |
| H9 위치 10·20/s D < 0.05, 40/s D ≥ 0.20 | 지지 | LOC10 0, LOC20 0, LOC30 0.99, LOC40 1.0, 각 3/3 |
| H10 탐지기 유효 | 지지 | `none` A0 D = 0 3/3, `step` A0 in-flight 40/40/40 |
| H11 위치 상한 20, 40/s 보호, 20/s, 평상시 거절 0 | 지지 | 40, 30/s D = 0, 수신 210 대 410, 계수기 0/0/0, 장애 607~608 |
| H12 in-flight = λ × 1.24 s ±25%, 12/s 상한 20 거절 0, 16/s 거절 | 부분 반증(12/s) | 12/s 14.7~16.2, 16/s 21.1~22.5, 거절 78/76/59 대 0/10/3 |
| H13 brownout A0 D < 0.05, 보호 arm 이득 0 | 지지 | A0 D = 0, A3 성공 20/14/13, A4 17/9/21, A5 39~45 |
| H14 거부 전 arm 포화 0건 | 지지 | D = 0, in-flight 0.2~0.9, UNKNOWN 160/160, A4 복구 13 s |

- A6 `cap`: D = 0 3/3, 성공 33, 58, 59건
- A6 `cap` 비교: A1-20 72~74건, A4 22~55건, 정적 상한보다 성공 감소
- H1 근거: 연산 5종 모두 p99 1.49~2.10 s(n = 299~300)
- H1 근거: 10 s 초과 create order 2/300(0.67%, 반증 기준 3건 미만)
- H1 근거: 시간대별로는 시간대 1, 2에 한 건씩, 시간대 의존
- H2 근거: 예측 8 × 1.24 = 9.9
- H2 근거: `none` in-flight 평균 9.6~11.8(예측 ±25% 안), 최댓값 12~16
- H2 근거: A1-20은 3/3 거절 0, A1-10은 3/3 거절 49, 63, 74건
- H3 근거: A3 `cap` OPEN 2, 2, 2회
- H3 근거: `flap`, `step`에서는 1회
- H4 근거: OPEN 2 대 2로 동일
- H4 근거: 복구 s A4 11, 11, 11
- H4 근거: A3 2, 4, 2, 3/3에서 1.3배 초과
- H5 근거: A3 `step` 첫 열림 10.1, 9.0, 8.8 s
- H5 근거: A4 `hang` 10.5, 10.5, 10.4 s, 지지
- H5 근거: A4 `step` 6.8, 8.7, 6.4 s
- H5 판정: 2/3이 7 s 이내, 반증
- H5 근거: 모든 `step`에서 열리기 전 PayPal in-flight 40
- H6 근거: 3/3씩 D = 0, in-flight 최댓값 20
- H6 근거: 장애 구간 PayPal 도달 `step` 49~56, `cap` 74~76, `hang` 41~42건
- H7 근거: 규칙 12 s(10 s보다 김), 포화 차단 실패
- H7 근거: A2 `step` D = 0.704, 0.657, 0.730(A0 0.712~0.719)
- H7 근거: A2 `cap` D = 0.476, 0.519, 0.521(A0 0.517~0.565)
- H7 보강 근거: `none` UNKNOWN A2b 1, 3, 4건
- H7 보강 근거: A0 3, 1, 2건(약 160건 중)
- H7 보강 근거: `step` D = 0 3/3, `cap` D = 0 3/3
- H7 보강 대가: `step` 결제 POST 160/160 UNKNOWN(A0 39~45건), doomed 스레드 s 483~498 대 A0 440~490
- H8 근거: D = 0 3/3, 한도 5~7에서 18(방향 전환 8~10회)
- H8 근거: doomed s A5 40, 10, 10(평균 20)
- H8 근거: A1-20 doomed s 20, 20, 30(평균 23.3), 14% 감소
- H8 근거: `step` 거절 A5 167~186, A1-20 115~124, `none` 거절 0 3/3
- H9 근거: LOC10 0, LOC20 0(p50 2.09 s), LOC40 1.0(p50 5.6 s), 각 3/3
- H9 근거: LOC30 0.990~0.993(3/3, p50 4.3 s), 30/s 포화
- H10 근거: `none` A0 D = 0(3/3), `step` A0 in-flight 40, 40, 40
- H11 근거: 40/s와 30/s D = 0 3/3씩, 위치 POST p50 9 ms
- H11 근거: 가짜 위치 서버 장애 구간 수신 210건(상한 없음 410건), 20/s D = 0 3/3
- H11 근거: 평상시 40/s(`LOCctlc20`) D = 0 3/3
- H11 근거: 거절 계수기 `atlas_inventory_location_bulkhead_rejected_total` 0, 0, 0
- H11 근거: 대조군 수신 4,579~4,678건
- H11 근거: 상한 없음 4,574~4,666건, 같은 범위
- H11 근거: 장애 40/s 계수기 607, 608, 608(양성 대조)
- H11 근거: 앞 실행 한 칸 21건 차이, 호출 수 변동(계수기 0)
- H12 근거: 12/s 평균 14.7, 15.9, 16.2(예측 14.9, ±25% 안)
- H12 근거: 12/s 최댓값 19, 18, 20
- H12 근거: 16/s 평균 22.5, 21.1, 21.5(예측 19.9, ±25% 안)
- H12 근거: 16/s 최댓값 27, 25, 25
- H12 근거: 16/s A1-20 거절 78, 76, 59건, A1-30 거절 0(3/3)
- H12 근거: 12/s A1-20 거절 0, 10, 3건(2/3에서 거절 ≥ 1), 반증
- H12 근거: 평균 in-flight 15.8~17.3(상한의 약 80%)
- H12 근거: UNKNOWN 3, 15, 7건(약 240건 중)
- H12 판단: 상한 = 평균 in-flight의 1.5배 이상(12/s 약 22)
- H13 근거: A0 D = 0 3/3(in-flight 평균 20.9~24.9)
- H13 근거: A4 거절 220, 227, 225건
- H13 근거: A4 성공 17, 9, 21건
- H13 근거: A5 거절 154~170건, 성공 39~45건
- H13 근거: A3 거절 195, 197, 216건
- H13 근거: 성공 20, 14, 13건
- H13 근거: A3 OPEN 2, 2, 2회, 첫 열림 1.8~2.8 s
- H13 근거: A0 성공 103~108건, 전부 그 미만
- H13 근거: A1-20 거절 22~55건, 성공 87~96건
- H14 근거: A0, A1-20, A4 각 3/3 D = 0, in-flight 평균 0.2~0.9
- H14 근거: 장애 구간 결제 전부 UNKNOWN(160/160, A0 포함)
- H14 근거: A4 거절 213건, OPEN 4회, 복구 13 s 대 A0 0~3 s
- A6 `none`: 거절 0 3/3, UNKNOWN 응답 0, 3, 3건
- A6 `none` 판정: 평상시 무영향
- A6 `step`: D = 0, 거절 233~238건, A1-20 115~124건 대비 다수

### 주장 근거 상세

- 상한 20: 16/s 거절, 상한 30: 16/s 무거절(3/3)
- 상한 20: 12/s 거절 0건, 10건, 3건(2/3 거절)
- 위치 20/s 비포화, 30/s 이상 포화(읽기 2 s)
- 위치 상한 20: 30, 40/s 보호, 계수기 607~608
- 평상시 in-flight: 8/s 9.6~11.8, 12/s 14.7~16.2, 16/s 21.1~22.5
- brownout 보호 arm: A3, A4, A5 성공 감소(A0 103~108)
- 재검토: 운영 busy 35 이상 10초 유지, λ × h 40 이상
- 문서: R64 Azure Bulkhead pattern, P95, P99 기준

## 해석

- bulkhead: 이 환경에서도 최소·충분
- 정적 상한 20: `step`, `cap`, `hang` D = 0(3/3), `none`·세션 16/s 무거절
- 상한 30: 세션 16/s 거절 0
- 상한 10: 평상시 거절(49~74건)
- 상한 20: 16/s 거절(59~78건)
- 조건: 도착률 × 평균 지연 ≤ 상한의 약 2/3
- breaker: 여전히 늦고 이득 미미
- 첫 열림: 6.4~10.5 s(완료 호출 기반), 그 전 40 포화
- D: A3 0.12~0.16, A4 0.01~0.13, `hang` A4 0.20
- 점진 복구: 단순보다 느림(11 s 대 2~4 s)
- 진동: `cap`에서도 미발생(OPEN 2회)
- `cap` 재현: 용량 저하로 대기 지연 상승
- brownout: A0 D = 0, A4 성공 결제 103~108 → 9~21건
- 거부: 이득 0건, 복구만 지연
- A6: 거절 다수, `cap` 성공 감소
- A5: D는 정적과 동일, 비용 증가
- A5 `step`: 거절 다수, brownout 성공 40건대
- timeout 단축: 포화 차단, 비용 큼
- 3 s: `step` D = 0, 장애 구간 결제 전부 UNKNOWN
- 거부: 모든 arm 결제 UNKNOWN, 복구 worker 담당
- 백분위 규칙: 꼬리 2건으로 12 s, 이득 0건
- UNKNOWN 복구 부하(worker 재전송 호출 수): 칸 메타만, 미집계
- 위치 서비스: 30/s부터 포화
- 20/s D = 0, 30/s D ≈ 0.99, 40/s D = 1.0
- 경계: PayPal과 동일(λ, h = 40 부근)
- 최소 세션 위치 호출 3건, 계약 지속 10 세션/s = 30/s
- 옵트인 상한 20: 30·40/s D = 0

## 결정

1. PayPal: **ADR-0098 옵트인 상한 유지, 다른 것 불변**(기본 0 유지)
2. 미도입: breaker, 적응형 한도, 읽기 timeout 변경
3. 기본값 미활성 근거: 평상시 in-flight = 도착률 × 평균 지연(8/s 평균 약 10, 최댓값 12~16), 상한 20은 16/s 거절. 운영 도착률·지연 측정 불가, 안전 고정값 근거 0건
4. 위치 서비스: **옵트인 상한 추가**(`atlas.order-inventory-reservation.bulkhead.max-concurrent-calls`, 기본 0)
5. 구현: `LocationCallBulkhead`(application 모듈 `service.impl`, 약 35줄), 요청 스레드만 집계, 근거 ADR-0099
6. 거절: 초과 시 위치 호출 전 `RETRYABLE_UNKNOWN`(`INVENTORY_BUSY`), worker 미집계·미거절
7. 크기 공식: 평상시 in-flight ≈ 호출 도착률 × 평균 지연
8. 실측: PayPal Sandbox 평균 1.24 s, 12/s 14.7~16.2, 16/s 21.1~22.5
9. 상한 범위: `도착률 × 평균 지연 × 1.5` 이상, Tomcat 최대 스레드(40) 미만(8/s 약 15, 12/s 약 22)
10. 16/s 무거절: 상한 30 필수

## 회귀 시험과 변이 확인

- 추가: `HttpLocationClientTest` 1개(MockWebServer, `RequestContextHolder`로 서블릿 요청 흉내)
- 상한 1, 요청 스레드 대기 중 조건 (1): 다른 요청 스레드 호출 `RETRYABLE_UNKNOWN`/`INVENTORY_BUSY` 거절, 서버 수신 1건
- 조건 (2): 요청 밖 스레드(복구 worker) 같은 시점 위치 서버 도달·응답
- 조건 (3): 거절 계수기 1
- 경계 선택: HTTP 클라이언트 경계, AGENTS.md 기준 MockWebServer(PostgreSQL 상태 0건)

| 코드 | 결과 |
|---|---|
| 수정 후(실제) | 2개 통과(기존 1 + 신규 1) |
| M0: 상한 없이 항상 위임 | 신규 1개 실패 |
| M1: 요청 밖 스레드도 상한 대상 | 신규 1개 실패 |
| M2: 거절하면서 호출 먼저 전송 | 신규 1개 실패 |

- 변이 복원: 매회 원본 복원, 복원 뒤 파일 동일 확인

### 전체 검증

- `fullcheck.sh`(`clean check`) 1회, 호스트 잠금 아래(커밋 `98f8a23d`)
- 결과: 종료 코드 0, `BUILD SUCCESSFUL in 6m 1s`
- 테스트 결과 XML: 190개
- 테스트: 1,147개, 실패 0
- 실제 실행 모듈: `atlas-order:test`, `atlas-application:test`
- 나머지 모듈: 입력 동일, 빌드 캐시

## 한계

- 운영 PayPal 측정 불가, Sandbox 지연 시간대 의존(10 s 초과 시간대 1·2만)
- 가짜 서버 지연 모델: 시간대 1~2 연산당 150건 경험 분포, 꼬리 실제보다 두꺼움(10 s 초과 2/150)
- 운영 게이트: authorize 성공, capture, refund, return 실제 지연·부하(Sandbox 가맹점 카드 처리 활성 승인 필요)
- 게이트 사유: Sandbox 가맹점 카드 처리 미활성, 승인 생성 불가(활성화 뒤 측정이 수용 기준)
- 같은 한 지점(`PayPalCallBulkhead`) 경유, 부하 미경유
- 설계상 제외 조합: 위치 상한 활성 세션 24/s 중간점(20, 30, 40/s만 측정)
- UNKNOWN 복구 worker 호출 수: 칸 메타만, 미집계
- Tomcat busy 지표: 앞 24칸 안팎 미생성(PayPal in-flight·D로 갈음)
- 호스트 공유: 시간 값은 맥락
- 위치 칸 응답: 2xx 집계, 본문 상태(예약 확정) 확인 0건

## 검증 상태

- `측정`: Sandbox 3a 1,498호출(시간대 4, n=299~300), 3b~A5 가짜 서버 n=2~3, 시험 1,147개 실패 0
- `계산`: in-flight = 도착률 × 평균 지연(8/s 9.6~11.8, 16/s 21.1~22.5)
- `운영 게이트`: authorize 성공, capture, refund 실제 지연(Sandbox 가맹점 카드 처리 활성 승인), 운영 PayPal 지연 분포와 평상시 동시 호출 수
- `설계상 제외`: 위치 상한 활성 세션 24/s 중간점(20, 30, 40/s만), 구매자 승인 필요 경로 부하
- `가정`: 호스트 공유로 시간 값은 맥락, 오염 12칸 local-only

## 주장 표

| 주장 | 확신도 | 근거 |
|---|---|---|
| Sandbox 연산 5종 p99 ≤ 2.1 s, 10 s 초과 create order 2/300 | confirmed(n = 299~300, 시간대 4, Sandbox 한정) | 3a |
| in-flight = 도착률 × 평균 지연(8/s 9.6~11.8, 16/s 21.1~22.5) | confirmed(n = 3씩, 가짜 서버 + Sandbox 분포) | `none`, `nonebig` |
| 구매자 결제 경로에서도 지연 8배(`step`)가 무관 GET 포화(D ≈ 0.71) | confirmed(n = 3) | A0 `step` |
| 정적 상한 20, `step`, `cap`, `hang` 무관 GET 보호 | confirmed(n = 3씩) | A1-20 |
| 상한 20, 16/s 거절, 상한 30 무거절 | confirmed(n = 3씩) | A1-20r16, A1-30r16 |
| 상한 20, 12/s 무거절 | not confirmed(반증: 거절 0/10/3, 2/3 거절), 상한 = 평균의 1.5배 이상 | A1-20r12 |
| `cap` 단순 breaker 진동 | not confirmed(반증: OPEN 2회) | A3 `cap` |
| 점진 복구 > 단순 breaker | not confirmed(반증: 복구 11 s 대 2~4 s) | A3, A4 `cap` |
| 완료 기반 breaker 첫 열림 6~10 s, 포화 전 차단 실패 | confirmed(n = 3씩) | A3, A4 `step` |
| 적응형 한도 doomed 스레드 시간 30% 감소 | not confirmed(반증: 14% 감소) | A5 대 A1-20 `cap` |
| 백분위 규칙 timeout > 10 s | not confirmed(반증: 규칙 12 s, `step` D 0.66~0.73, `cap` D 0.48~0.52) | A2 |
| 읽기 timeout 3 s, 포화 차단, 장애 구간 결제 전부 UNKNOWN | confirmed(n = 3, `step`) | A2b |
| brownout breaker·적응형, A0보다 성공 결제 감소, 이득 0 | confirmed(n = 3씩, A3, A4, A5) | `brown` |
| 거부, 전 arm 포화 0건 | confirmed(n = 3씩, A0, A1-20, A4) | `refuse` |
| 위치 20/s 비포화, 30/s 이상 포화(읽기 2 s) | confirmed(n = 3씩) | LOC20, LOC30, LOC40 |
| 위치 상한 20, 30·40/s 보호 | confirmed(n = 3씩), 장애 40/s 계수기 607~608 | LOC30c20, LOC40c20 |
| 위치 상한 20, 평상시 40/s 무거절 | confirmed(n = 3, 계수기 0/0/0, 대조 n = 3 동일 범위) | LOCctlc20 |
| 운영 PayPal 지연 분포·평상시 동시 호출 수 | not confirmed(측정 불가) | - |
| 호스트 부하 낮은 칸만 결론 | local-only(오염 12칸, 같은 칸 다른 반복과 방향 동일) | 오염 칸 |

## 후속

### R1: Flyway URL `options` 상속

- 질문: 운영 기본 URL `options=-c statement_timeout=30000 -c idle_in_transaction_session_timeout=60000 -c lock_timeout=5000`(`application.yml`)
- 함의: Flyway 연결에도 적용 시 30 s 초과 마이그레이션(큰 테이블 인덱스 생성 등) 취소
- 방법: 실제 앱 컨텍스트(`SpringApplication`, `spring.main.web-application-type=none`), PostgreSQL 18.6 컨테이너, 2회 기동
- 대조군: `options` 없이 기본 마이그레이션(V1~V6)
- 시험군: 같은 데이터베이스, URL `options=-c statement_timeout=1500 -c lock_timeout=5000`, `SELECT pg_sleep(3)` 한 문장 V99 추가
- 결과: 대조군 V1~V6 전부 적용(V1 baseline 약 0.34 s)
- 시험군: `Migrating schema "public" to version "99 - r1 sleep"` 04:07:27.057 시작, 1.52 s 뒤 04:07:28.575 `Migration ... failed! Changes successfully rolled back.`
- 원인: `PSQLException: ERROR: canceling statement due to statement timeout`
- 결론: **Flyway 마이그레이션 연결은 URL `options` 상속**
- 대조군 후속 실패: 웹 없는 실행의 `HttpSecurity` 빈 부재, 마이그레이션은 그 전 완료, 결론 무영향
- 판단: 별도 Flyway 데이터소스·역할 **현재 불필요**
- 근거: V1~V6 합계 1 s 안쪽, 30 s 한도 대비 충분(V1 baseline 최장 약 0.34 s)
- 30 s 초과 마이그레이션 발생 시: 코드 변경 없이 `spring.flyway.url`(또는 `SPRING_FLYWAY_URL`)·`spring.flyway.user`에 `statement_timeout=0` URL 지정
- 미시험: 이 속성으로 분리되는 범위
- 재검토 조건: 운영 크기 데이터에서 마이그레이션 10 s 초과 또는 `statement_timeout` 취소로 배포 실패

### 동시 승인 시험 간헐 실패 정정

- 증상: CI 1회 `expected 403 but was 409`(검증자 응답)
- 원인(코드 읽기, 결정적 재현): `PayoutDispatchApprovalService.approve` 비transaction, `dispatches.find`(빈 값) 다음 `payouts.find`
- 경쟁: 사이 다른 운영자 commit 시 `payouts.find`가 `APPROVED` 표시
- 결과: "Approved payout has no durable provider intent" 충돌(409)
- 시점: 4-eyes trigger `settlement_payout_operator_action` insert 이전, 행 생성 0건
- 해석: 검증자 거절은 정상, 상태 코드만 403/409
- 시험 변경: 검증자 응답 403 또는 409(2xx 아님)
- 추가 단언: 매 round `PAYOUT_APPROVED`, `PAYOUT_APPROVAL_REPLAYED` 행 actor에 검증자 부재(승인자 단언 유지)
- 시험 클래스: `PayoutOperatorMakerCheckerIntegrationTest`
- 새 시험 `verifierThatReadsNoDispatchAfterTheApproverCommittedGetsConflictWithoutAnyActionRow`: `PayoutDispatchStore`를 `@MockitoSpyBean`으로 감싸 승인자 commit 뒤 첫 `find`만 빈 값 반환, 끼어들기 결정적 재현
- 새 시험 기대: 검증자 응답 409, 승인 행 actor 승인자 1명, 재생 행 0건
- 라운드 확인: `H7_ROUNDS=100`, XML system-out `H7-CONCURRENCY rounds=100 approvedRows=100 outboxRows=100 verifier403=100 verifier409=0 approverConflict409=0 approverAccepted202=200`
- 100 round 자연 발생 409: 0건, 원인 확인은 결정적 시험 담당
- 기본 3 round: `rounds=3 ... verifier403=6`
- 변이 MB1(4-eyes trigger 비활성): 동시 시험 실패(`검증자의 승인은 언제나 거절(403 또는 409)`, 검증자 응답 202)
- 변이 MB2(trigger 비활성 + 상태 단언 `202` 허용): actor 단언 실패(`검증자가 재생 행의 actor가 된 적 없음`, 행에 검증자 계정 존재)
- 복원: 매회 원본 복원, 파일 동일 확인
- 전체 시험 `PayoutOperatorMakerCheckerIntegrationTest`: 15개 통과

## 삭제한 파일의 내용

- 대상: 아래 구동·분석 파일, 저장소 미포함, 작업 폴더 보존(삭제 0건)
- 정본: 위 표
- 이 절 용도: 같은 측정 재현에 필요한 동작, 매개변수, 명령
- 파일 자체: 이 PR 이력에 없음, 아래 명세로 재작성

### 실제 Sandbox 지연 측정기 (파이썬 약 60줄)

- 자격 증명(`PAYPAL_CLIENT_ID`, `PAYPAL_CLIENT_SECRET`, `PAYPAL_BASE_URL`): `.env로컬 산출물`에서 프로세스 안에서만 읽기, 출력·기록 0건
- 연결: HTTPS 1개(keep-alive), 순차 호출, 시작 간격 최소 1/3 s(≤3 req/s)
- 사이클 1: `POST /v1/oauth2/token`(Basic, `grant_type=client_credentials`)
- 사이클 2: `POST /v2/checkout/orders`(`intent=AUTHORIZE`, `purchase_units[0].amount` 10.00 USD)
- 사이클 2(계속): `payment_source.paypal.experience_context`의 `return_url`, `cancel_url`, `user_action=PAY_NOW`, 새 `PayPal-Request-Id`
- 사이클 3: `GET /v2/checkout/orders/{id}`, `POST /v2/checkout/orders/{id}/authorize`(미승인 422 `ORDER_NOT_APPROVED`)
- 사이클 4: `POST /v1/notifications/verify-webhook-signature`(가짜 서명)
- 시간대: 75 사이클, 4개, 간격 약 23~28분
- 총계: 1,500호출, 연산 5종 × 약 300
- 기록 열 1: 시각(epoch), 시간대, 연산, HTTP 상태(예외 -1)
- 기록 열 2: 지연(s), 오류 문자열, 새 연결 여부, load1
- 분석: nearest-rank 백분위(`v[ceil(p·n)-1]`), 3, 5, 10 s 초과 건수
- 시도·불가: 구매자 승인 없는 authorize 성공, capture
- 근거: 카드 `payment_source` 주문 생성 422 `PAYEE_NOT_ENABLED_FOR_CARD_PROCESSING`(Sandbox 가맹점 카드 처리 미활성), 미승인 주문 authorize 422 `ORDER_NOT_APPROVED`, 카드 `confirm-payment-source` 422
- 구매자 승인: 브라우저 필요(`load-tests/paypal-real-fault` Playwright 흐름)
- 운영 게이트: authorize 성공, capture, refund 실제 지연(가맹점 카드 처리 활성 승인 필요)

### 용량 제한 가짜 서버 (파이썬 asyncio 약 280줄)

- 인자: `<PayPal 포트> <제어 포트> <위치 포트> <모델 json>`(127.0.0.1)
- 모델 json: 연산(`token`, `create_order`, `get_order`, `verify_webhook`)별 3a 지연 표본 배열
- 모델 표본: 시간대 1~2, 연산당 150건, 시간대 3~4는 모델 검증 전용
- 처리 모델: 서버마다 worker W, 대기열 Q
- 대기열: worker 유휴 시 즉시, 아니면 FIFO(길이 < Q), Q 만원 시 즉시 503(`OVERLOADED`)
- 서비스 시간: 연산별 모델 복원 추출 × U(0.95, 1.05) × `mult`
- 대기 중 클라이언트 이탈: `dead_queue=drop` 요청 폐기, `dropped_dead` 집계
- 서비스 중 이탈: `aborted`
- 경로 1: `POST /v1/oauth2/token`(즉시; 토큰 만료 32400 s), `GET /v1/latest`(환율; 즉시; KRW 1400)
- 경로 2: `POST /v2/checkout/orders`(`PAYER_ACTION_REQUIRED`, `payer-action` 링크), `GET /v2/checkout/orders/{id}`
- 경로 3: `POST /v1/notifications/verify-webhook-signature`(`SUCCESS`)
- 위치 서버: 고정 서비스 시간 `delay_ms`, `/availability/…`(`{"available":100}`), 예약(`RESERVED`, 2분 뒤 만료)
- 제어 API 1: `/ctl?workers=&queue=&mult=&err=&mode=ok|hang|refuse&dead_queue=drop|keep`, `/loc?workers=&queue=&delay_ms=&mode=`
- 제어 API 2: `/reset`, `GET /stats`
- 제어 API 3: `GET /calls`(호출별 JSON 줄)
- 호출 줄 열: 서버; 도착 시각; 연산; 대기 s; 서비스 s; 결과 `ok|aborted|shed|err503|hang|dropped_dead`
- `mode=hang`: 연결 수락, 3,600 s 무응답
- `mode=refuse`: 수신 소켓 닫기
- `err`: 서비스 전 503 확률

### 시나리오와 매개변수

- 기준(`none`): PayPal worker 16, 대기열 64, `mult=1`
- 기준 시각: 장애 시작 T = 5 s, 끝 25 s, 총 40 s + 6 s 추가 표집(복구 worker 호출)
- `step`: worker 1000, 대기열 1000(사실상 무제한), 장애 구간 `mult=8`
- `cap`: worker 16에서 4(대기열 64 유지, 대기 지연 상승), 장애 끝 16 복귀
- `hang`: 장애 구간 `mode=hang`
- `flap`: `mult=8`·`mult=1` 5 s씩 두 번(5~10 s, 15~20 s 느림)
- `brown`: `err=0.3`, `mult=3`
- `refuse`: 장애 구간 수신 소켓 닫기
- 위치 `locslow`: 장애 구간 `delay_ms=5000`(읽기 상한 2 s, h = 2 s), worker 64, 대기열 256
- 앱(칸마다 새 JVM, `-Xms1g -Xmx1g`): `atlas.payment.provider=paypal`, PayPal·Frankfurter 기준 URL 모두 가짜 서버, `ATLAS_PAYPAL_LOCAL_PROXY_ENABLED=true`
- 인증 제한: `ATLAS_AUTH_THROTTLE_*_LIMIT=1000000`(구매자 로그인 180건, 한 출처)
- 복구 worker 초기 지연: `PT10S`
- 관리 포트: `management.server.port` 별도
- 기타: `server.tomcat.mbeanregistry.enabled=true`, 프로파일 `observability`
- 위치 칸만: `atlas.order-inventory-reservation.enabled=true`, 위치 endpoint, 그 밖 false(checkout이 위치 서비스 호출, 구매자 칸은 로컬 재고)

### 시드와 부하 (파이썬 약 70줄 + k6 약 110줄)

- 시드: `POST /api/auth/signup`(이메일 `k6-exp109-<역할>-<i>@example.test`, 비밀번호 실행마다 무작위 12~128자)
- 인증: 메일함(Mailpit) `one-time token:` 줄, `POST /api/auth/verify-email`
- 데이터 1: Seller 1명 `POST /api/sellers`, 상품 1
- 데이터 2: SKU 1(`priceWon` 10000, `initialStock` 1,000,000)
- 데이터 3: 구매자 180명
- DB: 시드 `atlas_seed`, 칸마다 `CREATE DATABASE atlas_run TEMPLATE atlas_seed`
- k6: `constant-arrival-rate` 3개 동시 40 s
- 카탈로그: `GET /api/products?limit=20` 20/s
- 구매자 세션 8/s 1: `PUT /api/buyers/{ref}/cart/items/{seller}/{sku}`
- 구매자 세션 8/s 2: `POST /api/buyers/{ref}/cart/checkout`(`Idempotency-Key` 호출마다 새 값)
- 구매자 세션 8/s 3: `POST /api/checkouts/{id}/payment`
- 장애 주입기: 제어 API 시각 호출, 시작 시각 `T0` 로그
- 위치 칸: 세션 대신 `POST /api/internal/order-inventory/reservations`(`X-Atlas-Service-Token`)
- 위치 칸(계속): 호출마다 새 `Idempotency-Key`, 새 `orderId`, 20·40/s
- 결제 응답: `paymentState`(`AUTHORIZATION_PENDING` = 성공, `UNKNOWN`)를 `pay_dur` 태그로 기록
- 표집기: 1 Hz `/actuator/prometheus`의 `tomcat_threads_busy_threads`, `tomcat_threads_current_threads`, `hikaricp_connections_active|pending`, 가짜 서버 `/stats`를 JSON 줄 기록
- 칸 끝 1: `/calls`, `payment_attempt`(`payment_phase`, `state`별), `payment_recovery_job`(`status`별)
- 칸 끝 2: `measure-lock.sh status`, load1(시작·끝)
- 분석 구간: 요청 시작 시각(완료 − 지연) 기준 T0
- 구간: 기준(0~5 s), 장애, 복구
- D: 장애 시작 + 3 s~장애 끝, (지연 > 1 s 또는 비2xx) 카탈로그 비율
- 복구 s: 장애 끝 뒤 3 s window 결제 성공 ≥ 90%(window당 ≥ 3건) 첫 시각
- 오염: 시작 load1 > 12 또는 시작·끝 `status`에 라벨 `res`, `pool110`(유휴, 다른 팀 PostgreSQL) 외 컨테이너

### 실험용 arm 구현 (자바 약 450줄, 한 클래스, 미포함)

- 기준: `PayPalCallBulkhead`의 `call`/`run`(모든 PayPal HTTP 호출 지점)을 `-Dexp.arm=A0|A1|A3|A4|A5|A6`으로 분기
- 유지: 생성자 서명, `max-concurrent-calls` 설정
- 요청 밖 스레드(`RequestContextHolder.getRequestAttributes() == null`): 전 arm 통과, 통계 제외
- 거절: `action.get()` 전 `onRejected.run()` + `PayPalBusyException`
- A3: 완료 요청 스레드 호출 최근 10개(COUNT_BASED), 나쁨 = 예외 또는 ≥ `exp.slowMs`(2000 ms)
- A3 열림: 10개 충족, 나쁜 비율 ≥ 0.5 → OPEN, 5 s(`exp.openMs`) 전부 거절
- A3 반개방: 시험 호출 3개(`exp.halfOpenCalls`), 나쁜 비율 < 0.5 → CLOSED(window 초기화), 아니면 OPEN
- A3 이전 상태 시작 호출: breaker 무시(통계 집계)
- A4: A3 열림 규칙, OPEN 뒤 RECOVER33(시험 3개, 이후 번호 % 3 == 0만 통과)
- A4 단계: RECOVER67(번호 % 3 != 2), RECOVER100(전부)
- A4 단계 상승: ≥ `exp.stepMs`(5 s), 완료 ≥ 3건, 나쁜 비율 < 0.5
- A4 재개방: 단계 안 (완료 ≥ 3건, 나쁜 비율 ≥ 0.5) 또는 나쁜 완료 ≥ `exp.stepBadAbs`(3)
- A4 RECOVER100 → CLOSED: 같은 조건(설계 문서 HALF_OPEN 대신 OPEN에서 RECOVER33 직행)
- A5: AIMD, 초기 20, 최소 2, 최대 40
- A5 감소: 나쁜 완료 시 × 0.9(최대 `exp.cooldownMs` = 1000 ms 1회)
- A5 증가: 좋은 완료·시작 in-flight ≥ 한도/2 시 + 1/한도(CAS 루프)
- A5 거절: in-flight ≥ floor(한도)
- A5 로그: 정수 변경 시만 `EXPSTATE ... LIMIT->n`(200 ms 1줄)
- A6: 정적 상한(설정 20) permit 선획득(breaker 거절 시 반환), A4 적용
- 관측 상태 전이: `EXPSTATE <epoch ms> <arm> <FROM>-><TO> limit=<n>`
- 관측 1 s: 데몬 스레드 `EXPSTAT <epoch ms> inflight=<n> admitted= rejected= ok= bad= slow= state= limit= bad_ms= busy_ms=`(요청 스레드, 누적)
- `bad_ms`: 예외 종료 호출 지속 시간 합(doomed thread-seconds)
- `busy_ms`: 모든 완료 호출 지속 시간 합
- 위치 상한(`LocationCallBulkhead`, 이 PR 운영 코드): 별도 jar(`atlas.order-inventory-reservation.bulkhead.max-concurrent-calls`)로 측정

### R1 Flyway 연결 옵션 시험 (자바 55줄)

- 시험 클래스 `FlywayConnectionOptionsProbe`(`@Testcontainers`, PostgreSQL 18.6 1개): `SpringApplication(AtlasApplication).run(...)` 2회
- 대조군 인자: `--spring.datasource.url=<컨테이너 URL>&ApplicationName=r1-control`, `--spring.flyway.locations=classpath:db/migration`
- 시험군 인자: URL에 `options=-c%20statement_timeout%3D1500%20-c%20lock_timeout%3D5000`, `--spring.flyway.locations=classpath:db/migration,classpath:db/r1probe`
- 공통 인자: `--spring.main.web-application-type=none`, `--atlas.admission.expiry-poll-interval=PT24H`, `--atlas.orders.expiry-poll-interval=PT24H`
- 반환: 컨텍스트 기동 시 `STARTED`, 예외 시 최내측 원인 클래스·메시지, 결과 2줄을 작업 폴더 텍스트 파일 기록
- `db/r1probe/V99__r1_sleep.sql`: `SELECT pg_sleep(3);` 1줄
- 컴파일러 `-Werror`: `try-with-resources` 미사용 변수 경고 회피 위해 `context.isRunning()` 읽기
- 실행: `./gradlew :atlas-application:test --tests '*FlywayConnectionOptionsProbe' -i`, Flyway 로그 `Migrating schema "public" to version "99 - r1 sleep"` 시작·실패 시각 차이 판독

### 위치 상한 거절 계수기 수집 (칸 실행기 수정)

- 칸 끝, 앱 종료 전 `/actuator/prometheus` 전문 1회, `atlas_inventory_location_bulkhead` 접두 줄을 칸 메타 저장(이름 필터 `includedNames`는 `_total` 접미 counter 이름 불일치로 빈 결과)
- 장애 40/s 칸: 양성 대조 병행

### 실행 명령 (삭제 파일, 이력 미복원, 위 명세로 재작성)

```sh
# 호스트 잠금을 쥔 동안에만
bash .omp/scripts/measure-lock.sh acquire <태그> 40
docker run -d --name <이름> --label atlasexp=res -e POSTGRES_USER=atlas -e POSTGRES_PASSWORD=<로컬 전용> \
  -e POSTGRES_DB=atlas -p 127.0.0.1:<포트>:5432 postgres:18 -c max_connections=200 -c fsync=off
docker run -d --name <이름> --label atlasexp=res -p 127.0.0.1:<SMTP 포트>:1025 -p 127.0.0.1:<API 포트>:8025 axllent/mailpit:latest
# 가짜 서버
python3 fake3.py <PayPal 포트> <제어 포트> <위치 포트> model.json
# 앱(칸마다 새 프로세스)
ATLAS_PAYMENT_PROVIDER=paypal PAYPAL_BASE_URL=http://127.0.0.1:<PayPal 포트> ATLAS_PAYPAL_LOCAL_PROXY_ENABLED=true \
PAYPAL_CLIENT_ID=<가짜> PAYPAL_CLIENT_SECRET=<가짜> PAYPAL_WEBHOOK_ID=<가짜> ATLAS_EXCHANGE_RATE_PROVIDER=frankfurter \
ATLAS_AUTH_THROTTLE_ORIGIN_LIMIT=1000000 ATLAS_AUTH_THROTTLE_SUBJECT_LIMIT=1000000 ATLAS_PAYMENT_RECOVERY_INITIAL_DELAY=PT10S \
java -Xms1g -Xmx1g -Dexp.arm=<A0|A1|A3|A4|A5|A6> -jar <실험 jar> --server.port=<포트> --management.server.port=<관리 포트> \
  --spring.profiles.active=observability --server.tomcat.mbeanregistry.enabled=true \
  --atlas.payment.frankfurter.base-url=http://127.0.0.1:<PayPal 포트> \
  --atlas.payment.paypal.bulkhead.max-concurrent-calls=<A1·A6의 상한> --atlas.payment.paypal.read-timeout=<A2: PT12S, A2b: PT3S>
bash .omp/scripts/measure-lock.sh release <태그>
```
