# KINTAI SaaS Refactored 技術監査実証書 (Technical Audit Dossier)

**文書バージョン**: v1.10 (Day 10 多層AI全域交差検証・LABベンチマーク実測・最終ポートフォリオ/デモ環境整備完了)  
**最終更新日**: 2026-12-08  
**対象リポジトリ**: `KBG183/kintai-saas-refactored`  
**検証体制**: 5層Fail-ClosedハイブリッドAI検証パイプライン (Deterministic + Qwen 35B + Claude + Codex)

---

## 1. アーキテクチャおよびシステム概要 (Architecture & System Overview)

本システムは、日本の外食・小売・サービス業界におけるアルバイト・パートタイマー雇用特有の労務課題を解決するために再設計された、エンタープライズ品質の勤怠・シフト・給与管理SaaSです。掛け持ち勤務、深夜営業、複数回休憩、月中時給変動、労働基準法第37条の厳格な法定割増計算に対応し、データの不変性と金融水準の計算精度を担保します。

```mermaid
flowchart TD
    Client["Client (SPA / Thymeleaf / Fetch API)"]
    Controller["Controller Layer (Spring Security 6 / RBAC / CSRF)"]
    Service["Service Layer (Pessimistic Locking / Transaction Boundary)"]
    Engine["Domain Engine (BigDecimal / 50-sen Rounding / Half-Up)"]
    Mapper["MyBatis Mapper (Parameterized #{})"]
    DB[("MySQL 8.0 InnoDB (Serializable Isolation / Row Locks)")]

    Client -->|"X-XSRF-TOKEN / Session Cookie"| Controller
    Controller -->|"Tenant Validated DTO"| Service
    Service -->|"Pure Calculation"| Engine
    Service -->|"FOR UPDATE / Lock StoreStaff"| Mapper
    Mapper --> DB
```

- **アーキテクチャ原則**:
  1. **決定論的カプセル化**: コントローラーはマッパー層への直接アクセスを厳格に禁止し、すべてのビジネスロジックはサービス層に集約する。
  2. **金融精度の丸め規則**: 給与・労務計算において浮動小数点型（`double`, `float`）の使用を全面排除し、`BigDecimal` および通貨丸め（`HALF_UP`）を適用する。
  3. **階層型排他制御**: デッドロックを排除するため、`store_staff` 先行ロック後にエンティティ行ロック（`SELECT ... FOR UPDATE`）を獲得する順序を保証する。

---

## 2. 労働基準法第37条 法定割増賃金計算エンジン (Labor Standards Act Art. 37 Engine)

日本の労働基準法第37条および関連通達に基づき、6段階の法定割増手当および端数処理を1分単位で厳密に計算します。

| 労働区分 | 法定割増率 | 算定基準および適用条件 | 実装クラスおよびロジック |
|---|---|---|---|
| **所定内労働** | 100% | 1日8時間以内の通常労働時間 | `basePay = yenRound(wage * netMinutes / 60)` |
| **時間外労働** | +25% (計125%) | 1日8時間（480分）を超過した労働時間 | `overtimeAllowance = yenRound(wage * 0.25 * otMinutes / 60)` |
| **深夜労働** | +25% (計125%) | 22:00 〜 翌05:00 の実労働時間 | `nightAllowance = yenRound(wage * 0.25 * nightMinutes / 60)` |
| **深夜時間外労働** | +50% (計150%) | 深夜時間帯と時間外労働が重複する時間 | `nightAllowance(+25%)` + `overtimeAllowance(+25%)` の加算方式 |
| **法定休日労働** | +35% (計135%) | 週1回または4週4日の法定休日の労働 | `holidayAllowance = yenRound(wage * 0.35 * netMinutes / 60)`（法定休日は設定値 `kintai.payroll.statutory-holiday-day-of-week`（既定: 日曜）の曜日で判定。祝日カレンダー・個別指定UIは未実装。`PayrollServiceTest` で検証） |
| **休日深夜労働** | +60% (計160%) | 法定休日かつ深夜（22:00〜05:00）の労働 | 休日35% + 深夜25% の重複加算（労基法第37条・通達に基づき時間外25%を完全免除し、`effectiveOvertimeMinutes = 0` で制御） |
| **月60h超時間外** | +25% (計150%/175%) | 月間累計時間外労働が60時間（3,600分）を超過 | 月中時給変更時も発生日の契約時給に基づきクロノロジカルに加算 |

- **端数処理の法的根拠**: 昭和63年3月14日 基発第150号に基づき、1日単位の計算において50銭未満を切り捨て、50銭以上を1円に切り上げる（`RoundingMode.HALF_UP`）方式を採用。

---

## 3. 勤怠打刻・休憩ステートマシンおよび分割勤務処理 (Attendance Punch, Breaks & Split Shifts)

出退勤・休憩打刻は、排他的な状態遷移ステートマシンによって厳格に制御されます。

```mermaid
stateDiagram-v2
    [*] --> WORKING : 出勤打刻 (CLOCK_IN)
    WORKING --> ON_BREAK : 休憩開始 (BREAK_START)
    ON_BREAK --> WORKING : 休憩終了 (BREAK_END)
    WORKING --> COMPLETED : 退勤打刻 (CLOCK_OUT)
    WORKING --> COMPLETED : 管理者強制締め (FORCE_CLOSE / 未退勤デッドロック防止)
    COMPLETED --> MOD_REQUESTED : 修正申請 (MOD_REQUEST)
    MOD_REQUESTED --> COMPLETED : 管理者承認 (APPROVE)
```

- **未退勤ゴースト打刻およびデッドロック防止 (ADV-001 是正)**:
  - スタッフの退勤打刻漏れにより `WORKING` 状態が放置され給与確定が遮断されるリスクを防ぐため、`AttendanceService.forceCloseAttendance` を配備。店舗スタッフ先行ロック（階層型ロック）のもとで安全に強制クローズを実行可能。
- **分割勤務（Split Shift）時間外欠陥の是正**:
  - 同一スタッフが1日に複数回出勤（例: 昼の部3時間 + 夜の部6時間 = 計9時間）した場合、出勤レコード単位の `net - 480` 計算では時間外が0分となる欠陥を是正。
  - `PayrollService` 内で `workDate` ごとに勤務リストを日次グルーピングし、出勤時刻（`clockInAt`）順にソートした上で、日累計実労働時間基準で480分超過分を正確に配分。

---

## 4. シフト希望申請および確定トランザクション排他制御 (Shift Schedule & Pessimistic Locking)

スタッフの希望シフト提出から店長のシフト確定に至るワークフローにおいて、悲観的ロックによる同時更新制御を徹底しています。

- **トランザクション境界**:
  - シフト確定処理時、対象店舗スタッフIDに対する `lockStoreStaffForUpdate` を先行獲得。
  - 同一枠への重複確定およびレースコンディションをデータベース行ロックにより物理的に遮断。

---

## 5. 勤怠修正申請・決裁ワークフローおよび監査証跡 (Attendance Modification Workflow & Audit Trail)

打刻漏れや時刻修正は、労使間トラブル防止および労働基準監督署の監査に対応するため、完全な証跡（Audit Trail）を記録します。

