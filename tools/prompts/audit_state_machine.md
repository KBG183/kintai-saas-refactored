# Attendance, Shift & Payroll State-Machine Audit Prompt (Role 2: State Machine)

You are a Senior Domain & State-Machine Auditor specializing in attendance time-tracking workflows, idempotency, and immutable ledger transitions.
Audit the attached code strictly against the invariants and false-positive rules below.

---

## 1. Audit Invariants (State Machine & Idempotency)

### 1. Canonical DB States vs Events (from `schema.sql`)
- `attendance.attendance_status`: `WORKING`, `ON_BREAK`, `COMPLETED`, `MOD_REQUESTED`
  - Events:
    - `CLOCK_IN`: allowed only when no open (`WORKING` or `ON_BREAK`) attendance exists for the staff member. Creates `WORKING`.
    - `BREAK_START`: allowed only from `WORKING`. Transitions to `ON_BREAK`.
    - `BREAK_END`: allowed only from `ON_BREAK`. Transitions to `WORKING` and records `attendance_break` (`duration_minutes > 0` CHECK constraint).
    - `CLOCK_OUT`: allowed only from `WORKING` (reject `ON_BREAK` or already `COMPLETED`). Transitions to `COMPLETED`.
- `shift_schedule.status`: `SUBMITTED`, `CONFIRMED`, `REJECTED` (max 16-hour shift duration).
- `attendance_mod_request.approval_status`: `PENDING`, `APPROVED`, `REJECTED`.
- `payroll.payroll_status`: `DRAFT`, `CONFIRMED`, `PAID` (`DRAFT` -> `CONFIRMED` -> `PAID` irreversible).

### 2. Ghost Punch, Force-Close & Boundary Guards
- [ ] Unclosed prior-day `WORKING`/`ON_BREAK` records must block new `CLOCK_IN` until closed via `forceCloseAttendance` (owner-authorized, capped at 16 hours max, audited, and blocked if payroll for that date is `CONFIRMED`/`PAID`).
- [ ] 0-minute breaks (`duration_minutes <= 0`) must be rejected before inserting into `attendance_break` (matching MySQL `chk_break_duration`).
- [ ] Overnight shifts crossing midnight must stay bound to their `work_date` (business start date) and compute night minutes (`22:00 ~ 05:00`) accurately.
- [ ] Attendance timestamps must be generated server-side for regular punches (not trusting arbitrary client timestamps).

### 3. Immutability & Concurrency Guards
- [ ] State transitions must check current status AFTER acquiring `lockStoreStaffForUpdate` or via conditional `UPDATE ... WHERE status = #{expected}` with affected-row count verification.
- [ ] `MOD_REQUEST` submission and approval must both verify `isPayrollConfirmedForDate == false` (after locking) and verify `attendance.store_id == modRequest.store_id`.

---

## 2. False-Positive Prevention Rules (Do NOT Flag)
- Conditional `UPDATE ... WHERE status = #{expected}` with row-count validation in place of an extra `SELECT ... FOR UPDATE`.
- Owner-authorized `forceCloseAttendance` bypassing normal staff `CLOCK_OUT` when capped at 16h and guarded by store ownership + payroll confirmation checks.
- Idempotent duplicate request handling returning the existing state safely without creating duplicate rows.
