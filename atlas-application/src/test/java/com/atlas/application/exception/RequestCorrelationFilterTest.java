package com.atlas.application.exception;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.application.filter.RequestCorrelationFilter;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Nested;
import org.slf4j.Logger;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class RequestCorrelationFilterTest {
    @Test
    void generatesServerOwnedRequestIdAndClearsMdcAfterRequest() throws Exception {
        RequestCorrelationFilter filter = new RequestCorrelationFilter();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/orders");
        request.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, "caller-controlled");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain() {
            @Override
            public void doFilter(ServletRequest request, ServletResponse response) {
                assertThat(MDC.get(RequestCorrelationFilter.REQUEST_ID_MDC_KEY)).isNotEqualTo("caller-controlled");
                assertThat(MDC.get(RequestCorrelationFilter.REQUEST_ID_MDC_KEY)).isNotBlank();
            }
        };

        filter.doFilter(request, response, chain);

        String requestId = response.getHeader(RequestCorrelationFilter.REQUEST_ID_HEADER);
        assertThat(UUID.fromString(requestId)).isNotNull();
        assertThat(request.getAttribute(RequestCorrelationFilter.REQUEST_ID_ATTRIBUTE)).isEqualTo(requestId);
        assertThat(MDC.get(RequestCorrelationFilter.REQUEST_ID_MDC_KEY)).isNull();
    }

    @Nested
    static class SampledFailureLogTest {

        @Test
        void repeatedFailuresOfTheSameTypeLogOneStackPerIntervalAndOneLineOtherwise() {
            Logger logger = mock(Logger.class);
            SampledFailureLog log = new SampledFailureLog(
                    logger, Clock.fixed(Instant.parse("2026-11-23T00:00:00Z"), ZoneOffset.UTC), Duration.ofMinutes(1));

            for (int index = 0; index < 50; index++) {
                log.warn("req", new IllegalStateException("pool exhausted"));
            }

            verify(logger, times(1)).warn(anyString(), eq("req"), anyString(), any(Throwable.class));
            verify(logger, times(49)).warn(anyString(), eq("req"), anyString(), eq("pool exhausted"));
        }

    }
}