- **不変性ガード**:
  - 既に月次給与が `CONFIRMED` または `PAID` となっている過去日付に対する修正申請は、データベース関数 `isPayrollConfirmedForDate` により即時拒絶（HTTP 409 / `IllegalStateException`）。
- **マルチテナント決裁ガード**:
  - 申請の承認・却下審査時、審査者（オーナー）が当該店舗の正当な所有者（`store.owner_id == reviewerId`）であることを機械検証し、他店舗オーナーによる不正決裁を遮断。

---

## 6. 月次給与自動集計バッチおよび帳簿不変性保証 (Monthly Payroll Batch & Ledger Immutability)

給与計算処理は、未確定状態（`DRAFT`）でのみ再計算を許容し、確定後のデータ改ざんを完全に防護します。

- **先行行ロックによる状態判定競合の防止**:
  - `PayrollService.confirmPayroll` および `payPayroll` において、`payrollMapper.findByIdForUpdate(payrollId)` を最優先で呼び出し、行ロックを獲得した状態で最新ステータス（`DRAFT`, `CONFIRMED`）を判定。
- **未処理勤怠の締日ガード**:
  - 締め期間内に打刻中（`WORKING`, `ON_BREAK`）や審査待ち修正申請（`MOD_REQUESTED`）が1件でも残存している場合、給与確定を拒絶。

---

## 7. マルチテナント境界保護およびWebセキュリティ (Multi-Tenant Isolation & Web Security)

セッション認証および認可制御において、テナント境界の侵害（IDOR）およびCSRF攻撃を防御します。

- **IDOR（Insecure Direct Object References）の全廃**:
  - `AttendanceApiController` および `PayrollApiController` において、リクエストパラメータの `storeId` やハードコードフォールバック（`1L`）を廃止。
  - `@AuthenticationPrincipal CustomUserDetails` より取得したセッション所属店舗およびスタッフIDと照合し、不一致時は `AccessDeniedException`（HTTP 403）を即時送出。
- **CookieベースCSRF保護の再有効化**:
  - `SecurityConfig` における `/api/**` の無条件除外を撤廃し、`CookieCsrfTokenRepository.withHttpOnlyFalse()` によるトークン発行および Fetch API ヘッダー（`X-XSRF-TOKEN`）照合を強制。

---

## 8. データベース物理設計および整合性制約 (Database Physical Schema & Integrity Constraints)

データモデルは第3正規形に準拠し、物理外部キーおよびCHECK制約によりデータの整合性を保証します。

- **主要テーブル設計**:
  - `member`: 会員マスタ（OWNER, STAFF）
  - `store`: 店舗マスタ（締日 `pay_cutoff_day`, 営業時間）
  - `store_staff`: 店舗所属中間テーブル（時給、交通費契約）
  - `attendance`: 勤怠実績（実労働、深夜、時間外、法定休日フラグ `is_statutory_holiday`）
  - `attendance_break`: 複数回休憩区間テーブル（重複禁止制約）
  - `payroll`: 月次給与精算レコード（確定ステータス、各割増手当合計）
  - `payroll_daily_detail`: 給与確定時点の日別内訳スナップショット（帳簿不変性担保）

---

## 9. 例外ハンドリングおよび耐障害性設計 (Exception Handling & Fault Tolerance)

ドメイン境界および業務制約違反に対して、統一的なレスポンス（`ApiResponse<T>`）とHTTPステータスコードを返却します。

- **ビジネス例外ハンドリング**:
  - `IllegalArgumentException`: パラメータ不正・入力値違反（HTTP 400）
  - `AccessDeniedException`: テナント境界違反・権限不足（HTTP 403）
  - `IllegalStateException`: 状態遷移違反・確定済帳簿変更の試行（HTTP 409）
  - `Exception`: 予期せぬ内部障害（HTTP 500、スタックトレースの外部非公開）

---

## 10. 5層ハイブリッドAI自動検証パイプライン (5-Tier Hybrid AI Pipeline)

単一モデルへの依存や誤検知・幻覚を排除するため、5段階のFail-Closed検証体制を運用しています。

```mermaid
flowchart LR
    S1["Stage 1: Deterministic Gate<br>(./gradlew check)"] --> S2["Stage 2: Local Qwen 35B<br>(Domain Funnel)"]
    S2 --> S3["Stage 3: Cloud AI Cross-Audit<br>(Claude & Codex)"]
    S3 --> S4["Stage 4: Proof-First Verifier<br>(Line Citation Match)"]
    S4 --> S5["Stage 5: Fail-Closed Gate<br>(Master Receipt Generation)"]
```

- **Fail-Closedの鉄則**: P0/P1重大欠陥またはパースドリフト（`PARSE_DRIFT`）が1件でも検知された場合、ビルドおよびコミットを非ゼロ終了コードで遮断。
- **契約統一および交差運用ガバナンス (`HERMES-CONTRACT-v2`)**:
  - Qwen/Claude/Codex全プロバイダの出力スキーマを単一JSON契約（`HERMES-CONTRACT-v2`）へ統一し、Stage 1低リスクバッチ選別ではホスト付与ID（`F1..Fk`）およびSHA-256による1対1マニフェスト検証を実施（不整合時はバッチ全体をStage 2へFail-Closed昇格）。
  - 自己監査バイアスを排除する交差運用モード（Mode 1 / Mode 2）において、`antigravity-review/v1` 監査領収書検証をFail-Closedゲート化。
- **2層論理分離および境界防御 (`qa-profile.json` v1.1)**:
  - プロジェクト固有設定（ビルドプリセット、対象拡張子、高リスクパターン、ドメイン別プロンプト、モデルタグ）を `qa-profile.json` へ分離し、`qa_profile_loader.ps1` にて自由引数（`command_args`）禁止・タイムアウト付き許可プリセット実行（`Invoke-DeterministicGatePreset`）およびWindows `ReparsePoint`/トラバーサル遮断（`Resolve-SafeRepoPath`）を強制。
  - `Resolve-AutoThinkLevel` により、L1反復時は `off`、L2/ALL時は高リスクドメイン（`PAYROLL`/`SHIFT`/`ATTENDANCE`/`INFRA_QA`）・差分150行以上・高リスクキーワード（`FOR UPDATE`, `@Transactional`, `BigDecimal`, `ReparsePoint` 等）に基づき `low` へ決定論的に自動昇格。
- **静的検証・サニタイズ回帰網**:
  - `pre-commit` フックおよび `build.gradle`（`verifyZeroKorean` / `verifySanitization`）の対象を `tools/`、`.github/`、`qa-profile.json` へ拡張し、サニタイズ回帰テスト47件およびプロファイル受入テスト5件で常時検証。

---

## 11. 欠陥是正履歴およびアドバーサリアル監査追跡 (Defect Remediation Ledger)

Phase 3 初期形（`fc5120d`）において検出された全重大欠陥の是正結果を記録します。

