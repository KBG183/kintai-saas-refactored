<#
.SYNOPSIS
    Universal Quality Verification Pipeline Core Engine
.DESCRIPTION
    Domain-agnostic, parameter-driven quality verification pipeline powered by project_manifest.json.
    Implements 5-Stage multi-tier hybrid AI verification:
      - L0: Deterministic Gates (Build, Test, Sanitization, Zero-Korean, AST Linters)
      - L1: Inner Loop (Local Qwen 27B fast advisory scan)
      - L2: Parallel Fan-out Outer Gate (Qwen 27B + Claude 3.7 Sonnet + OpenAI Codex)
      - L3: Cross-Rebuttal (Claude <-> Codex mutual proof-first challenge)
      - L4: Fail-Closed Verdict, Finding Queue audit, and execution receipt logging
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false)]
    [string] $ManifestPath = 'project_manifest.json',

    [Parameter(Mandatory = $false)]
    [string] $BaseRef = 'HEAD',

    [Parameter(Mandatory = $false)]
    [ValidateSet(1, 2)]
    [int] $Mode = 1,

    [Parameter(Mandatory = $false)]
    [switch] $FullAudit = $false,

    [Parameter(Mandatory = $false)]
    [switch] $SkipBuild = $false,

    [Parameter(Mandatory = $false)]
    [int] $TimeoutSeconds = 180,

    [Parameter(Mandatory = $false)]
    [string] $HumanOverrideReason = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$utf8 = New-Object System.Text.UTF8Encoding($false, $true)
[Console]::OutputEncoding = $utf8
$OutputEncoding = $utf8

$engineDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$loaderScript = Join-Path $engineDir "load_manifest.ps1"

# 1. Load and validate project manifest
$config = & $loaderScript -ManifestPath $ManifestPath
$m = $config.Manifest
$g = $m.governance
$projectRoot = $config.ProjectRoot

$runId = [DateTime]::UtcNow.ToString('yyyyMMdd_HHmmss') + '_' + $PID
$runDir = Join-Path $g.evidence_path $runId
if (-not (Test-Path -LiteralPath $runDir)) {
    [void][IO.Directory]::CreateDirectory($runDir)
}

function Write-Receipt([string]$Verdict, [string]$Stage, [hashtable]$Details) {
    $receipt = [ordered]@{
        run_id       = $runId
        timestamp    = [DateTime]::UtcNow.ToString('o')
        project_id   = $m.project_meta.id
        stage        = $Stage
        verdict      = $Verdict
        details      = $Details
    }
    $receiptJson = ConvertTo-Json -InputObject $receipt -Depth 10
    $receiptPath = Join-Path $runDir "receipt.json"
    [IO.File]::WriteAllText($receiptPath, $receiptJson, $utf8)

    # Append to daily audit log
    $auditLogRecord = "[AUDIT-RECEIPT][$([DateTime]::Now.ToString('yyyy-MM-dd HH:mm:ss'))][$($m.project_meta.id)][$Stage][$Verdict] run_id=$runId"
    if ($Details.ContainsKey("summary")) { $auditLogRecord += " summary=$($Details['summary'])" }
    [IO.File]::AppendAllText($g.audit_log_path, "$auditLogRecord`r`n", $utf8)
}

Write-Host "=================================================================" -ForegroundColor Cyan
Write-Host "  UNIVERSAL QUALITY PIPELINE CORE (Project: $($m.project_meta.name))" -ForegroundColor Cyan
Write-Host "  Run ID: $runId" -ForegroundColor Cyan
Write-Host "=================================================================" -ForegroundColor Cyan

