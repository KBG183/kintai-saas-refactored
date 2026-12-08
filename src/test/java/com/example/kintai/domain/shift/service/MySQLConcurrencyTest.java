package com.example.kintai.domain.shift.service;

import com.example.kintai.domain.attendance.dto.AttendanceDto;
import com.example.kintai.domain.attendance.dto.AttendancePunchDto;
import com.example.kintai.domain.attendance.mapper.AttendanceMapper;
import com.example.kintai.domain.attendance.service.AttendanceService;
import com.example.kintai.domain.member.mapper.MemberMapper;
import com.example.kintai.domain.payroll.dto.PayrollDailyDetailDto;
import com.example.kintai.domain.payroll.dto.PayrollDto;
import com.example.kintai.domain.payroll.mapper.PayrollMapper;
import com.example.kintai.domain.shift.dto.ShiftDto;
import com.example.kintai.domain.shift.mapper.ShiftMapper;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.exceptions.PersistenceException;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * [HARNESS-002] Pessimistic Lock Order & MySQL Concurrency Verification Test
 * 1) Always verifies hierarchical lock acquisition order on AttendanceService under concurrent threads.
 * 2) When Docker is available, verifies real MySQL 8.0 CHECK constraints and FOR UPDATE row locking.
 */
@DisplayName("並行トランザクション排他制御・ロック順序検証 (MySQLConcurrencyTest)")
class MySQLConcurrencyTest {

