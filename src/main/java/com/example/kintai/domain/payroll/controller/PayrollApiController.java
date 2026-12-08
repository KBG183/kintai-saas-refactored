package com.example.kintai.domain.payroll.controller;

import com.example.kintai.domain.payroll.dto.PayrollBatchResultDto;
import com.example.kintai.domain.payroll.dto.PayrollCalculateRequestDto;
import com.example.kintai.domain.payroll.dto.PayrollConfirmRequestDto;
import com.example.kintai.domain.payroll.dto.PayrollDetailResponseDto;
import com.example.kintai.domain.payroll.dto.PayrollDto;
import com.example.kintai.domain.payroll.service.PayrollService;
import com.example.kintai.domain.payroll.util.PayrollExcelExporter;
import com.example.kintai.global.common.ApiResponse;
import com.example.kintai.global.security.CustomUserDetails;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/payroll")
public class PayrollApiController {

    private final PayrollService payrollService;

    public PayrollApiController(PayrollService payrollService) {
        this.payrollService = payrollService;
    }

    /**
     * スタッフ本人の給与一覧取得 (IDOR防御)
     */
    @GetMapping("/my")
    public ResponseEntity<ApiResponse<List<PayrollDto>>> getMyPayrolls(
            @RequestParam(name = "yearMonth", required = false) String yearMonth,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        if (userDetails == null || !"ROLE_STAFF".equals(userDetails.getRole()) || userDetails.getStoreStaffId() == null) {
            throw new AccessDeniedException("スタッフ認証セッションが必要です。");
        }
        String canonicalYearMonth = (yearMonth != null && !yearMonth.isBlank())
                ? PayrollExcelExporter.parseAndValidateYearMonth(yearMonth)
                : null;
        List<PayrollDto> list = payrollService.getPayrollsByStaff(userDetails.getStoreStaffId(), canonicalYearMonth);
        return ResponseEntity.ok(ApiResponse.ok("本人の給与一覧を取得しました。", list));
    }

    /**
     * 月別給与一覧取得
     */
    @GetMapping("/list")
    public ResponseEntity<ApiResponse<List<PayrollDto>>> getPayrollList(
            @RequestParam("storeId") Long storeId,
            @RequestParam("yearMonth") String yearMonth,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        validateStoreOwnerAccess(userDetails, storeId);
        String canonicalYearMonth = PayrollExcelExporter.parseAndValidateYearMonth(yearMonth);
        List<PayrollDto> list = payrollService.getPayrollsByStoreAndMonth(storeId, canonicalYearMonth);
        return ResponseEntity.ok(ApiResponse.ok("給与一覧を取得しました。", list));
    }

    /**
     * 月別給与一括計算 (Upsert)
     */
    @PostMapping("/calculate")
    public ResponseEntity<ApiResponse<PayrollBatchResultDto>> calculateMonthlyPayroll(
            @RequestBody PayrollCalculateRequestDto requestDto,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        validateStoreOwnerAccess(userDetails, requestDto.getStoreId());
        PayrollBatchResultDto result = payrollService.calculateMonthlyPayroll(
                requestDto.getStoreId(), requestDto.getTargetYearMonth()
        );
        return ResponseEntity.ok(ApiResponse.ok("給与計算が完了しました。", result));
    }

    /**
     * 給与確定処理 (帳簿ロック・排他制御適用)
     */
    @PostMapping("/{payrollId}/confirm")
    public ResponseEntity<ApiResponse<Void>> confirmPayroll(
            @PathVariable("payrollId") Long payrollId,
            @RequestBody(required = false) PayrollConfirmRequestDto confirmDto,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        validateOwnerPayrollAccess(userDetails, payrollId);
        payrollService.confirmPayroll(payrollId, confirmDto);
        return ResponseEntity.ok(ApiResponse.ok("給与が確定されました。", null));
    }

    /**
     * 給与支払確定処理 (CONFIRMED -> PAID)
     */
    @PostMapping("/{payrollId}/pay")
    public ResponseEntity<ApiResponse<Void>> payPayroll(
            @PathVariable("payrollId") Long payrollId,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        validateOwnerPayrollAccess(userDetails, payrollId);
        payrollService.payPayroll(payrollId);
        return ResponseEntity.ok(ApiResponse.ok("給与の支払処理が完了しました。", null));
    }