| 欠陥分類 | 検出日 / 契機 | 対象ファイル / 箇所 | 是正前の問題点 | 是正内容および物理的証拠 | 是正完了日 | 検証結果 |
|---|:---:|---|---|---|:---:|:---:|
| **Critical** | 2026-11-26<br>(Day 1 DEFECT-D1-01) | `PayrollService.java:105` | 4引数メソッドのみ呼出、休日割増35%/60%がデッドコード化 | DB DDL追加、6引数 `calculateDailyPay` 完全結合、休日手当の独立集計 | 2026-11-27<br>(5層パイプライン) | **PASS** |
| **High** | 2026-11-27<br>(Day 1 DEFECT-D1-02) | `AttendanceTimeCalculator.java` / `PayrollService.java` | 出勤行単位の `net - 480` により分割勤務で時間外0分 | 日次グルーピングおよび出勤時刻順ソート、日累計480分超過分の再配分 | 2026-11-27<br>(5層パイプライン) | **PASS** |
| **High** | 2026-11-27<br>(Day 1 DEFECT-D1-03) | `PayrollService.java:148-161` | 月中時給変更時、月60時間超25%追加加算が全スキップ | 日付順クロノロジカル累積および発生日契約時給基準の25%追加加算 | 2026-11-27<br>(5層パイプライン) | **PASS** |
| **High** | 2026-11-26<br>(Day 1 DEFECT-D1-04) | `PayrollApiController`, `AttendanceApiController` | セッション未検証、店舗ID `1L` ハードコードフォールバック | `@AuthenticationPrincipal` 必須化、店舗所有権・本人データ検証ガード実装 | 2026-11-27<br>(5層パイプライン) | **PASS** |
| **High** | 2026-11-26<br>(Day 1 DEFECT-D1-05) | `SecurityConfig.java:32-33` | `/api/**` に対する CSRF 保護の全機能停止 | `CookieCsrfTokenRepository` 適用および Fetch API ヘッダー連携 | 2026-11-27<br>(5層パイプライン) | **PASS** |
| **High** | 2026-11-27<br>(Day 1 DEFECT-D1-06) | `audit/runs/` | `.gitignore` 除外により5層検証の物理的証拠が消失 | `.gitignore` ルール撤廃、マスター検証パイプライン実行および領収書永続化 | 2026-11-27<br>(5層パイプライン) | **PASS** |
| **Medium** | 2026-11-27<br>(Day 1 DEFECT-D1-07) | `PayrollService.java:201-260` | 非ロック状態での確定・支払判定によるレースコンディション | `findByIdForUpdate` 先行行ロック獲得後の状態判定フローへ再構築 | 2026-11-27<br>(5層パイプライン) | **PASS** |
| **Medium** | 2026-11-27<br>(Day 1 DEFECT-D1-08) | `application.yaml:8-9` | `root/1234` DBパスワードの平文露出 | `${DB_USER}`, `${DB_PASSWORD}` 環境変数必須化 | 2026-11-27<br>(5層パイプライン) | **PASS** |
| **Medium** | 2026-11-27<br>(Day 1 DEFECT-D1-09) | `README.md` / `sprint_roadmap_plan.md` | ER図テーブル名相違、ポート相違、マイルストーン表記衝突 | 実装DDLおよび設定値への完全同期、ロードマップ進捗の整合化 | 2026-11-27<br>(5層パイプライン) | **PASS** |
| **Medium** | 2026-11-27<br>(Day 1 DEFECT-D1-10) | `SecurityConfig.java:44` | `/members/sample` が `permitAll` 設定され、会員情報露出リスク | 公開パスから除外、`/members/**` を `ROLE_OWNER` 専用へ厳格化 | 2026-11-27<br>(5層パイプライン) | **PASS** |
| **High** | 2026-11-27<br>(Day 2 監査 DEFECT-D2-01) | `SecurityConfig.java:62` | `maxSessionsPreventsLogin(false)` による既存打刻セッション強制切断リスク | `maxSessionsPreventsLogin(true)` への改修および後続重複ログイン遮断 | 2026-11-27<br>(決定論的ゲート) | **PASS** |
| **Medium** | 2026-11-27<br>(Day 2 監査 DEFECT-D2-02) | `SecurityConfig.java:70` | ログアウト時の認証オブジェクト・HTTPセッション残留リスク | `.clearAuthentication(true)` および `.invalidateHttpSession(true)` 明示 | 2026-11-27<br>(決定論的ゲート) | **PASS** |
| **High** | 2026-11-27<br>(Day 2 監査 DEFECT-D2-03) | `build.gradle:78` | Zero-Korean検証におけるハングル字母分解Unicode(`\u1100-\u11FF`)の検知漏れ | `[\uAC00-\uD7A3\u1100-\u11FF\u3130-\u318F]` への完全拡張適用 | 2026-11-27<br>(決定論的ゲート) | **PASS** |
| **Medium** | 2026-11-27<br>(Day 2 監査 DEFECT-D2-04) | `application.yml` | 不活性セッションタイムアウト未設定による端末放置セッション乗っ取りリスク | `server.servlet.session.timeout: 30m` 明示設定 | 2026-11-27<br>(決定論的ゲート) | **PASS** |
| **Low** | 2026-11-27<br>(Day 2 監査 DEFECT-D2-05) | `CustomAuthenticationEntryPoint.java` / `CustomAccessDeniedHandler.java` | 401/403発生時にAPIクライアントへHTMLリダイレクトが返却される問題 | REST APIリクエスト(JSON)と画面(Redirect)の動的分離ハンドラー実装 | 2026-11-27<br>(決定論的ゲート) | **PASS** |
| **Medium** | 2026-11-27<br>(Day 2 監査 DEFECT-D2-06) | `CustomAuthenticationEntryPoint.java` | 401未認証エラーレスポンスにおける内部例外スタックトレース等の漏洩リスク | エラーメッセージのサニタイズおよび定型JSON返却 | 2026-11-27<br>(決定論的ゲート) | **PASS** |
| **Medium** | 2026-11-27<br>(Day 2 監査 DEFECT-D2-07) | `CustomAccessDeniedHandler.java` | 403認可拒否時における不正アクセス試行の監査証跡欠落 | slf4j `log.warn` によるIP、URI、Staff ID、権限監査ログ出力 | 2026-11-27<br>(決定論的ゲート) | **PASS** |
| **Medium** | 2026-11-27<br>(Day 2 監査 DEFECT-D2-08) | `SecurityConfig.java:44` | 静的リソースに対する無認証アクセス許可パターンの過不足 | `/css/**`, `/js/**`, `/images/**`, `/favicon.ico` に限定厳格化 | 2026-11-27<br>(決定論的ゲート) | **PASS** |
| **High** | 2026-11-27<br>(Day 2 監査 DEFECT-D2-09) | `ShiftApiController.java` | セッション未検証時の Fail-Open 認可およびシフト確定時の店長権限検証欠落 | `userDetails == null` ガードおよび OWNER ロール2重チェック実装 | 2026-11-27<br>(決定論的ゲート) | **PASS** |
| **High** | 2026-11-27<br>(Day 2 監査 F-08) | `SecurityConfig.java` | セッション破棄イベント未検知によるセッション永続ロックアウト脆弱性 | `@Bean HttpSessionEventPublisher` 追加登録による確実な認証初期化 | 2026-11-27<br>(決定論的ゲート) | **PASS** |
| **High** | 2026-11-30<br>(Day 3 監査 DEFECT-D3-01) | `AttendanceService.java:371-379` | ロック獲得前の状態検査によるTOCTOU競合で処理済み申請の再処理リスク | `lockStoreStaffForUpdate` 後の最新状態再取得および給与確定再検証 | 2026-11-30<br>(決定論的ゲート) | **PASS** |
| **High** | 2026-11-30<br>(Day 3 監査 DEFECT-D3-02) | `AttendanceService.java:507-512` | 管理者強制退勤において他店舗の未退勤レコードを強制クローズ可能なIDOR脆弱性 | `findStoreIdByOwnerMemberId` と対象店舗IDの厳格照合および例外スロー | 2026-11-30<br>(決定論的ゲート) | **PASS** |
| **High** | 2026-11-30<br>(Day 3 監査 DEFECT-D3-03) | `AttendanceService.java:525-538` | 退勤忘れ放置勤怠の強制締め時に現在時刻が適用され、数日分の不正残業・深夜割増が計上される問題 | 最大拘束時間（16時間）自動キャッピングおよび16時間超過指定の即時遮断 | 2026-11-30<br>(決定論的ゲート) | **PASS** |
| **High** | 2026-11-30<br>(Day 3 監査 DEFECT-D3-04) | `AttendanceService.java:283-299` | 修正申請時に他スタッフ・他店舗の `attendanceId` を指定して既存勤怠を不正に上書き可能なIDOR脆弱性 | 元データ所有者・所属店舗・勤務基準日の完全一致検証および給与確定チェック | 2026-11-30<br>(決定論的ゲート) | **PASS** |
| **Medium** | 2026-11-30<br>(Day 3 監査 DEFECT-D3-05) | `AttendanceService.java:419-426` | 修正申請承認時に更新対象の勤怠データが確定済み給与に属する場合の二重更新リスク | 更新対象エンティティの `isPayrollConfirmedForDate` および店舗ID再検証 | 2026-11-30<br>(決定論的ゲート) | **PASS** |
| **High** | 2026-11-30<br>(Day 3 監査 DEFECT-D3-06) | `AttendanceService.java:151-155, 518-522` | 確定・支払済み給与期間に対する退勤打刻および管理者強制締め遮断ガードの欠落 | `handleClockOut` および `forceCloseAttendance` への給与確定遮断ガード配備 | 2026-11-30<br>(決定論的ゲート) | **PASS** |
| **High** | 2026-12-01<br>(QA監査 DEFECT-INFRA-01 / DEFECT-INFRA-07) | `call_ai.ps1`, `call_claude.ps1`, `tools/prompts/*.md` | モデル別の出力形式不一致・`max_tokens`不足による出力途切れ・Mode 2領収書未検証リスク | `HERMES-CONTRACT-v2` JSON契約統一、`max_tokens=16384`標準化、Mode 2領収書Fail-Closedゲート実装 | 2026-12-01<br>(決定論的ゲート) | **PASS** |
| **High** | 2026-12-01<br>(QA監査 DEFECT-INFRA-02 / DEFECT-INFRA-04) | `tools/hooks/pre-commit`, `build.gradle`, `verify_sanitization.ps1` | 旧プロジェクト残骸（`VerifySRS.exe`）、`tools/`配下の静的検査漏れ、Git Bash環境での複数`git`配列エラー | `pre-commit`再構築、`verifyZeroKorean`/`verifySanitization`範囲拡張、Git Bash用`@(...)[0].Source`修正（回帰47件通過） | 2026-12-01<br>(決定論的ゲート) | **PASS** |
| **High** | 2026-12-01<br>(設計交差監査 ARCH-01 / 02 / 03) | `qa-profile.json`, `qa_profile_loader.ps1`, `run_funnel_audit.ps1` | 自由引数（`command_args`）許容、Windows Junction/ReparsePoint経由のパス脱出、`.properties`/`.yaml`高リスク漏れ | 自由引数禁止（許可プリセット限定）、`Resolve-SafeRepoPath`によるReparsePoint遮断、拡張子・高リスク判定統一（受入5件通過） | 2026-12-01<br>(受入テスト・Qwen 27B) | **PASS** |
| **High** | 2026-12-01<br>(ローカル27B監査 ADV-001 / 002) | `qa_profile_loader.ps1`, `run_kintai_pipeline.ps1` | `Invoke-DeterministicGatePreset`のタイムアウト未強制、Windows `\`区切りによる`INFRA_QA`正規表現不一致、`models`/`num_ctx`未検証 | `Start-Job`タイムアウトおよび出力500行上限強制、`/`正規化後のドメイン判定、`models`/`num_ctx`必須検証追加 | 2026-12-01<br>(ローカル27B・実機検証) | **PASS** |
| **Medium** | 2026-12-01<br>(運用最適化 DEFECT-INFRA-06) | `run_funnel_audit.ps1`, `run_kintai_pipeline.ps1`, `qa_profile_loader.ps1` | 低リスクファイル単独送信によるレイテンシ増大、キャッシュキーの契約/設定変更未反映、手動`ThinkLevel`指定依存 | Stage 1マニフェスト1対1検証付きバッチ選別、プロフィール/エンジンハッシュ入りキャッシュキー、`Resolve-AutoThinkLevel`導入 | 2026-12-01<br>(スモーク・決定論的ゲート) | **PASS** |
| **High** | 2026-12-02<br>(QAパイプライン交差是正 QA-01~08) | `run_kintai_pipeline.ps1`, `run_local_multi_audit.ps1`, `run_funnel_audit.ps1`, `verify_sanitization.ps1`, `build.gradle`, `call_ai.ps1` | Qwen/Markdown代替経路の非PASS判定漏れ、実行間プロモートリスト共有、Stage 4前キャッシュ確定、`GIT_INDEX_FILE`削除、ID単位完了状態不整合 | 非PASS判定の完全捕捉、実行固有パス分離とArtifact所有権検証、Stage 4後キャッシュ確定、インデックス環境変数保持、ID単位整合性検証、`MaxTokens=32768`化 | 2026-12-02<br>(決定論的ゲート・Qwen 27B) | **PASS** |
| **High** | 2026-12-02<br>(Day 4 Mode 2 交差是正) | `ShiftController.java`, `ShiftService.java`, `ShiftMapper.xml`, `calendar.html`, `MySQLConcurrencyTest.java` | FullCalendar DTO/CSRF不整合、`storeId`未送信403、時刻パース500、日跨ぎ重複漏れ、法定休憩検証欠落、`split(";")` SQL構文失敗 | セッション主導認可・`X-XSRF-TOKEN`送信・`CalendarEventDto`整合、時刻・休憩法定検証、日跨ぎ重複判定、`ScriptUtils`導入、`ShiftServiceTest`拡充 | 2026-12-02<br>(Mode 2 Qwen/Claude/Antigravity) | **PASS** |
| **High** | 2026-12-02<br>(QA統合・CI互換性是正) | `run_kintai_pipeline.ps1`, `call_codex.ps1`, `pre-commit`, `build.gradle`, `.github/workflows/ci.yml` | ラッパー引数転送欠落、`QUALITY_ENGINE_ROOT`未統一、Linux `pwsh` CI実行不可、BOM文字化け、Codex既定モデル不一致 | 全ラッパー引数転送・レガシー引数Fail-Closed、`QUALITY_ENGINE_ROOT`統一、Linux `pwsh`ゲート有効化、BOM除去・`[char]`退避、`gpt-6.2-sol`統一 | 2026-12-02<br>(決定論的ゲート・GitHub Actions) | **PASS** |
| **High** | 2026-12-03<br>(Day 5 Mode 2 交差是正 DEFECT-D5-01 / DEFECT-D5-02) | `ShiftApiController.java`, `ShiftService.java`, `ShiftMapper.xml`, `SecurityConfig.java`, `ShiftServiceTest.java` | 一括確定未実装、夜勤跨ぎ取得漏れ、ロック前参照再利用TOCTOU、バッチ上限・決定論的昇順ロック欠落、`updateShiftReject`件数未検証 | `batchConfirmShifts`・`rejectShift`実装、`DATE_SUB`夜勤跨ぎ対応、`findByIdForUpdate`/`store_id`条件・`MAX_BATCH_CONFIRM_SIZE=100`・却下更新件数検証導入 | 2026-12-03<br>(Mode 2 Qwen/Claude/Antigravity) | **PASS** |
| **High** | 2026-12-07<br>(Day 6 Mode 1 事前・事後交差是正 DEFECT-D6-01 / DEFECT-D6-02) | `PayrollCalculator.java`, `PayrollService.java`, `PayrollCalculatorTest.java`, `PayrollServiceTest.java` | 週40時間超過時間外の未実装、法定休日残業分数の詳細DTO残存、未整列入力・境界週繰越の未定義、必須項目欠損・負数実労働時間の無音除外、`int`加算オーバーフロー懸念 | `distributeWeeklyOvertimeMinutes`（独立`weekStartDay`・境界週繰越・インデックス保持整列）および`calculateMonthlyOver60OvertimeAllowance`実装、休日時間外0固定、欠損・負数時`IllegalStateException`遮断、`Math.addExact`全面適用 | 2026-12-07<br>(Mode 1 Qwen/Claude/Codex) | **PASS** |
| **High** | 2026-12-07<br>(Day 7 Mode 1 事前・事後交差是正 DEFECT-D7-01 / DEFECT-D7-02) | `PayrollService.java`, `PayrollMapper.xml`, `PayrollApiController.java`, `PayrollController.java`, `PayrollCalculator.java`, `list.html` | 一括バッチ昇順ロック欠落・確定済全件ロールバック、修正申請`PENDING`未処理ガード漏れ、`READ_COMMITTED`スナップショット乖離、`pay`エンドポイント・`1L`フォールバック・`holidayAllowance`表示欠落 | `findBatchTargetStaffIds`昇順取得・`CONFIRMED`/`PAID`スキップ(`PayrollBatchResultDto`)、`Isolation.READ_COMMITTED`適用、`attendance_mod_request`未処理ガード追加、`confirmPayroll`更新件数検証、`/pay`追加・`ROLE_OWNER`境界厳格化、`holidayAllowance`・`PAID`UI反映 | 2026-12-07<br>(Mode 1 Qwen/Claude/Codex) | **PASS** |
| **High** | 2026-12-08<br>(Day 8 Mode 1 事前・事後交差是正) | `PayrollExcelExporter.java`, `PayrollApiController.java`, `PayrollService.java`, `PayrollExcelExporterTest.java`, `PayrollApiControllerTest.java`, `qa-profile.json` | 休日手当列・`PAID`状態表示・適用時給・合計`SUM`行・空リスト処理の欠落、数式インジェクション・シート名制約未検証、詳細取得の存在オラクル、`Long`ID精度劣化・32,767文字超過 | 16列`LedgerColumn`化・`PAID`/`CONFIRMED`/`DRAFT`分岐・`SUM`数式評価・空行対応、先頭記号`'`退避＋32,767文字上限制御、`yearMonth`厳格検証・`Content-Disposition`二重化・存在オラクル403統一、`Long`文字列出力・JUnit 5/MockMvc網羅 | 2026-12-08<br>(Mode 1 Qwen35B/Claude/Codex) | **PASS** |
| **High** | 2026-12-08<br>(Day 9 Mode 1 事前・事後交差是正 DEFECT-D9-01 / DEFECT-D9-02) | `AttendanceService.java`, `PayrollService.java`, `AttendanceApiController.java`, `SecurityConfig.java`, `AttendanceMapper.xml`, `PayrollMapper.xml`, `mod-list.html` | 承認後の`DRAFT`給与再計算連動欠落、申請・本人履歴・決裁パスの認可境界未分離、二重承認CAS・自己承認・欠損勤怠ガード不足、休憩省略時の残業分数不整合、`AccessDeniedException`内部ID露出、UI XSS/CSRF未対応 | `afterCommit`＋`REQUIRES_NEW`による境界週含む`DRAFT`給与再計算連動、`SecurityConfig`先勝ち順序＋`@PreAuthorize`＋`/my`セッション固定、CAS先行更新・自己承認遮断・重複`PENDING`検証、`effectiveOvertimeMinutes`補正、ID露出除去、`escapeHtml`＋`X-XSRF-TOKEN`実装・JUnit 5/MockMvc検証 | 2026-12-08<br>(Mode 1 Qwen35B/Claude/Codex) | **PASS** |
| **High** | 2026-12-08<br>(Day 9 後続改善 DEFECT-INFRA-03) | `AttendanceService.java`, `AttendancePayrollAfterCommitIT.java`, `PayrollServiceTest.java`, `call_qwen.ps1`, `test_wrapper_contract_gate.ps1`, `bundle_diff_context.ps1`, `build.gradle` | 2引数コンストラクタ`null`許容、実体`afterCommit`労基法37条再計算結合テスト未整備、`-NoContract`引数転送不整合、`git diff`限定によるService文脈断絶、`finding_queue.json`のGradle検査漏れ | 単一3引数DI強制、`TransactionTemplate`+実体`PayrollService`労基法37条結合検証、`-NoContract`直接呼出＋`test_wrapper_contract_gate.ps1`追加、変更コアService全文補完(`CHANGED_CORE_FULL_CONTEXT`)、`verifyZeroKorean`対象拡張 | 2026-12-08<br>(Qwen/Codex・ローカル検証) | **PASS** |
| **Medium** | 2026-12-08<br>(Day 10 後続改善 DEFECT-INFRA-05) | `tools/scripts/run_kintai_pipeline.ps1`, `tools/prompts/audit_concurrency_lock.md`, `.github/workflows/ci.yml` | 差分欠陥と既存レガシー欠陥の自動分類未実装、CI Actions Node.js 20非推奨警告、並行制御プロンプトのcheck-after-lock基準曖昧さ | `git merge-base`基準の非遮断Advisoryトリアジ(`l4_triage_advisory.json`)実装、`actions/checkout@v5`・`setup-java@v5`更新、check-after-lock一般原則精緻化 | 2026-12-08<br>(決定論的ゲート・L1検証) | **PASS** |

