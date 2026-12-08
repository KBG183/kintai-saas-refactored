package com.example.kintai.domain.payroll.util;

import com.example.kintai.domain.payroll.dto.PayrollDto;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.ss.util.WorkbookUtil;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 給与台帳 (Payroll Ledger) Excel エクスポートユーティリティ
 */
@Slf4j
public final class PayrollExcelExporter {

    private static final Pattern YEAR_MONTH_PATTERN = Pattern.compile("^\\d{4}-(0[1-9]|1[0-2])$");
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter DATETIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final int MAX_CELL_TEXT_LENGTH = 32767;
    public static final int DEFAULT_MAX_EXPORT_ROWS = 50000;
    private static final int TITLE_ROW_INDEX = 0;
    private static final int META_ROW_INDEX = 1;
    private static final int HEADER_ROW_INDEX = 3;
    private static final int DATA_START_ROW_INDEX = 4;

    private enum LedgerColumn {
        STAFF_ID(0, "スタッフID", 12, false),
        STAFF_NAME(1, "氏名", 18, false),
        STATUS(2, "状態", 14, false),
        APPLIED_HOURLY_WAGE(3, "適用時給", 13, false),
        WORK_DAYS(4, "勤務日数", 11, true),
        TOTAL_WORK_MINUTES(5, "総労働時間(分)", 16, true),
        TOTAL_NIGHT_MINUTES(6, "深夜労働(分)", 15, true),
        TOTAL_OVERTIME_MINUTES(7, "残業(分)", 12, true),
        BASE_PAY(8, "基本給", 14, true),
        NIGHT_ALLOWANCE(9, "深夜手当", 14, true),
        OVERTIME_ALLOWANCE(10, "残業手当", 14, true),
        HOLIDAY_ALLOWANCE(11, "休日手当", 14, true),
        TRANSPORT_ALLOWANCE(12, "通勤手当", 14, true),
        GROSS_PAY(13, "総支給額", 15, true),
        CONFIRMED_AT(14, "確定日時", 19, false),
        PAID_AT(15, "支払日時", 19, false),
        RECONCILE(16, "検算", 13, false);

        final int index;
        final String header;
        final int widthChars;
        final boolean summable;

        LedgerColumn(int index, String header, int widthChars, boolean summable) {
            this.index = index;
            this.header = header;
            this.widthChars = widthChars;
            this.summable = summable;
        }
    }

    private PayrollExcelExporter() {
    }

    public static String parseAndValidateYearMonth(String targetYearMonth) {
        if (targetYearMonth == null || !YEAR_MONTH_PATTERN.matcher(targetYearMonth).matches()) {
            throw new IllegalArgumentException("対象年月の形式が不正です (yyyy-MM): " + targetYearMonth);
        }
        try {
            return YearMonth.parse(targetYearMonth).toString();
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("対象年月が有効な年月ではありません: " + targetYearMonth, ex);
        }
    }

    public static byte[] exportToExcel(String targetYearMonth, List<PayrollDto> payrollList) throws IOException {
        return exportToExcel(targetYearMonth, payrollList, Clock.systemDefaultZone());
    }

    public static byte[] exportToExcel(String targetYearMonth, List<PayrollDto> payrollList, Clock clock) throws IOException {
        return exportToExcel(targetYearMonth, payrollList, clock, DEFAULT_MAX_EXPORT_ROWS);
    }

    static byte[] exportToExcel(String targetYearMonth, List<PayrollDto> payrollList, Clock clock, int maxRows) throws IOException {
        if (maxRows <= 0) {
            throw new IllegalArgumentException("最大出力行数は1以上である必要があります: " + maxRows);
        }
        String canonicalYearMonth = parseAndValidateYearMonth(targetYearMonth);
        Clock effectiveClock = clock != null ? clock : Clock.systemDefaultZone();
        List<PayrollDto> rows = payrollList != null ? payrollList : List.of();
        if (rows.size() > maxRows) {
            throw new IllegalArgumentException("出力件数が上限(" + maxRows + "件)を超えています: " + rows.size() + "件");
        }

        try (Workbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            String safeSheetName = WorkbookUtil.createSafeSheetName("給与台帳_" + canonicalYearMonth);
            Sheet sheet = workbook.createSheet(safeSheetName);

            Styles styles = new Styles(workbook);

            writeTitleAndMetaRows(sheet, canonicalYearMonth, rows, effectiveClock, styles);
            writeHeaderRow(sheet, styles);

            int currentRowIdx = DATA_START_ROW_INDEX;
            if (rows.isEmpty()) {
                writeEmptyNoticeRow(sheet, currentRowIdx++, styles);
                writeEmptyTotalsRow(sheet, currentRowIdx, styles);
            } else {
                int mismatchCount = 0;
                for (PayrollDto p : rows) {
                    if (p == null) {
                        throw new IllegalArgumentException("給与データ行にnullが含まれています。");
                    }
                    boolean matched = validateAndReconcileRow(p);
                    if (!matched) {
                        mismatchCount++;
                    }
                    writeDataRow(sheet, currentRowIdx++, p, matched, styles);
                }
                int dataEndRowIdx = currentRowIdx - 1;
                writeFormulaTotalsRow(sheet, currentRowIdx, DATA_START_ROW_INDEX, dataEndRowIdx, mismatchCount, styles);
            }

            applyColumnWidthsAndPrintSetup(sheet);
            workbook.getCreationHelper().createFormulaEvaluator().evaluateAll();
            workbook.write(out);
            return out.toByteArray();
        }
    }