    /**
     * スタッフ個人別給与明細詳細取得 (日別勤怠および計算内訳)
     */
    @GetMapping("/{payrollId}/detail")
    public ResponseEntity<ApiResponse<PayrollDetailResponseDto>> getPayrollDetail(
            @PathVariable("payrollId") Long payrollId,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) {
        validatePayrollAccess(userDetails, payrollId);
        PayrollDetailResponseDto detail = payrollService.getPayrollDetail(payrollId);
        return ResponseEntity.ok(ApiResponse.ok("給与明細詳細を取得しました。", detail));
    }

    /**
     * 給与台帳 Excel エクスポート
     */
    @GetMapping("/excel")
    public ResponseEntity<byte[]> downloadExcel(
            @RequestParam("storeId") Long storeId,
            @RequestParam("yearMonth") String yearMonth,
            @AuthenticationPrincipal CustomUserDetails userDetails
    ) throws IOException {
        validateStoreOwnerAccess(userDetails, storeId);
        String canonicalYearMonth = PayrollExcelExporter.parseAndValidateYearMonth(yearMonth);
        byte[] excelBytes = payrollService.exportPayrollToExcel(storeId, canonicalYearMonth);

        log.info("Payroll Excel exported: storeId={}, yearMonth={}, actor={}",
                storeId, canonicalYearMonth, userDetails.getUsername());

        String asciiFileName = "payroll_" + canonicalYearMonth.replace("-", "") + ".xlsx";
        String utf8FileName = URLEncoder.encode("給与台帳_" + canonicalYearMonth + ".xlsx", StandardCharsets.UTF_8)
                .replace("+", "%20");

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + asciiFileName + "\"; filename*=UTF-8''" + utf8FileName)
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noStore())
                .contentLength(excelBytes.length)
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(excelBytes);
    }

    private void validateStoreOwnerAccess(CustomUserDetails userDetails, Long storeId) {
        if (userDetails == null || !"ROLE_OWNER".equals(userDetails.getRole())) {
            throw new AccessDeniedException("オーナー権限が必要です。");
        }
        if (userDetails.getStoreId() == null || !userDetails.getStoreId().equals(storeId)) {
            throw new AccessDeniedException("アクセス権限のない店舗です。(ID: " + storeId + ")");
        }
    }

    private void validateOwnerPayrollAccess(CustomUserDetails userDetails, Long payrollId) {
        if (userDetails == null || !"ROLE_OWNER".equals(userDetails.getRole())) {
            throw new AccessDeniedException("オーナー権限が必要です。");
        }
        PayrollDto header = fetchPayrollHeaderOrDeny(payrollId);
        if (userDetails.getStoreId() == null || !userDetails.getStoreId().equals(header.getStoreId())) {
            throw new AccessDeniedException("アクセス権限のない給与データです。");
        }
    }

    private void validatePayrollAccess(CustomUserDetails userDetails, Long payrollId) {
        if (userDetails == null) {
            throw new AccessDeniedException("認証が必要です。");
        }
        PayrollDto header = fetchPayrollHeaderOrDeny(payrollId);
        Long payrollStoreId = header.getStoreId();
        Long staffId = header.getStoreStaffId();

        if ("ROLE_OWNER".equals(userDetails.getRole())) {
            if (userDetails.getStoreId() == null || !userDetails.getStoreId().equals(payrollStoreId)) {
                throw new AccessDeniedException("アクセス権限のない給与データです。");
            }
        } else if ("ROLE_STAFF".equals(userDetails.getRole())) {
            if (userDetails.getStoreStaffId() == null || !userDetails.getStoreStaffId().equals(staffId)) {
                throw new AccessDeniedException("アクセス権限のない給与データです。");
            }
        } else {
            throw new AccessDeniedException("アクセス権限のないロールです。");
        }
    }

    private PayrollDto fetchPayrollHeaderOrDeny(Long payrollId) {
        try {
            PayrollDto header = payrollService.getPayrollHeader(payrollId);
            if (header == null) {
                throw new AccessDeniedException("アクセス権限のない給与データです。");
            }
            return header;
        } catch (IllegalArgumentException ex) {
            throw new AccessDeniedException("アクセス権限のない給与データです。");
        }
    }
}