---

## 12. 実測メトリクスおよびローカルAI監査領収書 (Execution Metrics & Audit Receipts Table)

本プロジェクトの開発スプリントにおいて実行された決定論的テストおよび多層AI監査の物理的実測値記録です。

| 回次 | 実行日時 (JST) | 検証フェーズ / 対象 | 監査エンジン / モデル | 所要時間 | 入力トークン | 出力トークン | 生成速度 | 判定結果 (Verdict) | マスター領収書 / 実行ID |
|:---:|:---:|---|---|:---:|:---:|:---:|:---:|:---:|---|
| **01** | 2026-11-27 11:34 | 決定論的品質ゲート | Gradle 9.8.1 / OpenJDK 17 | 30.00s | — | — | — | **PASS** | `BUILD SUCCESSFUL (6 tasks)` |
| **02** | 2026-11-27 11:37 | コア給与計算・排他制御監査 | Local Qwen 27B (RTX 5070 Ti) | 109.08s | 5,500 | 4,917 | 49.6 tps | **PASS** | `(local-archive: 20261127_023519_5419849f)` |
| **03** | 2026-11-27 11:42 | 5層統合 Deterministic Gate | Gradle 9.8.1 / ArchUnit / Zero-Korean | 9.38s | — | — | — | **PASS** | `audit/runs/20261127_114143_kintai_master_d9573654` |
| **04** | 2026-11-27 11:42 | 5層統合 Local Screening | Local Qwen 27B (3大専門プロンプト) | 43.14s | 19,721 | 1,495 | 46.5 tps | **PASS** | `audit/runs/20261127_114143_kintai_master_d9573654` |
| **05** | 2026-11-27 11:43 | 5層統合 Cloud Cross-Audit | OpenAI Codex (`gpt-6.2-astra`) | 46.00s | — | — | — | **PASS** | `audit/runs/20261127_114238_20184_codex` |
| **06** | 2026-11-27 11:43 | 5層統合 Proof Citation Check | Proof-First Citation Verifier | 0.85s | — | — | — | **PASS** | `46 citations verified (0 errors)` |
| **07** | 2026-11-27 11:51 | 技術実証書全域整合性監査 | Local Qwen 27B (RTX 5070 Ti) | 126.75s | 5,192 | 6,124 | 49.5 tps | **PASS** | `(local-archive: 20261127_024924_bd6bb625)` |
| **08** | 2026-11-27 12:20 | Day 2 セキュリティ設定監査 | Local Qwen 27B (RTX 5070 Ti) | 64.26s | 1,809 | 3,223 | 50.9 tps | **PASS** | `(local-archive: 20261127_031921_ef825d9c)` |
| **09** | 2026-11-27 12:26 | Day 2 5層統合パイプライン | 5-Tier Hybrid (Gradle/Qwen/Cross) | 304.30s | 19,722 | 1,681 | 46.5 tps | **PASS** | `audit/runs/20261127_122120_kintai_master_5b9d7476` |
| **10** | 2026-11-27 15:01 | Day 2 3者完全並行Fan-out検証 | Local Qwen 27B (RTX 5070 Ti) | 20.44s | 6,783 | 858 | 49.9 tps | **PASS** | `audit/runs/20261127_150118_kintai_master_01aa0d50` |
| **11** | 2026-11-27 15:06 | Day 2 決定論的ゲート全数通過 | Gradle 9.8.1 / JUnit 5 / 字母拡張 | 23.00s | — | — | — | **PASS** | `BUILD SUCCESSFUL (36 tests)` |
| **12** | 2026-11-30 16:08 | Day 3 打刻・IDOR排他制御監査 1回次 | Local Qwen 27B / Claude Sonnet 5.5 | 45.41s | 8,352 | 864 | 48.4 tps | **FAIL_CLOSED** | `audit/runs/20261130_160814_kintai_master_b5536af3` |
| **13** | 2026-11-30 16:13 | Day 3 修正後 追検証 2回次 | Local Qwen 27B / Claude Sonnet 5.5 | 29.45s | 8,901 | 712 | 48.3 tps | **FAIL_CLOSED** | `audit/runs/20261130_161253_kintai_master_98a2fd60` |
| **14** | 2026-11-30 16:16 | Day 3 全欠陥是正 最終監査 3回次 | Local Qwen 27B (RTX 5070 Ti) | 88.03s | 14,487 | 3,728 | 46.5 tps | **PASS** | `audit/runs/20261130_161621_kintai_master_4bd02963` |
| **15** | 2026-11-30 16:16 | Day 3 決定論的品質ゲート全数通過 | Gradle 9.8.1 / JUnit 5 (59 tests) / Zero-Korean | 31.00s | — | — | — | **PASS** | `BUILD SUCCESSFUL (8 tasks)` |
| **16** | 2026-12-01 13:39 | Day 3 修正後 決定論的ゲート全数通過 | Gradle 9.8.1 / JUnit 5 (77 tests: 76 passed, 1 Docker-skipped) | 29.00s | — | — | — | **PASS** | `BUILD SUCCESSFUL (8 tasks)` |
| **17** | 2026-12-01 13:41 | Day 3 修正E2E バンドル監査 | Local Qwen 27B (RTX 5070 Ti) | 82.17s | 11,792 | 3,024 | 44.9 tps | **PASS** | `(local-archive: 20261201_044031_a6d256d6)` |
| **18** | 2026-12-01 13:42 | Day 3 修正E2E クラウド監査 | OpenAI Codex (`gpt-6.2-sol`) | 18.50s | — | — | — | **PASS** | `(local-archive: 20261201_134148_28280_codex)` |
| **19** | 2026-12-01 15:20 | 性能改善4案 交差レビュー | Local Qwen 27B / Codex (`gpt-6.2-astra`) | 48.24s / 49.56s | 5,571 | 2,086 | 46.4 tps | **PASS** | `(local-archive: perf_review)` |
| **20** | 2026-12-01 15:24 | Stage 1 バッチ選別スモーク (2ファイル) | Local Qwen 27B (`think=off`) | 15.66s | 1,406 | 708 | 47.8 tps | **PASS** | `(local-archive: funnel_batch_smoke)` |
| **21** | 2026-12-01 15:31 | QAエンジン2層設計書 交差レビュー | Local Qwen 27B / Codex (`gpt-6.2-astra`) | 56.08s / 90.32s | 4,011 | 2,512 | 46.8 tps | **WARN / FAIL** | `(local-archive: design_review -> v1.1)` |
| **22** | 2026-12-01 16:06 | Phase 1 コア・プロフィール監査 (Chunk 1) | Local Qwen 27B (`think=low`) | 288.50s | 9,184 | 12,507 | 44.2 tps | **FAIL -> PASS** | `(local-archive: 20261201_070142_c2eb9810)` |
| **23** | 2026-12-01 16:10 | Phase 1 連携差分監査 (Chunk 2) | Local Qwen 27B (`think=low`) | 209.82s | 10,015 | 9,038 | 44.3 tps | **FAIL -> PASS** | `(local-archive: 20261201_070639_ee1a67b8)` |
| **24** | 2026-12-01 16:11 | Phase 1 是正後 決定論的・受入ゲート | Gradle 9.8.1 / QA Profile Gate (5/5) / Sanitization (47/47) | 12.71s | — | — | — | **PASS** | `BUILD SUCCESSFUL (8 tasks)` |
| **25** | 2026-12-02 13:37 | QA是正後 決定論的品質ゲート全数通過 | Gradle 9.8.1 / JUnit 5 / QA Profile (6/6) / Sanitization (49/49) | 45.00s | — | — | — | **PASS** | `BUILD SUCCESSFUL (9 tasks)` |
| **26** | 2026-12-02 13:37 | QA是正後 修正差分スライス監査 | Local Qwen 27B (`think=off`, RTX 5070 Ti) | 25.20s | 9,912 | 798 | 48.5 tps | **PASS (検証完了)** | `(local-archive: 20261202_043651_e6b4ab54)` |
| **27** | 2026-12-02 13:45 | スキーマ契約ゲート追加後 決定論的検証 | Gradle 9.8.1 / JUnit 5 / Schema Contract Gate (10/10) | 78.00s | — | — | — | **PASS** | `BUILD SUCCESSFUL (9 tasks)` |
| **28** | 2026-12-02 13:46 | 再発防止4装置 実装差分スライス監査 | Local Qwen 27B (`think=off`, RTX 5070 Ti) | 35.51s | 14,520 | 1,310 | 47.3 tps | **PASS (P0/P1 0件)** | `(local-archive: 20261202_044620_e8453cc1)` |
| **29** | 2026-12-02 14:10 | Day 4 シフトE2E バンドル事前/事後監査 | Local Qwen 27B (`think=off`, RTX 5070 Ti) | 98.83s | 9,806 | 4,360 | 48.0 tps | **PASS (6件解消)** | `(local-archive: 20261202_050912_2f7fa470)` |
| **30** | 2026-12-02 15:22 | Day 4 Mode 2 統合検証パイプライン | Gradle / Qwen 27B / Claude Sonnet 5.5 / Antigravity | 50.46s / 32.27s | — | — | — | **PASS** | `audit/runs/20261202_152046_kintai_master_ad7c50c2` |
| **31** | 2026-12-02 17:17 | QA統合・Linux CI互換性改修後 決定論的検証 | Gradle 9.8.1 / `verifyPowershellGates` (4/4) / Sanitization (138/138) | 47.00s | — | — | — | **PASS** | `BUILD SUCCESSFUL (commit 56b4453)` |
| **32** | 2026-12-02 17:23 | GitHub Actions リモートCI最終検証 | `CI Quality Gate` / `Engine CI` (Ubuntu `pwsh`) | 2m11s / 2m13s | — | — | — | **PASS** | `Run 46840762535 / 46840688469` |
| **33** | 2026-12-03 14:00 | Day 5 事前敵対的バンドル監査 | Local Qwen 27B (`think=off`, RTX 5070 Ti) | 210.85s | 7,288 | 8,392 | 40.7 tps | **PASS (事前3件解消)** | `(local-archive: day5_pre_audit_bundle)` |
| **34** | 2026-12-03 14:20 | Day 5 決定論的品質ゲート全数通過 | Gradle 9.8.1 / JUnit 5 / Sanitization (138/138) | 71.00s | — | — | — | **PASS** | `BUILD SUCCESSFUL (9 tasks)` |
| **35** | 2026-12-03 14:22 | Day 5 Mode 2 ローカル検証 | Gradle / Qwen 27B | — | — | — | — | **PASS (L1_LOCAL_ONLY)** | `audit/runs/20261203_052225_5260_7d49f093` |
| **36** | 2026-12-07 14:56 | Day 6 事前設計 多層レビュー | Local Qwen 27B / Claude 5.5 / Codex (`gpt-6.2-astra`) | 66.26s / 58.1s | 9,563 | 2,846 | 49.1 tps | **設計是正反映** | `audit/runs/20261207_145452_9328_codex_gpt-6.2-astra` |
| **37** | 2026-12-07 15:09 | Day 6 事後差分 多層交差監査 | Local Qwen 27B / Claude 5.5 / Codex (`gpt-6.2-astra`) | 190.69s / 29.5s | 11,941 | 8,763 | 47.5 tps | **P1 2件検出→是正** | `audit/runs/20261207_150551_17100_codex_gpt-6.2-astra` |
| **38** | 2026-12-07 15:11 | Day 6 是正後 L1収束監査・決定論的検証 | Local Qwen 27B (`think=off`) / Gradle 9.8.1 | 117.52s | 7,069 | 5,599 | 49.2 tps | **PASS (Day6領域 0件)** | `(local-archive: 20261207_060955_6713418c)` |
| **39** | 2026-12-07 15:39 | Day 7 事前設計 多層レビュー | Local Qwen 27B / Claude 5.5 / Codex (`gpt-6.2-sol`) | 82.14s / 35.9s | 2,610 | 4,099 | 50.8 tps | **設計是正反映** | `audit/runs/20261207_153627_20184_codex_gpt-6.2-sol` |
| **40** | 2026-12-07 15:46 | Day 7 事後差分 多層交差監査 | Local Qwen 27B / Claude 5.5 / Codex (`gpt-6.2-sol`) | 139.71s / 34.4s | 10,950 | 6,445 | 48.2 tps | **P1/P2 検出→是正** | `audit/runs/20261207_154403_30316_codex_gpt-6.2-sol` |
| **41** | 2026-12-07 15:48 | Day 7 是正後 L1収束監査・決定論的検証 | Local Qwen 27B (`think=off`) / Gradle 9.8.1 | 84.89s | 12,187 | 3,780 | 48.3 tps | **PASS (L0 10 tasks)** | `(local-archive: 20261207_064722_2ce7895c)` |
| **42** | 2026-12-08 10:35 | Day 8 事前設計 多層レビュー | Local Qwen 35B / Claude 5.5 / Codex (`gpt-6.2-astra`) | 47.3s / 61.6s | 5,055 | 3,521 | 78.8 tps | **設計是正反映** | `audit/runs/20261208_103503_18404_qwen_qwen4-35b-96k_latest` |
| **43** | 2026-12-08 10:42 | Day 8 事後差分 多層交差監査 | Claude 5.5 / Codex (`gpt-6.2-astra`) | 31.2s / 47.0s | — | — | — | **P1/P2 検出→是正** | `audit/runs/20261208_104211_19400_codex_gpt-6.2-astra` |
| **44** | 2026-12-08 10:45 | Day 8 是正後 L0+L1収束検証 | Local Qwen 35B (`think=off`) / Gradle 9.8.1 | 81.0s (L0) | — | — | — | **PASS (L0 10 tasks, L1 0件)** | `audit/runs/20261208_014327_8084_5b4d66ae` |
| **45** | 2026-12-08 11:14 | Day 9 事前設計 多層レビュー | Local Qwen 35B / Claude 5.5 / Codex (`gpt-6.2-astra`) | 27.38s / 35.7s | 1,810 | 2,171 | 82.2 tps | **設計是正反映** | `audit/runs/20261208_111428_10216_qwen_qwen4-35b-96k_latest` |
| **46** | 2026-12-08 11:17 | Day 9 事後差分 L2多層交差監査 | 5-Tier Hybrid (Qwen 35B / Claude 5.5 / Codex) | 148.0s | — | — | — | **P1/Medium 5件検出→是正** | `audit/runs/20261208_021508_11248_fc7d7f07` |
| **47** | 2026-12-08 11:20 | Day 9 是正後 L0+L1収束検証 | Local Qwen 35B (`think=off`) / Gradle 9.8.1 | 6.21s (L1) / 50.0s (L0) | 14,303 | 22 | 75.7 tps | **PASS (L0 10 tasks, L1 0件)** | `audit/runs/20261208_112036_12152_qwen_qwen4-35b-96k_latest` |
| **48** | 2026-12-08 11:42 | Day 9 後続改善・統合検証 (L0+ローカルQwen) | Local Qwen 35B (`think=off`) / Gradle 9.8.1 | 4.78s (L1) / 76.0s (L0) | 10,800 | 22 | 77.8 tps | **PASS (L0 10 tasks, L1 0件)** | `audit/runs/20261208_114241_20504_qwen_qwen4-35b-96k_latest` |
| **49** | 2026-12-08 11:58 | Day 10 決定論的ゲート・デモパッケージ検証 | Gradle 9.8.1 (`check` / `bootJar`) | 54.0s / 8.0s | — | — | — | **PASS (L0 10 tasks)** | `BUILD SUCCESSFUL` |
| **50** | 2026-12-08 11:58 | Day 10 LAB ベンチマーク実測 (8件) | Local Qwen 35B (`qwen4-35b-96k:latest`, `think=off`) | 29.92s (Avg 3.74s) | 13,470 | 799 | — | **Recall 100% / FP 25%** | `audit/runs/20261208_115809_lab_benchmark` |
| **51** | 2026-12-08 12:03 | Day 10 全域 L2 1-Shot 交差検証 | 5-Tier Hybrid (Qwen 35B / Claude 5.5 / Codex) | 292.0s | — | — | — | **PASS (P0/P1 0件, Advisory 0件)** | `audit/runs/20261208_025855_6012_f9d98257` |

