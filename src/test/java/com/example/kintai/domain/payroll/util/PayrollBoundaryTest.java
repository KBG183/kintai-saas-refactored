package com.example.kintai.domain.payroll.util;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import com.example.kintai.domain.payroll.util.PayrollCalculator.MonthlyOvertimeEntry;
import static org.assertj.core.api.Assertions.*;

class PayrollBoundaryTest {
    @ParameterizedTest
    @CsvSource({"2024-02,99,2024-02-01,2024-02-29", "2024-01,1,2023-12-02,2024-01-01",
            "2024-03,28,2024-02-29,2024-03-28"})
    void cutoffIncludesBothEndpoints(String month, int cutoff, LocalDate start, LocalDate end) {
        assertThat(PayrollCalculator.resolveDateRange(month, cutoff)).isEqualTo(new PayrollCalculator.DateRange(start, end));
    }

    @ParameterizedTest
    @CsvSource({"0,0", "1,5", "2,10"})
    void excessMinutesArePaidAtTheRateOnTheDayTheyOccur(int excess, int expected) {
        var entries = List.of(new MonthlyOvertimeEntry(960, 3599, false),
                new MonthlyOvertimeEntry(1800, 90, true), new MonthlyOvertimeEntry(960, 1, false),
                new MonthlyOvertimeEntry(1200, excess, false));
        assertThat(PayrollCalculator.calculateMonthlyOver60OvertimeAllowance(entries)).isEqualTo(expected);
    }

    @Test
    void grossPayRejectsOverflowAndNegativeComponents() {
        assertThatThrownBy(() -> PayrollCalculator.calculateAndVerifyGrossPay(Integer.MAX_VALUE, 0, 0, 0, 1))
                .isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> PayrollCalculator.calculateAndVerifyGrossPay(100, 0, 0, -1, 1))
                .isInstanceOf(IllegalStateException.class);
    }
}
