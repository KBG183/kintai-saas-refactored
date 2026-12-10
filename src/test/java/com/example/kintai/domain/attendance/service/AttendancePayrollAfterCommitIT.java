package com.example.kintai.domain.attendance.service;

import com.example.kintai.domain.attendance.dto.AttendanceDto;
import com.example.kintai.domain.attendance.dto.AttendanceModResponseDto;
import com.example.kintai.domain.attendance.dto.AttendanceModReviewDto;
import com.example.kintai.domain.attendance.mapper.AttendanceMapper;
import com.example.kintai.domain.member.mapper.MemberMapper;
import com.example.kintai.domain.payroll.dto.PayrollDto;
import com.example.kintai.domain.payroll.mapper.PayrollMapper;
import com.example.kintai.domain.payroll.service.PayrollService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AttendanceService と実体 PayrollService 間の afterCommit トランザクション境界および労基法37条再計算結合テスト
 */
class AttendancePayrollAfterCommitIT {

    private AttendanceMapper attendanceMapper;
    private MemberMapper memberMapper;
    private PayrollMapper payrollMapper;
    private PayrollService payrollService;
    private AttendanceService attendanceService;
    private TransactionTemplate txTemplate;

    @BeforeEach
    void setUp() {
        attendanceMapper = mock(AttendanceMapper.class);
        memberMapper = mock(MemberMapper.class);
        payrollMapper = mock(PayrollMapper.class);
        payrollService = spy(new PayrollService(payrollMapper, attendanceMapper, DayOfWeek.SUNDAY));
        attendanceService = new AttendanceService(attendanceMapper, memberMapper, payrollService);

        AbstractPlatformTransactionManager txManager = new AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() throws TransactionException {
                return new Object();
            }

            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) throws TransactionException {
            }

            @Override
            protected void doCommit(DefaultTransactionStatus status) throws TransactionException {
            }