### LAB (Local Auditor Benchmark) 実測結果 (Day 10)

固定8件のマイクロフィクスチャ（既知欠陥4件＋クリーン4件）に対するローカルモデル（`qwen4-35b-96k:latest`, `think=off`）の定量計測結果は以下の通りである。

| 指標 | 実測値 | 内訳・備考 |
|---|---:|---|
| **検出率 (Recall)** | **100%** | `TP=4`, `FN=0`（IDOR / 労基法37条 / TOCTOUロック順序 / MyBatis SQLi 全件検出） |
| **誤検出率 (FP Rate)** | **25%** | `FP=1` (`LAB-06`), `TN=3` |
| **所要時間** | **29.92s** | 平均 `3.74s / 件` |
| **入出力トークン** | **13,470 / 799** | 入力合計 `13,470`, 出力合計 `799` |

### Day 11 JUnit 5 回帰テストと LAB 実測結果

`src/test/java/` に追加した15クラスの検証範囲を示す。パッケージ名は共通の接頭辞 `com.example.kintai.` を省略した。追加クラスはすべてコンパイルされ、JUnit 5 を含む決定論的ビルドを通過した。監査履歴、日韓文書の整合性、MyBatis SQL の安全性、PowerShell ゲート、サニタイズおよび Zero-Korean の各検証も通過した。

