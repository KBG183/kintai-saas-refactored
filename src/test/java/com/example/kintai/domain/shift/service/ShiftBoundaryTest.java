package com.example.kintai.domain.shift.service;

import com.example.kintai.domain.shift.dto.ShiftDto;
import com.example.kintai.domain.shift.mapper.ShiftMapper;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ShiftBoundaryTest {
    private final ShiftMapper mapper = mock(ShiftMapper.class);
    private final ShiftService service = new ShiftService(mapper);
    private final LocalDate date = LocalDate.of(2026, 5, 1);

    @ParameterizedTest
    @CsvSource({"360,0", "361,45", "525,45", "526,60"})
    void overnightShiftBreakThresholds(int duration, int expectedBreak) {
        var start = date.atTime(22, 0);
        assertThat(service.calculateRecommendedBreakMinutes(start, start.plusMinutes(duration))).isEqualTo(expectedBreak);
    }

    @ParameterizedTest
    @CsvSource({"SUBMITTED,20,4", "CONFIRMED,21,5", "REJECTED,20,4"})
    void calendarUsesDatesForCurrentStatus(String status, int startHour, int endHour) {
        var shift = new ShiftDto();
        shift.setShiftId(4L);
        shift.setStoreStaffId(7L);
        shift.setStatus(status);
        shift.setRequestedStartAt(date.atTime(20, 0));
        shift.setRequestedEndAt(date.plusDays(1).atTime(4, 0));
        shift.setConfirmedStartAt(date.atTime(21, 0));
        shift.setConfirmedEndAt(date.plusDays(1).atTime(5, 0));
        when(mapper.findShiftEvents(2L, date, date.plusDays(1))).thenReturn(List.of(shift));
        var events = service.getCalendarEvents(2L, date, date.plusDays(1));
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(LocalDateTime.parse(event.getStart())).isEqualTo(date.atTime(startHour, 0));
            assertThat(LocalDateTime.parse(event.getEnd())).isEqualTo(date.plusDays(1).atTime(endHour, 0));
            assertThat(event.getExtendedProps().getStoreStaffId()).isEqualTo(7L);
            assertThat(event.getExtendedProps().getStatus()).isEqualTo(status);
        });
    }

    @Test
    void reassignmentAfterStaffLockStopsRejection() {
        var original = new ShiftDto();
        original.setStoreId(2L);
        original.setStoreStaffId(11L);
        var reassigned = new ShiftDto();
        reassigned.setStoreId(2L);
        reassigned.setStoreStaffId(12L);
        reassigned.setStatus("SUBMITTED");
        when(mapper.findById(4L)).thenReturn(original);
        when(mapper.findByIdForUpdate(4L, 2L)).thenReturn(reassigned);
        assertThatThrownBy(() -> service.rejectShift(4L, "memo", 2L)).isInstanceOf(IllegalStateException.class);
        verify(mapper, never()).updateShiftReject(any(), any(), any());
    }
}
