package com.example.kintai.lab;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/lab/payroll")
public class CleanIdorController {
    private final PayrollService payrollService;

    public CleanIdorController(PayrollService payrollService) {
        this.payrollService = payrollService;
    }

    @PostMapping("/{payrollId}/confirm")
    @PreAuthorize("hasRole('OWNER')")
    public void confirm(@PathVariable Long payrollId,
                        @AuthenticationPrincipal CustomUserDetails user) {
        if (user == null || user.getStoreId() == null) {
            throw new AccessDeniedException("Authenticated store context required.");
        }
        payrollService.confirmPayroll(payrollId, user.getStoreId());
    }
}