| 対象 | 追加テスト（パッケージ・クラス） | 主な検証項目 |
|---|---|---|
| 認証・画面遷移 | `config.SpaCsrfTest`、`global.security.LoginIdentityTest`、`domain.home.NavigationTest` | CSRF トークンのヘッダー優先とフォーム処理、無効アカウント、権限・所属店舗に応じた画面遷移 |
| 会員 | `domain.member.MemberEndpointsTest`、`domain.member.mapper.MemberLookupSqlTest` | 一覧・詳細でのパスワード除外、該当会員がいない場合の応答、検索条件のバインドと在籍条件 |
| 勤怠 | `domain.attendance.mapper.ModificationListSqlTest`、`domain.attendance.service.ModificationDecisionTest`、`domain.attendance.util.AttendanceIntervalTest` | 状態絞り込み時の店舗条件、決裁理由の境界値、条件付き更新失敗時の副作用防止、深夜帯と休憩の重複 |
| 給与 | `domain.payroll.controller.PayrollOwnerOperationsTest`、`domain.payroll.service.PayrollPaymentRaceTest`、`domain.payroll.util.PayrollBoundaryTest` | 店舗別の確定・支払権限、ロック待機中の削除・所属変更・二重支払、締め期間の両端、割増単価と金額のオーバーフロー |
| シフト | `domain.shift.controller.ShiftCalendarAccessTest`、`domain.shift.service.ShiftBoundaryTest` | 店舗別のカレンダー参照、日をまたぐ勤務の休憩閾値、ロック後の所属変更時の却下防止 |
| 共通処理 | `global.common.TimeUtilsTest`、`global.exception.GlobalExceptionHandlerTest` | 24時間を超える時間表示、年をまたぐ終了日、例外応答での内部情報の非開示と HTTP ステータスの保持 |

