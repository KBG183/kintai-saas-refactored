package com.example.kintai.domain.shift.controller;

import com.example.kintai.domain.member.dto.MemberDto;
import com.example.kintai.domain.shift.dto.CalendarEventDto;
import com.example.kintai.domain.shift.service.ShiftService;
import com.example.kintai.global.security.CustomUserDetails;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ShiftCalendarAccessTest {
    private final ShiftService shifts = mock(ShiftService.class);
    private final ShiftApiController controller = new ShiftApiController(shifts);
    private final LocalDate start = LocalDate.of(2026, 5, 1);
    private final LocalDate end = start.plusMonths(1);

    private CustomUserDetails staff(Long store) {
        var member = new MemberDto();
        member.setRole("ROLE_STAFF");
        return new CustomUserDetails(member, 8L, store);
    }

    @Test
    void missingAssignmentAndForeignStoreNeverReadCalendar() {
        assertThatExceptionOfType(ResponseStatusException.class)
                .isThrownBy(() -> controller.getEvents(3L, start, end, staff(null)))
                .satisfies(error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
        assertThatExceptionOfType(ResponseStatusException.class)
                .isThrownBy(() -> controller.getEvents(3L, start, end, staff(4L)))
                .satisfies(error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        verifyNoInteractions(shifts);
    }

    @Test
    void ownStoreReturnsEventsForRequestedRange() {
        var events = List.of(new CalendarEventDto());
        when(shifts.getCalendarEvents(3L, start, end)).thenReturn(events);
        assertThat(controller.getEvents(3L, start, end, staff(3L)).getBody()).containsExactlyElementsOf(events);
    }
}