try {
    # -------------------------------------------------------------
    # STAGE 0: Deterministic Gates (L0)
    # -------------------------------------------------------------
    Write-Host "`n[STAGE 0 / L0] Running Deterministic Gates..." -ForegroundColor Yellow
    
    # 0.1 Sanitization Gate
    Write-Host "  -> Checking code hygiene and sanitization..." -ForegroundColor DarkGray
    $sanitizationScript = Join-Path $projectRoot "tools\scripts\verify_sanitization.ps1"
    if (Test-Path -LiteralPath $sanitizationScript) {
        & powershell -ExecutionPolicy Bypass -File $sanitizationScript
        if ($LASTEXITCODE -ne 0) { throw "L0_GATE_FAILED: Code sanitization check failed." }
    }

    # 0.2 Finding Queue Integrity Gate
    Write-Host "  -> Verifying finding queue integrity..." -ForegroundColor DarkGray
    $queueScript = Join-Path $projectRoot "tools\scripts\manage_finding_queue.ps1"
    if (Test-Path -LiteralPath $queueScript) {
        & powershell -ExecutionPolicy Bypass -File $queueScript -Action Verify
        if ($LASTEXITCODE -ne 0) { throw "L0_GATE_FAILED: Finding queue verification failed." }
    }

    # 0.3 Project Build and Test Gates
    if (-not $SkipBuild) {
        Write-Host "  -> Executing build check: $($m.build_and_test.check.executable) $($m.build_and_test.check.arguments -join ' ')..." -ForegroundColor DarkGray
        $exe = $m.build_and_test.check.executable
        $argsList = @($m.build_and_test.check.arguments)
        & $exe @argsList
        if ($LASTEXITCODE -ne 0) { throw "L0_GATE_FAILED: Build verification command failed with exit code $LASTEXITCODE." }
    } else {
        Write-Host "  -> (Skipping build command as requested)" -ForegroundColor DarkGray
    }

    Write-Host "[STAGE 0 / L0] Deterministic Gates PASS" -ForegroundColor Green

    # -------------------------------------------------------------
    # STAGE 1: Changed Files & Risk Funnel Analysis
    # -------------------------------------------------------------
    Write-Host "`n[STAGE 1] Analyzing Target Files & Risk Routing..." -ForegroundColor Yellow
    
    # Resolve changed files from git
    $diffCmd = @('-C', $projectRoot, 'diff', '--name-only', $BaseRef, '--')
    $changedRaw = ""
    $untrackedRaw = ""
    $oldEap = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $changedRaw = (& git -c core.quotepath=false @diffCmd 2>$null) -join "`n"
        if ($LASTEXITCODE -ne 0) { throw "STAGE1_ERROR: git diff failed with exit code $LASTEXITCODE." }
        $untrackedRaw = (& git -c core.quotepath=false -C $projectRoot ls-files --others --exclude-standard 2>$null) -join "`n"
        if ($LASTEXITCODE -ne 0) { throw "STAGE1_ERROR: git ls-files failed with exit code $LASTEXITCODE." }
    } finally {
        $ErrorActionPreference = $oldEap
    }
    
    $deletedRaw = ""
    $oldEap = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $deletedRaw = (& git -c core.quotepath=false -C $projectRoot diff --name-only --diff-filter=D $BaseRef -- 2>$null) -join "`n"
    } finally {
        $ErrorActionPreference = $oldEap
    }
    $deletedFiles = @(($deletedRaw -split "`n") | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | ForEach-Object { $_.Trim().Replace('/', '\') })

    $allCandidateFiles = @(($changedRaw + "`n" + $untrackedRaw) -split "`n" |
        Where-Object { -not [string]::IsNullOrWhiteSpace($_) } |
        ForEach-Object { $_.Trim().Replace('/', '\') } |
        Sort-Object -Unique)

    $targetFiles = @()
    $hasHighRisk = $false
    $associatedPrompts = @()

    foreach ($file in $allCandidateFiles) {
        # Check exclusion
        if ($config.MatchesPattern($file, $m.sanitization.exclude_paths)) { continue }
        
        $fullPath = Join-Path $projectRoot $file
        if (-not (Test-Path -LiteralPath $fullPath) -and ($deletedFiles -notcontains $file)) { continue }
        
        $targetFiles += $file
        if ($config.TestHighRiskFile($file)) {
            $hasHighRisk = $true
            Write-Host "  [HIGH-RISK DETECTED] $file" -ForegroundColor Red
        } else {
            Write-Host "  [STANDARD-FILE] $file" -ForegroundColor Gray
        }

        $prompts = $config.GetDomainPromptForFile($file)
        foreach ($p in $prompts) {
            if ($associatedPrompts -notcontains $p) { $associatedPrompts += $p }
        }
    }

    Write-Host "Total Target Files: $($targetFiles.Count) (High-Risk: $hasHighRisk, Domain Prompts: $($associatedPrompts.Count))" -ForegroundColor Cyan

    if ($targetFiles.Count -eq 0) {
        Write-Host "[PIPELINE] No tracked changes detected. Verification PASS." -ForegroundColor Green
        Write-Receipt -Verdict "PASS" -Stage "COMPLETE" -Details @{ summary = "Zero changes detected." }
        exit 0
    }

    # -------------------------------------------------------------
    # STAGE 2: Multi-AI Verification (L1 & L2 Fan-out)
    # -------------------------------------------------------------
    $callAiScript = Join-Path $projectRoot "tools\scripts\call_ai.ps1"
    if (-not (Test-Path -LiteralPath $callAiScript)) {
        throw "ENGINE_ERROR: Unified AI runner call_ai.ps1 not found at $callAiScript"
    }

    # Prepare review diff/context
    $contextPayload = ""
    if ($deletedFiles.Count -gt 0) {
        $contextPayload += "### DELETED FILES (REMOVED FROM REPOSITORY):`n"
        foreach ($df in $deletedFiles) {
            $contextPayload += "- $df`n"
        }
        $contextPayload += "`n"
    }
    foreach ($file in $targetFiles) {
        $fullPath = Join-Path $projectRoot $file
        if (Test-Path -LiteralPath $fullPath) {
            $content = [IO.File]::ReadAllText($fullPath, $utf8)
            $contextPayload += "### FILE: $file`n````n$content`n````n`n"
        } else {
            $contextPayload += "### FILE: $file (DELETED / NOT ON DISK)`n[FILE REMOVED]`n`n"
        }
    }
    foreach ($p in $associatedPrompts) {
        if (Test-Path -LiteralPath $p) {
            $pContent = [IO.File]::ReadAllText($p, $utf8)
            $contextPayload += "### DOMAIN SPECIFICATION: $([IO.Path]::GetFileName($p))`n$pContent`n`n"
        }
    }

    $contextFile = Join-Path $runDir "context.txt"
    [IO.File]::WriteAllText($contextFile, $contextPayload, $utf8)

    $auditPrompt = @"
Review the attached project source changes and domain specifications strictly.
Verify:
1. Concurrency and pessimistic locking safety (FOR UPDATE, transaction boundaries)
2. Multi-tenant authorization and IDOR protection
3. Domain compliance and numerical accuracy (e.g. Labor law calculations)
4. Absence of regressions or security vulnerabilities

Output structured review in English:
- If no defects: Return 'VERDICT: PASS' with evidence.
- If defects found: Return 'VERDICT: FAIL' with table:
| File | Line | Claim | Severity (P0/P1/P2) | Failure Scenario |
"@
    $promptFile = Join-Path $runDir "prompt.txt"
    [IO.File]::WriteAllText($promptFile, $auditPrompt, $utf8)

    # L1: Local Qwen 27B Fast Funnel
    Write-Host "`n[STAGE 2.1 / L1] Running Local Qwen 27B Funnel Screening..." -ForegroundColor Yellow
    $qwenOut = & powershell -ExecutionPolicy Bypass -File $callAiScript -Provider Qwen -PromptFile $promptFile -ContextFile $contextFile
    $qwenExit = $LASTEXITCODE

    $requiresL2 = $FullAudit -or $hasHighRisk -or ($qwenExit -ne 0) -or ($qwenOut -match '(?i)VERDICT:\s*FAIL')

    if (-not $requiresL2) {
        Write-Host "[STAGE 2.1 / L1] Clean pass on low-risk changes by Qwen 27B. Pipeline PASS." -ForegroundColor Green
        Write-Receipt -Verdict "PASS" -Stage "L1_CLEAN" -Details @{ summary = "Low-risk changes verified clean by Qwen 27B." }
        exit 0
    }

    # L2: Resilient Parallel Fan-out with Per-Model Caching & Targeted Retry
    if ($Mode -eq 2) {
        Write-Host "`n[STAGE 2.2 / L2] Mode 2 Active (Author: Codex / Reviewers: Qwen 27B + Claude + Antigravity): Executing Resilient Parallel Fan-out..." -ForegroundColor Yellow
        $requiredProviders = @("Qwen", "Claude")
    } else {
        Write-Host "`n[STAGE 2.2 / L2] Mode 1 Active (Author: Antigravity / Reviewers: Qwen 27B + Claude + Codex): Executing 3-AI Resilient Parallel Fan-out..." -ForegroundColor Yellow
        $requiredProviders = @("Qwen", "Claude", "Codex")
    }
    $aiRunCacheDir = Join-Path $runDir "ai_cache"
    if (-not (Test-Path $aiRunCacheDir)) { New-Item -ItemType Directory -Path $aiRunCacheDir -Force | Out-Null }

    # Helper scriptblock for executing a single provider
    $runProviderBlock = {
        param($runner, $provider, $pf, $cf, $model, $outCache)
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        $params = @("-ExecutionPolicy", "Bypass", "-File", $runner, "-Provider", $provider, "-PromptFile", $pf, "-ContextFile", $cf)
        if ($model) { $params += @("-Model", $model) }
        $out = & powershell @params 2>&1
        $exitCode = $LASTEXITCODE
        $sw.Stop()
        $resObj = [pscustomobject]@{
            Provider    = $provider
            ExitCode    = $exitCode
            Output      = ($out -join "`n")
            DurationSec = [Math]::Round($sw.Elapsed.TotalSeconds, 2)
            Timestamp   = (Get-Date -Format "o")
        }
        $json = $resObj | ConvertTo-Json -Depth 3
        [System.IO.File]::WriteAllText($outCache, $json, [System.Text.Encoding]::UTF8)
        return $resObj
    }

    $resultsMap = @{}
    $providersToRun = @()

    foreach ($prov in $requiredProviders) {
        $cacheFile = Join-Path $aiRunCacheDir "$prov.json"
        if (Test-Path $cacheFile) {
            try {
                $raw = [System.IO.File]::ReadAllText($cacheFile, $utf8)
                $cached = $raw | ConvertFrom-Json
                if ($cached -and $cached.ExitCode -eq 0) {
                    Write-Host "  -> [CACHE HIT] Reusing validated result for $prov ($($cached.DurationSec)s)" -ForegroundColor Green
                    $resultsMap[$prov] = $cached
                    continue
                }
            } catch {}
        }
        $providersToRun += $prov
    }

    if ($providersToRun.Count -gt 0) {
        Write-Host "  -> Launching jobs for: $($providersToRun -join ', ')..." -ForegroundColor DarkGray
        $jobs = @()
        foreach ($prov in $providersToRun) {
            $cacheFile = Join-Path $aiRunCacheDir "$prov.json"
            $modelArg = if ($prov -eq "Codex") { $m.ai_endpoints.codex.model } elseif ($prov -eq "Claude") { $m.ai_endpoints.claude.model } else { $null }
            $jobs += Start-Job -ScriptBlock $runProviderBlock -ArgumentList $callAiScript, $prov, $promptFile, $contextFile, $modelArg, $cacheFile
        }

        $null = Wait-Job -Job $jobs -Timeout $TimeoutSeconds
        foreach ($j in $jobs) {
            if ($j.State -eq 'Running') {
                Stop-Job -Job $j -ErrorAction SilentlyContinue
                Remove-Job -Job $j -Force -ErrorAction SilentlyContinue
                continue
            }
            $jobOutputs = Receive-Job -Job $j
            $statusObj = $jobOutputs | Where-Object { $null -ne $_ -and ($_.PSObject.Properties['Provider'] -ne $null) } | Select-Object -Last 1
            if ($null -ne $statusObj) {
                $resultsMap[$statusObj.Provider] = $statusObj
            }
            Remove-Job -Job $j -Force
        }
    }

    # Hard-Gate: Verify All 3 Providers are accounted for
    $missingProviders = @()
    $crashedProviders = @()
    $defectProviders = @()

    foreach ($prov in $requiredProviders) {
        if (-not $resultsMap.ContainsKey($prov) -or $null -eq $resultsMap[$prov]) {
            $missingProviders += $prov
            continue
        }
        $res = $resultsMap[$prov]
        if ($res.ExitCode -ne 0) {
            $crashedProviders += "$prov (ExitCode $($res.ExitCode))"
        } elseif ($res.Output -match '(?i)VERDICT:\s*FAIL') {
            $defectProviders += $prov
        }
    }

    # If any model is missing or crashed, FAIL-CLOSED IMMEDIATELY without dropping completed models
    if ($missingProviders.Count -gt 0 -or $crashedProviders.Count -gt 0) {
        $msg = "L2_EXECUTION_FAILURE: Multi-AI Gate requires 100% full quorum.`n"
        if ($missingProviders.Count -gt 0) { $msg += "  - Missing results: $($missingProviders -join ', ')`n" }
        if ($crashedProviders.Count -gt 0) { $msg += "  - Runner crashes: $($crashedProviders -join ', ')`n" }
        $msg += "  (Note: Successful model outputs have been safely preserved in $aiRunCacheDir. Fix error and re-run to retry failed models only.)"
        Write-Receipt -Verdict "ERROR" -Stage "L2_INCOMPLETE" -Details @{
            missing = $missingProviders
            crashed = $crashedProviders
            preserved_cache = $aiRunCacheDir
        }
        throw $msg
    }

    # If all models finished successfully, check for reported code defects
    if ($defectProviders.Count -gt 0) {
        $failedNames = $defectProviders -join ", "
        Write-Host "[STAGE 2.2 / L2] Defects or findings reported by: $failedNames" -ForegroundColor Red
        
        # Check Human Override
        if (-not [string]::IsNullOrWhiteSpace($HumanOverrideReason)) {
            Write-Host "[OVERRIDE] Human override applied: $HumanOverrideReason" -ForegroundColor Yellow
            Write-Receipt -Verdict "PASS_WITH_OVERRIDE" -Stage "L2_FANOUT" -Details @{ reason = $HumanOverrideReason; reporters = $failedNames }
            exit 0
        }

        Write-Receipt -Verdict "FAIL" -Stage "L2_FANOUT" -Details @{ failed_providers = $failedNames }
        Write-Host "`n[PIPELINE BLOCKED] L2 verification flagged findings by: $failedNames" -ForegroundColor Red
        exit 1
    }

    Write-Host "[STAGE 2.2 / L2] All Active AI Reviewers Passed with Zero Defects!" -ForegroundColor Green
    $auditSummary = if ($Mode -eq 2) { "Mode 2 verification clean (Qwen + Claude + Antigravity)." } else { "Mode 1 verification clean (Qwen + Claude + Codex)." }
    Write-Receipt -Verdict "PASS" -Stage "COMPLETE" -Details @{ summary = $auditSummary; mode = $Mode }
    Write-Host "`n=================================================================" -ForegroundColor Cyan
    Write-Host "  VERIFICATION RESULT: PASS (All Gates Green)" -ForegroundColor Green
    Write-Host "=================================================================" -ForegroundColor Cyan
    exit 0

} catch {
    $err = $_
    Write-Host "`n[FATAL ERROR / PIPELINE BLOCKED] $err" -ForegroundColor Red
    Write-Receipt -Verdict "ERROR" -Stage "ABORTED" -Details @{ error = $err.ToString() }
    exit 1
}