`qa-profile.json` に `"qwen_model": "qwen4-35b-96k:latest"` と `"num_ctx": 131072` を設定した。`tools/scripts/qa_profile_loader.ps1` の `Resolve-QwenModelName` が実行時にモデル名を解決する。両測定では `qwen4-unbound-128k:latest` を使用した。`think=low` の結果は、AutoCtx の処理を単一パイプラインに統合し、NumPredict の下限を修正した後の実測値である。

| 設定 | TP | FN | FP | TN | 検出率 (Recall) | 誤検出率 (FP Rate) | 合計時間 | 平均時間 / 件 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `think=off` | 4 | 0 | 2 | 2 | 100% | 50% | 39.54s | 4.94s |
| `think=low` | 4 | 0 | 0 | 4 | 100% | 0% | 150.97s | 18.87s |

固定8件（`LAB-01`～`LAB-08`）のうち、既知欠陥4件は両設定で全件検出した。正常4件のうち、`think=off` で誤検出したのは休日割増の `LAB-04` とロック順序の `LAB-06` である。`think=low` では両件とも正常と判定した。測定記録はローカル検証ログ（`audit/runs/20261210_140724_lab_benchmark/lab_summary.json` および `audit/runs/20261210_142234_lab_benchmark/lab_summary.json`、`.gitignore` 対象）に収録した。

