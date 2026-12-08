package com.example.kintai.global.security;

import com.example.kintai.domain.attendance.controller.AttendanceApiController;
import com.example.kintai.domain.attendance.mapper.AttendanceMapper;
import com.example.kintai.domain.attendance.service.AttendanceService;
import com.example.kintai.domain.member.dto.MemberDto;
import com.example.kintai.domain.member.mapper.MemberMapper;
import com.example.kintai.global.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * [HARNESS-004] Cross-Store IDOR & Validation Integration Test (MockMvc + Service Boundary)
 */
@DisplayName("店舗間IDOR認可境界およびバリデーション統合検証 (CrossStoreIdorTest)")
class CrossStoreIdorTest {

    private AttendanceMapper attendanceMapper;
    private MemberMapper memberMapper;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        attendanceMapper = mock(AttendanceMapper.class);
        memberMapper = mock(MemberMapper.class);
        AttendanceService attendanceService = new AttendanceService(
                attendanceMapper,
                memberMapper,
                mock(com.example.kintai.domain.payroll.service.PayrollService.class)
        );
        AttendanceApiController controller = new AttendanceApiController(attendanceService);

        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void authenticate(Long memberId, Long storeId, Long storeStaffId, String role) {
        MemberDto member = new MemberDto();
        member.setMemberId(memberId);
        member.setEmail("user" + memberId + "@example.com");
        member.setPassword("encoded");
        member.setName("Test User");
        member.setRole(role);
        member.setIsActive(true);
        CustomUserDetails principal = new CustomUserDetails(member, storeStaffId, storeId);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    @Test
    @DisplayName("店舗スタッフIDを持たないオーナーによる代理打刻IDOR試行は403 Forbiddenで遮断されること")
    void ownerProxyPunchAttempt_isBlocked() throws Exception {
        authenticate(10L, 1L, null, "ROLE_OWNER");

        mockMvc.perform(post("/api/attendance/punch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"storeId\":2,\"storeStaffId\":999,\"punchType\":\"CLOCK_IN\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("他店舗スタッフを指定した/api/attendance/active参照は403 Forbiddenで遮断されること")
    void crossStoreActiveAttendanceQuery_isBlocked() throws Exception {
        authenticate(10L, 1L, null, "ROLE_OWNER");
        when(memberMapper.findStoreIdByOwnerMemberId(10L)).thenReturn(1L);
        when(attendanceMapper.findStoreIdByStaffId(999L)).thenReturn(2L);

        mockMvc.perform(get("/api/attendance/active")
                        .param("storeStaffId", "999"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("一般スタッフによる管理者強制締めAPI呼出は403 Forbiddenで遮断されること")
    void staffForceCloseAttempt_isBlocked() throws Exception {
        authenticate(20L, 1L, 100L, "ROLE_STAFF");

        mockMvc.perform(post("/api/attendance/50/force-close")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adminReason\":\"unauthorized\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("@Valid不正入力時は500ではなく400 Bad Requestが返却されること")
    void invalidPunchRequest_returnsBadRequest() throws Exception {
        authenticate(20L, 1L, 100L, "ROLE_STAFF");

        var result = mockMvc.perform(post("/api/attendance/punch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"punchType\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).contains("打刻種別を指定してください");
    }
}
