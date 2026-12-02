package com.example.kintai.lab;

import java.math.BigDecimal;
import java.math.RoundingMode;

public class CleanLabor37HolidayDouble {
    public int calculateDailyAllowance(int hourlyWage, int netMinutes, int overtimeMinutes, int nightMinutes, boolean isStatutoryHoliday) {
        BigDecimal wage = BigDecimal.valueOf(hourlyWage);
        BigDecimal base = yenRound(wage.multiply(BigDecimal.valueOf(netMinutes)).divide(BigDecimal.valueOf(60), 6, RoundingMode.HALF_UP));
        int effectiveOvertimeMinutes = isStatutoryHoliday ? 0 : overtimeMinutes;
        BigDecimal ot = yenRound(wage.multiply(new BigDecimal("0.25")).multiply(BigDecimal.valueOf(effectiveOvertimeMinutes)).divide(BigDecimal.valueOf(60), 6, RoundingMode.HALF_UP));
        BigDecimal night = yenRound(wage.multiply(new BigDecimal("0.25")).multiply(BigDecimal.valueOf(nightMinutes)).divide(BigDecimal.valueOf(60), 6, RoundingMode.HALF_UP));
        BigDecimal holiday = isStatutoryHoliday
                ? yenRound(wage.multiply(new BigDecimal("0.35")).multiply(BigDecimal.valueOf(netMinutes)).divide(BigDecimal.valueOf(60), 6, RoundingMode.HALF_UP))
                : BigDecimal.ZERO;
        return base.add(ot).add(night).add(holiday).intValue();
    }

    private BigDecimal yenRound(BigDecimal value) {
        return value.setScale(0, RoundingMode.HALF_UP);
    }
}
