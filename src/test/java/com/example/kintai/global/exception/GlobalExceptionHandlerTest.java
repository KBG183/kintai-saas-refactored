package com.example.kintai.global.exception;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class GlobalExceptionHandlerTest {
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @ParameterizedTest
    @CsvSource({"/api/shifts,text/html", "/shifts,application/json", "/shifts,"})
    void unexpectedFailuresHideInternalDetails(String uri, String accept) throws Exception {
        var request = new MockHttpServletRequest("GET", uri);
        if (accept != null) {
            request.addHeader("Accept", accept);
        }
        var response = handler.handleGeneralException(new Exception("internal marker"), request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        var body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.isSuccess()).isFalse();
        assertThat(body.getMessage()).isNotBlank().doesNotContain("internal marker");
        assertThat(body.getData()).isNull();
    }

    @Test
    void htmlPagePropagatesOriginalExceptionToViewResolver() {
        var request = new MockHttpServletRequest("GET", "/shifts");
        request.addHeader("Accept", "text/html");
        var failure = new Exception("view failed");
        assertThatThrownBy(() -> handler.handleGeneralException(failure, request)).isSameAs(failure);
    }

    @Test
    void statusExceptionWithoutReasonRetainsStatusAndMessage() {
        var failure = new ResponseStatusException(HttpStatus.CONFLICT);
        var response = handler.handleResponseStatusException(failure);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().getMessage()).isEqualTo(failure.getMessage());
    }
}
