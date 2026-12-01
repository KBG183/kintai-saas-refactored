package com.example.kintai.domain.attendance.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

public class AttendanceModRequestDto {
    private Long modRequestId;
    private Long attendanceId; // NULLの場合は打刻漏れによる事後新規作成
    private Long storeId;
    private Long storeStaffId;
    @NotNull(message = "勤務基準日は必須です。")
    private LocalDate workDate;
    private LocalDateTime beforeClockInAt;
    private LocalDateTime beforeClockOutAt;
    private Integer beforeBreakMinutes;
    @NotNull(message = "修正希望出勤日時は必須です。")
    private LocalDateTime requestedClockInAt;
    @NotNull(message = "修正希望退勤日時は必須です。")
    private LocalDateTime requestedClockOutAt;
    @Min(value = 0, message = "休憩時間は0分以上で指定してください。")
    private Integer requestedBreakMinutes;
    @Valid
    private List<BreakTimeDto> requestedBreaks;
    @NotBlank(message = "修正申請理由は必須です。")
    private String reason;

    public AttendanceModRequestDto() {}

    public static class BreakTimeDto {
        private LocalDateTime startAt;
        private LocalDateTime endAt;

        public BreakTimeDto() {}
        public BreakTimeDto(LocalDateTime startAt, LocalDateTime endAt) {
            this.startAt = startAt;
            this.endAt = endAt;
        }

        public LocalDateTime getStartAt() { return startAt; }
        public void setStartAt(LocalDateTime startAt) { this.startAt = startAt; }
        public LocalDateTime getEndAt() { return endAt; }
        public void setEndAt(LocalDateTime endAt) { this.endAt = endAt; }
    }

    public Long getModRequestId() { return modRequestId; }
    public void setModRequestId(Long modRequestId) { this.modRequestId = modRequestId; }

    public Long getAttendanceId() { return attendanceId; }
    public void setAttendanceId(Long attendanceId) { this.attendanceId = attendanceId; }

    public Long getStoreId() { return storeId; }
    public void setStoreId(Long storeId) { this.storeId = storeId; }

    public Long getStoreStaffId() { return storeStaffId; }
    public void setStoreStaffId(Long storeStaffId) { this.storeStaffId = storeStaffId; }

    public LocalDate getWorkDate() { return workDate; }
    public void setWorkDate(LocalDate workDate) { this.workDate = workDate; }

    public LocalDateTime getBeforeClockInAt() { return beforeClockInAt; }
    public void setBeforeClockInAt(LocalDateTime beforeClockInAt) { this.beforeClockInAt = beforeClockInAt; }

    public LocalDateTime getBeforeClockOutAt() { return beforeClockOutAt; }
    public void setBeforeClockOutAt(LocalDateTime beforeClockOutAt) { this.beforeClockOutAt = beforeClockOutAt; }

    public Integer getBeforeBreakMinutes() { return beforeBreakMinutes; }
    public void setBeforeBreakMinutes(Integer beforeBreakMinutes) { this.beforeBreakMinutes = beforeBreakMinutes; }

    public LocalDateTime getRequestedClockInAt() { return requestedClockInAt; }
    public void setRequestedClockInAt(LocalDateTime requestedClockInAt) { this.requestedClockInAt = requestedClockInAt; }

    public LocalDateTime getRequestedClockOutAt() { return requestedClockOutAt; }
    public void setRequestedClockOutAt(LocalDateTime requestedClockOutAt) { this.requestedClockOutAt = requestedClockOutAt; }

    public Integer getRequestedBreakMinutes() { return requestedBreakMinutes; }
    public void setRequestedBreakMinutes(Integer requestedBreakMinutes) { this.requestedBreakMinutes = requestedBreakMinutes; }

    public List<BreakTimeDto> getRequestedBreaks() { return requestedBreaks; }
    public void setRequestedBreaks(List<BreakTimeDto> requestedBreaks) { this.requestedBreaks = requestedBreaks; }

    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }
}
