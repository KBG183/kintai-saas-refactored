package com.example.kintai.domain.shift.service;

import com.example.kintai.domain.shift.dto.ShiftConfirmDto;
import com.example.kintai.domain.shift.dto.ShiftDto;
import com.example.kintai.domain.shift.mapper.ShiftMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import com.example.kintai.domain.shift.dto.ShiftRequestDto;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ShiftServiceTest {

    private final ShiftMapper mapper = mock(ShiftMapper.class);
    private final ShiftService requestService = new ShiftService(mapper);
    private final LocalDate workDate = LocalDate.of(2026, 12, 2);

    @BeforeEach
    void setUp() {
        when(mapper.findStoreIdByStoreStaffId(7L)).thenReturn(2L);
    }

    @Test
    void requestShift_rejectsStaffOfAnotherStore() {
        when(mapper.findStoreIdByStoreStaffId(7L)).thenReturn(99L);
        assertThatThrownBy(() -> requestService.requestShift(request("09:00", "18:00"), 2L, 7L))
                .isInstanceOf(AccessDeniedException.class);
        verify(mapper, never()).insertShift(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"confirmed", "REJECTED"})
    void confirmShift_rejectsStatusChangedWhileWaitingForLock(String status) {
        ShiftDto shift = new ShiftDto();
        shift.setStoreId(2L);
        shift.setStoreStaffId(7L);
        shift.setStatus("SUBMITTED");
        when(mapper.findById(100L)).thenReturn(shift);
        when(mapper.findStatusForUpdate(100L)).thenReturn(status);

        assertThatThrownBy(() -> requestService.confirmShift(100L, new ShiftConfirmDto(), 2L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("既に処理済みのシフトです。(Status: " + status + ")");
        var order = inOrder(mapper);
        order.verify(mapper).lockStoreStaffForUpdate(7L);
        order.verify(mapper).findStatusForUpdate(100L);
        verify(mapper, never()).updateShiftConfirm(any());
    }

    @Test
    void requestShift_rejectsCallerMismatch() {
        ShiftRequestDto dto = request("09:00", "18:00");
        assertThatThrownBy(() -> requestService.requestShift(dto, 1L, 7L))
                .isInstanceOf(AccessDeniedException.class);
        verify(mapper, never()).lockStoreStaffForUpdate(anyLong());
        verify(mapper, never()).insertShift(any());
    }

    @Test
    void confirmShift_rejectsIllegalBreakMinutes() {
        ShiftDto shift = new ShiftDto();
        shift.setStoreId(2L);
        shift.setStoreStaffId(7L);
        shift.setWorkDate(workDate);
        when(mapper.findById(100L)).thenReturn(shift);
        when(mapper.findStatusForUpdate(100L)).thenReturn("SUBMITTED");

        ShiftConfirmDto dto = new ShiftConfirmDto();
        dto.setConfirmedStartTime("09:00");
        dto.setConfirmedEndTime("19:00");
        dto.setPlannedBreakMinutes(0);
        assertThatThrownBy(() -> requestService.confirmShift(100L, dto, 2L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("休憩時間は法定基準(60分以上)かつ拘束時間未満で指定してください。");
        verify(mapper, never()).updateShiftConfirm(any());
    }

    private ShiftRequestDto request(String start, String end) {
        ShiftRequestDto dto = new ShiftRequestDto();
        dto.setStoreId(2L);
        dto.setStoreStaffId(7L);
        dto.setWorkDate(workDate);
        dto.setRequestedStartTime(start);
        dto.setRequestedEndTime(end);
        return dto;
    }

    @ParameterizedTest
    @CsvSource({"09:00,18:00,0", "22:00,06:00,1", "06:00,22:00,0"})
    void requestShift_insertsSubmittedShift(String start, String end, int endDay) {
        LocalDateTime startAt = workDate.atTime(LocalTime.parse(start));
        LocalDateTime endAt = workDate.plusDays(endDay).atTime(LocalTime.parse(end));
        requestService.requestShift(request(start, end), 2L, 7L);

        var order = inOrder(mapper);
        var inserted = ArgumentCaptor.forClass(ShiftDto.class);
        order.verify(mapper).lockStoreStaffForUpdate(7L);
        order.verify(mapper).findStoreIdByStoreStaffId(7L);
        order.verify(mapper).existsOverlapShift(7L, startAt, endAt, null);
        order.verify(mapper).insertShift(inserted.capture());
        assertThat(inserted.getValue().getStatus()).isEqualTo("SUBMITTED");
        assertThat(inserted.getValue().getRequestedStartAt()).isEqualTo(startAt);
        assertThat(inserted.getValue().getRequestedEndAt()).isEqualTo(endAt);
    }

    @ParameterizedTest
    @CsvSource({"06:00,22:01", "09:00,09:00"})
    void requestShift_rejectsExcessiveDuration(String start, String end) {
        assertThatThrownBy(() -> requestService.requestShift(request(start, end), 2L, 7L))
                .isInstanceOf(IllegalArgumentException.class);
        verify(mapper, never()).insertShift(any());
    }

    @Test
    void requestShift_rejectsOverlap() {
        when(mapper.existsOverlapShift(7L, workDate.atTime(9, 0),
                workDate.atTime(18, 0), null)).thenReturn(true);
        assertThatThrownBy(() -> requestService.requestShift(request("09:00", "18:00"), 2L, 7L))
                .isInstanceOf(IllegalStateException.class);
        verify(mapper, never()).insertShift(any());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "25:99"})
    void requestShift_rejectsInvalidTime(String invalid) {
        for (ShiftRequestDto dto : java.util.List.of(request(invalid, "18:00"), request("09:00", invalid))) {
            assertThatThrownBy(() -> requestService.requestShift(dto, 2L, 7L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("時刻の形式が不正です。(HH:mm)");
        }
        verify(mapper, never()).insertShift(any());
    }


    @Test
    @DisplayName("IDOR防御: 他店舗のシフトは確定できず、ロック取得・更新も行われない")
    void confirmShift_rejectsShiftOfAnotherStore() {
        ShiftMapper shiftMapper = mock(ShiftMapper.class);
        ShiftService service = new ShiftService(shiftMapper);

        ShiftDto shift = new ShiftDto();
        shift.setStoreId(2L);
        shift.setStoreStaffId(5L);
        shift.setWorkDate(LocalDate.of(2026, 11, 24));
        when(shiftMapper.findById(100L)).thenReturn(shift);

        ShiftConfirmDto dto = new ShiftConfirmDto();
        dto.setConfirmedStartTime("09:00");
        dto.setConfirmedEndTime("17:00");

        // 呼び出し者の所属店舗は 1、シフトの店舗は 2
        assertThatThrownBy(() -> service.confirmShift(100L, dto, 1L))
                .isInstanceOf(AccessDeniedException.class);

        verify(shiftMapper, never()).lockStoreStaffForUpdate(anyLong());
        verify(shiftMapper, never()).updateShiftConfirm(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("IDOR防御: 呼び出し者の店舗IDが不明な場合も拒否される")
    void confirmShift_rejectsUnknownCallerStore() {
        ShiftMapper shiftMapper = mock(ShiftMapper.class);
        ShiftService service = new ShiftService(shiftMapper);

        ShiftDto shift = new ShiftDto();
        shift.setStoreId(1L);
        when(shiftMapper.findById(100L)).thenReturn(shift);

        assertThatThrownBy(() -> service.confirmShift(100L, new ShiftConfirmDto(), null))
                .isInstanceOf(AccessDeniedException.class);
    }
}
