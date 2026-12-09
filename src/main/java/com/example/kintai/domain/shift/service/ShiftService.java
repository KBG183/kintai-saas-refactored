package com.example.kintai.domain.shift.service;

import com.example.kintai.domain.shift.dto.CalendarEventDto;
import com.example.kintai.domain.shift.dto.ShiftBatchConfirmDto;
import com.example.kintai.domain.shift.dto.ShiftBatchConfirmDto.ShiftBatchConfirmItemDto;
import com.example.kintai.domain.shift.dto.ShiftConfirmDto;
import com.example.kintai.domain.shift.dto.ShiftDto;
import com.example.kintai.domain.shift.dto.ShiftRequestDto;
import com.example.kintai.domain.shift.mapper.ShiftMapper;
import com.example.kintai.global.common.TimeUtils;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@Transactional(readOnly = true)
public class ShiftService {

    private static final int MAX_BATCH_CONFIRM_SIZE = 100;
    private static final int MAX_OWNER_MEMO_LENGTH = 255;
    private static final DateTimeFormatter SHIFT_TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");

    private final ShiftMapper shiftMapper;

    public ShiftService(ShiftMapper shiftMapper) {
        this.shiftMapper = shiftMapper;
    }

    /**
     * 月間カレンダー用シフトイベント一覧取得
     */
    public List<CalendarEventDto> getCalendarEvents(Long storeId, LocalDate startDate, LocalDate endDate) {
        List<ShiftDto> shifts = shiftMapper.findShiftEvents(storeId, startDate, endDate);
        return shifts.stream()
                .map(CalendarEventDto::from)
                .toList();
    }

    /**
     * スタッフによる希望シフト提出
     */
    @Transactional
    public Long requestShift(ShiftRequestDto requestDto, Long callerStoreId, Long callerStoreStaffId) {
        if (requestDto == null) {
            throw new IllegalArgumentException("希望シフトを指定してください。");
        }
        if (callerStoreId == null || callerStoreStaffId == null
                || !callerStoreId.equals(requestDto.getStoreId())
                || !callerStoreStaffId.equals(requestDto.getStoreStaffId())) {
            throw new org.springframework.security.access.AccessDeniedException("申請者の店舗またはスタッフ情報が一致しません。");
        }
        if (requestDto.getWorkDate() == null) {
            throw new IllegalArgumentException("店舗、スタッフ、勤務日を指定してください。");
        }

        LocalDate workDate = requestDto.getWorkDate();
        LocalTime startLocalTime = parseRequestTime(requestDto.getRequestedStartTime());
        parseRequestTime(requestDto.getRequestedEndTime());

        LocalDateTime startAt = LocalDateTime.of(workDate, startLocalTime);
        LocalDateTime endAt = TimeUtils.resolveEndDateTime(workDate, requestDto.getRequestedStartTime(), requestDto.getRequestedEndTime());

        // 16時間超過検証の精度担保（Duration.compareToによる正確な比較）
        if (Duration.between(startAt, endAt).compareTo(Duration.ofHours(16)) > 0) {
            throw new IllegalArgumentException("1回のシフト時間は最大16時間以内である必要があります。");
        }

        shiftMapper.lockStoreStaffForUpdate(requestDto.getStoreStaffId());
        Long actualStoreId = shiftMapper.findStoreIdByStoreStaffId(requestDto.getStoreStaffId());
        if (actualStoreId == null || !actualStoreId.equals(requestDto.getStoreId())) {
            throw new org.springframework.security.access.AccessDeniedException("所属店舗とスタッフ情報が一致しません。");
        }
        // 重複シフト検証
        if (shiftMapper.existsOverlapShift(requestDto.getStoreStaffId(), startAt, endAt, null)) {
            throw new IllegalStateException("指定された時間帯に既に別のシフトが存在します。");
        }

        ShiftDto shift = new ShiftDto();
        shift.setStoreId(requestDto.getStoreId());
        shift.setStoreStaffId(requestDto.getStoreStaffId());
        shift.setWorkDate(workDate);
        shift.setRequestedStartAt(startAt);
        shift.setRequestedEndAt(endAt);
        shift.setPlannedBreakMinutes(0);
        shift.setStatus("SUBMITTED");
        shift.setStaffMemo(requestDto.getStaffMemo());

        shiftMapper.insertShift(shift);
        return shift.getShiftId();
    }

