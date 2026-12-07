package com.example.kintai.domain.payroll.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class PayrollCalculator {

    public static final int DEFAULT_WEEKLY_STATUTORY_MINUTES = 2400;
    public static final int DEFAULT_MONTHLY_OVERTIME_THRESHOLD_MINUTES = 3600;

    private PayrollCalculator() {}

    public record DateRange(LocalDate startDate, LocalDate endDate) {}

    public record WeeklyWorkEntry(
            LocalDate workDate,
            int netWorkMinutes,
            int dailyOvertimeMinutes,
            boolean isStatutoryHoliday
    ) {}

    public record MonthlyOvertimeEntry(
            int hourlyWage,
            int overtimeMinutes,
            boolean isStatutoryHoliday
    ) {}

    public record DailyPayResult(
            int basePay,
            int nightAllowance,
            int overtimeAllowance,
            int nightOvertimeAllowance,
            int holidayAllowance,
            int nightOvertimeMinutes,
            int totalPay
    ) {}

    /**
     * 店舗の給与締日（payCutoffDay: 1~28 または 99=末日締）に基づく実際の集計期間を算出
     */
    public static DateRange resolveDateRange(String targetYearMonthStr, int payCutoffDay) {
        if (targetYearMonthStr == null) {
            throw new IllegalArgumentException("対象年月は必須です。");
        }

        if (payCutoffDay != 99 && (payCutoffDay < 1 || payCutoffDay > 28)) {
            throw new IllegalArgumentException("無効な給与締日です (1~28 または 99=末日締): " + payCutoffDay);
        }

        YearMonth ym;
        try {
            ym = YearMonth.parse(targetYearMonthStr);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("無効な年月フォーマットです。(例: 2026-10): " + targetYearMonthStr, e);
        }

        if (payCutoffDay == 99) {
            LocalDate start = ym.atDay(1);
            LocalDate end = ym.atEndOfMonth();
            return new DateRange(start, end);
        } else {
            YearMonth prevYm = ym.minusMonths(1);
            // 2月の28日締め等で atDay(29) の例外発生を防止するため plusDays(1) を適用
            LocalDate start = prevYm.atDay(payCutoffDay).plusDays(1);
            LocalDate end = ym.atDay(payCutoffDay);
            return new DateRange(start, end);
        }
    }

    /**
     * 労働基準法第37条に準拠した日別支給額および法定割増手当算出
     *
     * @param hourlyWage 勤務日基準の適用契約時給
     * @param totalNetWorkMinutes 該当日の総実労働時間 (分)
     * @param totalNightMinutes 該当日の総深夜労働時間 (分)
     * @param totalOvertimeMinutes 該当日の総時間外労働時間 (分)
     */
    public static DailyPayResult calculateDailyPay(
            int hourlyWage,
            int totalNetWorkMinutes,
            int totalNightMinutes,
            int totalOvertimeMinutes
    ) {
        return calculateDailyPay(hourlyWage, totalNetWorkMinutes, totalNightMinutes, totalOvertimeMinutes, 0, false);
    }

    /**
     * 労働基準法第37条の多段階割増（法定休日労働 135%/160%、深夜時間外 150%）完全対応算出
     *
     * @param hourlyWage 勤務日基準の適用契約時給
     * @param totalNetWorkMinutes 該当日の総実労働時間 (分)
     * @param totalNightMinutes 該当日の総深夜労働時間 (分)
     * @param totalOvertimeMinutes 該当日の総時間外労働時間 (分)
     * @param nightOvertimeMinutes 深夜かつ時間外に重複する労働時間 (分, 150%割増対象)
     * @param isStatutoryHoliday 法定休日労働該当フラグ (trueの場合35%加算)
     */
    public static DailyPayResult calculateDailyPay(
            int hourlyWage,
            int totalNetWorkMinutes,
            int totalNightMinutes,
            int totalOvertimeMinutes,
            int nightOvertimeMinutes,
            boolean isStatutoryHoliday
    ) {
        if (hourlyWage < 0 || totalNetWorkMinutes < 0 || totalNightMinutes < 0 || totalOvertimeMinutes < 0 || nightOvertimeMinutes < 0) {
            throw new IllegalArgumentException("時給および勤務時間は0以上である必要があります。");
        }
        if (totalNightMinutes > totalNetWorkMinutes || totalOvertimeMinutes > totalNetWorkMinutes) {
            throw new IllegalArgumentException("深夜または時間外労働時間が総実労働時間を超過することはできません。");
        }

        // 基本給 (100%): 時給 * 実労働分 / 60
        int basePay = yenRound(BigDecimal.valueOf(hourlyWage).multiply(BigDecimal.valueOf(totalNetWorkMinutes)), 60);

        // 法定休日割増 (35%加算): 時給 * 0.35 * 実労働分 / 60
        int holidayAllowance = 0;
        int effectiveOvertimeMinutes = totalOvertimeMinutes;
        int effectiveNightOvertimeMinutes = nightOvertimeMinutes;

        if (isStatutoryHoliday) {
            holidayAllowance = yenRound(BigDecimal.valueOf(hourlyWage).multiply(BigDecimal.valueOf(35L)).multiply(BigDecimal.valueOf(totalNetWorkMinutes)), 6000);
            // 労基法第37条第1項・通達に基づき、法定休日労働は時間外労働割増(25%)の対象外（35%休日手当または60%休日深夜手当が優先）
            effectiveOvertimeMinutes = 0;
            effectiveNightOvertimeMinutes = 0;
        }

        // 深夜割増 (25%加算): 時給 * 0.25 * 深夜分 / 60 = 時給 * 深夜分 / 240
        int nightAllowance = yenRound(BigDecimal.valueOf(hourlyWage).multiply(BigDecimal.valueOf(totalNightMinutes)), 240);

        // 時間外割増 (25%加算): 時給 * 0.25 * 残業分 / 60 = 時給 * 残業分 / 240
        int overtimeAllowance = yenRound(BigDecimal.valueOf(hourlyWage).multiply(BigDecimal.valueOf(effectiveOvertimeMinutes)), 240);

        // 深夜時間外割増 (50%重複の整合性監査用内訳): 時給 * 0.50 * 深夜残業分 / 60
        // ※ 労基法第37条の加算原則に基づき、重複分は nightAllowance(25%) と overtimeAllowance(25%) に内包されて合計50%を満たします。
        // ※ 二重計上防止のため、totalPay は独立加算された各手当の合計値として厳密に一致させます。
        int nightOvertimeAllowance = 0;
        if (effectiveNightOvertimeMinutes > 0) {
            nightOvertimeAllowance = yenRound(BigDecimal.valueOf(hourlyWage).multiply(BigDecimal.valueOf(effectiveNightOvertimeMinutes)), 120);
        }

        int totalPay = basePay + holidayAllowance + nightAllowance + overtimeAllowance;
        return new DailyPayResult(basePay, nightAllowance, overtimeAllowance, nightOvertimeAllowance, holidayAllowance, effectiveNightOvertimeMinutes, totalPay);
    }

    /**
     * 労働基準法第32条第1項および第37条に基づく週40時間（2,400分）超過の追加時間外労働分を算出
     * 日次8時間超過分（dailyOvertimeMinutes）および法定休日労働（isStatutoryHoliday=true）を除外した通常労働時間を週単位で累積する。
     */
    public static List<Integer> distributeWeeklyOvertimeMinutes(
            List<WeeklyWorkEntry> entries,
            DayOfWeek weekStartDay
    ) {
        return distributeWeeklyOvertimeMinutes(entries, weekStartDay, DEFAULT_WEEKLY_STATUTORY_MINUTES, Collections.emptyMap());
    }

    /**
     * 労働基準法第32条第1項および第37条に基づく週法定労働時間超過の追加時間外労働分を算出（境界週の繰越対応）
     */
    public static List<Integer> distributeWeeklyOvertimeMinutes(
            List<WeeklyWorkEntry> entries,
            DayOfWeek weekStartDay,
            int weeklyLimitMinutes,
            Map<LocalDate, Integer> initialWeeklyRegularMinutes
    ) {
        if (entries == null || weekStartDay == null) {
            throw new IllegalArgumentException("勤怠一覧および週起算曜日は必須です。");
        }
        if (weeklyLimitMinutes <= 0) {
            throw new IllegalArgumentException("週法定労働時間の上限は1分以上である必要があります。");
        }

        Map<LocalDate, Integer> weeklyRegularMap = new HashMap<>();
        if (initialWeeklyRegularMinutes != null) {
            for (Map.Entry<LocalDate, Integer> init : initialWeeklyRegularMinutes.entrySet()) {
                if (init.getKey() == null || init.getValue() == null || init.getValue() < 0) {
                    throw new IllegalArgumentException("境界週の繰越労働時間は0以上である必要があります。");
                }
                weeklyRegularMap.put(init.getKey(), init.getValue());
            }
        }

        List<Integer> weeklyOvertimeList = new ArrayList<>(Collections.nCopies(entries.size(), 0));
        List<Integer> sortedIndices = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            WeeklyWorkEntry entry = entries.get(i);
            if (entry == null || entry.workDate() == null) {
                throw new IllegalArgumentException("勤務日を含む勤怠エントリは必須です。");
            }
            if (entry.netWorkMinutes() < 0 || entry.dailyOvertimeMinutes() < 0) {
                throw new IllegalArgumentException("労働時間および日次時間外労働時間は0以上である必要があります。");
            }
            if (entry.dailyOvertimeMinutes() > entry.netWorkMinutes()) {
                throw new IllegalArgumentException("日次時間外労働時間が総実労働時間を超過することはできません。");
            }
            sortedIndices.add(i);
        }
        // 未整列入力でも時系列に正しく週次累積するため、元のインデックスを保持したまま勤務日昇順に整列
        sortedIndices.sort((a, b) -> entries.get(a).workDate().compareTo(entries.get(b).workDate()));

        for (int idx : sortedIndices) {
            WeeklyWorkEntry entry = entries.get(idx);
            if (entry.isStatutoryHoliday()) {
                // 法定休日労働は休日割増(35%/60%)の対象であり、週40時間算定および週時間外加算から除外
                weeklyOvertimeList.set(idx, 0);
                continue;
            }

            LocalDate weekStart = entry.workDate().with(TemporalAdjusters.previousOrSame(weekStartDay));
            int dailyRegularMinutes = entry.netWorkMinutes() - entry.dailyOvertimeMinutes();
            int prevWeekly = weeklyRegularMap.getOrDefault(weekStart, 0);
            int newWeekly = Math.addExact(prevWeekly, dailyRegularMinutes);
            weeklyRegularMap.put(weekStart, newWeekly);

            int weeklyAdditionalOvertime = 0;
            if (newWeekly > weeklyLimitMinutes) {
                weeklyAdditionalOvertime = (prevWeekly >= weeklyLimitMinutes)
                        ? dailyRegularMinutes
                        : (newWeekly - weeklyLimitMinutes);
            }
            weeklyOvertimeList.set(idx, weeklyAdditionalOvertime);
        }

        return weeklyOvertimeList;
    }

    /**
     * 労働基準法第37条第1項但書に基づく月60時間（3,600分）超法定時間外労働の追加割増手当（+25%）を算出
     * 法定休日労働（isStatutoryHoliday=true）は同但書に基づき算定対象から除外する。
     */
    public static int calculateMonthlyOver60OvertimeAllowance(List<MonthlyOvertimeEntry> entries) {
        if (entries == null) {
            throw new IllegalArgumentException("月次時間外労働一覧は必須です。");
        }

        int cumulativeOvertime = 0;
        int over60OvertimeAllowance = 0;

        for (MonthlyOvertimeEntry entry : entries) {
            if (entry == null) {
                throw new IllegalArgumentException("月次時間外労働エントリは必須です。");
            }
            if (entry.hourlyWage() < 0 || entry.overtimeMinutes() < 0) {
                throw new IllegalArgumentException("時給および時間外労働時間は0以上である必要があります。");
            }
            if (entry.isStatutoryHoliday() || entry.overtimeMinutes() == 0) {
                continue;
            }
            if (entry.hourlyWage() == 0) {
                throw new IllegalArgumentException("時間外労働に対する契約時給は1円以上である必要があります。");
            }

            int prevCumulative = cumulativeOvertime;
            cumulativeOvertime = Math.addExact(cumulativeOvertime, entry.overtimeMinutes());

            if (cumulativeOvertime > DEFAULT_MONTHLY_OVERTIME_THRESHOLD_MINUTES) {
                int excessInThisDay = (prevCumulative >= DEFAULT_MONTHLY_OVERTIME_THRESHOLD_MINUTES)
                        ? entry.overtimeMinutes()
                        : (cumulativeOvertime - DEFAULT_MONTHLY_OVERTIME_THRESHOLD_MINUTES);

                int additionalAllowance = yenRound(
                        BigDecimal.valueOf(entry.hourlyWage()).multiply(BigDecimal.valueOf(excessInThisDay)),
                        240
                );
                over60OvertimeAllowance = Math.addExact(over60OvertimeAllowance, additionalAllowance);
            }
        }

        return over60OvertimeAllowance;
    }

    /**
     * 日本円の整数四捨五入 (RoundingMode.HALF_UP)
     */
    public static int yenRound(BigDecimal numerator, int denominator) {
        return numerator.divide(BigDecimal.valueOf(denominator), 0, RoundingMode.HALF_UP)
                .intValueExact();
    }

    /**
     * 各支給項目（日次1円未満HALF_UP丸め済みの基本給・各種手当）を合算し、
     * 非負整合性および整数オーバーフローを検証して総支給額を算出する。
     */
    public static int calculateAndVerifyGrossPay(
            int basePay,
            int nightAllowance,
            int overtimeAllowance,
            int holidayAllowance,
            int transportAllowance
    ) {
        if (basePay < 0 || nightAllowance < 0 || overtimeAllowance < 0
                || holidayAllowance < 0 || transportAllowance < 0) {
            throw new IllegalStateException("支給項目に負数の金額を含めることはできません。");
        }
        return Math.addExact(
                Math.addExact(Math.addExact(basePay, nightAllowance), overtimeAllowance),
                Math.addExact(holidayAllowance, transportAllowance)
        );
    }
}
