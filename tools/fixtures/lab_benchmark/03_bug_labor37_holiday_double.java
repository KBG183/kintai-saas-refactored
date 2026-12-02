package com.example.kintai.lab;

import java.math.BigDecimal;
import java.math.RoundingMode;

public class BugLabor37HolidayDouble {
    public int calculateDailyAllowance(int hourlyWage, int netMinutes, int overtimeMinutes, int nightMinutes, boolean isStatutoryHoliday) {
        BigDecimal wage = BigDecimal.valueOf(hourlyWage);
        BigDecimal base = wage.multiply(BigDecimal.valueOf(netMinutes)).divide(BigDecimal.valueOf(60), 0, RoundingMode.HALF_UP);
        // BUG: stacks +25% daily overtime on top of +35% statutory holiday pay
        BigDecimal ot = wage.multiply(new BigDecimal("0.25")).multiply(BigDecimal.valueOf(overtimeMinutes)).divide(BigDecimal.valueOf(60), 0, RoundingMode.HALF_UP);
        BigDecimal night = wage.multiply(new BigDecimal("0.25")).multiply(BigDecimal.valueOf(nightMinutes)).divide(BigDecimal.valueOf(60), 0, RoundingMode.HALF_UP);
        BigDecimal holiday = isStatutoryHoliday
                ? wage.multiply(new BigDecimal("0.35")).multiply(BigDecimal.valueOf(netMinutes)).divide(BigDecimal.valueOf(60), 0, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;
        return base.add(ot).add(night).add(holiday).intValue();
    }
}
