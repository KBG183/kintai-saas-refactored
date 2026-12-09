package com.example.kintai.domain.payroll.service;

import com.example.kintai.domain.attendance.dto.AttendanceDto;
import com.example.kintai.domain.attendance.mapper.AttendanceMapper;
import com.example.kintai.domain.payroll.dto.*;
import com.example.kintai.domain.payroll.mapper.PayrollMapper;
import com.example.kintai.domain.payroll.util.PayrollCalculator;
import com.example.kintai.domain.payroll.util.PayrollExcelExporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

@Service
@Transactional(readOnly = true)
public class PayrollService {

    private static final Logger log = LoggerFactory.getLogger(PayrollService.class);

    private final PayrollMapper payrollMapper;
    private final AttendanceMapper attendanceMapper;
    // 就業規則上の法定休日（週1回）の曜日。事業所ごとの設定値（既定: 日曜）
    private final DayOfWeek statutoryHolidayDayOfWeek;
    // 労働基準法第32条の週40時間算定における週起算曜日（既定: 日曜）
    private final DayOfWeek weekStartDay;
    private final int weeklyLimitMinutes;

    public PayrollService(
            PayrollMapper payrollMapper,
            AttendanceMapper attendanceMapper,
            DayOfWeek statutoryHolidayDayOfWeek
    ) {
        this(
                payrollMapper,
                attendanceMapper,
                statutoryHolidayDayOfWeek,
                DayOfWeek.SUNDAY,
                PayrollCalculator.DEFAULT_WEEKLY_STATUTORY_MINUTES
        );
    }

    @Autowired
    public PayrollService(
            PayrollMapper payrollMapper,
            AttendanceMapper attendanceMapper,
            @Value("${kintai.payroll.statutory-holiday-day-of-week:SUNDAY}") DayOfWeek statutoryHolidayDayOfWeek,
            @Value("${kintai.payroll.week-start-day:SUNDAY}") DayOfWeek weekStartDay,
            @Value("${kintai.payroll.weekly-limit-minutes:2400}") int weeklyLimitMinutes
    ) {
        this.payrollMapper = payrollMapper;
        this.attendanceMapper = attendanceMapper;
        this.statutoryHolidayDayOfWeek = statutoryHolidayDayOfWeek;
        this.weekStartDay = weekStartDay;
        this.weeklyLimitMinutes = weeklyLimitMinutes;
    }

    public List<PayrollDto> getPayrollsByStoreAndMonth(Long storeId, String targetYearMonth) {
        return payrollMapper.findPayrollsByStoreAndMonth(storeId, targetYearMonth);
    }

    /**
     * スタッフ本人の給与一覧取得
     */
    public List<PayrollDto> getPayrollsByStaff(Long storeStaffId, String targetYearMonth) {
        if (storeStaffId == null) {
            throw new IllegalArgumentException("店舗スタッフIDが必須です。");
        }
        List<PayrollDto> list = payrollMapper.findPayrollsByStaff(storeStaffId, targetYearMonth);
        return list != null ? list : Collections.emptyList();
    }

