package com.example.kintai.domain.payroll.service;

import com.example.kintai.domain.attendance.mapper.AttendanceMapper;
import com.example.kintai.domain.payroll.dto.PayrollDto;
import com.example.kintai.domain.payroll.mapper.PayrollMapper;
import com.example.kintai.domain.payroll.dto.PayrollConfirmRequestDto;
import java.time.DayOfWeek;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PayrollPaymentRaceTest {
    private final PayrollMapper mapper = mock(PayrollMapper.class);
    private final PayrollService service = new PayrollService(mapper, mock(AttendanceMapper.class), DayOfWeek.MONDAY);

    private PayrollDto row(long staff, String status) {
        var row = new PayrollDto();
        row.setStoreStaffId(staff);
        row.setPayrollStatus(status);
        return row;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rowRemovedOrReassignedWhileWaitingCannotBePaid(boolean reassigned) {
        when(mapper.findById(5L)).thenReturn(row(8L, "CONFIRMED"));
        when(mapper.findByIdForUpdate(5L)).thenReturn(reassigned ? row(9L, "CONFIRMED") : null);
        assertThatThrownBy(() -> service.payPayroll(5L)).isInstanceOf(IllegalArgumentException.class);
        var order = inOrder(mapper);
        order.verify(mapper).findById(5L);
        order.verify(mapper).lockStoreStaffForUpdate(8L);
        order.verify(mapper).findByIdForUpdate(5L);
        verify(mapper, never()).lockStoreStaffForUpdate(9L);
        verify(mapper, never()).updatePayrollStatusPaid(any(), any());
    }

    @Test
    void confirmationRejectsExpectedGrossPayThatDiffersFromRecalculation() {
        var draft = row(8L, "DRAFT");
        draft.setStoreId(2L);
        draft.setPayrollId(5L);
        draft.setTargetYearMonth("2024-01");
        draft.setRangeStartDate(LocalDate.of(2024, 1, 1));
        draft.setRangeEndDate(LocalDate.of(2024, 1, 31));
        draft.setGrossPay(1000);
        when(mapper.findById(5L)).thenReturn(draft);
        when(mapper.findByIdForUpdate(5L)).thenReturn(draft);
        when(mapper.findByStaffAndMonthForUpdate(8L, "2024-01")).thenReturn(draft);
        var confirmation = new PayrollConfirmRequestDto();
        confirmation.setExpectedGrossPay(1000);

        // No completed attendance remains, so the recalculated gross pay is zero.
        assertThatThrownBy(() -> service.confirmPayroll(5L, confirmation))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("確認額: 1000円, 再計算額: 0円");
        var order = inOrder(mapper);
        order.verify(mapper).lockStoreStaffForUpdate(8L);
        order.verify(mapper).findByIdForUpdate(5L);
        order.verify(mapper).upsertPayroll(any(PayrollDto.class));
        verify(mapper, never()).updatePayrollStatusConfirm(any(), any());
    }

    @Test
    void concurrentPaymentObservedAfterLockIsNotPaidAgain() {
        when(mapper.findById(5L)).thenReturn(row(8L, "CONFIRMED"));
        when(mapper.findByIdForUpdate(5L)).thenReturn(row(8L, "PAID"));
        assertThatThrownBy(() -> service.payPayroll(5L)).isInstanceOf(IllegalStateException.class);
        verify(mapper, never()).updatePayrollStatusPaid(any(), any());
    }
}
