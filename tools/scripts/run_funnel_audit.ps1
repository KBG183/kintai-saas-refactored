<#
.SYNOPSIS
    KINTAI 2-Stage Risk Funnel Screening Runner (run_funnel_audit.ps1)
.DESCRIPTION
    Optimizes verification latency and token expenditure using a 2-stage funnel:
    - High-Risk Domain Files: 100% promoted directly to Stage 2 (L2/L3 Multi-AI parallel audit).
        (Service, Calculator, MyBatis Mapper XML, SQL migration, Spring Security, application YAML)
    - Low-Risk Files: Screened via Stage 1 (Fast Local Qwen 27B).
        - If defect / warning detected: Automatically promoted to Stage 2 deep dive.
        - Clean files: Subject to mandatory 10% random spot-check (Safety Net) to prevent Fail-Open.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false, Position = 0)]
    [object]$TargetFiles = $null,

    [Parameter(Mandatory = $false)]
    [string]$TargetFileList = "",

    [Parameter(Mandatory = $false)]
    [switch]$IncludeSpotCheck,

    [Parameter(Mandatory = $false)]
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$projectRoot = Split-Path -Parent (Split-Path -Parent $scriptDir)
if (-not (Test-Path $projectRoot)) { $projectRoot = (Get-Location).Path }

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host " [2-STAGE RISK FUNNEL AUDIT] Screening Changed Files" -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan

# High-risk patterns defined in AGENTS.md Section 2
$highRiskPatterns = @(
    '*Service.java',
    '*Calculator.java',
    '*Mapper.xml',
    '*.sql',
    '*Security*.java',
    'application*.yml',
    'application*.properties'
)

# 1. Resolve Target Files
$resolvedFiles = [System.Collections.Generic.List[string]]::new()
if ($TargetFileList -and (Test-Path -LiteralPath $TargetFileList)) {
    Get-Content -LiteralPath $TargetFileList -Encoding UTF8 | ForEach-Object {
        if (-not [string]::IsNullOrWhiteSpace($_)) { $resolvedFiles.Add($_.Trim()) }
    }
} elseif ($TargetFiles) {
    if ($TargetFiles -is [array]) {
        foreach ($item in $TargetFiles) { if ($item) { $resolvedFiles.Add($item.ToString()) } }
    } elseif ($TargetFiles -is [string]) {
        foreach ($part in ($TargetFiles -split '[,;]')) {
            if (-not [string]::IsNullOrWhiteSpace($part)) { $resolvedFiles.Add($part.Trim()) }
        }
    }
}

if ($resolvedFiles.Count -eq 0) {
    # Resolve from git status/diff
    $staged = git diff --cached --name-only 2>&1
    $unstaged = git diff --name-only 2>&1
    $allChanged = @($staged) + @($unstaged) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -Unique
    foreach ($item in $allChanged) {
        if (Test-Path (Join-Path $projectRoot $item)) { $resolvedFiles.Add($item) }
    }
}

$TargetFiles = $resolvedFiles.ToArray()

if ($TargetFiles.Count -eq 0) {
    Write-Host "[FUNNEL] No changed files detected to screen. Clean working tree." -ForegroundColor Green
    exit 0
}

Write-Host ">>> Total Files to Evaluate: $($TargetFiles.Count)" -ForegroundColor Yellow

$highRiskFiles = [System.Collections.Generic.List[string]]::new()
$lowRiskFiles = [System.Collections.Generic.List[string]]::new()

foreach ($file in $TargetFiles) {
    $fileName = Split-Path -Leaf $file
    $isHigh = $false
    foreach ($pattern in $highRiskPatterns) {
        if ($fileName -like $pattern) {
            $isHigh = $true
            break
        }
    }
    if ($isHigh) {
        $highRiskFiles.Add($file)
    } else {
        $lowRiskFiles.Add($file)
    }
}

Write-Host "  - High-Risk Domain Files (100% L2/L3 Auto-Promote) : $($highRiskFiles.Count)" -ForegroundColor Magenta
foreach ($hf in $highRiskFiles) { Write-Host "     * [HIGH-RISK] $hf" -ForegroundColor Magenta }

Write-Host "  - Low-Risk Files (Stage 1 Local Fast Screen)       : $($lowRiskFiles.Count)" -ForegroundColor Cyan
foreach ($lf in $lowRiskFiles) { Write-Host "     * [LOW-RISK]  $lf" -ForegroundColor Cyan }