    /**
     * 月別給与の一括集計および計算 (Upsert)
     * 確定済み(CONFIRMED)または支払済み(PAID)の給与は不変性保護のためスキップし、集計サマリを返却する。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PayrollBatchResultDto calculateMonthlyPayroll(Long storeId, String targetYearMonth) {
        if (storeId == null || !payrollMapper.existsStoreById(storeId)) {
            throw new IllegalArgumentException("存在しない店舗IDです。(ID: " + storeId + ")");
        }
        Integer cutoffDay = payrollMapper.getPayCutoffDayByStoreId(storeId);
        if (cutoffDay == null) {
            throw new IllegalStateException("店舗の給与締日(pay_cutoff_day)が未設定です。(店舗ID: " + storeId + ")");
        }

        PayrollCalculator.DateRange range = PayrollCalculator.resolveDateRange(targetYearMonth, cutoffDay);
        LocalDate startDate = range.startDate();
        LocalDate endDate = range.endDate();

        List<Long> staffIds = payrollMapper.findBatchTargetStaffIds(storeId, startDate, endDate, targetYearMonth);
        if (staffIds == null) {
            staffIds = Collections.emptyList();
        }

        int calculatedCount = 0;
        int skippedConfirmedCount = 0;
        int skippedPaidCount = 0;
        List<Long> skippedStaffIds = new ArrayList<>();

        for (Long staffId : staffIds) {
            PayrollDto result = calculatePayrollForStaffInternal(
                    storeId, staffId, targetYearMonth, startDate, endDate, true
            );
            if (result == null) {
                continue;
            }
            if ("CONFIRMED".equals(result.getPayrollStatus())) {
                skippedConfirmedCount++;
                skippedStaffIds.add(staffId);
            } else if ("PAID".equals(result.getPayrollStatus())) {
                skippedPaidCount++;
                skippedStaffIds.add(staffId);
            } else {
                calculatedCount++;
            }
        }

        return new PayrollBatchResultDto(
                staffIds.size(),
                calculatedCount,
                skippedConfirmedCount,
                skippedPaidCount,
                skippedStaffIds
        );
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PayrollDto calculatePayrollForStaff(Long storeId, Long staffId, String targetYearMonth, LocalDate startDate, LocalDate endDate) {
        return calculatePayrollForStaffInternal(storeId, staffId, targetYearMonth, startDate, endDate, false);
    }

    private PayrollDto calculatePayrollForStaffInternal(
            Long storeId,
            Long staffId,
            String targetYearMonth,
            LocalDate startDate,
            LocalDate endDate,
            boolean skipIfImmutable
    ) {
        // 排他制御: 同時計算競合を防止する悲観的ロック (Level 1: store_staff)
        payrollMapper.lockStoreStaffForUpdate(staffId);

        // 不変性検証: 既に確定(CONFIRMED)または支払済(PAID)の給与データが存在する場合は再計算・上書きを遮断
        PayrollDto existingPayroll = payrollMapper.findByStaffAndMonthForUpdate(staffId, targetYearMonth);
        if (existingPayroll != null && !"DRAFT".equals(existingPayroll.getPayrollStatus())) {
            if (skipIfImmutable && ("CONFIRMED".equals(existingPayroll.getPayrollStatus())
                    || "PAID".equals(existingPayroll.getPayrollStatus()))) {
                return existingPayroll;
            }
            throw new IllegalStateException("既に確定または支払済みの給与データは再計算・上書きできません。(状態: " + existingPayroll.getPayrollStatus() + ")");
        }

        // 未処理勤怠の確認（打刻途中や未承認申請がある場合は計算中断）
        int unresolvedCount = payrollMapper.countUnresolvedAttendance(staffId, startDate, endDate);
        if (unresolvedCount > 0) {
            throw new IllegalStateException("未承認または打刻途中の勤怠が存在するため、給与計算を中断しました。(職員ID: " + staffId + ")");
        }

        // 境界週の繰越通常労働時間（startDateより前の同一週分）を算出
        LocalDate boundaryWeekStart = startDate.with(TemporalAdjusters.previousOrSame(weekStartDay));
        Map<LocalDate, Integer> initialWeeklyRegularMinutes = new HashMap<>();
        if (boundaryWeekStart.isBefore(startDate)) {
            LocalDate boundaryEnd = startDate.minusDays(1);
            int boundaryUnresolvedCount = payrollMapper.countUnresolvedAttendance(staffId, boundaryWeekStart, boundaryEnd);
            if (boundaryUnresolvedCount > 0) {
                throw new IllegalStateException("境界週の前期間に未承認または打刻途中の勤怠が存在するため、給与計算を中断しました。(職員ID: " + staffId + ")");
            }
            List<AttendanceDto> rawBoundaryAttendances = attendanceMapper.findCompletedAttendancesForStaffAndPeriod(
                    staffId, boundaryWeekStart, boundaryEnd
            );
            List<AttendanceDto> boundaryFiltered = new ArrayList<>();
            if (rawBoundaryAttendances != null) {
                for (AttendanceDto att : rawBoundaryAttendances) {
                    if (att != null && att.getWorkDate() != null
                            && !att.getWorkDate().isBefore(boundaryWeekStart)
                            && att.getWorkDate().isBefore(startDate)) {
                        boundaryFiltered.add(att);
                    }
                }
            }
            List<AttendanceDto> preparedBoundary = prepareAttendancesWithDailyOvertime(boundaryFiltered);
            int boundaryRegularMinutes = 0;
            for (AttendanceDto att : preparedBoundary) {
                if (!Boolean.TRUE.equals(att.getIsStatutoryHoliday())) {
                    int net = (att.getNetWorkMinutes() != null) ? att.getNetWorkMinutes() : 0;
                    int dailyOt = (att.getOvertimeMinutes() != null) ? att.getOvertimeMinutes() : 0;
                    boundaryRegularMinutes = Math.addExact(boundaryRegularMinutes, Math.max(0, net - dailyOt));
                }
            }
            if (boundaryRegularMinutes > 0) {
                initialWeeklyRegularMinutes.put(boundaryWeekStart, boundaryRegularMinutes);
            }
        }

        List<AttendanceDto> rawAttendances = attendanceMapper.findCompletedAttendancesForStaffAndPeriod(staffId, startDate, endDate);
        List<AttendanceDto> attendances = prepareAttendancesWithDailyOvertime(rawAttendances);

        // 週40時間超過分の時間外労働を追加配分（法定休日労働は対象外）
        List<PayrollCalculator.WeeklyWorkEntry> weeklyEntries = new ArrayList<>(attendances.size());
        for (AttendanceDto att : attendances) {
            int net = (att.getNetWorkMinutes() != null) ? att.getNetWorkMinutes() : 0;
            int dailyOt = (att.getOvertimeMinutes() != null) ? att.getOvertimeMinutes() : 0;
            weeklyEntries.add(new PayrollCalculator.WeeklyWorkEntry(
                    att.getWorkDate(),
                    net,
                    dailyOt,
                    Boolean.TRUE.equals(att.getIsStatutoryHoliday())
            ));
        }
        List<Integer> weeklyAdditionalOvertime = PayrollCalculator.distributeWeeklyOvertimeMinutes(
                weeklyEntries, weekStartDay, weeklyLimitMinutes, initialWeeklyRegularMinutes
        );
        for (int i = 0; i < attendances.size(); i++) {
            AttendanceDto att = attendances.get(i);
            if (Boolean.TRUE.equals(att.getIsStatutoryHoliday())) {
                att.setOvertimeMinutes(0);
            } else {
                int baseOt = (att.getOvertimeMinutes() != null) ? att.getOvertimeMinutes() : 0;
                att.setOvertimeMinutes(Math.addExact(baseOt, weeklyAdditionalOvertime.get(i)));
            }
        }

        // 通勤手当上限額（1回の精算あたりの上限）および契約履歴一括取得
        Integer transportLimitVal = payrollMapper.findTransportLimitForStaffOnDate(staffId, endDate);
        int transportLimit = (transportLimitVal != null) ? transportLimitVal : 15000;
        List<StaffContractHistoryDto> contractHistories = payrollMapper.findContractHistoriesForStaffInPeriod(staffId, startDate, endDate);

        int totalWorkMinutes = 0;
        int totalNightMinutes = 0;
        int totalOvertimeMinutes = 0;
        int totalBasePay = 0;
        int totalNightAllowance = 0;
        int totalOvertimeAllowance = 0;
        int totalHolidayAllowance = 0;
        int totalTransportAllowance = 0;

        Set<Integer> uniqueWages = new HashSet<>();
        Set<LocalDate> workedDates = new HashSet<>();

        List<PayrollDailyDetailDto> detailsToInsert = new ArrayList<>();
        List<PayrollCalculator.MonthlyOvertimeEntry> monthlyOvertimeEntries = new ArrayList<>(attendances.size());

        for (AttendanceDto att : attendances) {
            LocalDate workDate = att.getWorkDate();
            boolean useBatchContracts = contractHistories != null && !contractHistories.isEmpty();
            StaffContractHistoryDto contract = useBatchContracts ? resolveContractOnDate(contractHistories, workDate) : null;
            Integer hourlyWageVal = useBatchContracts
                    ? (contract != null ? contract.getHourlyWage() : null)
                    : payrollMapper.findHourlyWageForStaffOnDate(staffId, workDate);
            if (hourlyWageVal == null || hourlyWageVal <= 0) {
                throw new IllegalStateException("勤務日 (" + workDate + ") に有効な契約時給データが存在しません。");
            }
            int hourlyWage = hourlyWageVal;
            uniqueWages.add(hourlyWage);

            boolean isStatutoryHoliday = Boolean.TRUE.equals(att.getIsStatutoryHoliday());
            int nightMinutes = (att.getNightWorkMinutes() != null) ? att.getNightWorkMinutes() : 0;
            int effectiveOvertime = isStatutoryHoliday ? 0 : att.getOvertimeMinutes();
            int nightOvertime = (!isStatutoryHoliday && effectiveOvertime > 0 && nightMinutes > 0)
                    ? Math.min(effectiveOvertime, nightMinutes)
                    : 0;

            // 6引数完全版日別計算（労基法第37条: 法定休日35%、休日深夜60%、時間外25%、深夜25%、深夜時間外50%）
            PayrollCalculator.DailyPayResult dailyPay = PayrollCalculator.calculateDailyPay(
                    hourlyWage,
                    att.getNetWorkMinutes(),
                    nightMinutes,
                    effectiveOvertime,
                    nightOvertime,
                    isStatutoryHoliday
            );

            // 1日1回通勤手当支給および月額上限枠内での配分
            int transportAmount = 0;
            if (!workedDates.contains(workDate)) {
                workedDates.add(workDate);
                Integer dailyTransportVal = useBatchContracts
                        ? (contract != null ? contract.getDailyTransportFee() : null)
                        : payrollMapper.findDailyTransportFeeForStaffOnDate(staffId, workDate);
                int dailyTransport = (dailyTransportVal != null) ? dailyTransportVal : 0;
                int remainingLimit = Math.max(0, transportLimit - totalTransportAllowance);
                transportAmount = Math.min(dailyTransport, remainingLimit);
                totalTransportAllowance = Math.addExact(totalTransportAllowance, transportAmount);
            }

            totalWorkMinutes = Math.addExact(totalWorkMinutes, att.getNetWorkMinutes());
            totalNightMinutes = Math.addExact(totalNightMinutes, nightMinutes);
            totalOvertimeMinutes = Math.addExact(totalOvertimeMinutes, effectiveOvertime);
            totalBasePay = Math.addExact(totalBasePay, dailyPay.basePay());
            totalNightAllowance = Math.addExact(totalNightAllowance, dailyPay.nightAllowance());
            totalOvertimeAllowance = Math.addExact(totalOvertimeAllowance, dailyPay.overtimeAllowance());
            totalHolidayAllowance = Math.addExact(totalHolidayAllowance, dailyPay.holidayAllowance());

            PayrollDailyDetailDto detail = new PayrollDailyDetailDto();
            detail.setAttendanceId(att.getAttendanceId());
            detail.setWorkDate(workDate);
            detail.setAppliedHourlyWage(hourlyWage);
            detail.setTotalBreakMinutes(att.getTotalBreakMinutes());
            detail.setNetWorkMinutes(att.getNetWorkMinutes());
            detail.setNightWorkMinutes(nightMinutes);
            detail.setOvertimeMinutes(effectiveOvertime);
            detail.setNightOvertimeMinutes(dailyPay.nightOvertimeMinutes());
            detail.setIsStatutoryHoliday(isStatutoryHoliday);
            detail.setBasePay(dailyPay.basePay());
            detail.setNightAllowance(dailyPay.nightAllowance());
            detail.setOvertimeAllowance(dailyPay.overtimeAllowance());
            detail.setHolidayAllowance(dailyPay.holidayAllowance());
            detail.setTransportAmount(transportAmount);

            detailsToInsert.add(detail);
            monthlyOvertimeEntries.add(new PayrollCalculator.MonthlyOvertimeEntry(
                    hourlyWage, effectiveOvertime, isStatutoryHoliday
            ));
        }

        Integer appliedHourlyWage = (uniqueWages.size() == 1) ? uniqueWages.iterator().next() : null;

        // 労働基準法第37条第1項但書: 月60時間超法定時間外労働割増 (25%追加加算、法定休日労働は除外)
        int over60OvertimeAllowance = PayrollCalculator.calculateMonthlyOver60OvertimeAllowance(monthlyOvertimeEntries);
        totalOvertimeAllowance = Math.addExact(totalOvertimeAllowance, over60OvertimeAllowance);

        int grossPay = PayrollCalculator.calculateAndVerifyGrossPay(
                totalBasePay,
                totalNightAllowance,
                totalOvertimeAllowance,
                totalHolidayAllowance,
                totalTransportAllowance
        );

        PayrollDto payroll = new PayrollDto();
        payroll.setStoreId(storeId);
        payroll.setStoreStaffId(staffId);
        payroll.setTargetYearMonth(targetYearMonth);
        payroll.setRangeStartDate(startDate);
        payroll.setRangeEndDate(endDate);
        payroll.setWorkDaysCount(workedDates.size());
        payroll.setTotalWorkMinutes(totalWorkMinutes);
        payroll.setTotalNightMinutes(totalNightMinutes);
        payroll.setTotalOvertimeMinutes(totalOvertimeMinutes);
        payroll.setAppliedHourlyWage(appliedHourlyWage);
        payroll.setAppliedTransportLimit(transportLimit);
        payroll.setBasePay(totalBasePay);
        payroll.setNightAllowance(totalNightAllowance);
        payroll.setOvertimeAllowance(totalOvertimeAllowance);
        payroll.setHolidayAllowance(totalHolidayAllowance);
        payroll.setTransportAllowance(totalTransportAllowance);
        payroll.setGrossPay(grossPay);
        payroll.setPayrollStatus("DRAFT");

        payrollMapper.upsertPayroll(payroll);

        // 日別詳細スナップショットの再保存
        payrollMapper.deleteDailyDetailsByPayrollId(payroll.getPayrollId());
        for (PayrollDailyDetailDto detail : detailsToInsert) {
            detail.setPayrollId(payroll.getPayrollId());
            payrollMapper.insertPayrollDailyDetail(detail);
        }

        return payroll;
    }

    /**
     * 勤怠一覧を日付・出勤時刻の昇順に整列し、法定休日判定および分割勤務の日次8時間超過再配分を行う
     */
    private List<AttendanceDto> prepareAttendancesWithDailyOvertime(List<AttendanceDto> rawAttendances) {
        if (rawAttendances == null || rawAttendances.isEmpty()) {
            return Collections.emptyList();
        }
        List<AttendanceDto> sorted = new ArrayList<>();
        for (AttendanceDto att : rawAttendances) {
            if (att == null || att.getWorkDate() == null || att.getNetWorkMinutes() == null) {
                Long attId = (att != null) ? att.getAttendanceId() : null;
                Long attStaffId = (att != null) ? att.getStoreStaffId() : null;
                throw new IllegalStateException("完了勤怠に必須項目(勤務日または実労働時間)が欠損しています。(勤怠ID: " + attId + ", 職員ID: " + attStaffId + ")");
            }
            if (att.getNetWorkMinutes() < 0) {
                throw new IllegalStateException("実労働時間が負数です。(勤怠ID: " + att.getAttendanceId() + ", 実労働分: " + att.getNetWorkMinutes() + ")");
            }
            if (att.getWorkDate().getDayOfWeek() == statutoryHolidayDayOfWeek) {
                att.setIsStatutoryHoliday(true);
            }
            sorted.add(att);
        }
        sorted.sort(Comparator.comparing(AttendanceDto::getWorkDate)
                .thenComparing(AttendanceDto::getClockInAt, Comparator.nullsLast(Comparator.naturalOrder())));

        Map<LocalDate, List<AttendanceDto>> attendancesByDate = new LinkedHashMap<>();
        for (AttendanceDto att : sorted) {
            attendancesByDate.computeIfAbsent(att.getWorkDate(), k -> new ArrayList<>()).add(att);
        }

        for (List<AttendanceDto> dayList : attendancesByDate.values()) {
            int dayAccumulatedNet = 0;
            for (AttendanceDto att : dayList) {
                if (Boolean.TRUE.equals(att.getIsStatutoryHoliday())) {
                    att.setOvertimeMinutes(0);
                    continue;
                }
                int prevAccumulated = dayAccumulatedNet;
                dayAccumulatedNet = Math.addExact(dayAccumulatedNet, att.getNetWorkMinutes());
                if (dayAccumulatedNet > 480) {
                    int dayOvertime = (prevAccumulated >= 480)
                            ? att.getNetWorkMinutes()
                            : (dayAccumulatedNet - 480);
                    att.setOvertimeMinutes(dayOvertime);
                } else {
                    att.setOvertimeMinutes(0);
                }
            }
        }

        return sorted;
    }