    private static void writeTitleAndMetaRows(
            Sheet sheet,
            String canonicalYearMonth,
            List<PayrollDto> rows,
            Clock clock,
            Styles styles
    ) {
        Row titleRow = sheet.createRow(TITLE_ROW_INDEX);
        titleRow.setHeightInPoints(26);
        Cell titleCell = titleRow.createCell(0);
        titleCell.setCellValue("月次給与台帳（" + canonicalYearMonth + "）");
        titleCell.setCellStyle(styles.title);
        sheet.addMergedRegion(new CellRangeAddress(TITLE_ROW_INDEX, TITLE_ROW_INDEX, 0, LedgerColumn.values().length - 1));

        String periodText = resolvePeriodRange(rows);
        String exportedAt = LocalDateTime.now(clock).format(DATETIME_FORMAT);

        Row metaRow = sheet.createRow(META_ROW_INDEX);
        metaRow.setHeightInPoints(18);
        Cell m0 = metaRow.createCell(0);
        m0.setCellValue("対象年月: " + canonicalYearMonth);
        m0.setCellStyle(styles.meta);

        Cell m2 = metaRow.createCell(3);
        m2.setCellValue("集計期間: " + periodText);
        m2.setCellStyle(styles.meta);

        Cell m12 = metaRow.createCell(12);
        m12.setCellValue("出力日時: " + exportedAt);
        m12.setCellStyle(styles.meta);
    }

    private static String resolvePeriodRange(List<PayrollDto> rows) {
        LocalDate minStart = null;
        LocalDate maxEnd = null;
        for (PayrollDto dto : rows) {
            if (dto == null) {
                continue;
            }
            if (dto.getRangeStartDate() != null && (minStart == null || dto.getRangeStartDate().isBefore(minStart))) {
                minStart = dto.getRangeStartDate();
            }
            if (dto.getRangeEndDate() != null && (maxEnd == null || dto.getRangeEndDate().isAfter(maxEnd))) {
                maxEnd = dto.getRangeEndDate();
            }
        }
        if (minStart != null && maxEnd != null) {
            return minStart.format(DATE_FORMAT) + " ～ " + maxEnd.format(DATE_FORMAT);
        }
        return "-";
    }

    private static void writeHeaderRow(Sheet sheet, Styles styles) {
        Row headerRow = sheet.createRow(HEADER_ROW_INDEX);
        headerRow.setHeightInPoints(24);
        for (LedgerColumn col : LedgerColumn.values()) {
            Cell cell = headerRow.createCell(col.index);
            cell.setCellValue(col.header);
            cell.setCellStyle(styles.header);
        }
    }

    private static void writeEmptyNoticeRow(Sheet sheet, int rowIdx, Styles styles) {
        Row row = sheet.createRow(rowIdx);
        row.setHeightInPoints(22);
        int lastCol = LedgerColumn.values().length - 1;
        for (int i = 0; i <= lastCol; i++) {
            Cell cell = row.createCell(i);
            if (i == 0) {
                cell.setCellValue("対象期間に給与データがありません。");
            }
            cell.setCellStyle(styles.centerText);
        }
        sheet.addMergedRegion(new CellRangeAddress(rowIdx, rowIdx, 0, lastCol));
    }

