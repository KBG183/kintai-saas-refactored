package com.example.kintai.domain.attendance.service;

import com.example.kintai.domain.attendance.dto.AttendanceBreakDto;
import com.example.kintai.domain.attendance.dto.AttendanceDto;
import com.example.kintai.domain.attendance.dto.AttendanceModRequestDto;
import com.example.kintai.domain.attendance.dto.AttendanceModResponseDto;
import com.example.kintai.domain.attendance.dto.AttendanceModReviewDto;
import com.example.kintai.domain.attendance.dto.AttendancePunchDto;
import com.example.kintai.domain.attendance.mapper.AttendanceMapper;
import com.example.kintai.domain.member.mapper.MemberMapper;
import com.example.kintai.domain.payroll.service.PayrollService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.access.AccessDeniedException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 勤怠管理サービス（打刻ステートマシン・排他制御・IDOR防御）単体テスト
 */
class AttendanceServiceTest {

    private static final Long STAFF = 11L;
    private static final Long STORE = 21L;
    private static final Long REVIEWER = 31L;
    private static final Long ATTENDANCE = 41L;
    private static final Long REQUEST = 51L;

    private AttendanceMapper attendance;
    private MemberMapper members;
    private PayrollService payrollService;
    private AttendanceService service;

    @BeforeEach
    void setUp() {
        attendance = mock(AttendanceMapper.class);
        members = mock(MemberMapper.class);
        payrollService = mock(PayrollService.class);
        service = new AttendanceService(attendance, members, payrollService);
        when(attendance.findStoreIdByStaffId(STAFF)).thenReturn(STORE);
    }

    private AttendancePunchDto punch(String type) {
        AttendancePunchDto dto = mock(AttendancePunchDto.class);
        when(dto.getStoreStaffId()).thenReturn(STAFF);
        when(dto.getStoreId()).thenReturn(STORE);
        when(dto.getPunchType()).thenReturn(type);
        return dto;
    }

    private AttendanceDto existing(String status) {
        AttendanceDto dto = new AttendanceDto();
        dto.setAttendanceId(ATTENDANCE);
        dto.setStoreId(STORE);
        dto.setStoreStaffId(STAFF);
        dto.setClockInAt(LocalDateTime.now().minusHours(4));
        dto.setTotalBreakMinutes(0);
        dto.setAttendanceStatus(status);
        return dto;
    }

    @Test
    @DisplayName("出勤、休憩開始、休憩終了、退勤の順に勤務状態を更新できる")
    void completesPunchSequence() {
        AttendanceDto record = service.punch(punch("CLOCK_IN"));
        assertEquals("WORKING", record.getAttendanceStatus());
        verify(attendance).insertAttendance(record);

        record.setAttendanceId(ATTENDANCE);
        record.setClockInAt(LocalDateTime.now().minusHours(4));
        when(attendance.findActiveAttendance(STAFF)).thenReturn(record);

        assertEquals("ON_BREAK", service.punch(punch("BREAK_START")).getAttendanceStatus());
        assertNotNull(record.getBreakStartAt());

        record.setBreakStartAt(LocalDateTime.now().minusHours(3));
        assertEquals("WORKING", service.punch(punch("BREAK_END")).getAttendanceStatus());
        assertNull(record.getBreakStartAt());
        assertNotNull(record.getBreakEndAt());

        AttendanceBreakDto breakDto = new AttendanceBreakDto(
                LocalDateTime.now().minusHours(3),
                LocalDateTime.now().minusHours(2),
                60
        );
        breakDto.setAttendanceId(ATTENDANCE);
        when(attendance.findBreaksByAttendanceId(ATTENDANCE)).thenReturn(List.of(breakDto));

        assertEquals("COMPLETED", service.punch(punch("CLOCK_OUT")).getAttendanceStatus());
        assertNotNull(record.getClockOutAt());

        var order = inOrder(attendance);
        for (int i = 0; i < 4; i++) {
            order.verify(attendance).lockStoreStaffForUpdate(STAFF);
            order.verify(attendance).findActiveAttendance(STAFF);
        }
    }

