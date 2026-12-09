package com.example.kintai.domain.payroll.dto;

import lombok.Getter;
import lombok.Setter;

import java.time.LocalDate;

@Getter
@Setter
public class StaffContractHistoryDto {
    private LocalDate effectiveFrom;
    private LocalDate effectiveTo;
    private Integer hourlyWage;
    private Integer dailyTransportFee;
    private Integer monthlyTransportLimit;
}