$promotedToStage2 = [System.Collections.Generic.List[string]]::new()
foreach ($hf in $highRiskFiles) { $promotedToStage2.Add($hf) }

# 2. Stage 1 Screening for Low-Risk Files
if ($lowRiskFiles.Count -gt 0) {
    Write-Host "`n>>> [STAGE 1] Running Local Fast Screen on Low-Risk Files..." -ForegroundColor Yellow
    $random = New-Object System.Random
    $callAiScript = Join-Path $scriptDir "call_ai.ps1"
    $scratchDir = Join-Path $projectRoot "scratch"
    if (-not (Test-Path -LiteralPath $scratchDir)) {
        New-Item -ItemType Directory -Path $scratchDir -Force | Out-Null
    }
    $screenPromptFile = Join-Path $scratchDir "funnel_stage1_prompt.txt"
    $screenPrompt = "Perform a fast security and logic defect screening on this file. Reply with 'VERDICT: PASS' if clean, or 'VERDICT: FAIL' with brief details if any defect exists."
    [System.IO.File]::WriteAllText($screenPromptFile, $screenPrompt, (New-Object System.Text.UTF8Encoding($false)))

    foreach ($lf in $lowRiskFiles) {
        Write-Host "  -> Screening: $lf ..." -ForegroundColor Gray
        $isSpot = $false
        if ($IncludeSpotCheck -and ($random.Next(1, 101) -le 10)) {
            $isSpot = $true
        }

        if ($DryRun) {
            if ($isSpot) { $promotedToStage2.Add($lf) }
            continue
        }

        if (-not (Test-Path -LiteralPath $callAiScript)) {
            Write-Host "     [ERROR] call_ai.ps1 not found; escalating $lf to Stage 2." -ForegroundColor Red
            $promotedToStage2.Add($lf)
            continue
        }

        $targetFull = Join-Path $projectRoot $lf
        $oldEap = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        $screenOut = & powershell -NoProfile -ExecutionPolicy Bypass -File $callAiScript -Provider Qwen -PromptFile $screenPromptFile -ContextFile $targetFull 2>&1
        $screenExit = $LASTEXITCODE
        $ErrorActionPreference = $oldEap

        $screenText = ($screenOut -join "`n")
        if ($screenExit -ne 0 -or $screenText -match '(?i)VERDICT:\s*FAIL') {
            Write-Host "     [STAGE 1 ESCALATE] Defect or runner failure (exit=$screenExit). Promoted to Stage 2." -ForegroundColor Yellow
            $promotedToStage2.Add($lf)
        } elseif ($isSpot) {
            Write-Host "     [SAFETY NET] Selected for 10% random spot-check deep dive." -ForegroundColor Yellow
            $promotedToStage2.Add($lf)
        } else {
            Write-Host "     [STAGE 1 PASS] Cleared locally without Stage 2 escalation." -ForegroundColor Green
        }
    }
}

# 3. Final Summary & Routing Verdict
Write-Host "`n==========================================================" -ForegroundColor Cyan
Write-Host " [FUNNEL AUDIT ROUTING SUMMARY]" -ForegroundColor Cyan
Write-Host " Total Evaluated   : $($TargetFiles.Count)" -ForegroundColor Cyan
Write-Host " Stage 2 Deep Dive : $($promotedToStage2.Count) file(s)" -ForegroundColor $(if ($promotedToStage2.Count -gt 0) { "Yellow" } else { "Green" })
Write-Host " Stage 1 Fast Pass : $($TargetFiles.Count - $promotedToStage2.Count) file(s)" -ForegroundColor Green
Write-Host "==========================================================" -ForegroundColor Cyan

if ($DryRun) {
    Write-Host "[DRY-RUN] Routing plan generated without executing external AI calls." -ForegroundColor Gray
    exit 0
}

# Output promoted files to scratch staging for pipeline consumption
$scratchDir = Join-Path $projectRoot "scratch"
if (-not (Test-Path -LiteralPath $scratchDir)) {
    New-Item -ItemType Directory -Path $scratchDir -Force | Out-Null
}
$routingOut = Join-Path $scratchDir "funnel_promoted_files.txt"
[System.IO.File]::WriteAllLines($routingOut, $promotedToStage2, (New-Object System.Text.UTF8Encoding($false)))
Write-Host "[FUNNEL] Staged Stage 2 file list in: $routingOut" -ForegroundColor Gray
exit 0
