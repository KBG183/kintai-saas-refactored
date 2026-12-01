package com.example.kintai.domain.attendance.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public class AttendanceModReviewDto {
    @NotBlank(message = "審査アクションを指定してください。")
    @Pattern(regexp = "(?i)APPROVE|REJECT", message = "審査アクションは APPROVE または REJECT を指定してください。")
    private String action; // "APPROVE" or "REJECT"
    private String rejectReason;

    public AttendanceModReviewDto() {}

    public String getAction() { return action; }
    public void setAction(String action) { this.action = action; }

    public String getRejectReason() { return rejectReason; }
    public void setRejectReason(String rejectReason) { this.rejectReason = rejectReason; }
}
