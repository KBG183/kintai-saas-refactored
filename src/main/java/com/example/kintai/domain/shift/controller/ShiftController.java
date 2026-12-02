package com.example.kintai.domain.shift.controller;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import com.example.kintai.global.security.CustomUserDetails;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

@Controller
public class ShiftController {

    @GetMapping("/shifts")
    public String shiftCalendarView(
            @AuthenticationPrincipal CustomUserDetails userDetails,
            Model model
    ) {
        if (userDetails == null || userDetails.getStoreId() == null) {
            return "redirect:/login";
        }
        model.addAttribute("storeId", userDetails.getStoreId());
        model.addAttribute("storeStaffId", userDetails.getStoreStaffId());
        model.addAttribute("staffName", userDetails.getName());
        model.addAttribute("role", userDetails.getRole());
        return "shift/calendar";
    }
}
