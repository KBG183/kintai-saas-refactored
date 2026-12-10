package com.example.kintai.domain.attendance.mapper;

import com.example.kintai.domain.attendance.dto.AttendanceBreakDto;
import com.example.kintai.domain.attendance.dto.AttendanceDto;
import com.example.kintai.domain.attendance.dto.AttendanceModRequestDto;
import com.example.kintai.domain.attendance.dto.AttendanceModResponseDto;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface AttendanceMapper {

    AttendanceDto findActiveAttendance(@Param("storeStaffId") Long storeStaffId);

    AttendanceDto findById(@Param("attendanceId") Long attendanceId);

    AttendanceDto findByIdForUpdate(@Param("attendanceId") Long attendanceId);

    List<AttendanceDto> findByIds(@Param("attendanceIds") List<Long> attendanceIds);

    int insertAttendance(AttendanceDto attendance);

    int updateAttendance(AttendanceDto attendance);

    int insertBreak(AttendanceBreakDto breakDto);

    List<AttendanceBreakDto> findBreaksByAttendanceId(@Param("attendanceId") Long attendanceId);

    int deleteBreaksByAttendanceId(@Param("attendanceId") Long attendanceId);

    // 該当勤務日の給与が確定済（CONFIRMED / PAID）か確認
    boolean isPayrollConfirmedForDate(
            @Param("storeStaffId") Long storeStaffId,
            @Param("workDate") LocalDate workDate
    );

    // 同時更新防止のための悲観的ロック (SELECT ... FOR UPDATE)
    Long lockStoreStaffForUpdate(@Param("storeStaffId") Long storeStaffId);

    // スタッフ所属店舗IDの検証取得 (IDOR・テナント境界保護)
    Long findStoreIdByStaffId(@Param("storeStaffId") Long storeStaffId);

    Long findConfirmedShiftIdForDate(
            @Param("storeStaffId") Long storeStaffId,
            @Param("workDate") LocalDate workDate
    );

    List<AttendanceDto> findCompletedAttendancesForStaffAndPeriod(
            @Param("storeStaffId") Long storeStaffId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate
    );

    // 勤怠修正申請関連
    int insertModRequest(AttendanceModRequestDto modRequest);

    int insertModBreak(
            @Param("modRequestId") Long modRequestId,
            @Param("breakSetType") String breakSetType,
            @Param("startAt") LocalDateTime startAt,
            @Param("endAt") LocalDateTime endAt,
            @Param("duration") int duration
    );

    List<AttendanceModResponseDto> findModRequestsByStoreId(
            @Param("storeId") Long storeId,
            @Param("status") String status
    );

    List<AttendanceModResponseDto> findModRequestsByStoreStaffId(
            @Param("storeStaffId") Long storeStaffId,
            @Param("status") String status
    );

    int countPendingModRequests(
            @Param("storeStaffId") Long storeStaffId,
            @Param("workDate") LocalDate workDate
    );

    Long findMemberIdByStaffId(@Param("storeStaffId") Long storeStaffId);

    AttendanceModResponseDto findModRequestById(@Param("modRequestId") Long modRequestId);

    AttendanceModResponseDto findModRequestByIdForUpdate(@Param("modRequestId") Long modRequestId);

    List<AttendanceBreakDto> findModBreaksByRequestId(
            @Param("modRequestId") Long modRequestId,
            @Param("breakSetType") String breakSetType
    );

    int updateModRequestReview(
            @Param("modRequestId") Long modRequestId,
            @Param("status") String status,
            @Param("reviewerId") Long reviewerId,
            @Param("rejectReason") String rejectReason,
            @Param("reviewedAt") LocalDateTime reviewedAt
    );
}