    @Test
    @DisplayName("休憩中の退勤では最後の休憩を退勤時刻で終了して集計する")
    void closesOpenBreakAtClockOut() {
        AttendanceDto record = existing("ON_BREAK");
        LocalDateTime start = LocalDateTime.now().minusMinutes(30);
        record.setBreakStartAt(start);
        when(attendance.findActiveAttendance(STAFF)).thenReturn(record);

        List<AttendanceBreakDto> saved = new ArrayList<>();
        doAnswer(call -> {
            saved.add(call.getArgument(0));
            return null;
        }).when(attendance).insertBreak(any(AttendanceBreakDto.class));
        when(attendance.findBreaksByAttendanceId(ATTENDANCE)).thenReturn(saved);

        AttendanceDto result = service.punch(punch("CLOCK_OUT"));

        assertEquals("COMPLETED", result.getAttendanceStatus());
        assertEquals(1, saved.size());
        assertEquals(start, saved.get(0).getBreakStartAt());
        assertEquals(result.getClockOutAt(), saved.get(0).getBreakEndAt());
        assertEquals(result.getClockOutAt(), result.getBreakEndAt());
        assertNull(result.getBreakStartAt());
        assertTrue(result.getTotalBreakMinutes() >= 30);
    }

    @ParameterizedTest
    @CsvSource({
            "NONE, BREAK_START", "NONE, BREAK_END", "NONE, CLOCK_OUT",
            "WORKING, CLOCK_IN", "WORKING, BREAK_END",
            "ON_BREAK, CLOCK_IN", "ON_BREAK, BREAK_START",
            "COMPLETED, BREAK_START", "COMPLETED, BREAK_END", "COMPLETED, CLOCK_OUT"
    })
    @DisplayName("勤務状態と整合しない打刻では勤怠と休憩を更新しない")
    void rejectsInvalidTransition(String status, String type) {
        if (!"NONE".equals(status)) {
            when(attendance.findActiveAttendance(STAFF)).thenReturn(existing(status));
        }

        assertThrows(IllegalStateException.class, () -> service.punch(punch(type)));

        verify(attendance, never()).insertAttendance(any());
        verify(attendance, never()).updateAttendance(any());
        verify(attendance, never()).insertBreak(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"WORKING", "COMPLETED"})
    @DisplayName("他店舗の所有者は未処理および締め済みの勤怠を強制締めできない（IDOR防御）")
    void deniesForceCloseAcrossStores(String status) {
        when(attendance.findById(ATTENDANCE)).thenReturn(existing(status));
        when(attendance.findByIdForUpdate(ATTENDANCE)).thenReturn(existing(status));
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(STORE + 1);

        assertThrows(AccessDeniedException.class,
                () -> service.forceCloseAttendance(ATTENDANCE, REVIEWER, "退勤記録の確認"));

        verify(attendance, never()).findBreaksByAttendanceId(anyLong());
        verify(attendance, never()).insertBreak(any());
        verify(attendance, never()).updateAttendance(any());
    }

