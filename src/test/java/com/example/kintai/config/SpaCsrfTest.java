package com.example.kintai.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import jakarta.servlet.FilterChain;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SpaCsrfTest {
    private final CsrfToken token = new DefaultCsrfToken("X-XSRF-TOKEN", "_csrf", "cookie-token");
    private final SecurityConfig.SpaCsrfTokenRequestHandler handler = new SecurityConfig.SpaCsrfTokenRequestHandler();

    @Test
    void rawHeaderTakesPrecedenceOverFormValue() {
        var request = new MockHttpServletRequest();
        request.addHeader(token.getHeaderName(), token.getToken());
        request.setParameter(token.getParameterName(), "unrelated");
        assertThat(handler.resolveCsrfTokenValue(request, token)).isEqualTo(token.getToken());
    }

    @Test
    void maskedFormTokenRoundTripsWithoutHeader() {
        var request = new MockHttpServletRequest();
        handler.handle(request, new MockHttpServletResponse(), () -> token);
        var exposed = (CsrfToken) request.getAttribute("_csrf");
        String masked = exposed.getToken();
        assertThat(masked).isNotEqualTo(token.getToken());
        request.setParameter(token.getParameterName(), masked);
        assertThat(handler.resolveCsrfTokenValue(request, token)).isEqualTo(token.getToken());
    }

    @ParameterizedTest
    @ValueSource(strings = {"_csrf", "org.springframework.security.web.csrf.CsrfToken"})
    void filterMaterializesDeferredTokenAndContinues(String attribute) throws Exception {
        var request = new MockHttpServletRequest();
        var response = new MockHttpServletResponse();
        var chain = mock(FilterChain.class);
        var deferred = mock(CsrfToken.class);
        request.setAttribute(attribute, deferred);
        new SecurityConfig.CsrfCookieFilter().doFilter(request, response, chain);
        var order = inOrder(deferred, chain);
        order.verify(deferred).getToken();
        order.verify(chain).doFilter(request, response);
    }
}
