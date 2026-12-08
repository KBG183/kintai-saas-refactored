package com.example.kintai.domain.shift.controller;

import com.example.kintai.config.SecurityConfig;
import com.example.kintai.domain.member.dto.MemberDto;
import com.example.kintai.domain.shift.service.ShiftService;
import com.example.kintai.global.exception.GlobalExceptionHandler;
import com.example.kintai.global.security.CustomAccessDeniedHandler;
import com.example.kintai.global.security.CustomAuthenticationEntryPoint;
import com.example.kintai.global.security.CustomAuthenticationSuccessHandler;
import com.example.kintai.global.security.CustomUserDetails;
import com.example.kintai.global.security.CustomUserDetailsService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ShiftApiController.class)
@Import({SecurityConfig.class, CustomAccessDeniedHandler.class, CustomAuthenticationEntryPoint.class, GlobalExceptionHandler.class})
class ShiftApiControllerSecurityTest {
    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ShiftService shiftService;

    @MockitoBean
    private CustomUserDetailsService userDetailsService;

    @MockitoBean
    private CustomAuthenticationSuccessHandler successHandler;

    @ParameterizedTest
    @ValueSource(strings = {"/batch-confirm", "/42/reject"})
    void staffIsDeniedByTheSecurityFilterBeforeReachingTheController(String path) throws Exception {
        mockMvc.perform(shiftRequest(path, "ROLE_STAFF"))
                .andExpect(status().isForbidden())
                .andExpect(result -> assertThat(result.getHandler()).isNull());
        verifyNoInteractions(shiftService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/batch-confirm", "/42/reject"})
    void ownerCanReachTheController(String path) throws Exception {
        mockMvc.perform(shiftRequest(path, "ROLE_OWNER")).andExpect(status().isOk());
        if (path.equals("/batch-confirm")) {
            verify(shiftService).batchConfirmShifts(any(), eq(7L));
        } else {
            verify(shiftService).rejectShift(42L, "memo", 7L);
        }
    }

    @Test
    void staffRequestForAnotherStaffReturns403InsteadOf500() throws Exception {
        MemberDto member = new MemberDto();
        member.setEmail("staff@example.invalid");
        member.setRole("ROLE_STAFF");
        member.setIsActive(true);
        CustomUserDetails principal = new CustomUserDetails(member, 22L, 7L);

        mockMvc.perform(post("/api/shifts/request")
                        .with(user(principal))
                        .cookie(new Cookie("XSRF-TOKEN", "shift-test-token"))
                        .header("X-XSRF-TOKEN", "shift-test-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .content("{\"storeId\":7,\"storeStaffId\":99}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));
        verifyNoInteractions(shiftService);
    }

    private static MockHttpServletRequestBuilder shiftRequest(String path, String role) {
        MemberDto member = new MemberDto();
        member.setEmail("test@example.invalid");
        member.setRole(role);
        member.setIsActive(true);
        CustomUserDetails principal = new CustomUserDetails(member, 22L, 7L);
        String body = path.equals("/batch-confirm") ? "{\"items\":[{\"shiftId\":42}]}" : "{\"ownerMemo\":\"memo\"}";
        return put("/api/shifts" + path).with(user(principal))
                .cookie(new Cookie("XSRF-TOKEN", "shift-test-token")).header("X-XSRF-TOKEN", "shift-test-token")
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON).content(body);
    }
}
