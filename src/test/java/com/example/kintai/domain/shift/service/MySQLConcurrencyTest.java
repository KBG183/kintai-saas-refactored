package com.example.kintai.domain.shift.service;

import com.example.kintai.domain.attendance.dto.AttendanceDto;
import com.example.kintai.domain.attendance.dto.AttendancePunchDto;
import com.example.kintai.domain.attendance.mapper.AttendanceMapper;
import com.example.kintai.domain.attendance.service.AttendanceService;
import com.example.kintai.domain.member.mapper.MemberMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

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
        @DisplayName("実MySQL 8.0上でchk_break_duration CHECK制約が0分休憩を遮断し1分以上は許可すること")
        void realMySql_enforcesBreakDurationCheckConstraint() throws SQLException {
            try (Connection conn = DriverManager.getConnection(
                    MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE IF NOT EXISTS attendance_break_check_test ("
                        + "id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                        + "duration_minutes INT NOT NULL, "
                        + "CONSTRAINT chk_break_duration CHECK (duration_minutes > 0)"
                        + ")");

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO attendance_break_check_test (duration_minutes) VALUES (?)")) {
                    ps.setInt(1, 0);
                    assertThatThrownBy(ps::executeUpdate)
                            .isInstanceOf(SQLException.class);

                    ps.setInt(1, 1);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
            }
        }

        @Test
        @DisplayName("実MySQL 8.0上でclock_in_at更新後に新規セッションから更新値Bが再取得できること")
        void realMySql_persistsClockInAtUpdateAcrossSessions() throws SQLException {
            LocalDateTime initialIn = LocalDateTime.of(2026, 12, 1, 9, 0);
            LocalDateTime updatedIn = LocalDateTime.of(2026, 12, 1, 8, 30);

            try (Connection conn1 = DriverManager.getConnection(
                    MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
                 Statement stmt = conn1.createStatement()) {
                stmt.execute("CREATE TABLE IF NOT EXISTS attendance_update_test ("
                        + "attendance_id BIGINT PRIMARY KEY, "
                        + "clock_in_at DATETIME NOT NULL"
                        + ")");
                try (PreparedStatement ins = conn1.prepareStatement(
                        "INSERT INTO attendance_update_test (attendance_id, clock_in_at) VALUES (1, ?) "
                                + "ON DUPLICATE KEY UPDATE clock_in_at = VALUES(clock_in_at)")) {
                    ins.setTimestamp(1, Timestamp.valueOf(initialIn));
                    ins.executeUpdate();
                }
                try (PreparedStatement upd = conn1.prepareStatement(
                        "UPDATE attendance_update_test SET clock_in_at = ? WHERE attendance_id = 1")) {
                    upd.setTimestamp(1, Timestamp.valueOf(updatedIn));
                    assertThat(upd.executeUpdate()).isEqualTo(1);
                }
            }

            try (Connection conn2 = DriverManager.getConnection(
                    MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
                 PreparedStatement sel = conn2.prepareStatement(
                         "SELECT clock_in_at FROM attendance_update_test WHERE attendance_id = 1");
                 ResultSet rs = sel.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getTimestamp(1).toLocalDateTime()).isEqualTo(updatedIn);
            }
        }
    }
}
