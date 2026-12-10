package com.example.kintai.global.common;

import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.assertj.core.api.Assertions.assertThat;

class TimeUtilsTest {
    @ParameterizedTest
    @CsvSource({"-1,00:00,0時間00分", "59,00:59,0時間59分", "60,01:00,1時間00分", "1507,25:07,25時間07分"})
    void formatsDurationsWithoutDayRollover(int minutes, String clock, String japanese) {
        assertThat(TimeUtils.formatMinutesToHHmm(minutes)).isEqualTo(clock);
        assertThat(TimeUtils.formatMinutesToJapanese(minutes)).isEqualTo(japanese);
    }

    @ParameterizedTest
    @CsvSource({"09:00,18:00,2024-12-31T18:00", "23:00,01:00,2025-01-01T01:00", "09:00,09:00,2025-01-01T09:00"})
    void resolvesEndDateAcrossYearBoundary(String start, String end, LocalDateTime expected) {
        assertThat(TimeUtils.resolveEndDateTime(LocalDate.of(2024, 12, 31), start, end)).isEqualTo(expected);
    }
}
