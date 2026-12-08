package com.example.kintai.domain.payroll.controller;

import com.example.kintai.config.SecurityConfig;
import com.example.kintai.domain.member.dto.MemberDto;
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
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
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
