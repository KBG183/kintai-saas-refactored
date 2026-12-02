<#
.SYNOPSIS
    Offline regression tests for Shared Quality Engine schema contract, replay isolation, and prompt size cap.
#>
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$engineDir = if (-not [string]::IsNullOrWhiteSpace($env:QUALITY_ENGINE_ROOT)) {
    $env:QUALITY_ENGINE_ROOT
} else {
    Join-Path $env:USERPROFILE '.gemini\quality-engine'
}
$validatorPath = Join-Path $engineDir "schema_validator.ps1"
$callAiPath = Join-Path $PSScriptRoot "call_ai.ps1"
$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)

if (-not (Test-Path -LiteralPath $validatorPath)) {
    throw "SCHEMA_VALIDATOR_MISSING: $validatorPath"
}
. $validatorPath

$passed = 0

function Assert-True {
    param([bool]$Condition, [string]$Message)
    if (-not $Condition) {
        throw "ASSERTION_FAILED: $Message"
    }
    $script:passed++
}

# 1. Legacy schema {file, line, rule} PASS
$legacyPass = @'
{
  "verdict": "PASS",
  "findings": [
    {
      "file": "src/main/java/Demo.java",
      "line": 12,
      "rule": "IDOR_CHECK",
      "severity": "INFO",
      "verdict": "PASS",
      "evidence": "Verified userId check"
    }
  ]
}
'@
$r1 = Test-AuditOutputSchema -OutputText $legacyPass -RequireJson $true
Assert-True ($r1.StructuredVerdictFound -eq $true -and $r1.DetectedVerdict -eq 'PASS' -and $r1.SchemaErrors.Count -eq 0) "Legacy schema PASS"

# 2. Hermes v2 schema {file_line, role | finding_id} PASS
$hermesPass = @'
```json
{
  "verdict": "PASS",
  "findings": [
    {
      "file_line": "build.gradle:314",
      "role": "QA_GATE",
      "severity": "P2",
      "verdict": "PASS",
      "evidence": "Gate verified"
    },
    {
      "file_line": "call_ai.ps1:464",
      "finding_id": "QA-01",
      "severity": "INFO",
      "verdict": "RESOLVED",
      "evidence": "Schema accepted"
    }
  ]
}
```
'@
$r2 = Test-AuditOutputSchema -OutputText $hermesPass -RequireJson $true
Assert-True ($r2.StructuredVerdictFound -eq $true -and $r2.DetectedVerdict -eq 'PASS' -and $r2.ExtractedFindings.Count -eq 2) "Hermes v2 schema PASS"

# 3. P1 finding forces FAIL override even if verdict says PASS
$highSevJson = @'
{
  "verdict": "PASS",
  "findings": [
    {
      "file_line": "Service.java:42",
      "finding_id": "SEC-01",
      "severity": "P1",
      "verdict": "FAIL",
      "evidence": "Missing lock"
    }
  ]
}
'@
$r3 = Test-AuditOutputSchema -OutputText $highSevJson -RequireJson $true
Assert-True ($r3.HighSeverityCount -eq 1 -and $r3.DetectedVerdict -eq 'FAIL') "P1 finding forces FAIL"

# 4. Missing required fields fails schema
$badSchema = @'
{
  "verdict": "PASS",
  "findings": [
    {
      "severity": "INFO",
      "evidence": "Missing file and rule"
    }
  ]
}
'@
$r4 = Test-AuditOutputSchema -OutputText $badSchema -RequireJson $true
Assert-True ($r4.StructuredVerdictFound -eq $false -and $r4.SchemaErrors.Count -ge 2) "Missing required fields fails"

# 5. Malformed JSON fails schema
$r5 = Test-AuditOutputSchema -OutputText "{ not valid json" -RequireJson $true
Assert-True ($r5.StructuredVerdictFound -eq $false -and $r5.SchemaErrors.Count -ge 1) "Malformed JSON fails"

# 6. Offline -ReplayFromFile does NOT write to audit/runs and respects exit code 0
$tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("schema_gate_" + [guid]::NewGuid().ToString("N").Substring(0, 8))
[void][System.IO.Directory]::CreateDirectory($tmpDir)
try {
    $fixturePath = Join-Path $tmpDir "replay_pass.txt"
    $outJsonPath = Join-Path $tmpDir "structured.json"
    [System.IO.File]::WriteAllText($fixturePath, $hermesPass, [System.Text.Encoding]::UTF8)

    $auditRunsDir = Join-Path $repoRoot "audit\runs"
    $beforeAuditDirs = @()
    if (Test-Path -LiteralPath $auditRunsDir) {
        $beforeAuditDirs = @(Get-ChildItem -LiteralPath $auditRunsDir -Directory | Select-Object -ExpandProperty FullName)
    }

    & powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $callAiPath -Provider Codex -ReplayFromFile $fixturePath -StructuredOutputPath $outJsonPath -ProjectRoot $repoRoot -Quiet
    $replayExit = $LASTEXITCODE
    Assert-True ($replayExit -eq 0) "ReplayFromFile PASS fixture exits 0"
    Assert-True (Test-Path -LiteralPath $outJsonPath) "ReplayFromFile writes structured output"
    $parsedOut = [System.IO.File]::ReadAllText($outJsonPath, [System.Text.Encoding]::UTF8) | ConvertFrom-Json
    Assert-True ($parsedOut.replay_mode -eq $true) "ReplayFromFile sets replay_mode=true"

    $afterAuditDirs = @()
    if (Test-Path -LiteralPath $auditRunsDir) {
        $afterAuditDirs = @(Get-ChildItem -LiteralPath $auditRunsDir -Directory | Select-Object -ExpandProperty FullName)
    }
    $newAuditDirs = @($afterAuditDirs | Where-Object { $beforeAuditDirs -notcontains $_ })
    Assert-True ($newAuditDirs.Count -eq 0) "ReplayFromFile never writes to audit/runs"

    # 7. MaxPromptChars blocks oversized prompt before provider call
    $errOut = & powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $callAiPath -Provider Codex -Prompt "12345678901234567890" -MaxPromptChars 10 -ProjectRoot $repoRoot 2>&1
    $capExit = $LASTEXITCODE
    Assert-True ($capExit -ne 0 -and (($errOut -join "`n") -match 'PROMPT_SIZE_LIMIT_EXCEEDED')) "MaxPromptChars blocks oversized prompt"

    # 8. Dynamic wrapper forwarding + shared engine budget guard
    $budgetDir = Join-Path $tmpDir "scratch\runs"
    [void][System.IO.Directory]::CreateDirectory($budgetDir)
    $budgetFile = Join-Path $budgetDir "cloud_budget_wrapper_test.count"
    [System.IO.File]::WriteAllText($budgetFile, "1", [System.Text.Encoding]::UTF8)

    $budgetOut = & powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $callAiPath -Provider Codex -Prompt "hello" -ProjectRoot $tmpDir -MaxCloudCallsPerSession 1 -BudgetSessionId "wrapper_test" 2>&1
    $budgetExit = $LASTEXITCODE
    Assert-True ($budgetExit -ne 0 -and (($budgetOut -join "`n") -match 'CLOUD_SESSION_BUDGET_EXCEEDED')) "Wrapper forwards MaxCloudCallsPerSession and blocks exceeded budget"
} finally {
    if (Test-Path -LiteralPath $tmpDir) {
        Remove-Item -LiteralPath $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}

Write-Host "test_schema_contract_gate PASS ($passed/11 assertions)" -ForegroundColor Green
exit 0
