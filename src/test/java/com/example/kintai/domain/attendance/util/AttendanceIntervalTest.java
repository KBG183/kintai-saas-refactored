package com.example.kintai.domain.attendance.util;

import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import com.example.kintai.domain.attendance.util.AttendanceTimeCalculator.BreakInterval;
import com.example.kintai.domain.attendance.util.AttendanceTimeCalculator.CalculationResult;
import static org.assertj.core.api.Assertions.*;

class AttendanceIntervalTest {
    private final LocalDateTime start = LocalDateTime.parse("2024-02-29T14:00");

    @Test
    void adjacentBreaksDelayOvertimeAcrossTheNightBoundary() {
        var result = AttendanceTimeCalculator.calculate(start, start.plusHours(9), List.of(
                new BreakInterval(start.plusMinutes(480), start.plusMinutes(490)),
                new BreakInterval(start.plusMinutes(470), start.plusMinutes(480))));
        assertThat(result).isEqualTo(new CalculationResult(540, 20, 520, 50, 40, 40));
    }

    @Test
    void fiveAmEndsNightWorkEvenAcrossMonthBoundary() {
        var result = AttendanceTimeCalculator.calculate(start.withHour(22), start.plusDays(1).withHour(5).plusMinutes(1), null);
        assertThat(result).isEqualTo(new CalculationResult(421, 0, 421, 420, 0, 0));
    }

    @ParameterizedTest
    @CsvSource({"-1,5", "59,61", "0,60", "31,30"})
    void rejectsInvalidOrFullShiftBreak(long from, long to) {
        assertThatThrownBy(() -> AttendanceTimeCalculator.calculate(start, start.plusHours(1),
                List.of(new BreakInterval(start.plusMinutes(from), start.plusMinutes(to)))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsBreakWithIdenticalStartAndEnd() {
        var instant = start.plusMinutes(30);
        assertThatIllegalArgumentException().isThrownBy(() -> new BreakInterval(instant, instant));
    }

    @Test
    void rejectsOneMinuteOverlap() {
        var first = new BreakInterval(start.plusMinutes(5), start.plusMinutes(15));
        var second = new BreakInterval(start.plusMinutes(14), start.plusMinutes(18));
        assertThatThrownBy(() -> AttendanceTimeCalculator.calculate(start, start.plusHours(1), List.of(second, first)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
