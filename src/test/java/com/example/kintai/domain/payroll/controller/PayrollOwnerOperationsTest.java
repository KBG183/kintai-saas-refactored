package com.example.kintai.domain.payroll.controller;

import com.example.kintai.domain.member.dto.MemberDto;
import com.example.kintai.domain.payroll.dto.PayrollCalculateRequestDto;
import com.example.kintai.domain.payroll.dto.PayrollDto;
import com.example.kintai.domain.payroll.service.PayrollService;
import com.example.kintai.global.security.CustomUserDetails;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PayrollOwnerOperationsTest {
    private final PayrollService payroll = mock(PayrollService.class);
    private final PayrollApiController controller = new PayrollApiController(payroll);

    private CustomUserDetails owner(long store) {
        var member = new MemberDto();
        member.setRole("ROLE_OWNER");
        return new CustomUserDetails(member, null, store);
    }

    @Test
    void listAndCalculationRejectForeignStoreBeforeQuery() {
        var owner = owner(7L);
        var batch = new PayrollCalculateRequestDto();
        batch.setStoreId(8L);
        batch.setTargetYearMonth("2026-01");
        assertThatThrownBy(() -> controller.getPayrollList(8L, "2026-01", owner)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.calculateMonthlyPayroll(batch, owner)).isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(payroll);
    }

    @Test
    void foreignPayrollCannotBeConfirmedOrPaid() {
        var header = new PayrollDto();
        header.setStoreId(8L);
        when(payroll.getPayrollHeader(10L)).thenReturn(header);
        var owner = owner(7L);
        assertThatThrownBy(() -> controller.confirmPayroll(10L, null, owner)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.payPayroll(10L, owner)).isInstanceOf(AccessDeniedException.class);
        verify(payroll, never()).confirmPayroll(any(), any());
        verify(payroll, never()).payPayroll(any());
    }

    @Test
    void storeOwnerCanConfirmAndPayOwnPayroll() {
        var header = new PayrollDto();
        header.setStoreId(7L);
        when(payroll.getPayrollHeader(10L)).thenReturn(header);
        var owner = owner(7L);
        assertThat(controller.confirmPayroll(10L, null, owner).getBody().isSuccess()).isTrue();
        verify(payroll).confirmPayroll(10L, null);
        assertThat(controller.payPayroll(10L, owner).getBody().isSuccess()).isTrue();
        verify(payroll).payPayroll(10L);
    }
}