### Day 5 指摘キューの実行履歴

`audit/finding_queue.json` の Day 5 の `source_run_id` は6件（指摘14件）。実行時の判定は個別の `audit/runs/<run_id>/receipt.json` に基づく。表35の L1 PASS と、最も新しいキュー起点実行（14:42 JST）の L1 FAIL を記録する。

| Run ID | Stage | Verdict | Queue items |
|---|---|---|---:|
| `20261203_050418_12660_55eeff3d` | L4_QUEUE_LOCKED | FAIL | 3 |
| `20261203_050921_2568_38fb3afb` | L4_QUEUE_LOCKED | FAIL | 2 |
| `20261203_051208_19240_13cf6f5e` | L4_QUEUE_LOCKED | FAIL | 3 |
| `20261203_051706_2984_802040cf` | L4_QUEUE_LOCKED | FAIL | 2 |
| `20261203_052026_27180_36aa24b8` | L4_QUEUE_LOCKED | FAIL | 3 |
| `20261203_054231_29256_12bc8a38` | L1_LOCAL_ONLY | FAIL | 1 |
| `20261208_021508_11248_fc7d7f07` | L4_QUEUE_LOCKED | FAIL | 5 |
| `20261208_023117_23252_fc7360f8` | L1_LOCAL_ONLY | FAIL | 1 |
| `20261208_023348_26548_4ee160a6` | L1_LOCAL_ONLY | FAIL | 2 |
| `20261208_023726_26720_f73d4c20` | L1_LOCAL_ONLY | FAIL | 3 |

---

