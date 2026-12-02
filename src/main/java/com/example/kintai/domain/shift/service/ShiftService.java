package com.example.kintai.domain.shift.service;

import com.example.kintai.domain.shift.dto.CalendarEventDto;
import com.example.kintai.domain.shift.dto.ShiftConfirmDto;
import com.example.kintai.domain.shift.dto.ShiftDto;
import com.example.kintai.domain.shift.dto.ShiftRequestDto;
import com.example.kintai.domain.shift.mapper.ShiftMapper;
import com.example.kintai.global.common.TimeUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.List;

@Service
@Transactional(readOnly = true)
public class ShiftService {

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
    @Transactional
    public void confirmShift(Long shiftId, ShiftConfirmDto confirmDto, Long callerStoreId) {
        ShiftDto existing = shiftMapper.findById(shiftId);
        if (existing == null) {
            throw new IllegalArgumentException("存在しないシフトです。(ID: " + shiftId + ")");
        }
        // IDOR防御: 呼び出し者の所属店舗とシフトの店舗が一致しない場合は拒否
        if (callerStoreId == null || !callerStoreId.equals(existing.getStoreId())) {
            throw new org.springframework.security.access.AccessDeniedException("他店舗のシフトは確定できません。");
        }

        // 排他制御: シフト確定の競合を防止する悲観的ロック (store_staff 単位直列化)
        shiftMapper.lockStoreStaffForUpdate(existing.getStoreStaffId());
        String status = shiftMapper.findStatusForUpdate(shiftId);
        if (status == null) {
            throw new IllegalArgumentException("存在しないシフトです。(ID: " + shiftId + ")");
        }
        if ("CONFIRMED".equalsIgnoreCase(status) || "REJECTED".equalsIgnoreCase(status)) {
            throw new IllegalStateException("既に処理済みのシフトです。(Status: " + status + ")");
        }

        if (confirmDto == null) {
            throw new IllegalArgumentException("確定シフト情報を指定してください。");
        }
        LocalDate workDate = existing.getWorkDate();
        LocalTime confirmedStartTime = parseRequestTime(confirmDto.getConfirmedStartTime());
        parseRequestTime(confirmDto.getConfirmedEndTime());
        LocalDateTime confirmedStartAt = LocalDateTime.of(workDate, confirmedStartTime);
        LocalDateTime confirmedEndAt = TimeUtils.resolveEndDateTime(workDate, confirmDto.getConfirmedStartTime(), confirmDto.getConfirmedEndTime());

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
