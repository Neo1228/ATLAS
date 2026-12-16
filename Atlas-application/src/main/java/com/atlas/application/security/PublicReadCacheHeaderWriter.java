package com.atlas.application.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.security.web.header.HeaderWriter;
import org.springframework.util.StringUtils;

/**
 * 공개 읽기 응답에만 캐시 정책을 부여합니다.
 *
 * <p>배경: Spring Security 는 기본적으로 모든 응답에
 * {@code Cache-Control: no-cache, no-store} 를 붙입니다. 인증이 필요 없는 공개 상품
 * 조회에도 그 헤더가 붙어 CDN·프록시가 아무것도 캐시할 수 없었습니다.
 *
 * <p>측정(#395): 요청당 5.84 ms 중 3.92 ms(67%)가 HTTP/프레임워크 처리입니다.
 * 이 비용은 애플리케이션 코드로 줄일 수 없지만, <b>요청을 받지 않게</b> 만들 수는
 * 있습니다. 공개 목록·상세·리뷰는 비로그인 사용자와 로그인 사용자가 같은 응답을
 * 받으므로 공유 캐시에 적합합니다.
 *
 * <p>안전성: 캐시된 목록으로는 주문할 수 없습니다. 주문 가능 판정과 가격 확정은
 * 상세·체크아웃에서 원본을 다시 검증합니다. 다만 목록에는 시간 경계가 있는 판매가격이
 * 있으므로 캐시 TTL 은 1초로 제한하고 stale 응답은 제공하지 않습니다.
 *
 * <p>Spring Security 의 기본 cache-control writer 는 아래에서 끕니다. 그러므로 이
 * writer 는 공개 경로에만 public 을 붙이는 것뿐 아니라, 나머지 모든 응답에
 * {@code no-store} 를 명시적으로 다시 붙여야 합니다. Authorization 헤더가 있는
 * 공개 경로도 공유 캐시에 넣지 않습니다(향후 개인화가 추가될 때의 방어선).
 */
public class PublicReadCacheHeaderWriter implements HeaderWriter {
    /** 공유 캐시(CDN·프록시)용 초. 짧게 두어 상품 변경이 빨리 반영되게 한다. */
    static final int SHARED_MAX_AGE_SECONDS = 1;
    private final boolean saleFreshness;

    public PublicReadCacheHeaderWriter() {
        this(false);
    }

    public PublicReadCacheHeaderWriter(boolean saleFreshness) {
        this.saleFreshness = saleFreshness;
    }

    @Override
    public void writeHeaders(HttpServletRequest request, HttpServletResponse response) {
        // 공개 경로라도 4xx/5xx 를 공유 캐시에 저장하지 않는다. 특히 404 는
        // 상품이 새로 생성되거나 공개 전환된 뒤에도 stale-negative 캐시가 남을 수 있다.
        if (isPublicRead(request, saleFreshness) && response.getStatus() == HttpServletResponse.SC_OK) {
            response.setHeader(HttpHeaders.CACHE_CONTROL,
                    "public, max-age=0, s-maxage=" + SHARED_MAX_AGE_SECONDS);
            // Cache key 에 Authorization 을 포함한다. 공유 캐시가 먼저 응답하면
            // origin 의 bypass 로직은 실행되지 않으므로, Vary 로 익명 변형과
            // Authorization 변형을 분리해야 한다.
            response.addHeader(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION);
            response.addHeader(HttpHeaders.VARY, HttpHeaders.ACCEPT_ENCODING);
            response.addHeader(HttpHeaders.VARY, "Cookie");
            response.setHeader("Pragma", null);
            response.setHeader("Expires", null);
            return;
        }
        // Security 기본 writer 를 껐으므로 사용자별·인증 실패 응답에 no-store 를 직접 보장한다.
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, max-age=0, must-revalidate");
        response.setHeader("Pragma", "no-cache");
        response.setDateHeader("Expires", 0L);
    }

    /**
     * 공개 읽기 경로인지 판정합니다.
     *
     * <p>GET 만 대상으로 합니다. 목록·검색·상세·리뷰·캠페인이 여기 해당하며,
     * 인증이 필요한 쓰기·사용자별 경로는 제외됩니다.
     */
    static boolean isPublicRead(HttpServletRequest request) {
        return isPublicRead(request, false);
    }

    private static boolean isPublicRead(HttpServletRequest request, boolean saleFreshness) {
        if (!"GET".equals(request.getMethod())) return false;
        if (StringUtils.hasText(request.getHeader(HttpHeaders.AUTHORIZATION))
                || StringUtils.hasText(request.getHeader(HttpHeaders.COOKIE))) return false;
        String path = request.getRequestURI();
        if (path == null) return false;
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        Set<String> parameters = request.getParameterMap().keySet();
        if (path.equals("/api/products")) {
            return parameters.stream().allMatch(Set.of(
                    "sellerId", "query", "categoryId", "minPriceWon", "maxPriceWon", "limit", "cursor")::contains);
        }
        // 검색(ADR-0109)은 목록과 같은 공개 데이터를 같은 1초 상한으로 돌려준다.
        // 이 분기가 없으면 위의 상세 정규식(^/api/products/[^/]+$)에 걸려 q 파라미터
        // 때문에 no-store 가 되고, 가장 비싼 읽기 경로만 공유 캐시에서 빠진다(EXP-139).
        if (path.equals("/api/products/search")) {
            // 할인 경계를 걸친 느린 응답은 생성 후 1초를 더 줄 수 없다. 상세 경로로도 넘기지 않는다.
            if (saleFreshness) return false;
            return parameters.stream().allMatch(Set.of(
                    "q", "minPriceWon", "maxPriceWon", "limit")::contains);
        }
        if (path.matches("^/api/products/[^/]+/reviews$")) {
            return parameters.stream().allMatch(Set.of("limit", "offset")::contains);
        }
        if (path.matches("^/api/products/[^/]+$") || path.matches("^/api/campaigns/[^/]+$")) {
            return parameters.isEmpty();
        }
        return false;
    }
}