            @Override
            protected void doRollback(DefaultTransactionStatus status) throws TransactionException {
            }
        };
        txTemplate = new TransactionTemplate(txManager);
    }

    @Test
    @DisplayName("承認コミット時のみ afterCommit で実体 PayrollService が起動し、労基法37条割増（時間外25%・深夜25%）を再計算すること")
    void triggersRealArticle37RecalculationOnlyAfterCommit() {
        LocalDate workDate = LocalDate.of(2026, 12, 8); // Tuesday (所定労働日)
        AttendanceDto att = stubPendingApproval(workDate, 14, 24, 60); // 14:00-24:00 (休憩60分 -> 実働540分, 時間外60分, 深夜120分)

        PayrollDto draft = new PayrollDto();
        draft.setPayrollId(77L);
        draft.setStoreId(21L);
        draft.setStoreStaffId(11L);
        draft.setTargetYearMonth("2026-12");
        draft.setRangeStartDate(LocalDate.of(2026, 12, 1));
        draft.setRangeEndDate(LocalDate.of(2026, 12, 31));
        draft.setPayrollStatus("DRAFT");

        when(payrollMapper.findDraftPayrollsImpactedByDate(11L, workDate)).thenReturn(List.of(draft));
        when(payrollMapper.countUnresolvedAttendance(eq(11L), any(), any())).thenReturn(0);
        when(payrollMapper.findByStaffAndMonthForUpdate(11L, "2026-12")).thenReturn(draft);
        when(payrollMapper.findHourlyWageForStaffOnDate(11L, workDate)).thenReturn(1200);
        when(payrollMapper.findTransportLimitForStaffOnDate(eq(11L), any())).thenReturn(15000);
        when(payrollMapper.findDailyTransportFeeForStaffOnDate(11L, workDate)).thenReturn(500);
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(11L, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31)))
                .thenAnswer(inv -> List.of(att));

        AttendanceModReviewDto approve = new AttendanceModReviewDto();
        approve.setAction("APPROVE");

        // 1. ロールバック時は afterCommit が発火しないこと
        txTemplate.executeWithoutResult(status -> {
            attendanceService.reviewModification(50L, 30L, approve);
            status.setRollbackOnly();
        });
        verify(payrollService, never()).recalculateDraftPayrollsImpactedByDate(any(), any());
        verify(payrollMapper, never()).upsertPayroll(any(PayrollDto.class));

        // 2. コミット時は afterCommit が発火して実体 PayrollService による労基法37条割増計算が反映されること
        txTemplate.executeWithoutResult(status -> attendanceService.reviewModification(50L, 30L, approve));

        verify(attendanceMapper, org.mockito.Mockito.times(2)).lockStoreStaffForUpdate(11L);
        verify(payrollService).recalculateDraftPayrollsImpactedByDate(11L, workDate);
        ArgumentCaptor<PayrollDto> payrollCaptor = ArgumentCaptor.forClass(PayrollDto.class);
        verify(payrollMapper).upsertPayroll(payrollCaptor.capture());

        PayrollDto recalculated = payrollCaptor.getValue();
        // 時給1,200円: 基本給(540分)=10,800円, 時間外25%(60分)=300円, 深夜25%(120分)=600円, 交通費=500円 -> 総支給=12,200円
        assertEquals(10800, recalculated.getBasePay());
        assertEquals(300, recalculated.getOvertimeAllowance());
        assertEquals(600, recalculated.getNightAllowance());
        assertEquals(0, recalculated.getHolidayAllowance());
        assertEquals(12200, recalculated.getGrossPay());
    }

    @Test
    @DisplayName("afterCommit での給与再計算失敗時でも承認処理の完了自体は阻害しない")
    void approvalRemainsCommittedEvenIfAfterCommitRecalculationThrows() {
        LocalDate workDate = LocalDate.of(2026, 12, 8);
        stubPendingApproval(workDate, 9, 18, 60);
        doThrow(new RuntimeException("simulated recalculation failure"))
                .when(payrollService).recalculateDraftPayrollsImpactedByDate(11L, workDate);

        AttendanceModReviewDto approve = new AttendanceModReviewDto();
        approve.setAction("APPROVE");

        assertDoesNotThrow(() ->
                txTemplate.executeWithoutResult(status -> attendanceService.reviewModification(50L, 30L, approve)));
        verify(attendanceMapper).updateAttendance(any(AttendanceDto.class));
        verify(attendanceMapper).lockStoreStaffForUpdate(11L);
        verify(payrollService).recalculateDraftPayrollsImpactedByDate(11L, workDate);
    }

    @Test
    @DisplayName("法定休日・深夜重複(35%+25%=60%)および月60時間超割増(+25%)の再計算整合性をコミット後に検証する")
    void triggersRealHolidayNightAndOver60RecalculationAfterCommit() {
        LocalDate holidayDate = LocalDate.of(2026, 12, 13); // Sunday (法定休日)
        AttendanceDto holidayAtt = stubPendingApproval(holidayDate, 20, 24, 0); // 20:00-24:00 (240分, 深夜120分)
        holidayAtt.setIsStatutoryHoliday(true);

        List<AttendanceDto> attendances = new java.util.ArrayList<>();
        LocalDate[] eightLongDays = {
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 2),
                LocalDate.of(2026, 12, 3), LocalDate.of(2026, 12, 4),
                LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 8),
                LocalDate.of(2026, 12, 9), LocalDate.of(2026, 12, 10)
        };
        for (int i = 0; i < eightLongDays.length; i++) {
            LocalDate d = eightLongDays[i];
            AttendanceDto att = new AttendanceDto();
            att.setAttendanceId(100L + i);
            att.setStoreId(21L);
            att.setStoreStaffId(11L);
            att.setWorkDate(d);
            att.setClockInAt(d.atTime(6, 0));
            att.setClockOutAt(d.atTime(22, 0));
            att.setNetWorkMinutes(960); // 1日16h (所定480分 + 時間外480分, 週32hのため週40h超過0分)
            att.setNightWorkMinutes(0);
            att.setOvertimeMinutes(480);
            att.setIsStatutoryHoliday(false);
            att.setAttendanceStatus("COMPLETED");
            attendances.add(att);
        }
        attendances.add(holidayAtt);

        PayrollDto draft = new PayrollDto();
        draft.setPayrollId(78L);
        draft.setStoreId(21L);
        draft.setStoreStaffId(11L);
        draft.setTargetYearMonth("2026-12");
        draft.setRangeStartDate(LocalDate.of(2026, 12, 1));
        draft.setRangeEndDate(LocalDate.of(2026, 12, 31));
        draft.setPayrollStatus("DRAFT");

        when(payrollMapper.findDraftPayrollsImpactedByDate(11L, holidayDate)).thenReturn(List.of(draft));
        when(payrollMapper.countUnresolvedAttendance(eq(11L), any(), any())).thenReturn(0);
        when(payrollMapper.findByStaffAndMonthForUpdate(11L, "2026-12")).thenReturn(draft);
        when(payrollMapper.findHourlyWageForStaffOnDate(eq(11L), any())).thenReturn(1200);
        when(payrollMapper.findTransportLimitForStaffOnDate(eq(11L), any())).thenReturn(15000);
        when(payrollMapper.findDailyTransportFeeForStaffOnDate(eq(11L), any())).thenReturn(0);
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(11L, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31)))
                .thenAnswer(inv -> attendances);

        AttendanceModReviewDto approve = new AttendanceModReviewDto();
        approve.setAction("APPROVE");
        txTemplate.executeWithoutResult(status -> attendanceService.reviewModification(50L, 30L, approve));

        ArgumentCaptor<PayrollDto> captor = ArgumentCaptor.forClass(PayrollDto.class);
        verify(payrollMapper).upsertPayroll(captor.capture());
        PayrollDto recalculated = captor.getValue();
        // 法定休日240分(35%)=1,680円, 深夜120分(25%)=600円
        assertEquals(1680, recalculated.getHolidayAllowance());
        assertEquals(600, recalculated.getNightAllowance());
        // 8日*480分(25%)=19,200円 + 月60h超240分(25%)=1,200円 = 20,400円 (法定休日は加算対象外)
        assertEquals(20400, recalculated.getOvertimeAllowance());
    }

    private AttendanceDto stubPendingApproval(LocalDate workDate, int startHour, int endHour, int breakMinutes) {
        AttendanceModResponseDto pending = new AttendanceModResponseDto();
        pending.setModRequestId(50L);
        pending.setAttendanceId(41L);
        pending.setStoreId(21L);
        pending.setStoreStaffId(11L);
        pending.setApprovalStatus("PENDING");
        pending.setWorkDate(workDate);
        pending.setRequestedClockInAt(workDate.atTime(startHour, 0));
        pending.setRequestedClockOutAt(endHour == 24 ? workDate.plusDays(1).atTime(0, 0) : workDate.atTime(endHour, 0));
        pending.setRequestedBreakMinutes(breakMinutes);

        AttendanceDto att = new AttendanceDto();
        att.setAttendanceId(41L);
        att.setStoreId(21L);
        att.setStoreStaffId(11L);
        att.setWorkDate(workDate);
        att.setAttendanceStatus("COMPLETED");

        when(attendanceMapper.findModRequestById(50L)).thenReturn(pending);
        when(attendanceMapper.findModRequestByIdForUpdate(50L)).thenReturn(pending);
        when(memberMapper.findStoreIdByOwnerMemberId(30L)).thenReturn(21L);
        when(attendanceMapper.findMemberIdByStaffId(11L)).thenReturn(999L);
        when(attendanceMapper.isPayrollConfirmedForDate(11L, workDate)).thenReturn(false);
        when(attendanceMapper.updateModRequestReview(eq(50L), eq("APPROVED"), eq(30L), isNull(), any())).thenReturn(1);
        when(attendanceMapper.findModBreaksByRequestId(50L, "REQUESTED")).thenReturn(Collections.emptyList());
        when(attendanceMapper.findByIdForUpdate(41L)).thenReturn(att);
        return att;
    }
}
