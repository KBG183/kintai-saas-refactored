package com.example.kintai.domain.payroll.service;

import com.example.kintai.domain.attendance.dto.AttendanceDto;
import com.example.kintai.domain.attendance.mapper.AttendanceMapper;
import com.example.kintai.domain.payroll.dto.PayrollBatchResultDto;
import com.example.kintai.domain.payroll.dto.PayrollDailyDetailDto;
import com.example.kintai.domain.payroll.dto.PayrollDetailResponseDto;
import com.example.kintai.domain.payroll.dto.PayrollDto;
import com.example.kintai.domain.payroll.dto.StaffContractHistoryDto;
import com.example.kintai.domain.payroll.mapper.PayrollMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PayrollServiceTest {

    private static final long STAFF_ID = 1L;
    private static final long STORE_ID = 1L;
    private static final String YEAR_MONTH = "2026-11";
    private static final LocalDate START = LocalDate.of(2026, 11, 1);
    private static final LocalDate END = LocalDate.of(2026, 11, 30);
    // 2026-11-24 は火曜日、2026-11-29 は日曜日
    private static final LocalDate TUESDAY = LocalDate.of(2026, 11, 24);
    private static final LocalDate SUNDAY = LocalDate.of(2026, 11, 29);

    private PayrollMapper payrollMapper;
    private AttendanceMapper attendanceMapper;
    private PayrollService service;

    @BeforeEach
    void setUp() {
        payrollMapper = mock(PayrollMapper.class);
        attendanceMapper = mock(AttendanceMapper.class);
        service = new PayrollService(payrollMapper, attendanceMapper, DayOfWeek.SUNDAY);
        when(payrollMapper.findHourlyWageForStaffOnDate(anyLong(), any())).thenReturn(1000);
    }

    private AttendanceDto attendance(LocalDate date, int netMinutes) {
        AttendanceDto att = new AttendanceDto();
        att.setStoreStaffId(STAFF_ID);
        att.setWorkDate(date);
        att.setNetWorkMinutes(netMinutes);
        att.setNightWorkMinutes(0);
        att.setOvertimeMinutes(0);
        return att;
    }

    @Test
    void appliesContractWageOnEachSideOfMidPeriodChange() {
        LocalDate changeDate = LocalDate.of(2026, 11, 18);
        LocalDate priorDate = changeDate.minusDays(1);
        var previous = new StaffContractHistoryDto();
        previous.setEffectiveFrom(START);
        previous.setEffectiveTo(changeDate);
        previous.setHourlyWage(1100);
        var current = new StaffContractHistoryDto();
        current.setEffectiveFrom(changeDate);
        current.setHourlyWage(1500);
        when(payrollMapper.findContractHistoriesForStaffInPeriod(STAFF_ID, START, END))
                .thenReturn(List.of(current, previous));
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(STAFF_ID, START, END))
                .thenReturn(List.of(attendance(priorDate, 120), attendance(changeDate, 180)));

        var payroll = service.calculatePayrollForStaff(STORE_ID, STAFF_ID, YEAR_MONTH, START, END);

        var details = ArgumentCaptor.forClass(PayrollDailyDetailDto.class);
        verify(payrollMapper, times(2)).insertPayrollDailyDetail(details.capture());
        assertThat(details.getAllValues()).extracting(PayrollDailyDetailDto::getWorkDate,
                PayrollDailyDetailDto::getAppliedHourlyWage, PayrollDailyDetailDto::getBasePay)
                .containsExactly(tuple(priorDate, 1100, 2200), tuple(changeDate, 1500, 4500));
        assertThat(payroll.getGrossPay()).isEqualTo(6700);
        assertThat(payroll.getAppliedHourlyWage()).isNull();
    }

    private PayrollDto calculate(AttendanceDto att) {
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(STAFF_ID, START, END))
                .thenReturn(List.of(att));
        return service.calculatePayrollForStaff(STORE_ID, STAFF_ID, YEAR_MONTH, START, END);
    }

    @Test
    @DisplayName("設定した法定休日の曜日に勤務した場合、休日割増(35%)が計上される")
    void statutoryHolidayDayOfWeek_appliesHolidayAllowance() {
        // 時給1,000円 x 8時間 x 35% = 2,800円
        PayrollDto payroll = calculate(attendance(SUNDAY, 480));

        assertThat(payroll.getHolidayAllowance()).isEqualTo(2800);
    }

    @Test
    @DisplayName("法定休日以外の曜日では休日割増は計上されない")
    void nonHolidayDay_hasNoHolidayAllowance() {
        PayrollDto payroll = calculate(attendance(TUESDAY, 480));

        assertThat(payroll.getHolidayAllowance()).isZero();
    }

    @Test
    @DisplayName("月60時間超の追加割増は平日の時間外労働のみが対象であり、法定休日労働は算入されない")
    void over60HourAllowance_excludesStatutoryHolidayWork() {
        // 同一の長時間勤務(実働4,200分)を平日と法定休日で比較
        PayrollDto weekday = calculate(attendance(TUESDAY, 4200));
        PayrollDto holiday = calculate(attendance(SUNDAY, 4200));

        assertThat(weekday.getOvertimeAllowance()).isGreaterThan(0);
        // 法定休日労働は時間外累積に算入されないため、時間外手当(60h超加算を含む)は0
        assertThat(holiday.getOvertimeAllowance()).isZero();
    }

    @Test
    @DisplayName("支払処理のロック順序は store_staff -> payroll である")
    void payPayroll_locksStoreStaffBeforePayroll() {
        PayrollDto preview = new PayrollDto();
        preview.setStoreStaffId(STAFF_ID);
        PayrollDto locked = new PayrollDto();
        locked.setStoreStaffId(STAFF_ID);
        locked.setPayrollStatus("CONFIRMED");
        when(payrollMapper.findById(10L)).thenReturn(preview);
        when(payrollMapper.findByIdForUpdate(10L)).thenReturn(locked);
        when(payrollMapper.updatePayrollStatusPaid(anyLong(), any())).thenReturn(1);

        service.payPayroll(10L);

        InOrder order = inOrder(payrollMapper);
        order.verify(payrollMapper).lockStoreStaffForUpdate(STAFF_ID);
        order.verify(payrollMapper).findByIdForUpdate(10L);
    }

    @Test
    @DisplayName("日次8時間以内でも週6日×8時間勤務時は週40時間超過480分の割増手当が計上される")
    void calculatePayroll_weeklyOver40Hours_calculatesWeeklyOvertimeAllowance() {
        List<AttendanceDto> week = List.of(
                attendance(LocalDate.of(2026, 11, 2), 480),
                attendance(LocalDate.of(2026, 11, 3), 480),
                attendance(LocalDate.of(2026, 11, 4), 480),
                attendance(LocalDate.of(2026, 11, 5), 480),
                attendance(LocalDate.of(2026, 11, 6), 480),
                attendance(LocalDate.of(2026, 11, 7), 480)
        );
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(STAFF_ID, START, END))
                .thenReturn(week);

        PayrollDto payroll = service.calculatePayrollForStaff(STORE_ID, STAFF_ID, YEAR_MONTH, START, END);

        // 週40時間超過 = 480分 -> 時給1,000円 x 8h x 25% = 2,000円
        assertThat(payroll.getTotalOvertimeMinutes()).isEqualTo(480);
        assertThat(payroll.getOvertimeAllowance()).isEqualTo(2000);
    }

    @Test
    @DisplayName("月跨ぎ境界週において前期間の通常労働時間を繰越合算し週40時間超過を算出する")
    void calculatePayroll_boundaryWeekCarryover_triggersWeeklyOvertime() {
        LocalDate decStart = LocalDate.of(2026, 12, 1); // 火曜日 (境界週開始: 2026-11-29 日曜日)
        LocalDate decEnd = LocalDate.of(2026, 12, 31);
        LocalDate boundaryStart = LocalDate.of(2026, 11, 29);
        LocalDate boundaryEnd = LocalDate.of(2026, 11, 30);

        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(STAFF_ID, boundaryStart, boundaryEnd))
                .thenReturn(List.of(attendance(LocalDate.of(2026, 11, 30), 480)));
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(STAFF_ID, decStart, decEnd))
                .thenReturn(List.of(
                        attendance(LocalDate.of(2026, 12, 1), 480),
                        attendance(LocalDate.of(2026, 12, 2), 480),
                        attendance(LocalDate.of(2026, 12, 3), 480),
                        attendance(LocalDate.of(2026, 12, 4), 480),
                        attendance(LocalDate.of(2026, 12, 5), 480)
                ));

        PayrollDto payroll = service.calculatePayrollForStaff(STORE_ID, STAFF_ID, "2026-12", decStart, decEnd);

        // 11/30(480分) + 12/1~12/5(2,400分) = 2,880分 -> 12/5に週40時間超過480分計上
        assertThat(payroll.getTotalOvertimeMinutes()).isEqualTo(480);
        assertThat(payroll.getOvertimeAllowance()).isEqualTo(2000);
    }

    @Test
    @DisplayName("法定休日勤務時は実働600分でも休日割増35%のみ計上され時間外分数は0になる")
    void calculatePayroll_statutoryHoliday_zeroesOvertimeMinutes() {
        PayrollDto payroll = calculate(attendance(SUNDAY, 600));

        // 1,000円 x 10h x 35% = 3,500円, 時間外分数・手当は0
        assertThat(payroll.getHolidayAllowance()).isEqualTo(3500);
        assertThat(payroll.getTotalOvertimeMinutes()).isZero();
        assertThat(payroll.getOvertimeAllowance()).isZero();

        ArgumentCaptor<PayrollDailyDetailDto> detailCaptor = ArgumentCaptor.forClass(PayrollDailyDetailDto.class);
        verify(payrollMapper).insertPayrollDailyDetail(detailCaptor.capture());
        assertThat(detailCaptor.getValue().getOvertimeMinutes()).isZero();
        assertThat(detailCaptor.getValue().getNightOvertimeMinutes()).isZero();
    }

    @Test
    @DisplayName("週起算曜日(月曜)と法定休日曜日(水曜)が独立して動作し、日曜勤務に週40時間超過が計上される")
    void calculatePayroll_customWeekStartAndHoliday_calculatesWeeklyOvertimeOnSunday() {
        PayrollService customService = new PayrollService(
                payrollMapper, attendanceMapper, DayOfWeek.WEDNESDAY, DayOfWeek.MONDAY, 2400
        );
        // 2026-11-02(月)〜2026-11-08(日)のうち水曜(11/4)を除く6日各480分 -> 日曜(11/8)に480分超過
        LocalDate monStart = LocalDate.of(2026, 11, 2);
        LocalDate monEnd = LocalDate.of(2026, 11, 30);
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(STAFF_ID, monStart, monEnd))
                .thenReturn(List.of(
                        attendance(LocalDate.of(2026, 11, 2), 480),
                        attendance(LocalDate.of(2026, 11, 3), 480),
                        attendance(LocalDate.of(2026, 11, 5), 480),
                        attendance(LocalDate.of(2026, 11, 6), 480),
                        attendance(LocalDate.of(2026, 11, 7), 480),
                        attendance(LocalDate.of(2026, 11, 8), 480)
                ));

        PayrollDto payroll = customService.calculatePayrollForStaff(STORE_ID, STAFF_ID, YEAR_MONTH, monStart, monEnd);

        assertThat(payroll.getTotalOvertimeMinutes()).isEqualTo(480);
        assertThat(payroll.getOvertimeAllowance()).isEqualTo(2000);
    }

    @Test
    @DisplayName("境界週の前期間にある法定休日勤務は繰越通常労働時間から除外される")
    void calculatePayroll_boundaryWeekStatutoryHoliday_excludedFromCarryover() {
        LocalDate decStart = LocalDate.of(2026, 12, 1); // 火曜日 (境界週: 2026-11-29 日曜〜)
        LocalDate decEnd = LocalDate.of(2026, 12, 31);
        LocalDate boundaryStart = LocalDate.of(2026, 11, 29);
        LocalDate boundaryEnd = LocalDate.of(2026, 11, 30);

        // 11/29(日:法定休日 480分) + 11/30(月:480分) -> 繰越は480分のみ
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(STAFF_ID, boundaryStart, boundaryEnd))
                .thenReturn(List.of(
                        attendance(LocalDate.of(2026, 11, 29), 480),
                        attendance(LocalDate.of(2026, 11, 30), 480)
                ));
        // 12/1〜12/4 各480分(計1,920分) + 繰越480分 = 2,400分ちょうど -> 週残業0
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(STAFF_ID, decStart, decEnd))
                .thenReturn(List.of(
                        attendance(LocalDate.of(2026, 12, 1), 480),
                        attendance(LocalDate.of(2026, 12, 2), 480),
                        attendance(LocalDate.of(2026, 12, 3), 480),
                        attendance(LocalDate.of(2026, 12, 4), 480)
                ));

        PayrollDto payroll = service.calculatePayrollForStaff(STORE_ID, STAFF_ID, "2026-12", decStart, decEnd);

        assertThat(payroll.getTotalOvertimeMinutes()).isZero();
        assertThat(payroll.getOvertimeAllowance()).isZero();
    }

    @Test
    @DisplayName("当期および境界週で実労働時間がnullまたは負数の場合は保存を中断する")
    void calculatePayroll_nullOrNegativeNetMinutes_abortsWithoutUpsert() {
        AttendanceDto nullNet = attendance(TUESDAY, 480);
        nullNet.setNetWorkMinutes(null);
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(STAFF_ID, START, END))
                .thenReturn(List.of(nullNet));

        assertThatThrownBy(() -> service.calculatePayrollForStaff(STORE_ID, STAFF_ID, YEAR_MONTH, START, END))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("必須項目");
        verify(payrollMapper, never()).upsertPayroll(any());

        LocalDate decStart = LocalDate.of(2026, 12, 1);
        LocalDate decEnd = LocalDate.of(2026, 12, 31);
        AttendanceDto negativeBoundary = attendance(LocalDate.of(2026, 11, 30), -60);
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(
                STAFF_ID, LocalDate.of(2026, 11, 29), LocalDate.of(2026, 11, 30)
        )).thenReturn(List.of(negativeBoundary));

        assertThatThrownBy(() -> service.calculatePayrollForStaff(STORE_ID, STAFF_ID, "2026-12", decStart, decEnd))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("負数");
        verify(payrollMapper, never()).upsertPayroll(any());
    }

    @Test
    @DisplayName("境界週の前期間に未承認勤怠が存在する場合は給与計算を中断する")
    void calculatePayroll_unresolvedAttendanceInBoundaryWeek_throwsException() {
        LocalDate decStart = LocalDate.of(2026, 12, 1);
        LocalDate decEnd = LocalDate.of(2026, 12, 31);
        when(payrollMapper.countUnresolvedAttendance(STAFF_ID, LocalDate.of(2026, 11, 29), LocalDate.of(2026, 11, 30)))
                .thenReturn(1);

        assertThatThrownBy(() -> service.calculatePayrollForStaff(STORE_ID, STAFF_ID, "2026-12", decStart, decEnd))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("境界週の前期間");
    }

    @Test
    @DisplayName("月次バッチは確定済・支払済スタッフをスキップし、DRAFTのみ昇順ロックで再計算する")
    void calculateMonthlyPayroll_skipsConfirmedAndPaid_andProcessesDraftInOrder() {
        when(payrollMapper.existsStoreById(STORE_ID)).thenReturn(true);
        when(payrollMapper.getPayCutoffDayByStoreId(STORE_ID)).thenReturn(99);
        when(payrollMapper.findBatchTargetStaffIds(STORE_ID, START, END, YEAR_MONTH))
                .thenReturn(List.of(1L, 2L, 3L));

        PayrollDto confirmed = new PayrollDto();
        confirmed.setStoreStaffId(1L);
        confirmed.setPayrollStatus("CONFIRMED");

        PayrollDto paid = new PayrollDto();
        paid.setStoreStaffId(2L);
        paid.setPayrollStatus("PAID");

        PayrollDto draft = new PayrollDto();
        draft.setPayrollId(30L);
        draft.setStoreStaffId(3L);
        draft.setPayrollStatus("DRAFT");

        when(payrollMapper.findByStaffAndMonthForUpdate(1L, YEAR_MONTH)).thenReturn(confirmed);
        when(payrollMapper.findByStaffAndMonthForUpdate(2L, YEAR_MONTH)).thenReturn(paid);
        when(payrollMapper.findByStaffAndMonthForUpdate(3L, YEAR_MONTH)).thenReturn(draft);
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(3L, START, END))
                .thenReturn(List.of(attendance(TUESDAY, 480)));

        PayrollBatchResultDto result = service.calculateMonthlyPayroll(STORE_ID, YEAR_MONTH);

        assertThat(result.getTotalTargetCount()).isEqualTo(3);
        assertThat(result.getCalculatedCount()).isEqualTo(1);
        assertThat(result.getSkippedConfirmedCount()).isEqualTo(1);
        assertThat(result.getSkippedPaidCount()).isEqualTo(1);
        assertThat(result.getSkippedStaffIds()).containsExactly(1L, 2L);

        InOrder order = inOrder(payrollMapper);
        order.verify(payrollMapper).lockStoreStaffForUpdate(1L);
        order.verify(payrollMapper).findByStaffAndMonthForUpdate(1L, YEAR_MONTH);
        order.verify(payrollMapper).lockStoreStaffForUpdate(2L);
        order.verify(payrollMapper).findByStaffAndMonthForUpdate(2L, YEAR_MONTH);
        order.verify(payrollMapper).lockStoreStaffForUpdate(3L);
        order.verify(payrollMapper).findByStaffAndMonthForUpdate(3L, YEAR_MONTH);
        verify(payrollMapper, times(1)).upsertPayroll(any());
    }

    @Test
    @DisplayName("月次バッチで店舗未存在または締日未設定の場合は例外で中断する")
    void calculateMonthlyPayroll_missingStoreOrNullCutoff_throwsException() {
        when(payrollMapper.existsStoreById(999L)).thenReturn(false);
        assertThatThrownBy(() -> service.calculateMonthlyPayroll(999L, YEAR_MONTH))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("存在しない店舗");

        when(payrollMapper.existsStoreById(STORE_ID)).thenReturn(true);
        when(payrollMapper.getPayCutoffDayByStoreId(STORE_ID)).thenReturn(null);
        assertThatThrownBy(() -> service.calculateMonthlyPayroll(STORE_ID, YEAR_MONTH))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("締日");
    }

    @Test
    @DisplayName("確定処理は store_staff -> payroll 順でロックし、更新件数0の場合は例外を送出する")
    void confirmPayroll_locksStoreStaffBeforePayroll_andThrowsWhenUpdateReturnsZero() {
        PayrollDto preview = new PayrollDto();
        preview.setPayrollId(10L);
        preview.setStoreId(STORE_ID);
        preview.setStoreStaffId(STAFF_ID);

        PayrollDto locked = new PayrollDto();
        locked.setPayrollId(10L);
        locked.setStoreId(STORE_ID);
        locked.setStoreStaffId(STAFF_ID);
        locked.setTargetYearMonth(YEAR_MONTH);
        locked.setRangeStartDate(LocalDate.of(2025, 1, 1));
        locked.setRangeEndDate(LocalDate.of(2025, 1, 31));
        locked.setPayrollStatus("DRAFT");

        when(payrollMapper.findById(10L)).thenReturn(preview);
        when(payrollMapper.findByIdForUpdate(10L)).thenReturn(locked);
        when(payrollMapper.findByStaffAndMonthForUpdate(STAFF_ID, YEAR_MONTH)).thenReturn(locked);
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(eq(STAFF_ID), any(), any()))
                .thenReturn(List.of(attendance(LocalDate.of(2025, 1, 6), 480)));
        when(payrollMapper.updatePayrollStatusConfirm(eq(10L), any())).thenReturn(0);

        assertThatThrownBy(() -> service.confirmPayroll(10L, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("確定ステータス");

        InOrder order = inOrder(payrollMapper);
        order.verify(payrollMapper).lockStoreStaffForUpdate(STAFF_ID);
        order.verify(payrollMapper).findByIdForUpdate(10L);
    }

    @Test
    @DisplayName("明細詳細取得時にサマリと日別明細の双方へ休日手当がマッピングされる")
    void getPayrollDetail_includesHolidayAllowanceInSummaryAndDaily() {
        PayrollDto header = new PayrollDto();
        header.setPayrollId(50L);
        header.setStoreId(STORE_ID);
        header.setStoreStaffId(STAFF_ID);
        header.setStaffName("山田太郎");
        header.setTargetYearMonth(YEAR_MONTH);
        header.setWorkDaysCount(1);
        header.setTotalWorkMinutes(480);
        header.setTotalNightMinutes(0);
        header.setTotalOvertimeMinutes(0);
        header.setBasePay(8000);
        header.setNightAllowance(0);
        header.setOvertimeAllowance(0);
        header.setHolidayAllowance(2800);
        header.setTransportAllowance(500);
        header.setGrossPay(11300);
        header.setPayrollStatus("DRAFT");

        PayrollDailyDetailDto daily = new PayrollDailyDetailDto();
        daily.setAttendanceId(100L);
        daily.setWorkDate(SUNDAY);
        daily.setTotalBreakMinutes(60);
        daily.setNetWorkMinutes(480);
        daily.setNightWorkMinutes(0);
        daily.setOvertimeMinutes(0);
        daily.setAppliedHourlyWage(1000);
        daily.setBasePay(8000);
        daily.setNightAllowance(0);
        daily.setOvertimeAllowance(0);
        daily.setHolidayAllowance(2800);
        daily.setTransportAmount(500);

        when(payrollMapper.findById(50L)).thenReturn(header);
        when(payrollMapper.findDailyDetailsByPayrollId(50L)).thenReturn(List.of(daily));

        PayrollDetailResponseDto detail = service.getPayrollDetail(50L);

        assertThat(detail.getSummary().getHolidayAllowance()).isEqualTo(2800);
        assertThat(detail.getDailyAttendances()).hasSize(1);
        assertThat(detail.getDailyAttendances().get(0).getHolidayAllowance()).isEqualTo(2800);
    }

    @Test
    @DisplayName("端数四捨五入(HALF_UP)後の各支給項目合計が総支給額(grossPay)と厳密に一致する")
    void calculatePayroll_grossPayEqualsSumOfAllowances() {
        // 時給1,001円、実働481分(残業1分, 深夜0分):
        // 基本給 = 1001*481/60 = 8024.68... -> 8025円
        // 時間外 = 1001*1/240 = 4.17... -> 4円
        when(payrollMapper.findHourlyWageForStaffOnDate(STAFF_ID, TUESDAY)).thenReturn(1001);
        when(payrollMapper.findTransportLimitForStaffOnDate(STAFF_ID, END)).thenReturn(15000);
        when(payrollMapper.findDailyTransportFeeForStaffOnDate(STAFF_ID, TUESDAY)).thenReturn(420);

        PayrollDto payroll = calculate(attendance(TUESDAY, 481));

        int sumOfComponents = payroll.getBasePay()
                + payroll.getNightAllowance()
                + payroll.getOvertimeAllowance()
                + payroll.getHolidayAllowance()
                + payroll.getTransportAllowance();
        assertThat(payroll.getBasePay()).isEqualTo(8025);
        assertThat(payroll.getOvertimeAllowance()).isEqualTo(4);
        assertThat(payroll.getGrossPay()).isEqualTo(sumOfComponents);
        assertThat(payroll.getGrossPay()).isEqualTo(8449);
    }

    @Test
    @DisplayName("recalculateDraftPayrollsImpactedByDate: 対象DRAFT給与を再計算し、未処理勤怠残存時はスキップする")
    void recalculateDraftPayrollsImpactedByDate_recalculatesWhenCleanAndSkipsWhenUnresolved() {
        PayrollDto draft = new PayrollDto();
        draft.setPayrollId(77L);
        draft.setStoreId(STORE_ID);
        draft.setStoreStaffId(STAFF_ID);
        draft.setTargetYearMonth("2026-12");
        draft.setRangeStartDate(START);
        draft.setRangeEndDate(END);
        draft.setPayrollStatus("DRAFT");

        when(payrollMapper.findDraftPayrollsImpactedByDate(STAFF_ID, TUESDAY)).thenReturn(List.of(draft));
        when(payrollMapper.countUnresolvedAttendance(eq(STAFF_ID), any(), any())).thenReturn(0);
        when(payrollMapper.findByStaffAndMonthForUpdate(STAFF_ID, "2026-12")).thenReturn(draft);
        when(attendanceMapper.findCompletedAttendancesForStaffAndPeriod(eq(STAFF_ID), any(), any())).thenReturn(List.of());

        service.recalculateDraftPayrollsImpactedByDate(STAFF_ID, TUESDAY);

        verify(payrollMapper).upsertPayroll(any(PayrollDto.class));

        // 未処理勤怠が残存している場合は再計算をスキップする
        org.mockito.Mockito.reset(payrollMapper);
        when(payrollMapper.findDraftPayrollsImpactedByDate(STAFF_ID, TUESDAY)).thenReturn(List.of(draft));
        when(payrollMapper.countUnresolvedAttendance(STAFF_ID, START, END)).thenReturn(1);

        service.recalculateDraftPayrollsImpactedByDate(STAFF_ID, TUESDAY);

        verify(payrollMapper, never()).upsertPayroll(any(PayrollDto.class));
    }
}