    private static void writeEmptyTotalsRow(Sheet sheet, int rowIdx, Styles styles) {
        Row row = sheet.createRow(rowIdx);
        row.setHeightInPoints(22);
        for (LedgerColumn col : LedgerColumn.values()) {
            Cell cell = row.createCell(col.index);
            if (col == LedgerColumn.STAFF_ID) {
                cell.setCellValue("合計");
                cell.setCellStyle(styles.totalLabel);
            } else if (col.summable) {
                cell.setCellValue(0);
                cell.setCellStyle(isCurrencyColumn(col) ? styles.totalCurrency : styles.totalNumber);
            } else {
                cell.setCellValue("");
                cell.setCellStyle(styles.totalLabel);
            }
        }
    }

    private static void writeDataRow(Sheet sheet, int rowIdx, PayrollDto p, boolean reconciled, Styles styles) {
        Row row = sheet.createRow(rowIdx);
        row.setHeightInPoints(20);

        Cell idCell = row.createCell(LedgerColumn.STAFF_ID.index);
        if (p.getStoreStaffId() != null) {
            idCell.setCellValue(String.valueOf(p.getStoreStaffId()));
        } else {
            idCell.setCellValue("（未設定）");
        }
        idCell.setCellStyle(styles.centerText);

        Cell nameCell = row.createCell(LedgerColumn.STAFF_NAME.index);
        nameCell.setCellValue(sanitizeTextCell(p.getStaffName()));
        nameCell.setCellStyle(styles.text);

        Cell statusCell = row.createCell(LedgerColumn.STATUS.index);
        statusCell.setCellValue(formatStatusLabel(p.getPayrollStatus()));
        statusCell.setCellStyle(styles.centerText);

        if (p.getAppliedHourlyWage() != null) {
            setNumericCell(row, LedgerColumn.APPLIED_HOURLY_WAGE, p.getAppliedHourlyWage(), styles.currency);
        } else {
            Cell wageCell = row.createCell(LedgerColumn.APPLIED_HOURLY_WAGE.index);
            wageCell.setCellValue("-");
            wageCell.setCellStyle(styles.centerText);
        }
        setNumericCell(row, LedgerColumn.WORK_DAYS, nullToZero(p.getWorkDaysCount()), styles.number);
        setNumericCell(row, LedgerColumn.TOTAL_WORK_MINUTES, nullToZero(p.getTotalWorkMinutes()), styles.number);
        setNumericCell(row, LedgerColumn.TOTAL_NIGHT_MINUTES, nullToZero(p.getTotalNightMinutes()), styles.number);
        setNumericCell(row, LedgerColumn.TOTAL_OVERTIME_MINUTES, nullToZero(p.getTotalOvertimeMinutes()), styles.number);
        setNumericCell(row, LedgerColumn.BASE_PAY, nullToZero(p.getBasePay()), styles.currency);
        setNumericCell(row, LedgerColumn.NIGHT_ALLOWANCE, nullToZero(p.getNightAllowance()), styles.currency);
        setNumericCell(row, LedgerColumn.OVERTIME_ALLOWANCE, nullToZero(p.getOvertimeAllowance()), styles.currency);
        setNumericCell(row, LedgerColumn.HOLIDAY_ALLOWANCE, nullToZero(p.getHolidayAllowance()), styles.currency);
        setNumericCell(row, LedgerColumn.TRANSPORT_ALLOWANCE, nullToZero(p.getTransportAllowance()), styles.currency);
        setNumericCell(row, LedgerColumn.GROSS_PAY, nullToZero(p.getGrossPay()), styles.currencyBold);

        Cell confirmedCell = row.createCell(LedgerColumn.CONFIRMED_AT.index);
        confirmedCell.setCellValue(formatDateTime(p.getConfirmedAt()));
        confirmedCell.setCellStyle(styles.centerText);

        Cell paidCell = row.createCell(LedgerColumn.PAID_AT.index);
        paidCell.setCellValue(formatDateTime(p.getPaidAt()));
        paidCell.setCellStyle(styles.centerText);

        Cell reconcileCell = row.createCell(LedgerColumn.RECONCILE.index);
        reconcileCell.setCellValue(reconciled ? "OK" : "MISMATCH");
        reconcileCell.setCellStyle(styles.centerText);
    }

