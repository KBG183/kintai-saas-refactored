package com.example.kintai.domain.payroll.dto;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 月次給与一括集計バッチ実行結果DTO
 */
public class PayrollBatchResultDto {

    private int totalTargetCount;
    private int calculatedCount;
    private int skippedConfirmedCount;
    private int skippedPaidCount;
    private List<Long> skippedStaffIds;

    public PayrollBatchResultDto() {
        this.skippedStaffIds = new ArrayList<>();
    }

    public PayrollBatchResultDto(
            int totalTargetCount,
            int calculatedCount,
            int skippedConfirmedCount,
            int skippedPaidCount,
            List<Long> skippedStaffIds
    ) {
        this.totalTargetCount = totalTargetCount;
        this.calculatedCount = calculatedCount;
        this.skippedConfirmedCount = skippedConfirmedCount;
        this.skippedPaidCount = skippedPaidCount;
        this.skippedStaffIds = (skippedStaffIds != null)
                ? Collections.unmodifiableList(new ArrayList<>(skippedStaffIds))
                : Collections.emptyList();
    }

    public int getTotalTargetCount() {
        return totalTargetCount;
    }

    public void setTotalTargetCount(int totalTargetCount) {
        this.totalTargetCount = totalTargetCount;
    }

    public int getCalculatedCount() {
        return calculatedCount;
    }

    public void setCalculatedCount(int calculatedCount) {
        this.calculatedCount = calculatedCount;
    }

    public int getSkippedConfirmedCount() {
        return skippedConfirmedCount;
    }

    public void setSkippedConfirmedCount(int skippedConfirmedCount) {
        this.skippedConfirmedCount = skippedConfirmedCount;
    }

    public int getSkippedPaidCount() {
        return skippedPaidCount;
    }

    public void setSkippedPaidCount(int skippedPaidCount) {
        this.skippedPaidCount = skippedPaidCount;
    }

    public List<Long> getSkippedStaffIds() {
        return skippedStaffIds;
    }

    public void setSkippedStaffIds(List<Long> skippedStaffIds) {
        this.skippedStaffIds = skippedStaffIds;
    }
}
