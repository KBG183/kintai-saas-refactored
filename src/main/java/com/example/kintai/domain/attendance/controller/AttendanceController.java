package com.example.kintai.domain.attendance.controller;

import com.example.kintai.global.security.CustomUserDetails;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 勤怠管理 画面遷移コントローラー
 */
@Controller
public class AttendanceController {

    /**
     * 打刻画面表示
     */
    @GetMapping("/attendance")
    public String attendancePunchView(
            @AuthenticationPrincipal CustomUserDetails userDetails,
            Model model
    ) {
        if (userDetails == null || userDetails.getStoreStaffId() == null) {
            return "redirect:/login";
        }

        model.addAttribute("storeStaffId", userDetails.getStoreStaffId());
        model.addAttribute("loginUserName", userDetails.getName());
        model.addAttribute("loginUserRole", userDetails.getRole());
        return "attendance/punch";
    }

    /**
     * 勤怠修正申請一覧（オーナー承認画面）表示
     */
    @GetMapping("/attendance/mod-requests")
    public String attendanceModListView(
            @AuthenticationPrincipal CustomUserDetails userDetails,
            Model model
    ) {
        if (userDetails == null || userDetails.getStoreId() == null) {
            return "redirect:/login";
        }

        model.addAttribute("storeId", userDetails.getStoreId());
        model.addAttribute("loginUserName", userDetails.getName());
        model.addAttribute("loginUserRole", userDetails.getRole());
        return "attendance/mod-list";
    }
}
