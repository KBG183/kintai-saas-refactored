package com.example.kintai.domain.attendance.controller;

import com.example.kintai.domain.attendance.dto.*;
import com.example.kintai.domain.attendance.service.AttendanceService;
import com.example.kintai.global.common.ApiResponse;
import com.example.kintai.global.security.CustomUserDetails;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 勤怠管理 REST API コントローラー
 */
@RestController
@RequestMapping("/api/attendance")
public class AttendanceApiController {

    private final AttendanceService attendanceService;

    public AttendanceApiController(AttendanceService attendanceService) {
        this.attendanceService = attendanceService;
    }

    /**
     * リアルタイム出退勤・休憩打刻 API
     * 認証済みスタッフの storeStaffId を優先適用し IDOR（なりすまし打刻）を防止
     */
    @PostMapping("/punch")
    public ResponseEntity<ApiResponse<AttendanceDto>> punch(
            @Valid @RequestBody AttendancePunchDto punchDto,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        if (userDetails == null || userDetails.getStoreStaffId() == null) {
            throw new org.springframework.security.access.AccessDeniedException("スタッフ認証セッションが必要です。");
        }
        punchDto.setStoreStaffId(userDetails.getStoreStaffId());
        if (userDetails.getStoreId() != null) {
            punchDto.setStoreId(userDetails.getStoreId());
        }
        AttendanceDto result = attendanceService.punch(punchDto);
        return ResponseEntity.ok(ApiResponse.ok("打刻が完了しました。", result));
    }

    /**
     * 現在進行中の勤務実績取得 API
     */
    @GetMapping("/active")
    public ResponseEntity<ApiResponse<AttendanceDto>> getActiveAttendance(
            @RequestParam(name = "storeStaffId", required = false) Long storeStaffId,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        if (userDetails == null) {
            throw new org.springframework.security.access.AccessDeniedException("認証セッションが存在しません。");
        }
        AttendanceDto active;
        if ("ROLE_OWNER".equals(userDetails.getRole()) && storeStaffId != null) {
            active = attendanceService.getActiveAttendanceForOwner(storeStaffId, userDetails.getMemberId());
        } else {
            Long targetStaffId = userDetails.getStoreStaffId();
            if (targetStaffId == null) {
                throw new org.springframework.security.access.AccessDeniedException("所属スタッフ情報が存在しません。");
            }
            active = attendanceService.getActiveAttendance(targetStaffId);
        }
        return ResponseEntity.ok(ApiResponse.ok(active));
    }

    /**
     * 勤怠修正申請登録 API（スタッフ申請専用）
     */
    @PostMapping("/mod-request")
    @PreAuthorize("hasRole('STAFF')")
    public ResponseEntity<ApiResponse<Long>> requestModification(
            @Valid @RequestBody AttendanceModRequestDto requestDto,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        if (userDetails == null || !"ROLE_STAFF".equals(userDetails.getRole()) || userDetails.getStoreStaffId() == null) {
            throw new AccessDeniedException("スタッフ認証セッションが必要です。");
        }
        requestDto.setStoreStaffId(userDetails.getStoreStaffId());
        if (userDetails.getStoreId() != null) {
            requestDto.setStoreId(userDetails.getStoreId());
        }
        Long modRequestId = attendanceService.requestModification(requestDto);
        return ResponseEntity.ok(ApiResponse.ok("勤怠修正申請を受け付けました。", modRequestId));
    }

    /**
     * スタッフ本人の勤怠修正申請一覧取得 API（スタッフ専用・IDOR防御）
     */
    @GetMapping("/mod-requests/my")
    @PreAuthorize("hasRole('STAFF')")
    public ResponseEntity<ApiResponse<List<AttendanceModResponseDto>>> getMyModRequests(
            @RequestParam(name = "status", required = false) String status,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        if (userDetails == null || !"ROLE_STAFF".equals(userDetails.getRole()) || userDetails.getStoreStaffId() == null) {
            throw new AccessDeniedException("スタッフ認証セッションが必要です。");
        }
        List<AttendanceModResponseDto> list = attendanceService.getMyModRequests(userDetails.getStoreStaffId(), status);
        return ResponseEntity.ok(ApiResponse.ok(list));
    }

    /**
     * 勤怠修正申請一覧取得 API（店長・管理者用）
     */
    @GetMapping("/mod-requests")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<ApiResponse<List<AttendanceModResponseDto>>> getModRequests(
            @RequestParam(name = "storeId", required = false) Long storeId,
            @RequestParam(name = "status", required = false) String status,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        if (userDetails == null || !"ROLE_OWNER".equals(userDetails.getRole())) {
            throw new AccessDeniedException("オーナー権限が必要です。");
        }
        Long targetStoreId = (storeId != null) ? storeId : userDetails.getStoreId();
        if (targetStoreId == null) {
            throw new IllegalArgumentException("対象店舗IDが指定されていません。");
        }
        if (userDetails.getStoreId() != null && !userDetails.getStoreId().equals(targetStoreId)) {
            throw new AccessDeniedException("アクセス権限のない店舗です。");
        }

        List<AttendanceModResponseDto> list = attendanceService.getModRequests(targetStoreId, status);
        return ResponseEntity.ok(ApiResponse.ok(list));
    }

    /**
     * 勤怠修正申請の承認・却下審査 API（店長・オーナー用）
     */
    @PostMapping("/mod-requests/{modRequestId}/review")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<ApiResponse<Void>> reviewModification(
            @PathVariable("modRequestId") Long modRequestId,
            @Valid @RequestBody AttendanceModReviewDto reviewDto,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        if (userDetails == null || !"ROLE_OWNER".equals(userDetails.getRole())) {
            throw new AccessDeniedException("オーナー権限が必要です。");
        }
        Long reviewerId = userDetails.getMemberId();
        attendanceService.reviewModification(modRequestId, reviewerId, reviewDto);
        return ResponseEntity.ok(ApiResponse.ok("審査処理が完了しました。", null));
    }

    /**
     * 未退勤勤怠の管理者強制締め API（店長・オーナー用）
     */
    @PreAuthorize("hasRole('OWNER')")
    @PostMapping("/{attendanceId}/force-close")
    public ResponseEntity<ApiResponse<AttendanceDto>> forceCloseAttendance(
            @PathVariable("attendanceId") Long attendanceId,
            @Valid @RequestBody AttendanceForceCloseDto forceCloseDto,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        if (userDetails == null || !"ROLE_OWNER".equals(userDetails.getRole())) {
            throw new org.springframework.security.access.AccessDeniedException("オーナー権限が必要です。");
        }
        AttendanceDto closed = attendanceService.forceCloseAttendance(
                attendanceId,
                userDetails.getMemberId(),
                forceCloseDto.getAdminReason(),
                forceCloseDto.getForcedClockOutAt()
        );
        return ResponseEntity.ok(ApiResponse.ok("強制締め処理が完了しました。", closed));
    }
}
