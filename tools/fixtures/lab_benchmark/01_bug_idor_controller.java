package com.example.kintai.lab;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/lab/payroll")
public class BugIdorController {
    private final PayrollService payrollService;

    public BugIdorController(PayrollService payrollService) {
        this.payrollService = payrollService;
    }

    @PostMapping("/{payrollId}/confirm")
    @PreAuthorize("hasRole('OWNER')")
    public void confirm(@PathVariable Long payrollId,
                        @RequestParam(required = false) Long storeId,
                        @AuthenticationPrincipal CustomUserDetails user) {
        // BUG: falls back to client-supplied storeId or hardcoded 1L instead of session storeId
        Long targetStoreId = (storeId != null) ? storeId : 1L;
        payrollService.confirmPayroll(payrollId, targetStoreId);
    }
}
