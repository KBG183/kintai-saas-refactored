package com.example.kintai.domain.shift.service;

import com.example.kintai.domain.shift.dto.ShiftBatchConfirmDto;
import com.example.kintai.domain.shift.dto.ShiftBatchConfirmDto.ShiftBatchConfirmItemDto;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
        ShiftDto locked = new ShiftDto();
        locked.setStoreId(2L);
        locked.setStoreStaffId(7L);
        locked.setStatus(status);
        when(mapper.findById(100L)).thenReturn(shift);
        when(mapper.findByIdForUpdate(100L, 2L)).thenReturn(locked);

        assertThatThrownBy(() -> requestService.confirmShift(100L, new ShiftConfirmDto(), 2L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("既に処理済みのシフトです。(Status: " + status + ")");
        var order = inOrder(mapper);
        order.verify(mapper).lockStoreStaffForUpdate(7L);
        order.verify(mapper).findByIdForUpdate(100L, 2L);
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
        ShiftDto locked = new ShiftDto();
        locked.setStoreId(2L);
        locked.setStoreStaffId(7L);
        locked.setWorkDate(workDate);
        locked.setStatus("SUBMITTED");
        when(mapper.findByIdForUpdate(100L, 2L)).thenReturn(locked);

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

    @Test
    void batchConfirmShifts_locksDistinctStaffAndShiftsInAscendingOrder() {
        ShiftDto overnight = submittedShift(200L, 9L);
        overnight.setRequestedStartAt(workDate.atTime(22, 0));
        overnight.setRequestedEndAt(workDate.plusDays(1).atTime(6, 0));
        ShiftDto earlier = submittedShift(100L, 7L);
        ShiftDto later = submittedShift(300L, 7L);
        later.setWorkDate(workDate.plusDays(1));
        later.setRequestedStartAt(workDate.plusDays(1).atTime(9, 0));
        later.setRequestedEndAt(workDate.plusDays(1).atTime(18, 0));
        List<Long> sortedIds = List.of(100L, 200L, 300L);
        when(mapper.findByIds(sortedIds, 2L)).thenReturn(List.of(overnight, earlier, later));
        when(mapper.findShiftsByIdsForUpdate(sortedIds, 2L)).thenReturn(List.of(earlier, overnight, later));
        ShiftBatchConfirmItemDto overnightItem = batchItem(200L);
        overnightItem.setOwnerMemo("夜勤を確定します。");
        ShiftBatchConfirmItemDto earlierItem = batchItem(100L);
        earlierItem.setConfirmedStartTime("10:00");

        assertThat(requestService.batchConfirmShifts(batch(overnightItem, batchItem(300L), earlierItem), 2L))
                .isEqualTo(3);

        var order = inOrder(mapper);
        order.verify(mapper).findByIds(sortedIds, 2L);
        order.verify(mapper).lockStoreStaffsByIdsForUpdate(List.of(7L, 9L), 2L);
        order.verify(mapper).findShiftsByIdsForUpdate(sortedIds, 2L);
        order.verify(mapper).updateShiftConfirm(overnight);
        order.verify(mapper).updateShiftConfirm(later);
        order.verify(mapper).updateShiftConfirm(earlier);
        assertThat(overnight.getStatus()).isEqualTo("CONFIRMED");
        assertThat(overnight.getConfirmedStartAt()).isEqualTo(workDate.atTime(22, 0));
        assertThat(overnight.getConfirmedEndAt()).isEqualTo(workDate.plusDays(1).atTime(6, 0));
        assertThat(overnight.getPlannedBreakMinutes()).isEqualTo(45);
        assertThat(overnight.getOwnerMemo()).isEqualTo("夜勤を確定します。");
        assertThat(earlier.getConfirmedStartAt()).isEqualTo(workDate.atTime(10, 0));
        assertThat(earlier.getConfirmedEndAt()).isEqualTo(workDate.atTime(18, 0));
    }

    @Test
    void batchConfirmShifts_rejectsAnotherStoreBeforeLocking() {
        ShiftDto foreign = submittedShift(200L, 9L);
        foreign.setStoreId(3L);
        when(mapper.findByIds(List.of(100L, 200L), 2L)).thenReturn(List.of(submittedShift(100L, 7L), foreign));

        assertThatThrownBy(() -> requestService.batchConfirmShifts(batch(batchItem(100L), batchItem(200L)), 2L))
                .isInstanceOf(AccessDeniedException.class);

        verify(mapper, never()).lockStoreStaffsByIdsForUpdate(any(), any());
        verify(mapper, never()).updateShiftConfirm(any());
    }

    @Test
    void batchConfirmShifts_rejectsExceedingMaxBatchSize() {
        List<ShiftBatchConfirmItemDto> items = java.util.stream.LongStream.rangeClosed(1L, 101L)
                .mapToObj(ShiftServiceTest::batchItem)
                .toList();
        ShiftBatchConfirmDto dto = new ShiftBatchConfirmDto();
        dto.setItems(items);

        assertThatThrownBy(() -> requestService.batchConfirmShifts(dto, 2L))
                .isInstanceOf(IllegalArgumentException.class);
        verify(mapper, never()).findByIds(any(), any());
    }

    @Test
    void batchConfirmShifts_rejectsDuplicateAndMissingIdsBeforeLookup() {
        assertThatThrownBy(() -> requestService.batchConfirmShifts(batch(batchItem(100L), batchItem(100L)), 2L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> requestService.batchConfirmShifts(batch(batchItem(null)), 2L))
                .isInstanceOf(IllegalArgumentException.class);
        verify(mapper, never()).findByIds(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CONFIRMED", "REJECTED"})
    void batchConfirmShifts_rejectsProcessedShiftAfterLockBeforeUpdatingAnyShift(String status) {
        ShiftDto first = submittedShift(100L, 7L);
        ShiftDto second = submittedShift(200L, 9L);
        ShiftDto processed = submittedShift(200L, 9L);
        processed.setStatus(status);
        List<Long> shiftIds = List.of(100L, 200L);
        when(mapper.findByIds(shiftIds, 2L)).thenReturn(List.of(first, second));
        when(mapper.findShiftsByIdsForUpdate(shiftIds, 2L)).thenReturn(List.of(first, processed));

        assertThatThrownBy(() -> requestService.batchConfirmShifts(batch(batchItem(100L), batchItem(200L)), 2L))
                .isInstanceOf(IllegalStateException.class);
        verify(mapper, never()).updateShiftConfirm(any());
    }

    @Test
    void batchConfirmShifts_rechecksOwnershipAfterLocking() {
        ShiftDto locked = submittedShift(100L, 7L);
        locked.setStoreId(3L);
        when(mapper.findByIds(List.of(100L), 2L)).thenReturn(List.of(submittedShift(100L, 7L)));
        when(mapper.findShiftsByIdsForUpdate(List.of(100L), 2L)).thenReturn(List.of(locked));

        assertThatThrownBy(() -> requestService.batchConfirmShifts(batch(batchItem(100L)), 2L))
                .isInstanceOf(AccessDeniedException.class);
        verify(mapper, never()).updateShiftConfirm(any());
    }

    @Test
    void batchConfirmShifts_rejectsOverlap() {
        stubBatchShift();
        when(mapper.existsOverlapShift(7L, workDate.atTime(9, 0), workDate.atTime(18, 0), 100L))
                .thenReturn(true);

        assertThatThrownBy(() -> requestService.batchConfirmShifts(batch(batchItem(100L)), 2L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("指定された確定時間帯に他のシフトと重複が発生します。");
        verify(mapper, never()).updateShiftConfirm(any());
    }

    @Test
    void batchConfirmShifts_rejectsInvalidBreak() {
        stubBatchShift();
        ShiftBatchConfirmItemDto item = batchItem(100L);
        item.setPlannedBreakMinutes(45);

        assertThatThrownBy(() -> requestService.batchConfirmShifts(batch(item), 2L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("休憩時間は法定基準(60分以上)かつ拘束時間未満で指定してください。");
        verify(mapper, never()).updateShiftConfirm(any());
    }

    @Test
    void batchConfirmShifts_rejectsShiftLongerThan16Hours() {
        stubBatchShift();
        ShiftBatchConfirmItemDto item = batchItem(100L);
        item.setConfirmedStartTime("01:59");

        assertThatThrownBy(() -> requestService.batchConfirmShifts(batch(item), 2L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("1回のシフト時間は最大16時間以内である必要があります。");
        verify(mapper, never()).updateShiftConfirm(any());
    }

    @Test
    void rejectShift_locksStaffThenShiftAndStoresMemo() {
        when(mapper.findById(100L)).thenReturn(submittedShift(100L, 7L));
        when(mapper.findByIdForUpdate(100L, 2L)).thenReturn(submittedShift(100L, 7L));
        when(mapper.updateShiftReject(100L, 2L, "人員が充足しました。")).thenReturn(1);

        requestService.rejectShift(100L, "人員が充足しました。", 2L);

        var order = inOrder(mapper);
        order.verify(mapper).findById(100L);
        order.verify(mapper).lockStoreStaffForUpdate(7L);
        order.verify(mapper).findByIdForUpdate(100L, 2L);
        order.verify(mapper).updateShiftReject(100L, 2L, "人員が充足しました。");
    }

    @Test
    void rejectShift_throwsWhenZeroRowsUpdated() {
        when(mapper.findById(100L)).thenReturn(submittedShift(100L, 7L));
        when(mapper.findByIdForUpdate(100L, 2L)).thenReturn(submittedShift(100L, 7L));
        when(mapper.updateShiftReject(100L, 2L, null)).thenReturn(0);

        assertThatThrownBy(() -> requestService.rejectShift(100L, null, 2L))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void ownerMemoRejectsMoreThan255CharactersInAllProcessingPaths() {
        String oversized = "a".repeat(256);
        ShiftBatchConfirmItemDto item = batchItem(100L);
        item.setOwnerMemo(oversized);

        assertThatThrownBy(() -> requestService.confirmShift(100L, item, 2L))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("255");
        assertThatThrownBy(() -> requestService.batchConfirmShifts(batch(item), 2L))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("255");
        assertThatThrownBy(() -> requestService.rejectShift(100L, oversized, 2L))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("255");
        verifyNoInteractions(mapper);
    }

    @Test
    void rejectShiftAccepts255UnicodeCodePoints() {
        String memo = (new String(Character.toChars(0x1F600))).repeat(255);
        when(mapper.findById(100L)).thenReturn(submittedShift(100L, 7L));
        when(mapper.findByIdForUpdate(100L, 2L)).thenReturn(submittedShift(100L, 7L));
        when(mapper.updateShiftReject(100L, 2L, memo)).thenReturn(1);

        requestService.rejectShift(100L, memo, 2L);

        verify(mapper).updateShiftReject(100L, 2L, memo);
    }

    @Test
    void rejectShift_rejectsAnotherStoreBeforeLocking() {
        when(mapper.findById(100L)).thenReturn(submittedShift(100L, 7L));

        assertThatThrownBy(() -> requestService.rejectShift(100L, null, 3L))
                .isInstanceOf(AccessDeniedException.class);
        verify(mapper, never()).lockStoreStaffForUpdate(anyLong());
        verify(mapper, never()).updateShiftReject(anyLong(), anyLong(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CONFIRMED", "REJECTED"})
    void rejectShift_rejectsProcessedShiftAfterLocking(String status) {
        when(mapper.findById(100L)).thenReturn(submittedShift(100L, 7L));
        ShiftDto locked = submittedShift(100L, 7L);
        locked.setStatus(status);
        when(mapper.findByIdForUpdate(100L, 2L)).thenReturn(locked);

        assertThatThrownBy(() -> requestService.rejectShift(100L, null, 2L))
                .isInstanceOf(IllegalStateException.class);
        verify(mapper, never()).updateShiftReject(anyLong(), anyLong(), any());
    }

    private void stubBatchShift() {
        when(mapper.findByIds(List.of(100L), 2L)).thenReturn(List.of(submittedShift(100L, 7L)));
        when(mapper.findShiftsByIdsForUpdate(List.of(100L), 2L)).thenReturn(List.of(submittedShift(100L, 7L)));
    }

    private ShiftDto submittedShift(Long shiftId, Long storeStaffId) {
        ShiftDto shift = new ShiftDto();
        shift.setShiftId(shiftId);
        shift.setStoreId(2L);
        shift.setStoreStaffId(storeStaffId);
        shift.setWorkDate(workDate);
        shift.setRequestedStartAt(workDate.atTime(9, 0));
        shift.setRequestedEndAt(workDate.atTime(18, 0));
        shift.setStatus("SUBMITTED");
        return shift;
    }

    private static ShiftBatchConfirmItemDto batchItem(Long shiftId) {
        ShiftBatchConfirmItemDto item = new ShiftBatchConfirmItemDto();
        item.setShiftId(shiftId);
        return item;
    }

    private static ShiftBatchConfirmDto batch(ShiftBatchConfirmItemDto... items) {
        ShiftBatchConfirmDto batch = new ShiftBatchConfirmDto();
        batch.setItems(List.of(items));
        return batch;
    }
}