    /**
     * 給与確定ロック処理（帳簿の不変性を保証）
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void confirmPayroll(Long payrollId, PayrollConfirmRequestDto confirmDto) {
        // 階層型排他制御: Level 1 store_staff を先に獲得 (calculatePayrollForStaff と同一順序: store_staff -> payroll)
        PayrollDto preview = payrollMapper.findById(payrollId);
        if (preview == null) {
            throw new IllegalArgumentException("存在しない給与データです。(ID: " + payrollId + ")");
        }
        payrollMapper.lockStoreStaffForUpdate(preview.getStoreStaffId());

        // Level 2: payroll 行ロックおよび職員ID一致の再検証
        PayrollDto existing = payrollMapper.findByIdForUpdate(payrollId);
        if (existing == null || !Objects.equals(preview.getStoreStaffId(), existing.getStoreStaffId())) {
            throw new IllegalArgumentException("存在しない給与データです。(ID: " + payrollId + ")");
        }

        // ロック獲得後の最新ステータス検証
        if (!"DRAFT".equals(existing.getPayrollStatus())) {
            throw new IllegalStateException("既に確定済みの給与データです。");
        }

        // 精算対象期間終了の検証（締め期間終了前の早期確定を防止, JSTタイムゾーン基準）
        LocalDate todayJst = LocalDate.now(ZoneId.of("Asia/Tokyo"));
        if (!todayJst.isAfter(existing.getRangeEndDate())) {
            throw new IllegalStateException("精算対象期間 (" + existing.getRangeEndDate() + ") が終了する前に給与を確定することはできません。");
        }

        // 未処理勤怠の確認
        int unresolved = payrollMapper.countUnresolvedAttendance(existing.getStoreStaffId(), existing.getRangeStartDate(), existing.getRangeEndDate());
        if (unresolved > 0) {
            throw new IllegalStateException("未処理の勤怠修正申請または勤務中打刻が存在するため、確定できません。");
        }

        // 最新データによる再計算
        PayrollDto recalculated = calculatePayrollForStaff(
                existing.getStoreId(),
                existing.getStoreStaffId(),
                existing.getTargetYearMonth(),
                existing.getRangeStartDate(),
                existing.getRangeEndDate()
        );

        // 店長が確認した金額と再計算金額の不一致チェック
        if (confirmDto != null && confirmDto.getExpectedGrossPay() != null) {
            int expected = confirmDto.getExpectedGrossPay();
            int actual = recalculated.getGrossPay();
            if (expected != actual) {
                throw new IllegalStateException("確認時と金額が一致しません。(確認額: " + expected + "円, 再計算額: " + actual + "円)。再確認が必要です。");
            }
        }

        int updated = payrollMapper.updatePayrollStatusConfirm(payrollId, com.example.kintai.global.common.TimeUtils.nowJst());
        if (updated == 0) {
            throw new IllegalStateException("給与確定ステータスの更新に失敗しました。既に確定済か競合が発生しています。(ID: " + payrollId + ")");
        }
    }

    /**
     * 給与支払確定処理 (Level 1: store_staff -> Level 2: payroll の階層型ロック保証)
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void payPayroll(Long payrollId) {
        // 階層型排他制御: Level 1 store_staff を先に獲得 (store_staff -> payroll)
        PayrollDto preview = payrollMapper.findById(payrollId);
        if (preview == null) {
            throw new IllegalArgumentException("存在しない給与データです。(ID: " + payrollId + ")");
        }
        payrollMapper.lockStoreStaffForUpdate(preview.getStoreStaffId());

        // Level 2: payroll 行ロックおよび職員ID一致の再検証
        PayrollDto existing = payrollMapper.findByIdForUpdate(payrollId);
        if (existing == null || !Objects.equals(preview.getStoreStaffId(), existing.getStoreStaffId())) {
            throw new IllegalArgumentException("存在しない給与データです。(ID: " + payrollId + ")");
        }

        // ロック獲得後の最新ステータス検証
        if (!"CONFIRMED".equals(existing.getPayrollStatus())) {
            throw new IllegalStateException("確定(CONFIRMED)状態の給与データのみ支払処理が可能です。(現在の状態: " + existing.getPayrollStatus() + ")");
        }

        int updated = payrollMapper.updatePayrollStatusPaid(payrollId, com.example.kintai.global.common.TimeUtils.nowJst());
        if (updated == 0) {
            throw new IllegalStateException("給与支払ステータスの更新に失敗しました。既に支払済か競合が発生しています。(ID: " + payrollId + ")");
        }
    }

    /**
     * 給与ヘッダー取得 (認可検証用軽量照会)
     */
    public PayrollDto getPayrollHeader(Long payrollId) {
        PayrollDto payroll = payrollMapper.findById(payrollId);
        if (payroll == null) {
            throw new IllegalArgumentException("存在しない給与データです。(ID: " + payrollId + ")");
        }
        return payroll;
    }

