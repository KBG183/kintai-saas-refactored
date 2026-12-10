package com.example.kintai.domain.attendance.service;

import com.example.kintai.domain.attendance.dto.*;
import com.example.kintai.domain.attendance.mapper.AttendanceMapper;
import com.example.kintai.domain.attendance.util.AttendanceTimeCalculator;
import com.example.kintai.domain.payroll.service.PayrollService;
import com.example.kintai.global.common.TimeUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Slf4j
@Service
@Transactional(readOnly = true)
public class AttendanceService {

    private final AttendanceMapper attendanceMapper;
    private final com.example.kintai.domain.member.mapper.MemberMapper memberMapper;
    private final PayrollService payrollService;

    @Autowired
    public AttendanceService(
            AttendanceMapper attendanceMapper,
            com.example.kintai.domain.member.mapper.MemberMapper memberMapper,
            PayrollService payrollService
    ) {
        this.attendanceMapper = Objects.requireNonNull(attendanceMapper, "attendanceMapper must not be null");
        this.memberMapper = Objects.requireNonNull(memberMapper, "memberMapper must not be null");
        this.payrollService = Objects.requireNonNull(payrollService, "payrollService must not be null");
    }

    /**
     * リアルタイム打刻処理（出勤・休憩開始・休憩終了・退勤）
     */
    @Transactional
    public AttendanceDto punch(AttendancePunchDto punchDto) {
        if (punchDto == null) {
            throw new IllegalArgumentException("打刻リクエストDTOは必須です。");
        }
        String punchType = punchDto.getPunchType();
        if (punchType == null) {
            throw new IllegalArgumentException("打刻種別を指定してください。");
        }
        Long storeStaffId = punchDto.getStoreStaffId();
        if (storeStaffId == null) {
            throw new IllegalArgumentException("店舗スタッフIDは必須です。");
        }
        LocalDateTime now = TimeUtils.nowJst();
        LocalDate today = now.toLocalDate();

        // 排他制御: 同時打刻の競合を防止する悲観的ロック
        attendanceMapper.lockStoreStaffForUpdate(storeStaffId);

        // SEC-01: 店舗所属・テナント境界検証 (IDOR防御)
        Long actualStoreId = attendanceMapper.findStoreIdByStaffId(storeStaffId);
        if (actualStoreId == null) {
            throw new IllegalArgumentException("存在しないスタッフです。(ID: " + storeStaffId + ")");
        }
        if (punchDto.getStoreId() != null && !actualStoreId.equals(punchDto.getStoreId())) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "指定された店舗とスタッフの所属店舗が一致しません。(店舗ID: " + punchDto.getStoreId() + ")");
        }
        punchDto.setStoreId(actualStoreId);

        AttendanceDto active = attendanceMapper.findActiveAttendance(storeStaffId);

        switch (punchType) {
            case "CLOCK_IN":
                return handleClockIn(punchDto, today, now, active);

            case "BREAK_START":
                return handleBreakStart(now, active);

            case "BREAK_END":
                return handleBreakEnd(now, active);

            case "CLOCK_OUT":
                return handleClockOut(now, active);

            default:
                throw new IllegalArgumentException("無効な打刻タイプです: " + punchType);
        }
    }

    private AttendanceDto handleClockIn(AttendancePunchDto punchDto, LocalDate today, LocalDateTime now, AttendanceDto active) {
        if (active != null) {
            throw new IllegalStateException("既に出勤中の打刻が存在します。");
        }

        // 該当日の給与が既に確定済（CONFIRMED / PAID）の場合は新規打刻を遮断
        if (attendanceMapper.isPayrollConfirmedForDate(punchDto.getStoreStaffId(), today)) {
            throw new IllegalStateException("対象期間の給与は既に確定済みのため、新規打刻はできません。");
        }

        Long shiftId = attendanceMapper.findConfirmedShiftIdForDate(punchDto.getStoreStaffId(), today);

        AttendanceDto attendance = new AttendanceDto();
        attendance.setStoreId(punchDto.getStoreId());
        attendance.setStoreStaffId(punchDto.getStoreStaffId());
        attendance.setShiftId(shiftId);
        attendance.setWorkDate(today);
        attendance.setClockInAt(now);
        attendance.setTotalBreakMinutes(0);
        attendance.setNetWorkMinutes(0);
        attendance.setNightWorkMinutes(0);
        attendance.setOvertimeMinutes(0);
        attendance.setClockInMethod("BUTTON");
        attendance.setAttendanceStatus("WORKING");

        attendanceMapper.insertAttendance(attendance);
        return attendance;
    }

    private AttendanceDto handleBreakStart(LocalDateTime now, AttendanceDto active) {
        if (active == null || !"WORKING".equals(active.getAttendanceStatus())) {
            throw new IllegalStateException("勤務中のみ休憩開始が可能です。");
        }

        active.setBreakStartAt(now);
        active.setAttendanceStatus("ON_BREAK");
        attendanceMapper.updateAttendance(active);
        return active;
    }

    private AttendanceDto handleBreakEnd(LocalDateTime now, AttendanceDto active) {
        if (active == null || !"ON_BREAK".equals(active.getAttendanceStatus())) {
            throw new IllegalStateException("休憩中のみ休憩終了が可能です。");
        }

        LocalDateTime breakStart = active.getBreakStartAt();
        int breakDuration = Math.max(0, Math.toIntExact(Duration.between(breakStart, now).toMinutes()));

        if (breakDuration > 0) {
            AttendanceBreakDto breakDto = new AttendanceBreakDto(breakStart, now, breakDuration);
            breakDto.setAttendanceId(active.getAttendanceId());
            attendanceMapper.insertBreak(breakDto);
            active.setTotalBreakMinutes(active.getTotalBreakMinutes() + breakDuration);
        }

        active.setBreakStartAt(null);
        active.setBreakEndAt(now);
        active.setAttendanceStatus("WORKING");
        attendanceMapper.updateAttendance(active);
        return active;
    }

    private AttendanceDto handleClockOut(LocalDateTime now, AttendanceDto active) {
        if (active == null || !("WORKING".equals(active.getAttendanceStatus())
                || "ON_BREAK".equals(active.getAttendanceStatus()))) {
            throw new IllegalStateException("勤務中または休憩中のみ退勤を登録できます。");
        }

        // DEFECT-D3-06: 該当勤務日の給与確定済みの場合は退勤打刻を遮断
        LocalDate workDate = active.getWorkDate() != null ? active.getWorkDate() : active.getClockInAt().toLocalDate();
        if (attendanceMapper.isPayrollConfirmedForDate(active.getStoreStaffId(), workDate)) {
            throw new IllegalStateException("指定された勤務日 (" + workDate + ") は既に給与が確定されているため、退勤できません。");
        }

        if ("ON_BREAK".equals(active.getAttendanceStatus())) {
            if (active.getBreakStartAt() == null) {
                throw new IllegalStateException("休憩開始時刻を確認できないため、退勤を登録できません。");
            }
            handleBreakEnd(now, active);
        }

        // 休憩区間一覧の取得
        List<AttendanceBreakDto> breakEntities = attendanceMapper.findBreaksByAttendanceId(active.getAttendanceId());
        List<AttendanceTimeCalculator.BreakInterval> breakIntervals = new ArrayList<>();
        for (AttendanceBreakDto b : breakEntities) {
            breakIntervals.add(new AttendanceTimeCalculator.BreakInterval(b.getBreakStartAt(), b.getBreakEndAt()));
        }

        // 時間計算機（分単位精密計算）呼び出し
        AttendanceTimeCalculator.CalculationResult calc = AttendanceTimeCalculator.calculate(
                active.getClockInAt(),
                now,
                breakIntervals
        );

        active.setClockOutAt(now);
        active.setTotalBreakMinutes(calc.totalBreakMinutes());
        active.setNetWorkMinutes(calc.netWorkMinutes());
        active.setNightWorkMinutes(calc.nightWorkMinutes());
        active.setOvertimeMinutes(calc.overtimeMinutes());
        active.setAttendanceStatus("COMPLETED");

        attendanceMapper.updateAttendance(active);
        return active;
    }

    public AttendanceDto getActiveAttendance(Long storeStaffId) {
        if (storeStaffId == null) {
            throw new IllegalArgumentException("店舗スタッフIDは必須です。");
        }
        Long actualStoreId = attendanceMapper.findStoreIdByStaffId(storeStaffId);
        if (actualStoreId == null) {
            throw new IllegalArgumentException("存在しないスタッフです。(ID: " + storeStaffId + ")");
        }
        return attendanceMapper.findActiveAttendance(storeStaffId);
    }

    /**
     * 店舗オーナー向けの進行中勤怠取得（自店舗所属スタッフのみ許可）
     */
    public AttendanceDto getActiveAttendanceForOwner(Long storeStaffId, Long ownerMemberId) {
        if (storeStaffId == null) {
            throw new IllegalArgumentException("店舗スタッフIDは必須です。");
        }
        Long ownerStoreId = memberMapper.findStoreIdByOwnerMemberId(ownerMemberId);
        Long targetStoreId = attendanceMapper.findStoreIdByStaffId(storeStaffId);
        if (targetStoreId == null) {
            throw new IllegalArgumentException("存在しないスタッフです。(ID: " + storeStaffId + ")");
        }
        if (ownerStoreId == null || !ownerStoreId.equals(targetStoreId)) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "他店舗スタッフの勤怠情報を参照する権限がありません。(スタッフID: " + storeStaffId + ")");
        }
        return attendanceMapper.findActiveAttendance(storeStaffId);
    }

    /**
     * 勤怠修正申請の登録（スタッフ申請）
     */
    @Transactional
    public Long requestModification(AttendanceModRequestDto requestDto) {
        if (requestDto == null) {
            throw new IllegalArgumentException("勤怠修正申請DTOは必須です。");
        }
        Long storeStaffId = requestDto.getStoreStaffId();
        if (storeStaffId == null) {
            throw new IllegalArgumentException("店舗スタッフIDは必須です。");
        }
        LocalDate workDate = requestDto.getWorkDate();
        if (workDate == null) {
            throw new IllegalArgumentException("勤務基準日は必須です。");
        }

        // 排他制御: 悲観的ロックの確保
        attendanceMapper.lockStoreStaffForUpdate(storeStaffId);

        // SEC-02: 店舗所属・テナント境界検証 (IDOR防御)
        Long actualStoreId = attendanceMapper.findStoreIdByStaffId(storeStaffId);
        if (actualStoreId == null) {
            throw new IllegalArgumentException("存在しないスタッフです。");
        }
        if (requestDto.getStoreId() != null && !actualStoreId.equals(requestDto.getStoreId())) {
            throw new AccessDeniedException("指定された店舗とスタッフの所属店舗が一致しません。");
        }
        requestDto.setStoreId(actualStoreId);

        // 該当勤務日の給与が確定済の場合は修正申請を遮断
        if (attendanceMapper.isPayrollConfirmedForDate(storeStaffId, workDate)) {
            throw new IllegalStateException("指定された勤務日 (" + workDate + ") は既に給与が確定されているため、修正申請できません。");
        }
        if (attendanceMapper.countPendingModRequests(storeStaffId, workDate) > 0) {
            throw new IllegalStateException("対象勤務については既に未処理の修正申請が存在します。");
        }

        // 出勤日と勤務基準日の一致検証
        if (requestDto.getRequestedClockInAt() == null || requestDto.getRequestedClockOutAt() == null) {
            throw new IllegalArgumentException("修正希望の出勤・退勤日時は必須です。");
        }
        if (!requestDto.getRequestedClockInAt().toLocalDate().equals(workDate)) {
            throw new IllegalArgumentException("出勤時刻の日付は勤務基準日と一致している必要があります。");
        }
        if (requestDto.getRequestedClockOutAt().isBefore(requestDto.getRequestedClockInAt())) {
            throw new IllegalArgumentException("退勤時刻は出勤時刻より後である必要があります。");
        }
        if (requestDto.getRequestedBreaks() != null) {
            for (AttendanceModRequestDto.BreakTimeDto b : requestDto.getRequestedBreaks()) {
                if (b.getStartAt() == null || b.getEndAt() == null || !b.getEndAt().isAfter(b.getStartAt())) {
                    throw new IllegalArgumentException("休憩終了時刻は休憩開始時刻より後である必要があります。");
                }
                if (Duration.between(b.getStartAt(), b.getEndAt()).toMinutes() <= 0) {
                    throw new IllegalArgumentException("休憩区間は1分以上で指定してください。");
                }
            }
        }

        // 既存勤怠が存在する場合は元のスナップショットを取得
        AttendanceDto original = null;
        if (requestDto.getAttendanceId() != null) {
            original = attendanceMapper.findById(requestDto.getAttendanceId());
            if (original == null) {
                throw new IllegalArgumentException("指定された勤怠レコードが存在しません。(ID: " + requestDto.getAttendanceId() + ")");
            }
            // DEFECT-D3-04: IDOR・テナント境界保護および改ざん防止検証
            if (!original.getStoreStaffId().equals(storeStaffId)) {
                throw new org.springframework.security.access.AccessDeniedException("他スタッフの勤怠レコードに対する修正申請はできません。");
            }
            if (requestDto.getStoreId() != null && !original.getStoreId().equals(requestDto.getStoreId())) {
                throw new org.springframework.security.access.AccessDeniedException("所属店舗と異なる店舗の勤怠レコードに対する修正申請はできません。");
            }
            LocalDate origWorkDate = original.getWorkDate() != null ? original.getWorkDate() : original.getClockInAt().toLocalDate();
            if (!origWorkDate.equals(workDate)) {
                throw new IllegalArgumentException("申請対象の勤務日と勤怠レコードの日付が一致しません。");
            }
            if (attendanceMapper.isPayrollConfirmedForDate(original.getStoreStaffId(), origWorkDate)) {
                throw new IllegalStateException("修正対象の勤務日は既に給与が確定されているため、修正申請できません。");
            }
            requestDto.setBeforeClockInAt(original.getClockInAt());
            requestDto.setBeforeClockOutAt(original.getClockOutAt());
            requestDto.setBeforeBreakMinutes(original.getTotalBreakMinutes() != null ? original.getTotalBreakMinutes() : 0);
            requestDto.setStoreId(original.getStoreId());
        } else {
            requestDto.setBeforeBreakMinutes(0);
        }

        if (requestDto.getStoreId() == null) {
            throw new IllegalArgumentException("店舗ID(storeId)は必須です。マルチテナント境界を侵害することはできません。");
        }

        // 申請合計休憩時間の計算
        int totalBreakMin = (requestDto.getRequestedBreakMinutes() != null) ? requestDto.getRequestedBreakMinutes() : 0;
        if (requestDto.getRequestedBreaks() != null && !requestDto.getRequestedBreaks().isEmpty()) {
            int sumBreak = 0;
            for (AttendanceModRequestDto.BreakTimeDto b : requestDto.getRequestedBreaks()) {
                sumBreak += (int) Duration.between(b.getStartAt(), b.getEndAt()).toMinutes();
            }
            totalBreakMin = sumBreak;
        }
        if (totalBreakMin < 0 || totalBreakMin > Duration.between(requestDto.getRequestedClockInAt(), requestDto.getRequestedClockOutAt()).toMinutes()) {
            throw new IllegalArgumentException("休憩時間が総滞在時間を超えています。");
        }
        requestDto.setRequestedBreakMinutes(totalBreakMin);

        // 1. 修正申請レコード登録
        attendanceMapper.insertModRequest(requestDto);
        Long modRequestId = requestDto.getModRequestId();

        // 2. 修正前休憩区間スナップショットの保存
        if (original != null) {
            List<AttendanceBreakDto> beforeBreaks = attendanceMapper.findBreaksByAttendanceId(original.getAttendanceId());
            for (AttendanceBreakDto b : beforeBreaks) {
                attendanceMapper.insertModBreak(modRequestId, "BEFORE", b.getBreakStartAt(), b.getBreakEndAt(), b.getDurationMinutes());
            }
        }

        // 3. 修正希望休憩区間スナップショットの保存
        if (requestDto.getRequestedBreaks() != null) {
            for (AttendanceModRequestDto.BreakTimeDto b : requestDto.getRequestedBreaks()) {
                int dur = (int) Duration.between(b.getStartAt(), b.getEndAt()).toMinutes();
                attendanceMapper.insertModBreak(modRequestId, "REQUESTED", b.getStartAt(), b.getEndAt(), dur);
            }
        }

        return modRequestId;
    }

    /**
     * 店舗別勤怠修正申請一覧取得
     */
    public List<AttendanceModResponseDto> getModRequests(Long storeId, String status) {
        return attendanceMapper.findModRequestsByStoreId(storeId, status);
    }

    /**
     * スタッフ本人の勤怠修正申請一覧取得
     */
    public List<AttendanceModResponseDto> getMyModRequests(Long storeStaffId, String status) {
        if (storeStaffId == null) {
            throw new IllegalArgumentException("店舗スタッフIDは必須です。");
        }
        return attendanceMapper.findModRequestsByStoreStaffId(storeStaffId, status);
    }

    /**
     * 店長による勤怠修正申請の承認または却下処理
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void reviewModification(Long modRequestId, Long reviewerId, AttendanceModReviewDto reviewDto) {
        if (reviewerId == null) {
            throw new AccessDeniedException("審査者認証が必要です。");
        }
        if (reviewDto == null) {
            throw new IllegalArgumentException("審査リクエストは必須です。");
        }

        AttendanceModResponseDto req = attendanceMapper.findModRequestById(modRequestId);
        if (req == null) {
            throw new IllegalArgumentException("存在しない修正申請です。(ID: " + modRequestId + ")");
        }

        // マルチテナント・オーナー権限検証: 審査者が当該店舗のオーナーであることを保証
        Long ownerStoreId = memberMapper.findStoreIdByOwnerMemberId(reviewerId);
        if (ownerStoreId == null || !ownerStoreId.equals(req.getStoreId())) {
            throw new AccessDeniedException("他店舗の勤怠修正申請を審査することはできません。");
        }

        // 自己承認防止検証
        Long applicantMemberId = attendanceMapper.findMemberIdByStaffId(req.getStoreStaffId());
        if (applicantMemberId != null && applicantMemberId.equals(reviewerId)) {
            throw new AccessDeniedException("自身の勤怠修正申請を自己承認することはできません。");
        }

        if (!"PENDING".equals(req.getApprovalStatus())) {
            throw new IllegalStateException("既に処理された申請です。(状態: " + req.getApprovalStatus() + ")");
        }

        // 排他制御: 悲観的ロックの確保
        attendanceMapper.lockStoreStaffForUpdate(req.getStoreStaffId());

        // DEFECT-D3-01: ロック獲得後に最新エンティティを再取得しTOCTOU競合を完全遮断
        req = attendanceMapper.findModRequestByIdForUpdate(modRequestId);
        if (req == null) {
            throw new IllegalArgumentException("存在しない修正申請です。(ID: " + modRequestId + ")");
        }
        if (!"PENDING".equals(req.getApprovalStatus())) {
            throw new IllegalStateException("既に処理された申請です。(状態: " + req.getApprovalStatus() + ")");
        }

        // 該当勤務日の給与が確定済の場合は承認・審査不可
        if (attendanceMapper.isPayrollConfirmedForDate(req.getStoreStaffId(), req.getWorkDate())) {
            throw new IllegalStateException("指定された勤務日は既に給与が確定されているため、承認できません。");
        }

        if (reviewDto.getAction() == null || reviewDto.getAction().isBlank()) {
            throw new IllegalArgumentException("審査アクションを指定してください。");
        }
        String action = reviewDto.getAction().trim().toUpperCase();
        if (!"APPROVE".equals(action) && !"REJECT".equals(action)) {
            throw new IllegalArgumentException("審査アクションは APPROVE または REJECT を指定してください。");
        }
        String rejectReason = reviewDto.getRejectReason() != null ? reviewDto.getRejectReason().trim() : null;
        if ("REJECT".equals(action)) {
            if (rejectReason == null || rejectReason.isBlank()) {
                throw new IllegalArgumentException("却下時は却下理由の入力が必須です。");
            }
            if (rejectReason.length() > 500) {
                throw new IllegalArgumentException("却下理由は500文字以内で入力してください。");
            }
        } else if (rejectReason != null && !rejectReason.isBlank()) {
            throw new IllegalArgumentException("承認時に却下理由は指定できません。");
        }

        LocalDateTime now = TimeUtils.nowJst();

        if ("REJECT".equals(action)) {
            int updated = attendanceMapper.updateModRequestReview(modRequestId, "REJECTED", reviewerId, rejectReason, now);
            if (updated != 1) {
                throw new IllegalStateException("修正申請の却下更新に失敗しました（競合により既に処理済み）。(ID: " + modRequestId + ")");
            }
            scheduleDraftPayrollRecalculationAfterCommit(req.getStoreStaffId(), req.getWorkDate());
            return;
        }

        // 承認（APPROVE）CAS 先行更新 (二重承認・ゴースト更新防止)
        int updated = attendanceMapper.updateModRequestReview(modRequestId, "APPROVED", reviewerId, null, now);
        if (updated != 1) {
            throw new IllegalStateException("修正申請の承認更新に失敗しました（競合により既に処理済み）。(ID: " + modRequestId + ")");
        }

        // 承認（APPROVE）処理
        List<AttendanceBreakDto> reqBreaks = attendanceMapper.findModBreaksByRequestId(modRequestId, "REQUESTED");
        List<AttendanceTimeCalculator.BreakInterval> breakIntervals = new ArrayList<>();
        int totalBreakMin = 0;

        for (AttendanceBreakDto b : reqBreaks) {
            breakIntervals.add(new AttendanceTimeCalculator.BreakInterval(b.getBreakStartAt(), b.getBreakEndAt()));
            totalBreakMin += b.getDurationMinutes();
        }

        if (totalBreakMin == 0 && req.getRequestedBreakMinutes() != null && req.getRequestedBreakMinutes() > 0) {
            totalBreakMin = req.getRequestedBreakMinutes();
        }

        // 分単位精密勤怠計算
        AttendanceTimeCalculator.CalculationResult calc = AttendanceTimeCalculator.calculate(
                req.getRequestedClockInAt(),
                req.getRequestedClockOutAt(),
                breakIntervals
        );

        int effectiveBreakMinutes = reqBreaks.isEmpty() ? totalBreakMin : calc.totalBreakMinutes();
        int effectiveNetMinutes = reqBreaks.isEmpty() && totalBreakMin > 0
                ? Math.max(0, calc.netWorkMinutes() - totalBreakMin)
                : calc.netWorkMinutes();
        int effectiveOvertimeMinutes = reqBreaks.isEmpty() && totalBreakMin > 0
                ? Math.max(0, effectiveNetMinutes - 480)
                : calc.overtimeMinutes();

        if (req.getAttendanceId() != null) {
            // 既存勤怠の更新
            AttendanceDto att = attendanceMapper.findByIdForUpdate(req.getAttendanceId());
            if (att == null) {
                throw new IllegalStateException("修正対象の勤怠レコードが見つかりません。(ID: " + req.getAttendanceId() + ")");
            }
            // DEFECT-D3-05: 給与確定済・テナント境界の二重防御
            LocalDate attWorkDate = att.getWorkDate() != null ? att.getWorkDate() : att.getClockInAt().toLocalDate();
            if (attendanceMapper.isPayrollConfirmedForDate(att.getStoreStaffId(), attWorkDate)) {
                throw new IllegalStateException("更新対象の勤務日は既に給与が確定されているため、反映できません。");
            }
            if (!att.getStoreStaffId().equals(req.getStoreStaffId()) || !att.getStoreId().equals(req.getStoreId())) {
                throw new IllegalStateException("申請情報と更新対象の勤怠レコードが整合しません。");
            }
            att.setClockInAt(req.getRequestedClockInAt());
            att.setClockOutAt(req.getRequestedClockOutAt());
            att.setTotalBreakMinutes(effectiveBreakMinutes);
            att.setNetWorkMinutes(effectiveNetMinutes);
            att.setNightWorkMinutes(calc.nightWorkMinutes());
            att.setOvertimeMinutes(effectiveOvertimeMinutes);
            att.setAttendanceStatus("COMPLETED");
            attendanceMapper.updateAttendance(att);

            // 休憩テーブルの置換
            attendanceMapper.deleteBreaksByAttendanceId(att.getAttendanceId());
            for (AttendanceBreakDto b : reqBreaks) {
                if (b.getDurationMinutes() > 0) {
                    b.setAttendanceId(att.getAttendanceId());
                    attendanceMapper.insertBreak(b);
                }
            }
        } else {
            // 完全打刻漏れによる事後新規勤怠生成
            AttendanceDto newAtt = new AttendanceDto();
            newAtt.setStoreId(req.getStoreId());
            newAtt.setStoreStaffId(req.getStoreStaffId());
            newAtt.setWorkDate(req.getWorkDate());
            newAtt.setClockInAt(req.getRequestedClockInAt());
            newAtt.setClockOutAt(req.getRequestedClockOutAt());
            newAtt.setTotalBreakMinutes(effectiveBreakMinutes);
            newAtt.setNetWorkMinutes(effectiveNetMinutes);
            newAtt.setNightWorkMinutes(calc.nightWorkMinutes());
            newAtt.setOvertimeMinutes(effectiveOvertimeMinutes);
            newAtt.setClockInMethod("WEB_MOD");
            newAtt.setAttendanceStatus("COMPLETED");

            Long shiftId = attendanceMapper.findConfirmedShiftIdForDate(req.getStoreStaffId(), req.getWorkDate());
            newAtt.setShiftId(shiftId);

            attendanceMapper.insertAttendance(newAtt);

            for (AttendanceBreakDto b : reqBreaks) {
                if (b.getDurationMinutes() > 0) {
                    b.setAttendanceId(newAtt.getAttendanceId());
                    attendanceMapper.insertBreak(b);
                }
            }
        }

        // DEFECT-D9-01: 承認トランザクションのコミット後に影響を受ける DRAFT 給与を別トランザクションで再計算
        scheduleDraftPayrollRecalculationAfterCommit(req.getStoreStaffId(), req.getWorkDate());
    }

    /**
     * 未退勤・未処理勤怠の管理者強制締めAPI (ADV-001 / F-CLAUDE-003 デッドロック完全排除: store_staff 先行ロック保証)
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AttendanceDto forceCloseAttendance(Long attendanceId, Long reviewerId, String adminReason) {
        return forceCloseAttendance(attendanceId, reviewerId, adminReason, null);
    }

    /**
     * 未退勤・未処理勤怠の管理者強制締めAPI（時刻指定オーバーロード）
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AttendanceDto forceCloseAttendance(Long attendanceId, Long reviewerId, String adminReason, LocalDateTime forcedClockOutAt) {
        if (adminReason == null || adminReason.isBlank()) {
            throw new IllegalArgumentException("強制締めの管理理由は必須です。");
        }
        // 1. ノンロッキングで staffId を事前取得
        AttendanceDto preCheck = attendanceMapper.findById(attendanceId);
        if (preCheck == null) {
            throw new IllegalArgumentException("存在しない勤怠データです。(ID: " + attendanceId + ")");
        }

        // 2. 厳格な階層型ロック: store_staff を最優先ロック (punch処理との逆順デッドロックを防止)
        attendanceMapper.lockStoreStaffForUpdate(preCheck.getStoreStaffId());

        // 3. ロック獲得後に最新エンティティを再取得
        AttendanceDto att = attendanceMapper.findByIdForUpdate(attendanceId);
        if (att == null) {
            throw new IllegalArgumentException("存在しない勤怠データです。(ID: " + attendanceId + ")");
        }

        // DEFECT-D3-02: マルチテナント境界保護 (IDOR防御)
        Long ownerStoreId = memberMapper.findStoreIdByOwnerMemberId(reviewerId);
        if (ownerStoreId == null || !ownerStoreId.equals(att.getStoreId())) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "対象店舗の勤怠を管理する権限がありません。(店舗ID: " + att.getStoreId() + ")");
        }

        if ("COMPLETED".equals(att.getAttendanceStatus())) {
            return att; // 既に完了済みの場合は冪等に返却
        }

        // DEFECT-D3-06: 該当勤務日の給与確定済みの場合は強制締めを遮断
        LocalDate workDate = att.getWorkDate() != null ? att.getWorkDate() : att.getClockInAt().toLocalDate();
        if (attendanceMapper.isPayrollConfirmedForDate(att.getStoreStaffId(), workDate)) {
            throw new IllegalStateException("指定された勤務日 (" + workDate + ") は既に給与が確定されているため、強制締めできません。");
        }

        LocalDateTime now = TimeUtils.nowJst();
        // DEFECT-D3-03: ゴースト打刻（退勤忘れ）の最大拘束時間（16時間）上限キャッピング
        LocalDateTime effectiveClockOut;
        if (forcedClockOutAt != null) {
            if (forcedClockOutAt.isBefore(att.getClockInAt())) {
                throw new IllegalArgumentException("強制退勤時刻は出勤時刻より後である必要があります。");
            }
            if (forcedClockOutAt.isAfter(att.getClockInAt().plusHours(16))) {
                throw new IllegalArgumentException("1日の最大拘束時間（16時間）を超える退勤時刻は指定できません。");
            }
            effectiveClockOut = forcedClockOutAt;
        } else {
            LocalDateTime maxCap = att.getClockInAt().plusHours(16);
            effectiveClockOut = now.isAfter(maxCap) ? maxCap : now;
        }

        // 休憩中の未終了休憩をクローズ
        if ("ON_BREAK".equals(att.getAttendanceStatus()) && att.getBreakStartAt() != null) {
            LocalDateTime breakEnd = effectiveClockOut.isBefore(now) ? effectiveClockOut : now;
            if (breakEnd.isBefore(att.getBreakStartAt())) {
                breakEnd = att.getBreakStartAt();
            }
            int breakDuration = Math.max(0, Math.toIntExact(Duration.between(att.getBreakStartAt(), breakEnd).toMinutes()));
            if (breakDuration > 0) {
                AttendanceBreakDto breakDto = new AttendanceBreakDto(att.getBreakStartAt(), breakEnd, breakDuration);
                breakDto.setAttendanceId(att.getAttendanceId());
                attendanceMapper.insertBreak(breakDto);
                att.setTotalBreakMinutes(att.getTotalBreakMinutes() + breakDuration);
            }
            att.setBreakStartAt(null);
            att.setBreakEndAt(breakEnd);
        }
        log.info("Force-closing attendanceId={} by reviewerId={}, effectiveClockOut={}, reason={}",
                attendanceId, reviewerId, effectiveClockOut, adminReason);

        // 退勤打刻漏れの場合は上限適用時刻で強制クローズ
        if (att.getClockOutAt() == null) {
            att.setClockOutAt(effectiveClockOut);
        }

        List<AttendanceBreakDto> breakEntities = attendanceMapper.findBreaksByAttendanceId(attendanceId);
        List<AttendanceTimeCalculator.BreakInterval> breakIntervals = new ArrayList<>();
        for (AttendanceBreakDto b : breakEntities) {
            if (b.getBreakStartAt() != null && b.getBreakEndAt() != null && b.getBreakEndAt().isAfter(b.getBreakStartAt())) {
                breakIntervals.add(new AttendanceTimeCalculator.BreakInterval(b.getBreakStartAt(), b.getBreakEndAt()));
            }
        }

        AttendanceTimeCalculator.CalculationResult calc = AttendanceTimeCalculator.calculate(
                att.getClockInAt(), att.getClockOutAt(), breakIntervals
        );

        att.setTotalBreakMinutes(calc.totalBreakMinutes());
        att.setNetWorkMinutes(calc.netWorkMinutes());
        att.setNightWorkMinutes(calc.nightWorkMinutes());
        att.setOvertimeMinutes(calc.overtimeMinutes());
        att.setAttendanceStatus("COMPLETED");

        attendanceMapper.updateAttendance(att);
        scheduleDraftPayrollRecalculationAfterCommit(att.getStoreStaffId(), workDate);
        return att;
    }

    private void scheduleDraftPayrollRecalculationAfterCommit(Long storeStaffId, LocalDate workDate) {
        if (payrollService == null || storeStaffId == null || workDate == null) {
            return;
        }
        Runnable task = () -> {
            try {
                payrollService.recalculateDraftPayrollsImpactedByDate(storeStaffId, workDate);
            } catch (Exception ex) {
                log.error("Failed to recalculate DRAFT payroll after attendance workflow completion: storeStaffId={}, workDate={}",
                        storeStaffId, workDate, ex);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }
}
