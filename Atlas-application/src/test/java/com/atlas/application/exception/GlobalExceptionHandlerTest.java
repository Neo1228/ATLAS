package com.atlas.application.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.admission.exception.AdmissionException;
import com.atlas.order.exception.CartException;
import com.atlas.catalog.exception.CatalogException;
import com.atlas.inventory.exception.InventoryException;
import com.atlas.order.exception.OrderException;
import com.atlas.payment.exception.PaymentException;
import com.atlas.settlement.exception.SettlementException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.util.UUID;
import org.slf4j.MDC;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.server.ResponseStatusException;

class GlobalExceptionHandlerTest {

    private static ObjectProvider<MeterRegistry> providerOf(MeterRegistry registry) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("meters", registry);
        return beans.getBeanProvider(MeterRegistry.class);
    }

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler(providerOf(meters));

    @Test
    void malformedUuidPathVariableMapsToSafeClientError() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new UuidPathController())
                .setControllerAdvice(handler)
                .build();

        String responseBody = mockMvc.perform(get("/uuid-path/not-a-valid-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.detail").value("요청 정보를 확인해 주세요."))
                .andReturn()
                .getResponse()
                .getContentAsString();

        assertThat(responseBody)
                .doesNotContain("not-a-valid-uuid", "MethodArgumentTypeMismatchException", "UUID");
    }

    @Test
    void errorResponseIncludesRequestIdFromCurrentRequestContext() {
        MDC.put("requestId", "request-123");
        try {
            var response = handler.moduleException(new OrderException(
                    OrderException.Code.CONFLICT, "Conflict"));
            assertThat(response.getBody().getProperties()).containsEntry("requestId", "request-123");
        } finally {
            MDC.remove("requestId");
        }
    }

    @Test
    void onlyTheRefundCapGuardIntegrityViolationBecomesConflictAndOtherIntegrityViolationsStayInternalErrors() {
        var guard = handler.dataIntegrityViolation(new DataIntegrityViolationException("commit failed",
                new SQLException("ERROR: payment_refund_exceeds_capture attempt=x refunded_won=1 capture_won=0",
                        "23000")));
        var unrelated = handler.dataIntegrityViolation(new DataIntegrityViolationException("duplicate",
                new SQLException("ERROR: duplicate key value violates unique constraint", "23505")));
        var unmarked = handler.dataIntegrityViolation(new DataIntegrityViolationException("generic",
                new SQLException("ERROR: some other integrity violation", "23000")));

        assertThat(guard.getStatusCode().value()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(guard.getBody().getProperties()).containsEntry("code", "REFUND_EXCEEDS_CAPTURE");
        assertThat(unrelated.getStatusCode().value()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR.value());
        assertThat(unmarked.getStatusCode().value()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR.value());
        assertThat(meters.get("atlas.payment.refund.cap.guard.violations").counter().count()).isEqualTo(1.0);
    }

    @Test
    void connectionPoolExhaustionIsServiceUnavailableWithRetryAfterAndNoInternalDetail() {
        var response = handler.capacityUnavailable(new CannotCreateTransactionException(
                "HikariPool-1 - Connection is not available, request timed out after 505ms"));

        assertThat(response.getStatusCode().value()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.value());
        assertThat(response.getBody().getProperties()).containsEntry("code", "SERVICE_UNAVAILABLE");
        assertThat(Integer.parseInt(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)))
                .isBetween(1, 3);
        assertThat(response.getBody().getDetail()).doesNotContain("Hikari");
    }

    @Test
    void unexpectedErrorsUseAStableProblemCodeWithoutExposingExceptionDetails() {
        var response = handler.handleUnexpected(new IllegalStateException("database password leaked"));

        assertThat(response.getStatusCode().value()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR.value());
        assertThat(response.getBody().getProperties()).containsEntry("code", "INTERNAL_ERROR");
        assertThat(response.getBody().getDetail())
                .isEqualTo("서버에서 요청을 처리하지 못했습니다. 요청 ID를 고객 지원에 전달해 주세요.")
                .doesNotContain("database password leaked");
    }
    @Test
    void serverErrorResponseIsSanitizedAndMappedToInternalError() {
        var response = handler.handleUnexpected(new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, "provider detail should stay server-side"));

        assertThat(response.getStatusCode().value()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR.value());
        assertThat(response.getBody().getProperties()).containsEntry("code", "INTERNAL_ERROR");
        assertThat(response.getBody().getDetail())
                .isEqualTo("서버에서 요청을 처리하지 못했습니다. 요청 ID를 고객 지원에 전달해 주세요.")
                .doesNotContain("provider detail");
    }


    @Test
    void applicationExceptionKeepsTheStatusAndCodeThatTheHttpExceptionUsedToProduce() {
        // 서비스가 던지던 ResponseStatusException(400/404/409)의 응답 계약(상태와 code)을 그대로 지킨다.
        var invalid = handler.moduleException(new ApplicationException(ApplicationException.Code.INVALID_REQUEST, "bad"));
        assertThat(invalid.getStatusCode().value()).isEqualTo(400);
        assertThat(invalid.getBody().getProperties()).containsEntry("code", "INVALID_REQUEST");

        var missing = handler.moduleException(new ApplicationException(ApplicationException.Code.NOT_FOUND, "none"));
        assertThat(missing.getStatusCode().value()).isEqualTo(404);
        assertThat(missing.getBody().getProperties()).containsEntry("code", "RESOURCE_NOT_FOUND");

        var conflict = handler.moduleException(new ApplicationException(ApplicationException.Code.CONFLICT, "dup"));
        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(conflict.getBody().getProperties()).containsEntry("code", "CONFLICT");
        assertThat(conflict.getBody().getDetail()).doesNotContain("dup");

        // 같은 입력을 예전 방식(ResponseStatusException)으로 던졌을 때와 상태와 code가 같다.
        var legacy = handler.handleUnexpected(new ResponseStatusException(HttpStatus.NOT_FOUND, "none"));
        assertThat(legacy.getStatusCode()).isEqualTo(missing.getStatusCode());
        assertThat(legacy.getBody().getProperties().get("code")).isEqualTo(missing.getBody().getProperties().get("code"));
    }

    @Test
    void paymentNotFoundAndConflictKeepTheStatusAndCodeTheOperatorServicesUsedToReturn() {
        var missing = handler.moduleException(new PaymentException(
                PaymentException.Code.NOT_FOUND, "retry event not found"));
        assertThat(missing.getStatusCode().value()).isEqualTo(404);
        assertThat(missing.getBody().getProperties()).containsEntry("code", "RESOURCE_NOT_FOUND");

        var conflict = handler.moduleException(new PaymentException(
                PaymentException.Code.CONFLICT, "requeue limit"));
        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(conflict.getBody().getProperties()).containsEntry("code", "CONFLICT");
    }

    @Test
    void settlementCodesMapToTheStatusAndCodeTheBalanceReportOperatorReturns() {
        var invalid = handler.moduleException(new SettlementException(SettlementException.Code.INVALID_REQUEST, "bad"));
        assertThat(invalid.getStatusCode().value()).isEqualTo(400);
        assertThat(invalid.getBody().getProperties()).containsEntry("code", "INVALID_REQUEST");

        var conflict = handler.moduleException(new SettlementException(SettlementException.Code.CONFLICT, "dup"));
        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(conflict.getBody().getProperties()).containsEntry("code", "CONFLICT");

        // 이전에는 운영자 서비스가 ApplicationException(NOT_FOUND)으로 RESOURCE_NOT_FOUND를 냈다.
        // 모듈 예외로 옮기면서 같은 정산 예외를 쓰는 지급 운영 API와 같은 NOT_FOUND code를 쓴다.
        var missing = handler.moduleException(new SettlementException(SettlementException.Code.NOT_FOUND, "none"));
        assertThat(missing.getStatusCode().value()).isEqualTo(404);
        assertThat(missing.getBody().getProperties()).containsEntry("code", "NOT_FOUND");
    }

    @Test
    void moduleExceptionCodesMapToStableClientStatuses() {
        var invalid = handler.moduleException(new AdmissionException(
                AdmissionException.Code.INVALID_REQUEST, "invalid ticket request"));
        assertThat(invalid.getStatusCode().value()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(invalid.getBody().getProperties()).containsEntry("code", "INVALID_REQUEST");

        assertThat(invalid.getBody().getDetail()).isEqualTo("요청 정보를 확인해 주세요.");
        var missing = handler.moduleException(new OrderException(OrderException.Code.NOT_FOUND, "missing order"));
        assertThat(missing.getStatusCode().value()).isEqualTo(HttpStatus.NOT_FOUND.value());
        assertThat(missing.getBody().getProperties()).containsEntry("code", "ORDER_NOT_FOUND");
        assertThat(missing.getBody().getDetail()).isEqualTo("요청한 정보를 찾을 수 없습니다.");
    }

    @Test
    void expiredFxQuoteReturnsTheExistingRetryContractWithoutLeakingProviderDetails() {
        var response = handler.moduleException(new PaymentException(
                PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE, "Exchange-rate quote is unavailable or expired"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isIn("1", "2", "3");
        assertThat(response.getBody().getProperties()).containsEntry("code", "PAYMENT_PROVIDER_UNAVAILABLE");
        assertThat(response.getBody().getDetail()).doesNotContain("Exchange-rate");
    }

    @Test
    void providerUnavailableUsesKoreanRetryGuidanceAndStableCode() {
        var response = handler.moduleException(new PaymentException(
                PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE, "PayPal API request failed"));

        assertThat(response.getStatusCode().value()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.value());
        assertThat(response.getBody().getProperties()).containsEntry("code", "PAYMENT_PROVIDER_UNAVAILABLE");
        assertThat(response.getBody().getDetail())
                .isEqualTo("결제 서비스에 일시적으로 연결할 수 없습니다. 결제 상태를 확인한 뒤 같은 요청으로 다시 시도해 주세요.")
                .doesNotContain("PayPal API request failed");
    }

    @Test
    void catalogCartAndInventoryErrorsUseStableProblemCodes() {
        var missingCart = handler.moduleException(new CartException(CartException.Code.NOT_FOUND, "missing cart"));
        assertThat(missingCart.getStatusCode().value()).isEqualTo(HttpStatus.NOT_FOUND.value());
        assertThat(missingCart.getBody().getProperties()).containsEntry("code", "CART_NOT_FOUND");

        var cartConflict = handler.moduleException(
                new CartException(CartException.Code.CONFLICT, "cart merge confirmation required"));
        assertThat(cartConflict.getStatusCode().value()).isEqualTo(HttpStatus.CONFLICT.value());

        assertThat(cartConflict.getBody().getProperties()).containsEntry("code", "CONFLICT");
        var missingCatalogItem = handler.moduleException(
                new CatalogException(CatalogException.Code.NOT_FOUND, "missing product"));
        assertThat(missingCatalogItem.getStatusCode().value()).isEqualTo(HttpStatus.NOT_FOUND.value());
        assertThat(missingCatalogItem.getBody().getProperties()).containsEntry("code", "CATALOG_RESOURCE_NOT_FOUND");

        var insufficientStock = handler.moduleException(
                new InventoryException(InventoryException.Code.INSUFFICIENT_STOCK, "insufficient stock"));
        assertThat(insufficientStock.getStatusCode().value()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(insufficientStock.getBody().getProperties()).containsEntry("code", "INSUFFICIENT_STOCK");
    }
    @Test
    void unavailableProductMapsToConflictWithStableCode() {
        var response = handler.moduleException(new CatalogException(
                CatalogException.Code.PRODUCT_NOT_ORDERABLE, "Product is unavailable"));
        assertThat(response.getStatusCode().value()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(response.getBody().getProperties()).containsEntry("code", "PRODUCT_NOT_ORDERABLE");
    }


    @Test
    void settlementErrorsMapToStableClientStatuses() {
        var invalid = handler.moduleException(new SettlementException(
                SettlementException.Code.INVALID_REQUEST, "Invalid statement request"));
        assertThat(invalid.getStatusCode().value()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(invalid.getBody().getProperties()).containsEntry("code", "INVALID_REQUEST");

        var conflict = handler.moduleException(new SettlementException(
                SettlementException.Code.CONFLICT, "Capture facts conflict"));
        assertThat(conflict.getStatusCode().value()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(conflict.getBody().getProperties()).containsEntry("code", "CONFLICT");
    }

    @Test
    void unreadableRequestBodyIsAClientErrorNotAnInternalError() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new EnumBodyController())
                .setControllerAdvice(handler)
                .build();
        for (String body : new String[] {"{\"kind\":\"BOGUS\"}", "{not-json"}) {
            mockMvc.perform(post("/enum-body").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
    }

    @RestController
    static class UuidPathController {

        @GetMapping("/uuid-path/{id}")
        public String find(@PathVariable UUID id) {
            return id.toString();
        }
    }
    enum Kind { A, B }

    record KindBody(Kind kind) { }

    @RestController
    static class EnumBodyController {
        @PostMapping("/enum-body")
        public String accept(@RequestBody KindBody body) {
            return String.valueOf(body.kind());
        }
    }
}
