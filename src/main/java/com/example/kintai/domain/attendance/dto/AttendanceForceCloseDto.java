package com.example.kintai.domain.attendance.dto;

import jakarta.validation.constraints.NotBlank;

import java.time.LocalDateTime;

/**
 * 管理者強制退勤締めリクエストDTO
 */
public class AttendanceForceCloseDto {
    @NotBlank(message = "強制締めの管理理由は必須です。")
    private String adminReason;
    private LocalDateTime forcedClockOutAt;

    public AttendanceForceCloseDto() {}

    public String getAdminReason() { return adminReason; }
    public void setAdminReason(String adminReason) { this.adminReason = adminReason; }

    public LocalDateTime getForcedClockOutAt() { return forcedClockOutAt; }
    public void setForcedClockOutAt(LocalDateTime forcedClockOutAt) { this.forcedClockOutAt = forcedClockOutAt; }
}
