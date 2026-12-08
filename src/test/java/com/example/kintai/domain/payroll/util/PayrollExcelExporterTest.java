package com.example.kintai.domain.payroll.util;

import com.example.kintai.domain.payroll.dto.PayrollDto;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.PaneInformation;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PayrollExcelExporterTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(
            Instant.parse("2026-12-08T01:30:00Z"),
            ZoneId.of("Asia/Tokyo")
    );

    @Test
    @DisplayName("Should export all statutory columns including holiday allowance, statuses, and evaluated SUM totals")
    void exportToExcelIncludesHolidayAllowanceStatusesAndTotals() throws IOException {
        PayrollDto paid = buildPayroll(101L, "Yamada Taro", "PAID", 1200, 20, 9600, 120, 300,
                192000, 3600, 7500, 8400, 5000, 216500);
        paid.setConfirmedAt(LocalDateTime.of(2026, 12, 1, 10, 0));
        paid.setPaidAt(LocalDateTime.of(2026, 12, 5, 15, 30));

        PayrollDto confirmed = buildPayroll(102L, "Sato Hanako", "CONFIRMED", 1100, 15, 7200, 0, 120,
                132000, 0, 2750, 0, 3000, 137750);
        confirmed.setConfirmedAt(LocalDateTime.of(2026, 12, 2, 11, 15));

        PayrollDto draft = buildPayroll(103L, "Suzuki Jiro", "DRAFT", 1050, 10, 4800, 60, 0,
                84000, 1575, 0, 0, 2000, 87575);

        byte[] bytes = PayrollExcelExporter.exportToExcel("2026-12", List.of(paid, confirmed, draft), FIXED_CLOCK);

        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            assertThat(wb.getNumberOfSheets()).isEqualTo(1);
            Sheet sheet = wb.getSheetAt(0);
            assertThat(sheet.getSheetName()).isEqualTo("給与台帳_2026-12");

            assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo("月次給与台帳（2026-12）");
            assertThat(sheet.getRow(1).getCell(12).getStringCellValue()).isEqualTo("出力日時: 2026-12-08 10:30");

            Row header = sheet.getRow(3);
            assertThat(header.getCell(11).getStringCellValue()).isEqualTo("休日手当");
            assertThat(header.getCell(13).getStringCellValue()).isEqualTo("総支給額");

            assertThat(sheet.getRow(4).getCell(2).getStringCellValue()).isEqualTo("支払済");
            assertThat(sheet.getRow(5).getCell(2).getStringCellValue()).isEqualTo("確定");
            assertThat(sheet.getRow(6).getCell(2).getStringCellValue()).isEqualTo("未確定(DRAFT)");

            assertThat(sheet.getRow(4).getCell(11).getNumericCellValue()).isEqualTo(8400d);

            Row totalRow = sheet.getRow(7);
            assertThat(totalRow.getCell(0).getStringCellValue()).isEqualTo("合計");
            assertThat(totalRow.getCell(4).getCellType()).isEqualTo(CellType.FORMULA);
            assertThat(totalRow.getCell(4).getNumericCellValue()).isEqualTo(45d);
            assertThat(totalRow.getCell(11).getNumericCellValue()).isEqualTo(8400d);
            assertThat(totalRow.getCell(13).getNumericCellValue()).isEqualTo(441825d);

            PaneInformation pane = sheet.getPaneInformation();
            assertThat(pane.isFreezePane()).isTrue();
            assertThat(pane.getVerticalSplitPosition()).isEqualTo((short) 2);
            assertThat(pane.getHorizontalSplitPosition()).isEqualTo((short) 4);
            assertThat(sheet.getPrintSetup().getLandscape()).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"=CMD|calc'!A0", "+1+1", "-2+3", "@SUM(1,1)", "\t=HYPERLINK()", "\r\n+evil"})
    @DisplayName("Should neutralize formula injection prefixes on staffName text cells")
    void exportToExcelSanitizesFormulaInjection(String dangerousName) throws IOException {
        PayrollDto dto = buildPayroll(201L, dangerousName, "DRAFT", 1000, 1, 480, 0, 0,
                8000, 0, 0, 0, 0, 8000);

        byte[] bytes = PayrollExcelExporter.exportToExcel("2026-12", List.of(dto), FIXED_CLOCK);

        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Cell nameCell = wb.getSheetAt(0).getRow(4).getCell(1);
            assertThat(nameCell.getCellType()).isEqualTo(CellType.STRING);
            assertThat(nameCell.getStringCellValue()).startsWith("'");
        }
    }

    @Test
    @DisplayName("Should handle empty and null payroll lists gracefully without self-referencing formulas")
    void exportToExcelHandlesEmptyAndNullList() throws IOException {
        for (List<PayrollDto> input : Arrays.asList(List.<PayrollDto>of(), null)) {
            byte[] bytes = PayrollExcelExporter.exportToExcel("2026-12", input, FIXED_CLOCK);
            try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
                Sheet sheet = wb.getSheetAt(0);
                assertThat(sheet.getRow(4).getCell(0).getStringCellValue()).isEqualTo("対象期間に給与データがありません。");
                Row totalRow = sheet.getRow(5);
                assertThat(totalRow.getCell(0).getStringCellValue()).isEqualTo("合計");
                assertThat(totalRow.getCell(13).getCellType()).isEqualTo(CellType.NUMERIC);
                assertThat(totalRow.getCell(13).getNumericCellValue()).isEqualTo(0d);
            }
        }
    }

    @Test
    @DisplayName("Should reject confirmed or paid payroll missing required basePay or grossPay")
    void exportToExcelRejectsMissingAmountsForConfirmedRow() {
        PayrollDto broken = buildPayroll(301L, "Broken Row", "CONFIRMED", 1000, 1, 480, 0, 0,
                null, 0, 0, 0, 0, null);

        assertThatThrownBy(() -> PayrollExcelExporter.exportToExcel("2026-12", List.of(broken), FIXED_CLOCK))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "2026-13", "2026-00", "2026/12", "2026-1", "../2026-12", "2026-12:bad"})
    @DisplayName("Should reject malformed yearMonth values before creating workbook")
    void parseAndValidateYearMonthRejectsInvalidInput(String invalidYearMonth) {
        assertThatThrownBy(() -> PayrollExcelExporter.parseAndValidateYearMonth(invalidYearMonth))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Should preserve large Long staffId precision, handle null hourly wage, and cap 32767-char prefixed text")
    void exportToExcelHandlesLargeStaffIdNullWageAndMaxCellLength() throws IOException {
        String maxFormulaName = "=" + "A".repeat(32766);
        PayrollDto dto = buildPayroll(9007199254740993L, maxFormulaName, "CONFIRMED", 1000, 1, 480, 0, 0,
                8000, 0, 0, 0, 0, 8000);
        dto.setAppliedHourlyWage(null);

        byte[] bytes = PayrollExcelExporter.exportToExcel("2026-12", List.of(dto), FIXED_CLOCK);

        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Row row = wb.getSheetAt(0).getRow(4);
            assertThat(row.getCell(0).getStringCellValue()).isEqualTo("9007199254740993");
            assertThat(row.getCell(1).getStringCellValue()).startsWith("'");
            assertThat(row.getCell(1).getStringCellValue().length()).isEqualTo(32767);
            assertThat(row.getCell(3).getStringCellValue()).isEqualTo("-");
        }
    }

    @Test
    @DisplayName("Should flag grossPay mismatch in reconcile column while preserving stored grossPay")
    void exportToExcelFlagsGrossPayMismatch() throws IOException {
        PayrollDto mismatched = buildPayroll(401L, "Mismatch User", "CONFIRMED", 1000, 1, 480, 0, 0,
                8000, 0, 0, 0, 0, 9999);

        byte[] bytes = PayrollExcelExporter.exportToExcel("2026-12", List.of(mismatched), FIXED_CLOCK);

        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Sheet sheet = wb.getSheetAt(0);
            assertThat(sheet.getRow(3).getCell(16).getStringCellValue()).isEqualTo("検算");
            assertThat(sheet.getRow(4).getCell(13).getNumericCellValue()).isEqualTo(9999d);
            assertThat(sheet.getRow(4).getCell(16).getStringCellValue()).isEqualTo("MISMATCH");
            assertThat(sheet.getRow(5).getCell(16).getStringCellValue()).isEqualTo("MISMATCH:1件");
        }
    }

    @Test
    @DisplayName("Should allow up to maxRows and reject maxRows + 1 before building workbook")
    void exportToExcelEnforcesMaxRowsLimit() throws IOException {
        PayrollDto row1 = buildPayroll(501L, "Row1", "CONFIRMED", 1000, 1, 480, 0, 0,
                8000, 0, 0, 0, 0, 8000);
        PayrollDto row2 = buildPayroll(502L, "Row2", "CONFIRMED", 1000, 1, 480, 0, 0,
                8000, 0, 0, 0, 0, 8000);

        byte[] allowedBytes = PayrollExcelExporter.exportToExcel("2026-12", List.of(row1, row2), FIXED_CLOCK, 2);
        assertThat(allowedBytes).isNotEmpty();

        assertThatThrownBy(() -> PayrollExcelExporter.exportToExcel("2026-12", List.of(row1, row2), FIXED_CLOCK, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("上限(1件)");
    }

    private static PayrollDto buildPayroll(
            Long staffId,
            String name,
            String status,
            int hourlyWage,
            int workDays,
            int totalWorkMinutes,
            int nightMinutes,
            int overtimeMinutes,
            Integer basePay,
            Integer nightAllowance,
            Integer overtimeAllowance,
            Integer holidayAllowance,
            Integer transportAllowance,
            Integer grossPay
    ) {
        PayrollDto dto = new PayrollDto();
        dto.setPayrollId(staffId + 1000);
        dto.setStoreId(1L);
        dto.setStoreStaffId(staffId);
        dto.setStaffName(name);
        dto.setTargetYearMonth("2026-12");
        dto.setRangeStartDate(LocalDate.of(2026, 11, 21));
        dto.setRangeEndDate(LocalDate.of(2026, 12, 20));
        dto.setAppliedHourlyWage(hourlyWage);
        dto.setWorkDaysCount(workDays);
        dto.setTotalWorkMinutes(totalWorkMinutes);
        dto.setTotalNightMinutes(nightMinutes);
        dto.setTotalOvertimeMinutes(overtimeMinutes);
        dto.setBasePay(basePay);
        dto.setNightAllowance(nightAllowance);
        dto.setOvertimeAllowance(overtimeAllowance);
        dto.setHolidayAllowance(holidayAllowance);
        dto.setTransportAllowance(transportAllowance);
        dto.setGrossPay(grossPay);
        dto.setPayrollStatus(status);
        return dto;
    }
}
