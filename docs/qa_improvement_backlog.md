# KINTAI Hybrid QA Pipeline - Improvement Backlog

Tracked non-blocking enhancements identified during QA v2.1 local-auditor (`qwen27b:latest` / `IQ3_M`) evaluation.
*(Note: Stored here rather than `scratch/pending_findings.json` because `manage_finding_queue.ps1 -Action Verify` is a fail-closed Stage 1.5 gate reserved for active P0/P1 defects.)*

## 1. Reduce Cross-Slice False Positives (Chunking & Self-Skeptic Context)
- **Observation**: 3 of 5 surviving Stage 2 `INFRA_QA` false positives (`INFRA_QA_1`, `INFRA_QA_5`, `INFRA_QA_7`) occurred because 450-line slices hid downstream guards (`verify_sanitization.ps1`, `run_funnel_audit.ps1` post-L280, `call_ai.ps1` timeout tree-kill).
- **Planned Action**:
  - Split PowerShell/Java files at function/block boundaries instead of fixed 450-line cuts where feasible.
  - Allow Stage 2 Self-Skeptic (`run_kintai_pipeline.ps1`) to pull 1-hop referenced helper/callee snippets when verifying cross-function or cross-file claims.

## 2. Expand Domain Exception Rules in `audit_infra_qa.md` & Self-Skeptic
- **Observation**: Local 27B flagged intentional patterns (`\x33` hex-escaped sanitization regex in `verify_sanitization.ps1:L41`, intentional `} catch {}` JSON-to-regex fallback in `call_ai.ps1:L422`).
- **Planned Action**:
  - Add explicit allowlist examples in `tools/prompts/audit_infra_qa.md` and the Self-Skeptic prompt for:
    1. Hex/Unicode-escaped regex literals inside sanitization scanners.
    2. Intentional `try { JSON } catch {}` blocks that immediately fall back to structured regex parsing and fail closed if neither matches.
