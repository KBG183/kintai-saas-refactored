package com.example.kintai.domain.home;

import com.example.kintai.domain.auth.controller.AuthController;
import com.example.kintai.domain.attendance.controller.AttendanceController;
import com.example.kintai.domain.payroll.controller.PayrollController;
import com.example.kintai.domain.shift.controller.ShiftController;
import com.example.kintai.domain.member.dto.MemberDto;
import com.example.kintai.global.security.CustomAuthenticationSuccessHandler;
import com.example.kintai.global.security.CustomUserDetails;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.ui.ExtendedModelMap;

import static org.assertj.core.api.Assertions.*;

class NavigationTest {
    private final ExtendedModelMap model = new ExtendedModelMap();
    private final AuthController login = new AuthController();

    @ParameterizedTest
    @CsvSource({"ROLE_OWNER,/attendance/mod-requests", "ROLE_STAFF,/attendance"})
    void authenticatedEntryPointsAgreeOnDestination(String role, String destination) throws Exception {
        var authentication = new TestingAuthenticationToken("user", null, role);
        assertThat(new HomeController().index(authentication)).isEqualTo("redirect:" + destination);
        assertThat(login.loginView(null, null, null, authentication, model)).isEqualTo("redirect:" + destination);
        var response = new MockHttpServletResponse();
        new CustomAuthenticationSuccessHandler().onAuthenticationSuccess(new MockHttpServletRequest(), response, authentication);
        assertThat(response.getRedirectedUrl()).isEqualTo(destination);
    }

    @Test
    void anonymousLoginShowsLogoutAndDenialMessages() {
        var anonymous = new TestingAuthenticationToken("anonymousUser", null, "ROLE_ANONYMOUS");
        assertThat(new HomeController().index(anonymous)).isEqualTo("redirect:/login");
        assertThat(login.loginView(null, "true", "true", anonymous, model)).isEqualTo("auth/login");
        assertThat(model).containsKeys("logoutMessage", "errorMessage");
    }

    private CustomUserDetails principal(String role, Long staff, Long store) {
        MemberDto member = new MemberDto();
        member.setRole(role);
        member.setName("Aki");
        return new CustomUserDetails(member, staff, store);
    }

    @Test
    void staffViewsUsePrincipalIdentity() {
        var staff = principal("ROLE_STAFF", 8L, 2L);
        assertThat(new AttendanceController().attendancePunchView(staff, model)).isEqualTo("attendance/punch");
        assertThat(model).containsEntry("storeStaffId", 8L).containsEntry("loginUserName", "Aki");
        model.clear();
        assertThat(new ShiftController().shiftCalendarView(staff, model)).isEqualTo("shift/calendar");
        assertThat(model).containsEntry("storeId", 2L).containsEntry("storeStaffId", 8L).containsEntry("role", "ROLE_STAFF");
        assertThatThrownBy(() -> new PayrollController().payrollListView("2026-03", staff, model))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void ownerViewsUseAssignedStoreAndSelectedMonth() {
        var owner = principal("ROLE_OWNER", null, 7L);
        assertThat(new AttendanceController().attendanceModListView(owner, model)).isEqualTo("attendance/mod-list");
        assertThat(model).containsEntry("storeId", 7L);
        model.clear();
        assertThat(new PayrollController().payrollListView("2026-03", owner, model)).isEqualTo("payroll/list");
        assertThat(model).containsEntry("targetYearMonth", "2026-03").containsEntry("storeId", 7L);
    }

    @Test
    void missingAssignmentCannotOpenScopedViews() {
        var owner = principal("ROLE_OWNER", null, null);
        var attendance = new AttendanceController();
        assertThat(attendance.attendancePunchView(owner, model)).isEqualTo("redirect:/login");
        assertThat(attendance.attendanceModListView(owner, model)).isEqualTo("redirect:/login");
        assertThat(new ShiftController().shiftCalendarView(owner, model)).isEqualTo("redirect:/login");
        assertThatThrownBy(() -> new PayrollController().payrollListView(null, owner, model))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(model).isEmpty();
    }
}
