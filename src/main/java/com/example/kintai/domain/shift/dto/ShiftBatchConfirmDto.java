package com.example.kintai.domain.shift.dto;

import java.util.List;

public class ShiftBatchConfirmDto {
    private List<ShiftBatchConfirmItemDto> items;

    public List<ShiftBatchConfirmItemDto> getItems() { return items; }
    public void setItems(List<ShiftBatchConfirmItemDto> items) { this.items = items; }

    public static class ShiftBatchConfirmItemDto extends ShiftConfirmDto {
        private Long shiftId;

        public Long getShiftId() { return shiftId; }
        public void setShiftId(Long shiftId) { this.shiftId = shiftId; }
    }
}