    private static void writeFormulaTotalsRow(
            Sheet sheet,
            int totalRowIdx,
            int dataStartRowIdx,
            int dataEndRowIdx,
            int mismatchCount,
            Styles styles
    ) {
        Row totalRow = sheet.createRow(totalRowIdx);
        totalRow.setHeightInPoints(22);

        int excelStartRow = dataStartRowIdx + 1;
        int excelEndRow = dataEndRowIdx + 1;

        for (LedgerColumn col : LedgerColumn.values()) {
            Cell cell = totalRow.createCell(col.index);
            if (col == LedgerColumn.STAFF_ID) {
                cell.setCellValue("合計");
                cell.setCellStyle(styles.totalLabel);
            } else if (col == LedgerColumn.RECONCILE) {
                cell.setCellValue(mismatchCount == 0 ? "OK" : "MISMATCH:" + mismatchCount + "件");
                cell.setCellStyle(styles.totalLabel);
            } else if (col.summable) {
                String colLetter = CellReference.convertNumToColString(col.index);
                cell.setCellFormula("SUM(" + colLetter + excelStartRow + ":" + colLetter + excelEndRow + ")");
                cell.setCellStyle(isCurrencyColumn(col) ? styles.totalCurrency : styles.totalNumber);
            } else {
                cell.setCellValue("");
                cell.setCellStyle(styles.totalLabel);
            }
        }
    }

    private static boolean validateAndReconcileRow(PayrollDto p) {
        String status = p.getPayrollStatus();
        if ("CONFIRMED".equals(status) || "PAID".equals(status)) {
            if (p.getBasePay() == null || p.getGrossPay() == null) {
                throw new IllegalStateException("確定済みまたは支払済み給与データに必須金額が欠落しています。(payrollId=" + p.getPayrollId() + ")");
            }
        }
        long expectedGross = (long) nullToZero(p.getBasePay())
                + nullToZero(p.getNightAllowance())
                + nullToZero(p.getOvertimeAllowance())
                + nullToZero(p.getHolidayAllowance())
                + nullToZero(p.getTransportAllowance());
        long actualGross = nullToZero(p.getGrossPay());
        if (!Objects.equals(expectedGross, actualGross)) {
            log.warn("Payroll grossPay mismatch detected: payrollId={}, staffId={}, expected={}, actual={}",
                    p.getPayrollId(), p.getStoreStaffId(), expectedGross, actualGross);
            return false;
        }
        return true;
    }

