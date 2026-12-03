package com.example.kintai.domain.shift.controller;

import com.example.kintai.domain.shift.dto.CalendarEventDto;
import com.example.kintai.domain.shift.dto.ShiftBatchConfirmDto;
import com.example.kintai.domain.shift.dto.ShiftConfirmDto;
import com.example.kintai.domain.shift.dto.ShiftRequestDto;
import com.example.kintai.domain.shift.service.ShiftService;
import com.example.kintai.global.common.ApiResponse;
import com.example.kintai.global.security.CustomUserDetails;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/shifts")
public class ShiftApiController {

    private final ShiftService shiftService;

    public ShiftApiController(ShiftService shiftService) {
        this.shiftService = shiftService;
    }

    /**
     * 月間カレンダー用シフトイベント一覧取得
     */
    @GetMapping("/events")
    public ResponseEntity<List<CalendarEventDto>> getEvents(
            @RequestParam("storeId") Long storeId,
            @RequestParam("start") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate start,
            @RequestParam("end") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate end,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        if (userDetails == null || userDetails.getStoreId() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "認証情報が不正です。");
        }
        if (!userDetails.getStoreId().equals(storeId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "他店舗のシフトを閲覧する権限がありません。");
        }
        List<CalendarEventDto> events = shiftService.getCalendarEvents(storeId, start, end);
        return ResponseEntity.ok(events);
    }

    /**
     * スタッフによる希望シフト提出
     */
    @PostMapping("/request")
    public ResponseEntity<ApiResponse<Long>> requestShift(
            @RequestBody ShiftRequestDto requestDto,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        if (userDetails == null || userDetails.getStoreStaffId() == null || userDetails.getStoreId() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "認証情報が不正です。");
        }
        if (!userDetails.getStoreStaffId().equals(requestDto.getStoreStaffId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "他スタッフ名義のシフト申請は禁止されています。");
        }
        if (!userDetails.getStoreId().equals(requestDto.getStoreId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "所属外店舗へのシフト申請は禁止されています。");
        }
        Long shiftId = shiftService.requestShift(requestDto, userDetails.getStoreId(), userDetails.getStoreStaffId());
        return ResponseEntity.ok(ApiResponse.ok("希望シフトが登録されました。", shiftId));
    }

    /**
     * 店長によるシフト確定・更新
     */
    @PutMapping("/{shiftId}/confirm")
    public ResponseEntity<ApiResponse<Void>> confirmShift(
            @PathVariable("shiftId") Long shiftId,
            @RequestBody ShiftConfirmDto confirmDto,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        requireShiftOwner(userDetails);
        shiftService.confirmShift(shiftId, confirmDto, userDetails.getStoreId());
        return ResponseEntity.ok(ApiResponse.ok("シフトが確定されました。", null));
    }

    @PutMapping("/batch-confirm")
    public ResponseEntity<ApiResponse<Integer>> batchConfirmShifts(
            @RequestBody ShiftBatchConfirmDto batchDto,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        requireShiftOwner(userDetails);
        int confirmedCount = shiftService.batchConfirmShifts(batchDto, userDetails.getStoreId());
        return ResponseEntity.ok(ApiResponse.ok("シフトが一括確定されました。", confirmedCount));
    }

    @PutMapping("/{shiftId}/reject")
    public ResponseEntity<ApiResponse<Void>> rejectShift(
            @PathVariable("shiftId") Long shiftId,
            @RequestBody(required = false) ShiftConfirmDto rejectDto,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        requireShiftOwner(userDetails);
        shiftService.rejectShift(shiftId, rejectDto != null ? rejectDto.getOwnerMemo() : null, userDetails.getStoreId());
        return ResponseEntity.ok(ApiResponse.ok("シフトが却下されました。", null));
    }

    private static void requireShiftOwner(CustomUserDetails userDetails) {
        if (userDetails == null || userDetails.getStoreId() == null
                || (!"OWNER".equalsIgnoreCase(userDetails.getRole())
                && !"ROLE_OWNER".equalsIgnoreCase(userDetails.getRole()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "シフトの処理には所属店舗の管理者権限が必要です。");
        }
    }
}