    /**
     * スタッフ個人別給与明細詳細モーダル用データ取得
     */
    public PayrollDetailResponseDto getPayrollDetail(Long payrollId) {
        PayrollDto payroll = payrollMapper.findById(payrollId);
        if (payroll == null) {
            throw new IllegalArgumentException("存在しない給与データです。(ID: " + payrollId + ")");
        }

        List<PayrollDailyDetailDto> details = payrollMapper.findDailyDetailsByPayrollId(payrollId);

        PayrollDetailResponseDto response = new PayrollDetailResponseDto();
        response.setPayrollId(payroll.getPayrollId());
        response.setStoreId(payroll.getStoreId());
        response.setStoreStaffId(payroll.getStoreStaffId());
        response.setStaffName(payroll.getStaffName());
        response.setTargetYearMonth(payroll.getTargetYearMonth());
        response.setAppliedHourlyWage(payroll.getAppliedHourlyWage());

        PayrollDetailResponseDto.PayrollSummary summary = new PayrollDetailResponseDto.PayrollSummary();
        summary.setWorkDaysCount(payroll.getWorkDaysCount());
        summary.setTotalWorkMinutes(payroll.getTotalWorkMinutes());
        summary.setTotalNightMinutes(payroll.getTotalNightMinutes());
        summary.setTotalOvertimeMinutes(payroll.getTotalOvertimeMinutes());
        summary.setBasePay(payroll.getBasePay());
        summary.setNightAllowance(payroll.getNightAllowance());
        summary.setOvertimeAllowance(payroll.getOvertimeAllowance());
        summary.setHolidayAllowance(payroll.getHolidayAllowance());
        summary.setTransportAllowance(payroll.getTransportAllowance());
        summary.setGrossPay(payroll.getGrossPay());
        summary.setPayrollStatus(payroll.getPayrollStatus());
        response.setSummary(summary);

        DateTimeFormatter timeFormatter = DateTimeFormatter.ofPattern("HH:mm");
        List<Long> attendanceIds = details.stream()
                .map(PayrollDailyDetailDto::getAttendanceId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, AttendanceDto> attendanceById = new HashMap<>();
        if (!attendanceIds.isEmpty()) {
            for (AttendanceDto att : attendanceMapper.findByIds(attendanceIds)) {
                attendanceById.put(att.getAttendanceId(), att);
            }
        }
        List<PayrollDetailResponseDto.DailyAttendanceDetail> dailyList = new ArrayList<>();

        for (PayrollDailyDetailDto d : details) {
            PayrollDetailResponseDto.DailyAttendanceDetail daily = new PayrollDetailResponseDto.DailyAttendanceDetail();
            daily.setWorkDate(d.getWorkDate().toString());
            daily.setBreakMinutes(d.getTotalBreakMinutes());
            daily.setNetWorkMinutes(d.getNetWorkMinutes());
            daily.setNightMinutes(d.getNightWorkMinutes());
            daily.setOvertimeMinutes(d.getOvertimeMinutes());
            daily.setAppliedHourlyWage(d.getAppliedHourlyWage());
            daily.setBasePay(d.getBasePay());
            daily.setNightAllowance(d.getNightAllowance());
            daily.setOvertimeAllowance(d.getOvertimeAllowance());
            daily.setHolidayAllowance(d.getHolidayAllowance());
            daily.setTransportAmount(d.getTransportAmount());

            // 元勤怠データから打刻時刻情報を補完
            AttendanceDto originalAtt = attendanceById.get(d.getAttendanceId());
            if (originalAtt != null) {
                daily.setClockInAt(originalAtt.getClockInAt() != null ? originalAtt.getClockInAt().format(timeFormatter) : "-");
                daily.setClockOutAt(originalAtt.getClockOutAt() != null ? originalAtt.getClockOutAt().format(timeFormatter) : "-");
            } else {
                daily.setClockInAt("-");
                daily.setClockOutAt("-");
            }

            dailyList.add(daily);
        }

        response.setDailyAttendances(dailyList);
        return response;
    }

    private static StaffContractHistoryDto resolveContractOnDate(
            List<StaffContractHistoryDto> contractHistories, LocalDate workDate) {
        for (StaffContractHistoryDto h : contractHistories) {
            if (!h.getEffectiveFrom().isAfter(workDate)
                    && (h.getEffectiveTo() == null || h.getEffectiveTo().isAfter(workDate))) {
                return h;
            }
        }
        return null;
    }

    /**
     * 給与台帳 Excel エクスポート
     */
    public byte[] exportPayrollToExcel(Long storeId, String targetYearMonth) throws IOException {
        String canonicalYearMonth = PayrollExcelExporter.parseAndValidateYearMonth(targetYearMonth);
        List<PayrollDto> payrolls = getPayrollsByStoreAndMonth(storeId, canonicalYearMonth);
        return PayrollExcelExporter.exportToExcel(canonicalYearMonth, payrolls);
    }

    /**
     * 勤怠修正承認・却下・強制締め後に影響を受ける未確定(DRAFT)給与を別トランザクションで再計算する (DEFECT-D9-01)
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void recalculateDraftPayrollsImpactedByDate(Long storeStaffId, LocalDate workDate) {
        if (storeStaffId == null || workDate == null) {
            return;
        }
        List<PayrollDto> impactedDrafts = payrollMapper.findDraftPayrollsImpactedByDate(storeStaffId, workDate);
        if (impactedDrafts == null || impactedDrafts.isEmpty()) {
            return;
        }
        for (PayrollDto draft : impactedDrafts) {
            if (draft == null || draft.getRangeStartDate() == null || draft.getRangeEndDate() == null) {
                continue;
            }
            LocalDate startDate = draft.getRangeStartDate();
            LocalDate endDate = draft.getRangeEndDate();
            int unresolved = payrollMapper.countUnresolvedAttendance(storeStaffId, startDate, endDate);
            if (unresolved > 0) {
                log.warn("Skipped DRAFT payroll recalculation due to unresolved attendance: storeStaffId={}, targetYearMonth={}, unresolved={}",
                        storeStaffId, draft.getTargetYearMonth(), unresolved);
                continue;
            }
            LocalDate boundaryWeekStart = startDate.with(TemporalAdjusters.previousOrSame(weekStartDay));
            if (boundaryWeekStart.isBefore(startDate)) {
                int boundaryUnresolved = payrollMapper.countUnresolvedAttendance(
                        storeStaffId, boundaryWeekStart, startDate.minusDays(1));
                if (boundaryUnresolved > 0) {
                    log.warn("Skipped DRAFT payroll recalculation due to boundary unresolved attendance: storeStaffId={}, targetYearMonth={}, boundaryUnresolved={}",
                            storeStaffId, draft.getTargetYearMonth(), boundaryUnresolved);
                    continue;
                }
            }
            calculatePayrollForStaffInternal(
                    draft.getStoreId(),
                    storeStaffId,
                    draft.getTargetYearMonth(),
                    startDate,
                    endDate,
                    true
            );
        }
    }
}
