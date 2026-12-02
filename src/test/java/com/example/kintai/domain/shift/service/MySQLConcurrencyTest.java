package com.example.kintai.domain.shift.service;

import com.example.kintai.domain.attendance.dto.AttendanceDto;
import com.example.kintai.domain.attendance.dto.AttendancePunchDto;
import com.example.kintai.domain.attendance.mapper.AttendanceMapper;
import com.example.kintai.domain.attendance.service.AttendanceService;
import com.example.kintai.domain.member.mapper.MemberMapper;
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
import java.time.LocalDateTime;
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
        AttendanceService service = new AttendanceService(attendanceMapper, memberMapper);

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

        @Test
        @DisplayName("実MySQL 8.0上でschema.sql適用後にchk_break_duration制約およびFOR UPDATE行ロック競合が機能すること")
        void realMySql_enforcesSchemaConstraintsAndForUpdateRowLock() throws Exception {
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
                stmt.execute("INSERT IGNORE INTO attendance (attendance_id, store_id, store_staff_id, work_date, clock_in_at) "
                        + "VALUES (1, 1, 1, '2026-12-01', '2026-12-01 09:00:00')");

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
    }
}