    @Test
    @DisplayName("打刻処理でstore_staff先行ロックがfindActiveAttendanceより必ず先に取得されること")
    void punch_acquiresStoreStaffLockBeforeReadingActiveAttendance() throws InterruptedException {
        AttendanceMapper attendanceMapper = mock(AttendanceMapper.class);
        MemberMapper memberMapper = mock(MemberMapper.class);
        AttendanceService service = new AttendanceService(
                attendanceMapper,
                memberMapper,
                mock(com.example.kintai.domain.payroll.service.PayrollService.class)
        );

        when(attendanceMapper.findStoreIdByStaffId(100L)).thenReturn(1L);
        when(attendanceMapper.findActiveAttendance(100L)).thenReturn(null);
        when(attendanceMapper.isPayrollConfirmedForDate(eq(100L), any())).thenReturn(false);

        int threads = 2;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger successCount = new AtomicInteger(0);

        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                try {
                    ready.countDown();
                    start.await();
                    AttendancePunchDto dto = new AttendancePunchDto();
                    dto.setStoreId(1L);
                    dto.setStoreStaffId(100L);
                    dto.setPunchType("CLOCK_IN");
                    AttendanceDto res = service.punch(dto);
                    if (res != null) {
                        successCount.incrementAndGet();
                    }
                } catch (Exception ignored) {
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await();
        start.countDown();
        boolean finished = done.await(5, TimeUnit.SECONDS);
        executor.shutdown();

        assertThat(finished).isTrue();
        assertThat(successCount.get()).isEqualTo(threads);

        InOrder order = inOrder(attendanceMapper);
        order.verify(attendanceMapper, atLeastOnce()).lockStoreStaffForUpdate(100L);
        order.verify(attendanceMapper, atLeastOnce()).findActiveAttendance(100L);
    }

    @Testcontainers(disabledWithoutDocker = true)
    static class RealMySQLContainerVerificationTest {

        @Container
        static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
                .withDatabaseName("kintai_test")
                .withUsername("test")
                .withPassword("test");

        private static SqlSessionFactory shiftSessions;

        @BeforeAll
        static void initializeDatabase() throws Exception {
            java.nio.file.Path schemaPath = java.nio.file.Paths.get("src/main/resources/db/schema.sql");
            String rawSql = java.nio.file.Files.readString(schemaPath, java.nio.charset.StandardCharsets.UTF_8);
            String cleanedSql = java.util.Arrays.stream(rawSql.split("\\R"))
                    .filter(line -> {
                        String t = line.trim().toUpperCase(java.util.Locale.ROOT);
                        return !t.startsWith("CREATE DATABASE") && !t.startsWith("USE ") && !t.startsWith("--");
                    })
                    .collect(java.util.stream.Collectors.joining("\n"));

            try (Connection initConn = DriverManager.getConnection(
                    MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
                 Statement stmt = initConn.createStatement()) {
                ScriptUtils.executeSqlScript(
                    initConn,
                    new ByteArrayResource(cleanedSql.getBytes(StandardCharsets.UTF_8))
                );
                stmt.execute("INSERT IGNORE INTO member (member_id, email, password, name, phone, role) "
                        + "VALUES (1, 'owner@test.invalid', 'hash', 'Owner', '09000000000', 'ROLE_OWNER')");
                stmt.execute("INSERT IGNORE INTO member (member_id, email, password, name, phone, role) "
                        + "VALUES (2, 'staff@test.invalid', 'hash', 'Staff', '09000000001', 'ROLE_STAFF')");
                stmt.execute("INSERT IGNORE INTO store (store_id, owner_id, store_name, invite_code, qr_token) "
                        + "VALUES (1, 1, 'TestStore', 'INV001', 'QR001')");
                stmt.execute("INSERT IGNORE INTO store_staff (store_staff_id, store_id, member_id, hourly_wage, joined_date) "
                        + "VALUES (1, 1, 2, 1200, '2026-11-01')");
                stmt.execute("INSERT INTO store (store_id, owner_id, store_name, invite_code, qr_token) "
                        + "VALUES (2, 1, 'OtherStore', 'INV002', 'QR002')");
                stmt.execute("INSERT INTO store_staff (store_staff_id, store_id, member_id, hourly_wage, joined_date) "
                        + "VALUES (2, 2, 2, 1200, '2026-11-01'), (3, 1, 1, 1200, '2026-11-01')");
                stmt.execute("""
                        INSERT INTO shift_schedule (shift_id, store_id, store_staff_id, work_date,
                            requested_start_at, requested_end_at) VALUES
                        (10, 1, 1, '2026-11-30', '2026-11-30 22:00:00', '2026-12-01 02:00:00'),
                        (11, 1, 3, '2026-11-30', '2026-11-30 18:00:00', '2026-12-01 00:00:00'),
                        (12, 1, 1, '2026-12-02', '2026-12-02 00:00:00', '2026-12-02 05:00:00'),
                        (13, 2, 2, '2026-12-01', '2026-12-01 08:00:00', '2026-12-01 14:00:00')
                        """);
                stmt.execute("INSERT IGNORE INTO attendance (attendance_id, store_id, store_staff_id, work_date, clock_in_at) "
                        + "VALUES (1, 1, 1, '2026-12-01', '2026-12-01 09:00:00')");
            }

            var dataSource = new UnpooledDataSource(MYSQL.getDriverClassName(), MYSQL.getJdbcUrl(),
                    MYSQL.getUsername(), MYSQL.getPassword());
            var config = new Configuration(new Environment("mysql-test", new JdbcTransactionFactory(), dataSource));
            config.setMapUnderscoreToCamelCase(true);
            String mapperPath = "mapper/shift/ShiftMapper.xml";
            try (var xml = ShiftMapper.class.getClassLoader().getResourceAsStream(mapperPath)) {
                new XMLMapperBuilder(xml, config, mapperPath, config.getSqlFragments()).parse();
            }
            String payrollMapperPath = "mapper/payroll/PayrollMapper.xml";
            try (var xml = PayrollMapper.class.getClassLoader().getResourceAsStream(payrollMapperPath)) {
                new XMLMapperBuilder(xml, config, payrollMapperPath, config.getSqlFragments()).parse();
            }
            shiftSessions = new SqlSessionFactoryBuilder().build(config);
        }

        @Test
        void realMySql_executesShiftLockQueriesAgainstScopedRows() throws Exception {
            try (var holder = shiftSessions.openSession(); var contender = shiftSessions.openSession()) {
                var locks = holder.getMapper(ShiftMapper.class);
                var waiting = contender.getMapper(ShiftMapper.class);
                List<Long> staffIds = List.of(3L, 2L, 1L);
                List<Long> shiftIds = List.of(13L, 11L, 10L);
                assertThat(locks.lockStoreStaffsByIdsForUpdate(staffIds, 1L)).containsExactly(1L, 3L);
                assertThat(locks.findShiftsByIdsForUpdate(shiftIds, 1L))
                        .extracting(ShiftDto::getShiftId).containsExactly(10L, 11L);

                try (Statement statement = contender.getConnection().createStatement()) {
                    statement.execute("SET SESSION innodb_lock_wait_timeout = 1");
                }
                assertThatThrownBy(() -> waiting.lockStoreStaffsByIdsForUpdate(staffIds, 1L))
                        .isInstanceOf(PersistenceException.class).hasRootCauseInstanceOf(SQLException.class)
                        .satisfies(error -> assertThat(((SQLException) error.getCause()).getErrorCode()).isEqualTo(1205));
                assertThatThrownBy(() -> waiting.findShiftsByIdsForUpdate(shiftIds, 1L))
                        .isInstanceOf(PersistenceException.class).hasRootCauseInstanceOf(SQLException.class)
                        .satisfies(error -> assertThat(((SQLException) error.getCause()).getErrorCode()).isEqualTo(1205));

                holder.commit(true);
                assertThat(waiting.lockStoreStaffsByIdsForUpdate(staffIds, 1L)).containsExactly(1L, 3L);
                assertThat(waiting.findShiftsByIdsForUpdate(shiftIds, 1L))
                        .extracting(ShiftDto::getShiftId).containsExactly(10L, 11L);
            }
        }

        @Test
        void realMySql_rejectUpdateChangesOnlyTheRequestedStoreRow() {
            try (var session = shiftSessions.openSession()) {
                var mapper = session.getMapper(ShiftMapper.class);
                assertThat(mapper.updateShiftReject(13L, 1L, "wrong store")).isZero();
                assertThat(mapper.findById(13L).getStatus()).isEqualTo("SUBMITTED");
                assertThat(mapper.updateShiftReject(13L, 2L, "declined")).isEqualTo(1);
                assertThat(mapper.findById(13L)).satisfies(shift -> {
                    assertThat(shift.getStatus()).isEqualTo("REJECTED");
                    assertThat(shift.getOwnerMemo()).isEqualTo("declined");
                });
            }
        }

        @Test
        void realMySql_calendarIncludesOvernightOverlapAndExcludesTouchingBoundaries() {
            try (var session = shiftSessions.openSession()) {
                LocalDate start = LocalDate.of(2026, 12, 1);
                assertThat(session.getMapper(ShiftMapper.class).findShiftEvents(1L, start, start.plusDays(1)))
                        .extracting(ShiftDto::getShiftId).containsExactly(10L);
            }
        }

        @Test
        @DisplayName("実MySQL 8.0上でschema.sql適用後にchk_break_duration制約およびFOR UPDATE行ロック競合が機能すること")
        void realMySql_enforcesSchemaConstraintsAndForUpdateRowLock() throws Exception {
            try (Connection initConn = DriverManager.getConnection(
                    MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {

                // 1. Real schema.sql chk_break_duration constraint rejects 0 and accepts 1
                try (PreparedStatement ps = initConn.prepareStatement(
                        "INSERT INTO attendance_break (attendance_id, break_start_at, break_end_at, duration_minutes) "
                                + "VALUES (1, '2026-12-01 12:00:00', '2026-12-01 12:01:00', ?)")) {
                    ps.setInt(1, 0);
                    assertThatThrownBy(ps::executeUpdate).isInstanceOf(SQLException.class);

                    ps.setInt(1, 1);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
            }

            // 2. Real two-connection InnoDB SELECT ... FOR UPDATE row lock contention
            try (Connection conn1 = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
                 Connection conn2 = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
                conn1.setAutoCommit(false);
                conn2.setAutoCommit(false);

                try (PreparedStatement lock1 = conn1.prepareStatement(
                        "SELECT store_staff_id FROM store_staff WHERE store_staff_id = 1 FOR UPDATE");
                     ResultSet rs1 = lock1.executeQuery()) {
                    assertThat(rs1.next()).isTrue();
                }

                CountDownLatch conn2Started = new CountDownLatch(1);
                CountDownLatch conn2Acquired = new CountDownLatch(1);
                ExecutorService lockExecutor = Executors.newSingleThreadExecutor();
                lockExecutor.submit(() -> {
                    conn2Started.countDown();
                    try (PreparedStatement lock2 = conn2.prepareStatement(
                            "SELECT store_staff_id FROM store_staff WHERE store_staff_id = 1 FOR UPDATE");
                         ResultSet rs2 = lock2.executeQuery()) {
                        if (rs2.next()) {
                            conn2Acquired.countDown();
                        }
                        conn2.commit();
                    } catch (SQLException ignored) {
                    }
                });

                conn2Started.await();
                // While conn1 holds FOR UPDATE, conn2 must remain blocked
                assertThat(conn2Acquired.await(300, TimeUnit.MILLISECONDS)).isFalse();

                conn1.commit();
                // After conn1 commits, conn2 acquires the lock immediately
                assertThat(conn2Acquired.await(5, TimeUnit.SECONDS)).isTrue();
                lockExecutor.shutdown();
            }
        }

        @Test
        @DisplayName("実MySQL上でDRAFT給与の再計算upsert時に既存payroll_idが返却され明細FKエラーが発生しないこと")
        void realMySql_upsertPayrollReturnsExistingIdOnDraftRecalculation() {
            try (var session = shiftSessions.openSession()) {
                var mapper = session.getMapper(PayrollMapper.class);

                PayrollDto first = new PayrollDto();
                first.setStoreId(1L);
                first.setStoreStaffId(1L);
                first.setTargetYearMonth("2026-12");
                first.setRangeStartDate(LocalDate.of(2026, 12, 1));
                first.setRangeEndDate(LocalDate.of(2026, 12, 31));
                first.setWorkDaysCount(1);
                first.setTotalWorkMinutes(480);
                first.setTotalNightMinutes(0);
                first.setTotalOvertimeMinutes(0);
                first.setAppliedHourlyWage(1200);
                first.setAppliedTransportLimit(15000);
                first.setBasePay(9600);
                first.setNightAllowance(0);
                first.setOvertimeAllowance(0);
                first.setHolidayAllowance(0);
                first.setTransportAllowance(500);
                first.setGrossPay(10100);
                first.setPayrollStatus("DRAFT");

                mapper.upsertPayroll(first);
                Long createdId = first.getPayrollId();
                assertThat(createdId).isNotNull().isPositive();

                PayrollDailyDetailDto detail = new PayrollDailyDetailDto();
                detail.setPayrollId(createdId);
                detail.setAttendanceId(1L);
                detail.setWorkDate(LocalDate.of(2026, 12, 1));
                detail.setAppliedHourlyWage(1200);
                detail.setTotalBreakMinutes(60);
                detail.setNetWorkMinutes(480);
                detail.setNightWorkMinutes(0);
                detail.setOvertimeMinutes(0);
                detail.setNightOvertimeMinutes(0);
                detail.setIsStatutoryHoliday(false);
                detail.setBasePay(9600);
                detail.setNightAllowance(0);
                detail.setOvertimeAllowance(0);
                detail.setHolidayAllowance(0);
                detail.setTransportAmount(500);
                mapper.insertPayrollDailyDetail(detail);

                // Recalculate identical DRAFT row via ON DUPLICATE KEY UPDATE
                PayrollDto recalc = new PayrollDto();
                recalc.setStoreId(1L);
                recalc.setStoreStaffId(1L);
                recalc.setTargetYearMonth("2026-12");
                recalc.setRangeStartDate(LocalDate.of(2026, 12, 1));
                recalc.setRangeEndDate(LocalDate.of(2026, 12, 31));
                recalc.setWorkDaysCount(1);
                recalc.setTotalWorkMinutes(480);
                recalc.setTotalNightMinutes(0);
                recalc.setTotalOvertimeMinutes(0);
                recalc.setAppliedHourlyWage(1200);
                recalc.setAppliedTransportLimit(15000);
                recalc.setBasePay(9600);
                recalc.setNightAllowance(0);
                recalc.setOvertimeAllowance(0);
                recalc.setHolidayAllowance(0);
                recalc.setTransportAllowance(500);
                recalc.setGrossPay(10100);
                recalc.setPayrollStatus("DRAFT");

                mapper.upsertPayroll(recalc);
                assertThat(recalc.getPayrollId()).isEqualTo(createdId);

                mapper.deleteDailyDetailsByPayrollId(recalc.getPayrollId());
                detail.setPayrollId(recalc.getPayrollId());
                mapper.insertPayrollDailyDetail(detail);
                assertThat(mapper.findDailyDetailsByPayrollId(createdId)).hasSize(1);

                session.rollback();
            }
        }

        @Test
        @DisplayName("findPayrollsByStaffが店舗・スタッフ単位で隔離し月別フィルタと降順ソートを行うこと")
        void findPayrollsByStaff_enforcesIsolationMonthFilterAndDescendingOrder() {
            try (var session = shiftSessions.openSession(false)) {
                PayrollMapper mapper = session.getMapper(PayrollMapper.class);

                PayrollDto staff1Nov = buildDraftPayroll(1L, 1L, "2026-11",
                        LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), 9600);
                PayrollDto staff1Dec = buildDraftPayroll(1L, 1L, "2026-12",
                        LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31), 10800);
                PayrollDto staff3SameStoreDec = buildDraftPayroll(1L, 3L, "2026-12",
                        LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31), 12000);
                PayrollDto staff2OtherStoreDec = buildDraftPayroll(2L, 2L, "2026-12",
                        LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31), 13200);

                mapper.upsertPayroll(staff1Nov);
                mapper.upsertPayroll(staff1Dec);
                mapper.upsertPayroll(staff3SameStoreDec);
                mapper.upsertPayroll(staff2OtherStoreDec);

                List<PayrollDto> allForStaff1 = mapper.findPayrollsByStaff(1L, null);
                assertThat(allForStaff1)
                        .extracting(PayrollDto::getPayrollId, PayrollDto::getTargetYearMonth)
                        .containsExactly(
                                org.assertj.core.groups.Tuple.tuple(staff1Dec.getPayrollId(), "2026-12"),
                                org.assertj.core.groups.Tuple.tuple(staff1Nov.getPayrollId(), "2026-11")
                        );

                List<PayrollDto> novForStaff1 = mapper.findPayrollsByStaff(1L, "2026-11");
                assertThat(novForStaff1)
                        .extracting(PayrollDto::getPayrollId, PayrollDto::getStoreStaffId)
                        .containsExactly(org.assertj.core.groups.Tuple.tuple(staff1Nov.getPayrollId(), 1L));

                session.rollback();
            }
        }

        private static PayrollDto buildDraftPayroll(
                Long storeId, Long storeStaffId, String yearMonth,
                LocalDate start, LocalDate end, int grossPay) {
            PayrollDto dto = new PayrollDto();
            dto.setStoreId(storeId);
            dto.setStoreStaffId(storeStaffId);
            dto.setTargetYearMonth(yearMonth);
            dto.setRangeStartDate(start);
            dto.setRangeEndDate(end);
            dto.setWorkDaysCount(1);
            dto.setTotalWorkMinutes(480);
            dto.setTotalNightMinutes(0);
            dto.setTotalOvertimeMinutes(0);
            dto.setAppliedHourlyWage(1200);
            dto.setAppliedTransportLimit(15000);
            dto.setBasePay(grossPay);
            dto.setNightAllowance(0);
            dto.setOvertimeAllowance(0);
            dto.setHolidayAllowance(0);
            dto.setTransportAllowance(0);
            dto.setGrossPay(grossPay);
            dto.setPayrollStatus("DRAFT");
            return dto;
        }
    }
}
