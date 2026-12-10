package com.example.kintai.domain.attendance.service;

import com.example.kintai.domain.attendance.dto.AttendanceModResponseDto;
import com.example.kintai.domain.attendance.dto.AttendanceModReviewDto;
import com.example.kintai.domain.attendance.mapper.AttendanceMapper;
import com.example.kintai.domain.member.mapper.MemberMapper;
import com.example.kintai.domain.payroll.service.PayrollService;
import java.time.LocalDate;
import com.example.kintai.domain.attendance.dto.AttendanceDto;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.access.AccessDeniedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModificationDecisionTest {
    private final AttendanceMapper attendance = mock(AttendanceMapper.class);
    private final MemberMapper members = mock(MemberMapper.class);
    private final PayrollService payroll = mock(PayrollService.class);
    private final AttendanceService service = new AttendanceService(attendance, members, payroll);
    private final LocalDate date = LocalDate.of(2026, 3, 1);

    private final AttendanceModResponseDto request = new AttendanceModResponseDto();

    @BeforeEach
    void pendingRequest() {
        request.setStoreId(2L);
        request.setStoreStaffId(3L);
        request.setApprovalStatus("PENDING");
        request.setWorkDate(date);
        when(members.findStoreIdByOwnerMemberId(9L)).thenReturn(2L);
        when(attendance.findModRequestById(4L)).thenReturn(request);
        when(attendance.findModRequestByIdForUpdate(4L)).thenReturn(request);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {7L})
    void reviewDeniedForNonOwnerOrOwnerOfAnotherStore(Long ownerStoreId) {
        when(members.findStoreIdByOwnerMemberId(9L)).thenReturn(ownerStoreId);

        assertThatThrownBy(() -> review("APPROVE", null)).isInstanceOf(AccessDeniedException.class);
        verify(attendance, never()).lockStoreStaffForUpdate(any());
        verify(attendance, never()).updateModRequestReview(any(), any(), any(), any(), any());
        verifyNoInteractions(payroll);
    }

    @Test
    void approvalRejectsAttendanceFromAnotherStore() {
        request.setAttendanceId(11L);
        request.setRequestedClockInAt(date.atTime(9, 0));
        request.setRequestedClockOutAt(date.atTime(17, 0));
        var record = new AttendanceDto();
        record.setStoreStaffId(3L);
        record.setStoreId(7L);
        record.setWorkDate(date);
        when(attendance.findByIdForUpdate(11L)).thenReturn(record);
        when(attendance.updateModRequestReview(eq(4L), eq("APPROVED"), eq(9L), isNull(), any())).thenReturn(1);

        assertThatThrownBy(() -> review("APPROVE", null)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("勤怠レコードが整合しません");
        verify(attendance, never()).updateAttendance(any());
        verify(attendance, never()).deleteBreaksByAttendanceId(any());
        verifyNoInteractions(payroll);
    }

    @Test
    void approvalStopsWhenPayrollIsConfirmedOrPaidForWorkDate() {
        when(attendance.isPayrollConfirmedForDate(3L, date)).thenReturn(true);

        assertThatThrownBy(() -> review("APPROVE", null)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("給与が確定");
        var order = inOrder(attendance);
        order.verify(attendance).lockStoreStaffForUpdate(3L);
        order.verify(attendance).findModRequestByIdForUpdate(4L);
        order.verify(attendance).isPayrollConfirmedForDate(3L, date);
        verify(attendance, never()).updateModRequestReview(any(), any(), any(), any(), any());
        verifyNoInteractions(payroll);
    }

    private void review(String action, String reason) {
        var decision = new AttendanceModReviewDto();
        decision.setAction(action);
        decision.setRejectReason(reason);
        service.reviewModification(4L, 9L, decision);
    }

    @ParameterizedTest
    @CsvSource({"REJECT,0", "REJECT,501", "APPROVE,1", "UNKNOWN,0"})
    void invalidDecisionNeverWrites(String action, int length) {
        assertThatThrownBy(() -> review(action, "a".repeat(length))).isInstanceOf(IllegalArgumentException.class);
        verify(attendance, never()).updateModRequestReview(any(), any(), any(), any(), any());
        verifyNoInteractions(payroll);
    }

    @Test
    void acceptsAndPersistsTrimmedFiveHundredCharacterReason() {
        String reason = "x".repeat(500);
        when(attendance.updateModRequestReview(eq(4L), eq("REJECTED"), eq(9L), eq(reason), any())).thenReturn(1);
        review(" reject ", " " + reason + " ");
        verify(payroll).recalculateDraftPayrollsImpactedByDate(3L, date);
    }

    @ParameterizedTest
    @CsvSource({"APPROVE,APPROVED,", "REJECT,REJECTED,reason"})
    void lostConditionalUpdateStopsAllDecisionSideEffects(String action, String status, String reason) {
        when(attendance.updateModRequestReview(eq(4L), eq(status), eq(9L), eq(reason), any())).thenReturn(0);
        assertThatThrownBy(() -> review(action, reason)).isInstanceOf(IllegalStateException.class);
        verify(attendance).updateModRequestReview(eq(4L), eq(status), eq(9L), eq(reason), any());
        verify(attendance, never()).findModBreaksByRequestId(any(), any());
        verifyNoInteractions(payroll);
    }
}