    static String sanitizeTextCell(String rawValue) {
        if (rawValue == null || rawValue.isBlank()) {
            return "（未設定）";
        }
        String cleaned = rawValue.replaceAll("[\\r\\n\\t\\x00-\\x1F\\x7F]", " ").trim();
        if (cleaned.isEmpty()) {
            return "（未設定）";
        }
        char first = cleaned.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@') {
            cleaned = "'" + cleaned;
        }
        if (cleaned.length() > MAX_CELL_TEXT_LENGTH) {
            cleaned = cleaned.substring(0, MAX_CELL_TEXT_LENGTH);
        }
        return cleaned;
    }

    static String formatStatusLabel(String status) {
        if (status == null) {
            return "不明";
        }
        return switch (status) {
            case "CONFIRMED" -> "確定";
            case "PAID" -> "支払済";
            case "DRAFT" -> "未確定(DRAFT)";
            default -> "不明";
        };
    }

    private static String formatDateTime(LocalDateTime dateTime) {
        return dateTime != null ? dateTime.format(DATETIME_FORMAT) : "-";
    }

    private static int nullToZero(Integer value) {
        return value != null ? value : 0;
    }

    private static void setNumericCell(Row row, LedgerColumn col, int value, CellStyle style) {
        Cell cell = row.createCell(col.index);
        cell.setCellValue(value);
        cell.setCellStyle(style);
    }

    private static boolean isCurrencyColumn(LedgerColumn col) {
        return col == LedgerColumn.APPLIED_HOURLY_WAGE
                || col == LedgerColumn.BASE_PAY
                || col == LedgerColumn.NIGHT_ALLOWANCE
                || col == LedgerColumn.OVERTIME_ALLOWANCE
                || col == LedgerColumn.HOLIDAY_ALLOWANCE
                || col == LedgerColumn.TRANSPORT_ALLOWANCE
                || col == LedgerColumn.GROSS_PAY;
    }

    private static void applyColumnWidthsAndPrintSetup(Sheet sheet) {
        for (LedgerColumn col : LedgerColumn.values()) {
            sheet.setColumnWidth(col.index, col.widthChars * 256);
        }
        sheet.createFreezePane(2, DATA_START_ROW_INDEX);
        sheet.setRepeatingRows(CellRangeAddress.valueOf((HEADER_ROW_INDEX + 1) + ":" + (HEADER_ROW_INDEX + 1)));

        PrintSetup printSetup = sheet.getPrintSetup();
        printSetup.setPaperSize(PrintSetup.A4_PAPERSIZE);
        printSetup.setLandscape(true);
        printSetup.setFitWidth((short) 1);
        printSetup.setFitHeight((short) 0);
        sheet.setFitToPage(true);
        sheet.setAutobreaks(true);
    }

    private static final class Styles {
        final CellStyle title;
        final CellStyle meta;
        final CellStyle header;
        final CellStyle text;
        final CellStyle centerText;
        final CellStyle number;
        final CellStyle currency;
        final CellStyle currencyBold;
        final CellStyle totalLabel;
        final CellStyle totalNumber;
        final CellStyle totalCurrency;

        Styles(Workbook workbook) {
            DataFormat dataFormat = workbook.createDataFormat();
            short currencyFmt = dataFormat.getFormat("#,##0\"円\";[Red]-#,##0\"円\"");
            short numberFmt = dataFormat.getFormat("#,##0");

            Font titleFont = workbook.createFont();
            titleFont.setBold(true);
            titleFont.setFontHeightInPoints((short) 14);
            this.title = workbook.createCellStyle();
            this.title.setFont(titleFont);
            this.title.setAlignment(HorizontalAlignment.CENTER);
            this.title.setVerticalAlignment(VerticalAlignment.CENTER);

            Font metaFont = workbook.createFont();
            metaFont.setFontHeightInPoints((short) 10);
            this.meta = workbook.createCellStyle();
            this.meta.setFont(metaFont);
            this.meta.setAlignment(HorizontalAlignment.LEFT);
            this.meta.setVerticalAlignment(VerticalAlignment.CENTER);

            Font headerFont = workbook.createFont();
            headerFont.setBold(true);
            headerFont.setColor(IndexedColors.WHITE.getIndex());
            this.header = workbook.createCellStyle();
            this.header.setFont(headerFont);
            this.header.setFillForegroundColor(IndexedColors.DARK_BLUE.getIndex());
            this.header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            this.header.setAlignment(HorizontalAlignment.CENTER);
            this.header.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(this.header);

            this.text = workbook.createCellStyle();
            this.text.setAlignment(HorizontalAlignment.LEFT);
            this.text.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(this.text);

            this.centerText = workbook.createCellStyle();
            this.centerText.setAlignment(HorizontalAlignment.CENTER);
            this.centerText.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(this.centerText);

            this.number = workbook.createCellStyle();
            this.number.setDataFormat(numberFmt);
            this.number.setAlignment(HorizontalAlignment.RIGHT);
            this.number.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(this.number);

            this.currency = workbook.createCellStyle();
            this.currency.setDataFormat(currencyFmt);
            this.currency.setAlignment(HorizontalAlignment.RIGHT);
            this.currency.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(this.currency);

            Font boldFont = workbook.createFont();
            boldFont.setBold(true);
            this.currencyBold = workbook.createCellStyle();
            this.currencyBold.cloneStyleFrom(this.currency);
            this.currencyBold.setFont(boldFont);

            this.totalLabel = workbook.createCellStyle();
            this.totalLabel.setFont(boldFont);
            this.totalLabel.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            this.totalLabel.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            this.totalLabel.setAlignment(HorizontalAlignment.CENTER);
            this.totalLabel.setVerticalAlignment(VerticalAlignment.CENTER);
            applyTotalBorders(this.totalLabel);

            this.totalNumber = workbook.createCellStyle();
            this.totalNumber.cloneStyleFrom(this.number);
            this.totalNumber.setFont(boldFont);
            this.totalNumber.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            this.totalNumber.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            applyTotalBorders(this.totalNumber);

            this.totalCurrency = workbook.createCellStyle();
            this.totalCurrency.cloneStyleFrom(this.currency);
            this.totalCurrency.setFont(boldFont);
            this.totalCurrency.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            this.totalCurrency.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            applyTotalBorders(this.totalCurrency);
        }

        private static void applyThinBorders(CellStyle style) {
            style.setBorderTop(BorderStyle.THIN);
            style.setBorderBottom(BorderStyle.THIN);
            style.setBorderLeft(BorderStyle.THIN);
            style.setBorderRight(BorderStyle.THIN);
        }

        private static void applyTotalBorders(CellStyle style) {
            style.setBorderTop(BorderStyle.MEDIUM);
            style.setBorderBottom(BorderStyle.DOUBLE);
            style.setBorderLeft(BorderStyle.THIN);
            style.setBorderRight(BorderStyle.THIN);
        }
    }
}