    private static LocalTime parseRequestTime(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("時刻の形式が不正です。(HH:mm)");
        }
        try {
            return LocalTime.parse(value);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("時刻の形式が不正です。(HH:mm)", ex);
        }
    }

    /**
     * 店長によるシフト確定および法定休憩時間の検証
     */
    // スタッフのロック待機中に確定した変更を重複検証に反映する。
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void confirmShift(Long shiftId, ShiftConfirmDto confirmDto, Long callerStoreId) {
        if (confirmDto == null) {
            throw new IllegalArgumentException("確定シフト情報を指定してください。");
        }
        validateOwnerMemo(confirmDto.getOwnerMemo());
        ShiftDto existing = lockShiftForProcessing(shiftId, callerStoreId);
        validateAndConfirmSingleShift(shiftId, existing, confirmDto, confirmDto.getConfirmedStartTime(),
                confirmDto.getConfirmedEndTime());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int batchConfirmShifts(ShiftBatchConfirmDto batchDto, Long callerStoreId) {
        requireCallerStore(callerStoreId);
        if (batchDto == null || batchDto.getItems() == null || batchDto.getItems().isEmpty()) {
            throw new IllegalArgumentException("確定するシフトを指定してください。");
        }

        List<ShiftBatchConfirmItemDto> items = batchDto.getItems();
        if (items.size() > MAX_BATCH_CONFIRM_SIZE) {
            throw new IllegalArgumentException("一括確定は最大" + MAX_BATCH_CONFIRM_SIZE + "件までです。");
        }
        Set<Long> uniqueShiftIds = new HashSet<>();
        for (ShiftBatchConfirmItemDto item : items) {
            if (item == null || item.getShiftId() == null || !uniqueShiftIds.add(item.getShiftId())) {
                throw new IllegalArgumentException("重複のないシフトIDを指定してください。");
            }
            validateOwnerMemo(item.getOwnerMemo());
        }
        List<Long> shiftIds = uniqueShiftIds.stream().sorted().toList();
        Map<Long, ShiftDto> existingShifts = indexByShiftId(shiftMapper.findByIds(shiftIds, callerStoreId));
        for (Long shiftId : shiftIds) {
            requireBatchOwnedShift(existingShifts.get(shiftId), callerStoreId);
        }

        List<Long> storeStaffIds = existingShifts.values().stream()
                .map(ShiftDto::getStoreStaffId)
                .distinct()
                .sorted()
                .toList();
        shiftMapper.lockStoreStaffsByIdsForUpdate(storeStaffIds, callerStoreId);
        Map<Long, ShiftDto> lockedShifts = indexByShiftId(shiftMapper.findShiftsByIdsForUpdate(shiftIds, callerStoreId));
        for (Long shiftId : shiftIds) {
            ShiftDto locked = requireBatchOwnedShift(lockedShifts.get(shiftId), callerStoreId);
            if (!existingShifts.get(shiftId).getStoreStaffId().equals(locked.getStoreStaffId())) {
                throw new IllegalStateException("シフトの担当スタッフが変更されました。");
            }
            requirePendingStatus(shiftId, locked.getStatus());
        }

        for (ShiftBatchConfirmItemDto item : items) {
            Long shiftId = item.getShiftId();
            ShiftDto locked = lockedShifts.get(shiftId);
            String start = resolveBatchTime(item.getConfirmedStartTime(), locked.getRequestedStartAt());
            String end = resolveBatchTime(item.getConfirmedEndTime(), locked.getRequestedEndAt());
            validateAndConfirmSingleShift(shiftId, locked, item, start, end);
        }
        return items.size();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void rejectShift(Long shiftId, String ownerMemo, Long callerStoreId) {
        validateOwnerMemo(ownerMemo);
        lockShiftForProcessing(shiftId, callerStoreId);
        int updated = shiftMapper.updateShiftReject(shiftId, callerStoreId, ownerMemo);
        if (updated != 1) {
            throw new IllegalStateException("シフトの却下更新に失敗しました。(ID: " + shiftId + ")");
        }
    }

    private static void validateOwnerMemo(String ownerMemo) {
        if (ownerMemo != null && ownerMemo.codePointCount(0, ownerMemo.length()) > MAX_OWNER_MEMO_LENGTH) {
            throw new IllegalArgumentException("管理者メモは255文字以内で入力してください。");
        }
    }

    private ShiftDto lockShiftForProcessing(Long shiftId, Long callerStoreId) {
        requireCallerStore(callerStoreId);
        ShiftDto existing = requireOwnedShift(shiftMapper.findById(shiftId), shiftId, callerStoreId);
        shiftMapper.lockStoreStaffForUpdate(existing.getStoreStaffId());
        ShiftDto locked = shiftMapper.findByIdForUpdate(shiftId, callerStoreId);
        if (locked == null || !callerStoreId.equals(locked.getStoreId())) {
            throw new IllegalArgumentException("存在しないシフトです。(ID: " + shiftId + ")");
        }
        if (!existing.getStoreStaffId().equals(locked.getStoreStaffId())) {
            throw new IllegalStateException("シフトの担当スタッフが変更されました。");
        }
        requirePendingStatus(shiftId, locked.getStatus());
        return locked;
    }

    private static void requireCallerStore(Long callerStoreId) {
        if (callerStoreId == null) {
            throw new AccessDeniedException("所属店舗を確認できません。");
        }
    }

    private static ShiftDto requireOwnedShift(ShiftDto shift, Long shiftId, Long callerStoreId) {
        if (shift == null) {
            throw new IllegalArgumentException("存在しないシフトです。(ID: " + shiftId + ")");
        }
        if (!callerStoreId.equals(shift.getStoreId())) {
            throw new AccessDeniedException("他店舗のシフトは処理できません。");
        }
        return shift;
    }

    private static ShiftDto requireBatchOwnedShift(ShiftDto shift, Long callerStoreId) {
        if (shift == null || !callerStoreId.equals(shift.getStoreId())) {
            throw new AccessDeniedException("対象シフトが存在しないか、処理権限がありません。");
        }
        return shift;
    }

    private static void requirePendingStatus(Long shiftId, String status) {
        if (status == null) {
            throw new IllegalArgumentException("存在しないシフトです。(ID: " + shiftId + ")");
        }
        if ("CONFIRMED".equalsIgnoreCase(status) || "REJECTED".equalsIgnoreCase(status)) {
            throw new IllegalStateException("既に処理済みのシフトです。(Status: " + status + ")");
        }
    }

    private static Map<Long, ShiftDto> indexByShiftId(List<ShiftDto> shifts) {
        return shifts.stream().collect(Collectors.toMap(ShiftDto::getShiftId, Function.identity()));
    }

    private static String resolveBatchTime(String confirmedTime, LocalDateTime requestedAt) {
        return confirmedTime == null && requestedAt != null ? requestedAt.format(SHIFT_TIME_FORMAT) : confirmedTime;
    }

    private void validateAndConfirmSingleShift(Long shiftId, ShiftDto existing, ShiftConfirmDto confirmDto,
                                               String startTime, String endTime) {
        LocalDate workDate = existing.getWorkDate();
        LocalTime confirmedStartTime = parseRequestTime(startTime);
        parseRequestTime(endTime);
        LocalDateTime confirmedStartAt = LocalDateTime.of(workDate, confirmedStartTime);
        LocalDateTime confirmedEndAt = TimeUtils.resolveEndDateTime(workDate, startTime, endTime);

        // 16時間超過検証
        if (Duration.between(confirmedStartAt, confirmedEndAt).compareTo(Duration.ofHours(16)) > 0) {
            throw new IllegalArgumentException("1回のシフト時間は最大16時間以内である必要があります。");
        }

        // 重複シフト検証（自身を除く）
        if (shiftMapper.existsOverlapShift(existing.getStoreStaffId(), confirmedStartAt, confirmedEndAt, shiftId)) {
            throw new IllegalStateException("指定された確定時間帯に他のシフトと重複が発生します。");
        }

        // 日本労働基準法第34条に基づく休憩時間計算 (6時間超45分、8時間超60分)
        long grossMinutes = Duration.between(confirmedStartAt, confirmedEndAt).toMinutes();
        int minLegalBreak = calculateRecommendedBreakMinutes(confirmedStartAt, confirmedEndAt);
        int plannedBreak = (confirmDto.getPlannedBreakMinutes() != null)
                ? confirmDto.getPlannedBreakMinutes()
                : minLegalBreak;
        if (plannedBreak < 0 || plannedBreak >= grossMinutes || plannedBreak < minLegalBreak) {
            throw new IllegalArgumentException("休憩時間は法定基準(" + minLegalBreak + "分以上)かつ拘束時間未満で指定してください。");
        }

        existing.setConfirmedStartAt(confirmedStartAt);
        existing.setConfirmedEndAt(confirmedEndAt);
        existing.setPlannedBreakMinutes(plannedBreak);
        existing.setStatus("CONFIRMED");
        existing.setOwnerMemo(confirmDto.getOwnerMemo());

        shiftMapper.updateShiftConfirm(existing);
    }

    /**
     * 日本労働基準法第34条 休憩時間推奨算定
     */
    public int calculateRecommendedBreakMinutes(LocalDateTime startAt, LocalDateTime endAt) {
        long grossMinutes = Duration.between(startAt, endAt).toMinutes();
        if (grossMinutes <= 360) {
            return 0; // 6時間以下
        } else if (grossMinutes <= 525) {
            return 45; // 6時間超 8時間以下 (滞在 525分 - 45分 = 実働 480分=8時間)
        } else {
            return 60; // 8時間超
        }
    }
}