    @Test
    @DisplayName("所有店舗が登録されていない審査者は勤怠を強制締めできない")
    void deniesForceCloseWithoutOwnedStore() {
        when(attendance.findById(ATTENDANCE)).thenReturn(existing("WORKING"));
        when(attendance.findByIdForUpdate(ATTENDANCE)).thenReturn(existing("WORKING"));
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(null);

        assertThrows(AccessDeniedException.class,
                () -> service.forceCloseAttendance(ATTENDANCE, REVIEWER, "退勤記録の確認"));

        verify(attendance, never()).updateAttendance(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"APPROVED", "REJECTED"})
    @DisplayName("ロック取得までに審査済みとなった申請は再処理しない（TOCTOU防護）")
    void rejectsRequestReviewedWhileWaiting(String finalStatus) {
        AttendanceModResponseDto pending = mock(AttendanceModResponseDto.class);
        when(pending.getStoreStaffId()).thenReturn(STAFF);
        when(pending.getStoreId()).thenReturn(STORE);
        when(pending.getApprovalStatus()).thenReturn("PENDING");

        AttendanceModResponseDto reviewed = mock(AttendanceModResponseDto.class);
        when(reviewed.getStoreStaffId()).thenReturn(STAFF);
        when(reviewed.getStoreId()).thenReturn(STORE);
        when(reviewed.getApprovalStatus()).thenReturn(finalStatus);

        when(attendance.findModRequestById(REQUEST)).thenReturn(pending);
        when(attendance.findModRequestByIdForUpdate(REQUEST)).thenReturn(reviewed);
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(STORE);
        AttendanceModReviewDto decision = mock(AttendanceModReviewDto.class);

        assertThrows(IllegalStateException.class,
                () -> service.reviewModification(REQUEST, REVIEWER, decision));

        var order = inOrder(attendance);
        order.verify(attendance).findModRequestById(REQUEST);
        order.verify(attendance).lockStoreStaffForUpdate(STAFF);
        order.verify(attendance).findModRequestByIdForUpdate(REQUEST);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"UNKNOWN"})
    @DisplayName("未指定または未定義の打刻種別を受け付けない")
    void rejectsUnknownPunchType(String type) {
        assertThrows(IllegalArgumentException.class, () -> service.punch(punch(type)));
        verify(attendance, never()).insertAttendance(any());
        verify(attendance, never()).updateAttendance(any());
    }

    @Test
    @DisplayName("給与確定済みの勤務日に対する退勤打刻は遮断される (DEFECT-D3-06)")
    void rejectsClockOutWhenPayrollConfirmed() {
        AttendanceDto record = existing("WORKING");
        when(attendance.findActiveAttendance(STAFF)).thenReturn(record);
        when(attendance.isPayrollConfirmedForDate(eq(STAFF), any())).thenReturn(true);

        assertThrows(IllegalStateException.class, () -> service.punch(punch("CLOCK_OUT")));
        verify(attendance, never()).updateAttendance(any());
    }

    @Test
    @DisplayName("給与確定済みの勤務日に対する管理者強制締めは遮断される (DEFECT-D3-06)")
    void rejectsForceCloseWhenPayrollConfirmed() {
        when(attendance.findById(ATTENDANCE)).thenReturn(existing("WORKING"));
        when(attendance.findByIdForUpdate(ATTENDANCE)).thenReturn(existing("WORKING"));
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(STORE);
        when(attendance.isPayrollConfirmedForDate(eq(STAFF), any())).thenReturn(true);

        assertThrows(IllegalStateException.class,
                () -> service.forceCloseAttendance(ATTENDANCE, REVIEWER, "強制締め"));
        verify(attendance, never()).updateAttendance(any());
    }

    @Test
    @DisplayName("退勤打刻漏れの放置勤怠（ゴースト打刻）は出勤から最大16時間で強制クローズされる (DEFECT-D3-03)")
    void capsGhostPunchDurationAt16Hours() {
        AttendanceDto record = existing("WORKING");
        LocalDateTime clockIn = LocalDateTime.now().minusDays(2);
        record.setClockInAt(clockIn);
        when(attendance.findById(ATTENDANCE)).thenReturn(record);
        when(attendance.findByIdForUpdate(ATTENDANCE)).thenReturn(record);
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(STORE);
        when(attendance.isPayrollConfirmedForDate(eq(STAFF), any())).thenReturn(false);

        AttendanceDto result = service.forceCloseAttendance(ATTENDANCE, REVIEWER, "退勤忘れ救済");

        assertEquals("COMPLETED", result.getAttendanceStatus());
        assertEquals(clockIn.plusHours(16), result.getClockOutAt());
        verify(attendance).updateAttendance(record);
    }

    @Test
    @DisplayName("管理者が指定した強制退勤時刻が16時間以内の場合はその時刻でクローズされる (DEFECT-D3-03)")
    void allowsForcedClockOutWithExplicitTimeWithin16Hours() {
        AttendanceDto record = existing("WORKING");
        LocalDateTime clockIn = LocalDateTime.now().minusHours(8);
        record.setClockInAt(clockIn);
        LocalDateTime forcedTime = clockIn.plusHours(5);

        when(attendance.findById(ATTENDANCE)).thenReturn(record);
        when(attendance.findByIdForUpdate(ATTENDANCE)).thenReturn(record);
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(STORE);
        when(attendance.isPayrollConfirmedForDate(eq(STAFF), any())).thenReturn(false);

        AttendanceDto result = service.forceCloseAttendance(ATTENDANCE, REVIEWER, "打刻修正", forcedTime);

        assertEquals("COMPLETED", result.getAttendanceStatus());
        assertEquals(forcedTime, result.getClockOutAt());
    }

    @Test
    @DisplayName("管理者が指定した強制退勤時刻が16時間を超える場合または出勤前である場合は例外 (DEFECT-D3-03)")
    void rejectsForcedClockOutExceeding16HoursOrBeforeClockIn() {
        AttendanceDto record = existing("WORKING");
        LocalDateTime clockIn = LocalDateTime.now().minusHours(20);
        record.setClockInAt(clockIn);

        when(attendance.findById(ATTENDANCE)).thenReturn(record);
        when(attendance.findByIdForUpdate(ATTENDANCE)).thenReturn(record);
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(STORE);

        // 出勤時刻より前
        assertThrows(IllegalArgumentException.class,
                () -> service.forceCloseAttendance(ATTENDANCE, REVIEWER, "理由", clockIn.minusHours(1)));

        // 16時間超過
        assertThrows(IllegalArgumentException.class,
                () -> service.forceCloseAttendance(ATTENDANCE, REVIEWER, "理由", clockIn.plusHours(17)));
    }

    @Test
    @DisplayName("他スタッフの勤怠レコードに対する修正申請は遮断される (DEFECT-D3-04)")
    void rejectsModRequestForOtherStaff() {
        AttendanceDto original = existing("COMPLETED");
        original.setStoreStaffId(999L);
        when(attendance.findById(ATTENDANCE)).thenReturn(original);

        AttendanceModRequestDto req = new AttendanceModRequestDto();
        req.setStoreStaffId(STAFF);
        req.setStoreId(STORE);
        req.setAttendanceId(ATTENDANCE);
        req.setWorkDate(LocalDate.now());
        req.setRequestedClockInAt(LocalDate.now().atTime(9, 0));
        req.setRequestedClockOutAt(LocalDate.now().atTime(18, 0));

        assertThrows(AccessDeniedException.class, () -> service.requestModification(req));
        verify(attendance, never()).insertModRequest(any());
    }

    @Test
    @DisplayName("修正対象の勤怠レコードが給与確定済みの場合は申請を遮断する (DEFECT-D3-04)")
    void rejectsModRequestWhenOriginalDateConfirmed() {
        AttendanceDto original = existing("COMPLETED");
        original.setWorkDate(LocalDate.now());
        when(attendance.findById(ATTENDANCE)).thenReturn(original);
        when(attendance.isPayrollConfirmedForDate(eq(STAFF), any())).thenReturn(false, true);

        AttendanceModRequestDto req = new AttendanceModRequestDto();
        req.setStoreStaffId(STAFF);
        req.setStoreId(STORE);
        req.setAttendanceId(ATTENDANCE);
        req.setWorkDate(LocalDate.now());
        req.setRequestedClockInAt(LocalDate.now().atTime(9, 0));
        req.setRequestedClockOutAt(LocalDate.now().atTime(18, 0));

        assertThrows(IllegalStateException.class, () -> service.requestModification(req));
        verify(attendance, never()).insertModRequest(any());
    }

    @Test
    @DisplayName("承認対象の既存勤怠レコードの給与が確定済みの場合は承認不可 (DEFECT-D3-05)")
    void rejectsReviewModificationWhenTargetPayrollConfirmed() {
        AttendanceModResponseDto pending = mock(AttendanceModResponseDto.class);
        when(pending.getStoreStaffId()).thenReturn(STAFF);
        when(pending.getStoreId()).thenReturn(STORE);
        when(pending.getApprovalStatus()).thenReturn("PENDING");
        when(pending.getAttendanceId()).thenReturn(ATTENDANCE);
        when(pending.getWorkDate()).thenReturn(LocalDate.now());
        when(pending.getRequestedClockInAt()).thenReturn(LocalDate.now().atTime(9, 0));
        when(pending.getRequestedClockOutAt()).thenReturn(LocalDate.now().atTime(18, 0));

        when(attendance.findModRequestById(REQUEST)).thenReturn(pending);
        when(attendance.findModRequestByIdForUpdate(REQUEST)).thenReturn(pending);
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(STORE);
        when(attendance.isPayrollConfirmedForDate(eq(STAFF), any())).thenReturn(false, true);

        AttendanceDto att = existing("COMPLETED");
        att.setWorkDate(LocalDate.now());
        when(attendance.findByIdForUpdate(ATTENDANCE)).thenReturn(att);

        AttendanceModReviewDto review = new AttendanceModReviewDto();
        review.setAction("APPROVE");

        assertThrows(IllegalStateException.class, () -> service.reviewModification(REQUEST, REVIEWER, review));
        verify(attendance, never()).updateAttendance(any());
    }

    @Test
    @DisplayName("スタッフの所属店舗と異なる店舗IDでの打刻は遮断される (SEC-01 IDOR防御)")
    void rejectsPunchWhenStoreMismatch() {
        AttendancePunchDto dto = mock(AttendancePunchDto.class);
        when(dto.getStoreStaffId()).thenReturn(STAFF);
        when(dto.getStoreId()).thenReturn(999L); // 他店舗ID
        when(dto.getPunchType()).thenReturn("CLOCK_IN");

        assertThrows(AccessDeniedException.class, () -> service.punch(dto));
        verify(attendance, never()).insertAttendance(any());
    }

    @Test
    @DisplayName("存在しないスタッフIDでの打刻は例外となる")
    void rejectsPunchWhenStaffNotFound() {
        AttendancePunchDto dto = mock(AttendancePunchDto.class);
        when(dto.getStoreStaffId()).thenReturn(999L);
        when(dto.getPunchType()).thenReturn("CLOCK_IN");
        when(attendance.findStoreIdByStaffId(999L)).thenReturn(null);

        assertThrows(IllegalArgumentException.class, () -> service.punch(dto));
        verify(attendance, never()).insertAttendance(any());
    }

    @Test
    @DisplayName("勤怠修正承認時に申請された出勤時刻が更新対象へ反映され、Mapper XMLにもclock_in_at更新が含まれること")
    void reviewModificationApproveUpdatesClockInAtAndMapperContainsColumn() throws Exception {
        LocalDate workDate = LocalDate.now();
        LocalDateTime reqIn = workDate.atTime(8, 30);
        LocalDateTime reqOut = workDate.atTime(17, 30);

        AttendanceModResponseDto pending = mock(AttendanceModResponseDto.class);
        when(pending.getStoreStaffId()).thenReturn(STAFF);
        when(pending.getStoreId()).thenReturn(STORE);
        when(pending.getApprovalStatus()).thenReturn("PENDING");
        when(pending.getAttendanceId()).thenReturn(ATTENDANCE);
        when(pending.getWorkDate()).thenReturn(workDate);
        when(pending.getRequestedClockInAt()).thenReturn(reqIn);
        when(pending.getRequestedClockOutAt()).thenReturn(reqOut);
        when(pending.getRequestedBreakMinutes()).thenReturn(0);

        AttendanceDto att = existing("COMPLETED");
        att.setWorkDate(workDate);
        att.setClockInAt(workDate.atTime(9, 0));

        when(attendance.findModRequestById(REQUEST)).thenReturn(pending);
        when(attendance.findModRequestByIdForUpdate(REQUEST)).thenReturn(pending);
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(STORE);
        when(attendance.isPayrollConfirmedForDate(eq(STAFF), any())).thenReturn(false);
        when(attendance.findModBreaksByRequestId(REQUEST, "REQUESTED")).thenReturn(java.util.Collections.emptyList());
        when(attendance.findByIdForUpdate(ATTENDANCE)).thenReturn(att);
        when(attendance.updateModRequestReview(eq(REQUEST), eq("APPROVED"), eq(REVIEWER), isNull(), any())).thenReturn(1);

        AttendanceModReviewDto review = new AttendanceModReviewDto();
        review.setAction("APPROVE");

        service.reviewModification(REQUEST, REVIEWER, review);

        var order = inOrder(attendance);
        order.verify(attendance).lockStoreStaffForUpdate(STAFF);
        order.verify(attendance).findModRequestByIdForUpdate(REQUEST);
        order.verify(attendance).findByIdForUpdate(ATTENDANCE);
        assertEquals(reqIn, att.getClockInAt());
        assertEquals(reqOut, att.getClockOutAt());
        verify(attendance).updateAttendance(att);

        String mapperXml = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/resources/mapper/attendance/AttendanceMapper.xml"));
        assertTrue(mapperXml.contains("clock_in_at = #{clockInAt}"));
    }

    @Test
    @DisplayName("60秒未満の休憩終了および強制締め時は0分休憩をDB挿入せずCHECK制約違反を回避すること")
    void skipsZeroMinuteBreakInsertOnShortBreakOrForceClose() {
        // 1. 休憩開始直後（0分）の休憩終了
        AttendanceDto onBreak = existing("ON_BREAK");
        onBreak.setBreakStartAt(com.example.kintai.global.common.TimeUtils.nowJst().minusSeconds(15));
        onBreak.setTotalBreakMinutes(10);
        when(attendance.findActiveAttendance(STAFF)).thenReturn(onBreak);

        AttendancePunchDto breakEndDto = new AttendancePunchDto();
        breakEndDto.setStoreStaffId(STAFF);
        breakEndDto.setStoreId(STORE);
        breakEndDto.setPunchType("BREAK_END");

        AttendanceDto afterBreak = service.punch(breakEndDto);
        assertEquals("WORKING", afterBreak.getAttendanceStatus());
        assertEquals(10, afterBreak.getTotalBreakMinutes());
        verify(attendance, never()).insertBreak(any());

        // 2. 休憩開始直後（0分）の管理者強制締め
        AttendanceDto onBreakForClose = existing("ON_BREAK");
        onBreakForClose.setBreakStartAt(com.example.kintai.global.common.TimeUtils.nowJst().minusSeconds(10));
        onBreakForClose.setTotalBreakMinutes(0);
        when(attendance.findById(ATTENDANCE)).thenReturn(onBreakForClose);
        when(attendance.findByIdForUpdate(ATTENDANCE)).thenReturn(onBreakForClose);
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(STORE);
        when(attendance.isPayrollConfirmedForDate(eq(STAFF), any())).thenReturn(false);

        AttendanceDto closed = service.forceCloseAttendance(ATTENDANCE, REVIEWER, "即時締め");
        assertEquals("COMPLETED", closed.getAttendanceStatus());
        verify(attendance, never()).insertBreak(any());
    }

    @Test
    @DisplayName("勤怠修正承認時にDRAFT給与再計算が連携され、却下時は理由必須および再計算連携が行われること")
    void reviewModificationTriggersDraftPayrollRecalculationOnApproveAndReject() {
        PayrollService payrollService = mock(PayrollService.class);
        AttendanceService serviceWithPayroll = new AttendanceService(attendance, members, payrollService);

        LocalDate workDate = LocalDate.of(2026, 12, 5);
        AttendanceModResponseDto pending = new AttendanceModResponseDto();
        pending.setModRequestId(REQUEST);
        pending.setStoreStaffId(STAFF);
        pending.setStoreId(STORE);
        pending.setApprovalStatus("PENDING");
        pending.setAttendanceId(ATTENDANCE);
        pending.setWorkDate(workDate);
        pending.setRequestedClockInAt(workDate.atTime(9, 0));
        pending.setRequestedClockOutAt(workDate.atTime(18, 0));
        pending.setRequestedBreakMinutes(60);

        AttendanceDto att = existing("COMPLETED");
        att.setWorkDate(workDate);

        when(attendance.findModRequestById(REQUEST)).thenReturn(pending);
        when(attendance.findModRequestByIdForUpdate(REQUEST)).thenReturn(pending);
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(STORE);
        when(attendance.findMemberIdByStaffId(STAFF)).thenReturn(999L);
        when(attendance.isPayrollConfirmedForDate(STAFF, workDate)).thenReturn(false);
        when(attendance.findModBreaksByRequestId(REQUEST, "REQUESTED")).thenReturn(java.util.Collections.emptyList());
        when(attendance.findByIdForUpdate(ATTENDANCE)).thenReturn(att);
        when(attendance.updateModRequestReview(eq(REQUEST), eq("APPROVED"), eq(REVIEWER), isNull(), any())).thenReturn(1);

        AttendanceModReviewDto approve = new AttendanceModReviewDto();
        approve.setAction("APPROVE");
        serviceWithPayroll.reviewModification(REQUEST, REVIEWER, approve);

        assertEquals(480, att.getNetWorkMinutes());
        assertEquals(0, att.getOvertimeMinutes());
        verify(payrollService).recalculateDraftPayrollsImpactedByDate(STAFF, workDate);

        // 却下時は理由必須
        AttendanceModReviewDto blankReject = new AttendanceModReviewDto();
        blankReject.setAction("REJECT");
        blankReject.setRejectReason("   ");
        assertThrows(IllegalArgumentException.class, () -> serviceWithPayroll.reviewModification(REQUEST, REVIEWER, blankReject));

        when(attendance.updateModRequestReview(eq(REQUEST), eq("REJECTED"), eq(REVIEWER), eq("打刻記録と不一致"), any())).thenReturn(1);
        AttendanceModReviewDto validReject = new AttendanceModReviewDto();
        validReject.setAction("REJECT");
        validReject.setRejectReason("打刻記録と不一致");
        serviceWithPayroll.reviewModification(REQUEST, REVIEWER, validReject);

        verify(payrollService, times(2)).recalculateDraftPayrollsImpactedByDate(STAFF, workDate);
    }

    @Test
    void forceCloseUsesAttendanceCompletedWhileWaitingForStaffLock() {
        when(attendance.findById(ATTENDANCE)).thenReturn(existing("WORKING"));
        var completed = existing("COMPLETED");
        when(attendance.findByIdForUpdate(ATTENDANCE)).thenReturn(completed);
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(STORE);

        assertSame(completed, service.forceCloseAttendance(ATTENDANCE, REVIEWER, "確認"));
        var order = inOrder(attendance);
        order.verify(attendance).findById(ATTENDANCE);
        order.verify(attendance).lockStoreStaffForUpdate(STAFF);
        order.verify(attendance).findByIdForUpdate(ATTENDANCE);
        verify(attendance, never()).updateAttendance(any());
    }

    @Test
    @DisplayName("自己承認・競合二重承認・対象勤怠欠損・重複PENDING申請を遮断すること")
    void reviewAndRequestGuardAgainstSelfApprovalDoubleReviewAndDuplicates() {
        LocalDate workDate = LocalDate.of(2026, 12, 6);

        // 1. 同一日重複PENDING申請の遮断
        AttendanceModRequestDto dupReq = new AttendanceModRequestDto();
        dupReq.setStoreStaffId(STAFF);
        dupReq.setStoreId(STORE);
        dupReq.setWorkDate(workDate);
        dupReq.setRequestedClockInAt(workDate.atTime(9, 0));
        dupReq.setRequestedClockOutAt(workDate.atTime(18, 0));
        when(attendance.countPendingModRequests(STAFF, workDate)).thenReturn(1);
        assertThrows(IllegalStateException.class, () -> service.requestModification(dupReq));
        dupReq.setAttendanceId(ATTENDANCE);
        assertThrows(IllegalStateException.class, () -> service.requestModification(dupReq));
        verify(attendance, never()).insertModRequest(any());

        // 2. 自己承認の遮断
        AttendanceModResponseDto selfPending = new AttendanceModResponseDto();
        selfPending.setModRequestId(REQUEST);
        selfPending.setStoreStaffId(STAFF);
        selfPending.setStoreId(STORE);
        selfPending.setApprovalStatus("PENDING");
        selfPending.setWorkDate(workDate);
        selfPending.setRequestedClockInAt(workDate.atTime(9, 0));
        selfPending.setRequestedClockOutAt(workDate.atTime(18, 0));
        when(attendance.findModRequestById(REQUEST)).thenReturn(selfPending);
        when(attendance.findModRequestByIdForUpdate(REQUEST)).thenReturn(selfPending);
        when(members.findStoreIdByOwnerMemberId(REVIEWER)).thenReturn(STORE);
        when(attendance.findMemberIdByStaffId(STAFF)).thenReturn(REVIEWER);

        AttendanceModReviewDto approve = new AttendanceModReviewDto();
        approve.setAction("APPROVE");
        assertThrows(AccessDeniedException.class, () -> service.reviewModification(REQUEST, REVIEWER, approve));

        // 3. CAS 更新0件（競合二重承認）の遮断
        when(attendance.findMemberIdByStaffId(STAFF)).thenReturn(999L);
        when(attendance.updateModRequestReview(eq(REQUEST), eq("APPROVED"), eq(REVIEWER), isNull(), any())).thenReturn(0);
        assertThrows(IllegalStateException.class, () -> service.reviewModification(REQUEST, REVIEWER, approve));

        // 4. attendanceId指定ありでfindByIdがnullの場合の遮断
        selfPending.setAttendanceId(ATTENDANCE);
        when(attendance.updateModRequestReview(eq(REQUEST), eq("APPROVED"), eq(REVIEWER), isNull(), any())).thenReturn(1);
        when(attendance.findByIdForUpdate(ATTENDANCE)).thenReturn(null);
        assertThrows(IllegalStateException.class, () -> service.reviewModification(REQUEST, REVIEWER, approve));
    }

    @Test
    @DisplayName("新規打刻漏れ修正申請時にbeforeBreakMinutesへ0が初期設定されること")
    void setsZeroBeforeBreakMinutesForNewModRequest() {
        LocalDate workDate = LocalDate.of(2026, 12, 7);
        AttendanceModRequestDto req = new AttendanceModRequestDto();
        req.setStoreStaffId(STAFF);
        req.setStoreId(STORE);
        req.setWorkDate(workDate);
        req.setRequestedClockInAt(workDate.atTime(9, 0));
        req.setRequestedClockOutAt(workDate.atTime(18, 0));
        req.setRequestedBreakMinutes(60);
        req.setReason("打刻忘れ");

        when(attendance.isPayrollConfirmedForDate(STAFF, workDate)).thenReturn(false);
        when(attendance.countPendingModRequests(STAFF, workDate)).thenReturn(0);

        service.requestModification(req);

        assertEquals(0, req.getBeforeBreakMinutes());
        verify(attendance).insertModRequest(req);
    }
}
