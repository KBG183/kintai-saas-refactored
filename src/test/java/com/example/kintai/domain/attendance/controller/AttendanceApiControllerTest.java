package com.example.kintai.domain.attendance.controller;

import com.example.kintai.config.SecurityConfig;
import com.example.kintai.domain.attendance.dto.AttendanceModResponseDto;
import com.example.kintai.domain.attendance.service.AttendanceService;
import com.example.kintai.domain.member.dto.MemberDto;
import com.example.kintai.global.security.CustomAccessDeniedHandler;
import com.example.kintai.global.security.CustomAuthenticationEntryPoint;
import com.example.kintai.global.security.CustomAuthenticationSuccessHandler;
import com.example.kintai.global.security.CustomUserDetails;
import com.example.kintai.global.security.CustomUserDetailsService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AttendanceApiController.class)
@Import({SecurityConfig.class, CustomAccessDeniedHandler.class, CustomAuthenticationEntryPoint.class})
class AttendanceApiControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AttendanceService attendanceService;

    @MockitoBean
    private CustomUserDetailsService userDetailsService;

    @MockitoBean
    private CustomAuthenticationSuccessHandler successHandler;

    @Test
    @DisplayName("STAFF can submit mod-request and query own mod-requests, but is forbidden from owner endpoints")
    void staffAndOwnerBoundariesAreStrictlyEnforced() throws Exception {
        CustomUserDetails staff = createUser(101L, 11L, 21L, "ROLE_STAFF");
        CustomUserDetails owner = createUser(201L, null, 21L, "ROLE_OWNER");

        String modPayload = """
                {
                  "workDate": "2026-12-05",
                  "requestedClockInAt": "2026-12-05T09:00:00",
                  "requestedClockOutAt": "2026-12-05T18:00:00",
                  "requestedBreakMinutes": 60,
                  "reason": "打刻漏れ修正"
                }
                """;

        when(attendanceService.requestModification(any())).thenReturn(500L);
        when(attendanceService.getMyModRequests(11L, null)).thenReturn(List.of(new AttendanceModResponseDto()));

        // STAFF: /mod-request (200) and /mod-requests/my (200)
        mockMvc.perform(post("/api/attendance/mod-request")
                        .with(user(staff))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(modPayload))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/attendance/mod-requests/my")
                        .param("staffId", "9999")
                        .with(user(staff))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk());
        verify(attendanceService).getMyModRequests(11L, null);

        // STAFF: /mod-requests (403) and /review (403)
        mockMvc.perform(get("/api/attendance/mod-requests")
                        .with(user(staff))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/attendance/mod-requests/500/review")
                        .with(user(staff))
                        .with(csrf())
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"APPROVE\"}"))
                .andExpect(status().isForbidden());

        // OWNER: /mod-request (403) and /mod-requests/my (403)
        mockMvc.perform(post("/api/attendance/mod-request")
                        .with(user(owner))
                        .with(csrf())
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(modPayload))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/attendance/mod-requests/my")
                        .with(user(owner))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());

        // OWNER: /mod-requests (200) and /review (200)
        when(attendanceService.getModRequests(21L, "PENDING")).thenReturn(List.of());
        mockMvc.perform(get("/api/attendance/mod-requests")
                        .param("status", "PENDING")
                        .with(user(owner))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/attendance/mod-requests/500/review")
                        .with(user(owner))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"APPROVE\"}"))
                .andExpect(status().isOk());
        verify(attendanceService).reviewModification(eq(500L), eq(201L), any());
    }

    @Test
    @DisplayName("POST review without CSRF token is rejected with 403")
    void reviewWithoutCsrfTokenIsForbidden() throws Exception {
        CustomUserDetails owner = createUser(201L, null, 21L, "ROLE_OWNER");

        mockMvc.perform(post("/api/attendance/mod-requests/500/review")
                        .with(user(owner))
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"APPROVE\"}"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(attendanceService);
    }

    private CustomUserDetails createUser(Long memberId, Long storeStaffId, Long storeId, String role) {
        MemberDto member = new MemberDto();
        member.setMemberId(memberId);
        member.setEmail(role.toLowerCase() + "@example.com");
        member.setName("テストユーザー");
        member.setRole(role);
        member.setIsActive(true);
        return new CustomUserDetails(member, storeStaffId, storeId);
    }
}
