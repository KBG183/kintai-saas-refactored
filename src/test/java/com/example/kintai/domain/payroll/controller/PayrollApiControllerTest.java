package com.example.kintai.domain.payroll.controller;

import com.example.kintai.config.SecurityConfig;
import com.example.kintai.domain.member.dto.MemberDto;
import com.example.kintai.domain.payroll.dto.PayrollDetailResponseDto;
import com.example.kintai.domain.payroll.dto.PayrollDto;
import com.example.kintai.domain.payroll.service.PayrollService;
import com.example.kintai.domain.payroll.util.PayrollExcelExporter;
import com.example.kintai.global.security.CustomAccessDeniedHandler;
import com.example.kintai.global.security.CustomAuthenticationEntryPoint;
import com.example.kintai.global.security.CustomAuthenticationSuccessHandler;
import com.example.kintai.global.security.CustomUserDetails;
import com.example.kintai.global.security.CustomUserDetailsService;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.ByteArrayInputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(PayrollApiController.class)
@Import({SecurityConfig.class, CustomAccessDeniedHandler.class, CustomAuthenticationEntryPoint.class})
class PayrollApiControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PayrollService payrollService;

    @MockitoBean
    private CustomUserDetailsService userDetailsService;

    @MockitoBean
    private CustomAuthenticationSuccessHandler successHandler;

    @Test
    @DisplayName("Unauthenticated caller is rejected from Excel export")
    void unauthenticatedExcelRequestIsRejected() throws Exception {
        mockMvc.perform(get("/api/payroll/excel")
                        .accept(MediaType.APPLICATION_JSON)
                        .param("storeId", "1")
                        .param("yearMonth", "2026-12"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(payrollService);
    }

    @Test
    @DisplayName("ROLE_STAFF caller is denied from Excel export")
    void staffIsDeniedFromExcelExport() throws Exception {
        mockMvc.perform(get("/api/payroll/excel")
                        .with(user(principal("ROLE_STAFF", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON)
                        .param("storeId", "1")
                        .param("yearMonth", "2026-12"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(payrollService);
    }

    @Test
    @DisplayName("Owner of another store is denied from Excel export (IDOR protection)")
    void foreignStoreOwnerIsDeniedFromExcelExport() throws Exception {
        mockMvc.perform(get("/api/payroll/excel")
                        .with(user(principal("ROLE_OWNER", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON)
                        .param("storeId", "2")
                        .param("yearMonth", "2026-12"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(payrollService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-13", "2026/12", "bad", ""})
    @DisplayName("Invalid yearMonth returns 400 before invoking service")
    void invalidYearMonthReturnsBadRequest(String invalidYearMonth) throws Exception {
        mockMvc.perform(get("/api/payroll/excel")
                        .with(user(principal("ROLE_OWNER", 1L, 10L)))
                        .param("storeId", "1")
                        .param("yearMonth", invalidYearMonth))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(payrollService);
    }

    @Test
    @DisplayName("Same-store owner receives valid XLSX workbook with security headers")
    void ownerDownloadsValidExcelWorkbook() throws Exception {
        PayrollDto dto = new PayrollDto();
        dto.setPayrollId(1L);
        dto.setStoreId(1L);
        dto.setStoreStaffId(10L);
        dto.setStaffName("Tanaka");
        dto.setPayrollStatus("PAID");
        dto.setBasePay(100000);
        dto.setHolidayAllowance(5000);
        dto.setGrossPay(105000);

        byte[] workbookBytes = PayrollExcelExporter.exportToExcel("2026-12", List.of(dto));
        when(payrollService.exportPayrollToExcel(1L, "2026-12")).thenReturn(workbookBytes);

        MvcResult result = mockMvc.perform(get("/api/payroll/excel")
                        .with(user(principal("ROLE_OWNER", 1L, 10L)))
                        .param("storeId", "1")
                        .param("yearMonth", "2026-12"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE,
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andReturn();

        String contentDisposition = result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION);
        assertThat(contentDisposition).contains("filename=\"payroll_202612.xlsx\"");
        assertThat(contentDisposition).contains("filename*=UTF-8''");

        byte[] responseBytes = result.getResponse().getContentAsByteArray();
        assertThat(responseBytes.length).isGreaterThan(4);
        assertThat(responseBytes[0]).isEqualTo((byte) 'P');
        assertThat(responseBytes[1]).isEqualTo((byte) 'K');

        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(responseBytes))) {
            assertThat(wb.getSheetAt(0).getSheetName()).isEqualTo("給与台帳_2026-12");
        }
        verify(payrollService).exportPayrollToExcel(1L, "2026-12");
    }

    @Test
    @DisplayName("Missing payrollId on detail endpoint returns 403 without leaking existence")
    void missingPayrollHeaderReturnsForbiddenInsteadOfServerError() throws Exception {
        when(payrollService.getPayrollHeader(999L))
                .thenThrow(new IllegalArgumentException("存在しない給与データです。(ID: 999)"));

        mockMvc.perform(get("/api/payroll/999/detail")
                        .with(user(principal("ROLE_OWNER", 1L, 10L))))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Unauthenticated caller is rejected from my payroll list and detail")
    void unauthenticatedMyPayrollAndDetailAreRejected() throws Exception {
        mockMvc.perform(get("/api/payroll/my")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/payroll/1/detail")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(payrollService);
    }

    @Test
    @DisplayName("ROLE_OWNER caller is denied from staff-only /api/payroll/my")
    void ownerIsDeniedFromStaffMyPayrolls() throws Exception {
        mockMvc.perform(get("/api/payroll/my")
                        .with(user(principal("ROLE_OWNER", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());
        verifyNoInteractions(payrollService);
    }

    @Test
    @DisplayName("ROLE_STAFF caller retrieves only own payroll list with optional yearMonth filter")
    void staffRetrievesOwnPayrollsOnly() throws Exception {
        PayrollDto dto = new PayrollDto();
        dto.setPayrollId(15L);
        dto.setStoreId(1L);
        dto.setStoreStaffId(10L);
        dto.setStaffName("Sato");
        dto.setTargetYearMonth("2026-12");
        dto.setGrossPay(120000);
        dto.setPayrollStatus("CONFIRMED");

        when(payrollService.getPayrollsByStaff(10L, "2026-12")).thenReturn(List.of(dto));

        mockMvc.perform(get("/api/payroll/my")
                        .with(user(principal("ROLE_STAFF", 1L, 10L)))
                        .param("yearMonth", "2026-12")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data[0].payrollId").value(15))
                .andExpect(jsonPath("$.data[0].storeStaffId").value(10))
                .andExpect(jsonPath("$.data[0].grossPay").value(120000));

        verify(payrollService).getPayrollsByStaff(10L, "2026-12");
    }

    @Test
    @DisplayName("ROLE_STAFF caller with invalid yearMonth on /api/payroll/my returns 400")
    void staffWithInvalidYearMonthOnMyPayrollsReturnsBadRequest() throws Exception {
        mockMvc.perform(get("/api/payroll/my")
                        .with(user(principal("ROLE_STAFF", 1L, 10L)))
                        .param("yearMonth", "2026-13")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(payrollService);
    }

    @Test
    @DisplayName("ROLE_STAFF caller can view own payroll detail")
    void staffCanViewOwnPayrollDetail() throws Exception {
        PayrollDto header = new PayrollDto();
        header.setPayrollId(15L);
        header.setStoreId(1L);
        header.setStoreStaffId(10L);

        PayrollDetailResponseDto detail = new PayrollDetailResponseDto();
        detail.setPayrollId(15L);
        detail.setStoreId(1L);
        detail.setStoreStaffId(10L);
        detail.setStaffName("Sato");
        detail.setTargetYearMonth("2026-12");

        when(payrollService.getPayrollHeader(15L)).thenReturn(header);
        when(payrollService.getPayrollDetail(15L)).thenReturn(detail);

        mockMvc.perform(get("/api/payroll/15/detail")
                        .with(user(principal("ROLE_STAFF", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.payrollId").value(15))
                .andExpect(jsonPath("$.data.storeStaffId").value(10));

        verify(payrollService).getPayrollDetail(15L);
    }

    @Test
    @DisplayName("ROLE_STAFF caller is denied from another staff's payroll detail (IDOR protection)")
    void staffIsDeniedFromOtherStaffPayrollDetail() throws Exception {
        PayrollDto otherStaffHeader = new PayrollDto();
        otherStaffHeader.setPayrollId(22L);
        otherStaffHeader.setStoreId(1L);
        otherStaffHeader.setStoreStaffId(99L);

        when(payrollService.getPayrollHeader(22L)).thenReturn(otherStaffHeader);

        mockMvc.perform(get("/api/payroll/22/detail")
                        .with(user(principal("ROLE_STAFF", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("ROLE_STAFF caller receives 403 when payrollId does not exist")
    void staffReceivesForbiddenOnMissingPayrollDetail() throws Exception {
        when(payrollService.getPayrollHeader(999L))
                .thenThrow(new IllegalArgumentException("存在しない給与データです。(ID: 999)"));

        mockMvc.perform(get("/api/payroll/999/detail")
                        .with(user(principal("ROLE_STAFF", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("ROLE_STAFF caller retrieves all own payrolls when yearMonth is omitted or blank")
    void staffRetrievesAllOwnPayrollsWhenYearMonthOmittedOrBlank() throws Exception {
        when(payrollService.getPayrollsByStaff(10L, null)).thenReturn(List.of());

        mockMvc.perform(get("/api/payroll/my")
                        .with(user(principal("ROLE_STAFF", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        mockMvc.perform(get("/api/payroll/my")
                        .with(user(principal("ROLE_STAFF", 1L, 10L)))
                        .param("yearMonth", "   ")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        verify(payrollService, org.mockito.Mockito.times(2)).getPayrollsByStaff(10L, null);
    }

    @Test
    @DisplayName("ROLE_STAFF caller is denied from POST /api/payroll/my and POST /api/payroll/{id}/detail")
    void staffIsDeniedFromPostOnMyPayrollsAndDetail() throws Exception {
        mockMvc.perform(post("/api/payroll/my")
                        .with(csrf())
                        .with(user(principal("ROLE_STAFF", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/payroll/15/detail")
                        .with(csrf())
                        .with(user(principal("ROLE_STAFF", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());
        verifyNoInteractions(payrollService);
    }

    @Test
    @DisplayName("ROLE_STAFF caller is denied from trailing-slash variants of payroll GET endpoints")
    void staffIsDeniedFromTrailingSlashPayrollEndpoints() throws Exception {
        mockMvc.perform(get("/api/payroll/my/")
                        .with(user(principal("ROLE_STAFF", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/payroll/15/detail/")
                        .with(user(principal("ROLE_STAFF", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());
        verifyNoInteractions(payrollService);
    }

    @Test
    @DisplayName("ROLE_OWNER can view same-store detail and is denied from foreign-store detail")
    void ownerDetailAccessEnforcesStoreIsolation() throws Exception {
        PayrollDto sameStoreHeader = new PayrollDto();
        sameStoreHeader.setPayrollId(30L);
        sameStoreHeader.setStoreId(1L);
        sameStoreHeader.setStoreStaffId(99L);

        PayrollDetailResponseDto detail = new PayrollDetailResponseDto();
        detail.setPayrollId(30L);
        detail.setStoreId(1L);
        detail.setStoreStaffId(99L);

        PayrollDto foreignStoreHeader = new PayrollDto();
        foreignStoreHeader.setPayrollId(31L);
        foreignStoreHeader.setStoreId(2L);
        foreignStoreHeader.setStoreStaffId(88L);

        when(payrollService.getPayrollHeader(30L)).thenReturn(sameStoreHeader);
        when(payrollService.getPayrollDetail(30L)).thenReturn(detail);
        when(payrollService.getPayrollHeader(31L)).thenReturn(foreignStoreHeader);

        mockMvc.perform(get("/api/payroll/30/detail")
                        .with(user(principal("ROLE_OWNER", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payrollId").value(30));

        mockMvc.perform(get("/api/payroll/31/detail")
                        .with(user(principal("ROLE_OWNER", 1L, 10L)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());
    }

    private static CustomUserDetails principal(String role, Long storeId, Long staffId) {
        MemberDto member = new MemberDto();
        member.setMemberId(1L);
        member.setEmail("owner@example.invalid");
        member.setName("Owner");
        member.setRole(role);
        member.setIsActive(true);
        return new CustomUserDetails(member, staffId, storeId);
    }
}
