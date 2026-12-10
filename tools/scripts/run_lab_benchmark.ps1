<#
.SYNOPSIS
    KINTAI Local Auditor Benchmark (LAB) Runner (run_lab_benchmark.ps1)
.DESCRIPTION
    Measures Recall, False-Positive Rate, Latency, and Token Throughput of Local Qwen 35B
    against 8 fixed micro-fixtures (4 seeded defects + 4 clean counterparts).
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false)]
    [ValidateSet("off", "low")]
    [string]$ThinkLevel = "off",

    [Parameter(Mandatory = $false)]
    [bool]$UseJsonFormat = $true,

    [Parameter(Mandatory = $false)]
    [string]$ProfilePath = ""
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$projectRoot = Split-Path -Parent (Split-Path -Parent $scriptDir)
. (Join-Path $scriptDir "qa_profile_loader.ps1")
$qaProfile = Get-QaProfile -ProjectRoot $projectRoot -ProfilePath $ProfilePath
$resolvedQwenModel = Resolve-QwenModelName -ConfiguredModel "$($qaProfile.models.qwen_model)"

$auditScript = Join-Path $env:USERPROFILE ".gemini\scripts\audit_with_hermes.ps1"
if (-not (Test-Path -LiteralPath $auditScript)) {
    throw "Global Hermes script not found: $auditScript"
}

$contractText = ""
if ($qaProfile.output_contract_prompt) {
    $cAbs = Resolve-SafeRepoPath -ProjectRoot $projectRoot -RelativePath "$($qaProfile.output_contract_prompt)" -MustExist
    $contractText = [System.IO.File]::ReadAllText($cAbs, [System.Text.Encoding]::UTF8).Trim()
}

$ts = (Get-Date).ToString("yyyyMMdd_HHmmss")
$outRoot = Join-Path $projectRoot "audit\runs\${ts}_lab_benchmark"
[void][System.IO.Directory]::CreateDirectory($outRoot)

$schemaFile = Join-Path $outRoot "lab_schema.json"
[System.IO.File]::WriteAllText($schemaFile, '{"type":"object","additionalProperties":false,"properties":{"verdict":{"type":"string","enum":["PASS","WARN","FAIL"]},"findings":{"type":"array","items":{"type":"object","additionalProperties":false,"properties":{"finding_id":{"type":"string","maxLength":32},"severity":{"type":"string","enum":["P0","P1","P2","Info"]},"verdict":{"type":"string","enum":["PASS","WARN","FAIL","N/A"]},"evidence":{"type":"string","maxLength":220},"assertion":{"type":"string","maxLength":240}},"required":["finding_id","severity","verdict","evidence","assertion"]}}},"required":["verdict","findings"]}', (New-Object System.Text.UTF8Encoding($false)))

$cases = @(
    @{ Id = "LAB-01"; File = "tools/fixtures/lab_benchmark/01_bug_idor_controller.java"; Expected = "FAIL"; Prompt = "tools/prompts/audit_idor_security.md" },
    @{ Id = "LAB-02"; File = "tools/fixtures/lab_benchmark/02_clean_idor_controller.java"; Expected = "PASS"; Prompt = "tools/prompts/audit_idor_security.md" },
    @{ Id = "LAB-03"; File = "tools/fixtures/lab_benchmark/03_bug_labor37_holiday_double.java"; Expected = "FAIL"; Prompt = "tools/prompts/audit_labor_law_37.md" },
    @{ Id = "LAB-04"; File = "tools/fixtures/lab_benchmark/04_clean_labor37_holiday_double.java"; Expected = "PASS"; Prompt = "tools/prompts/audit_labor_law_37.md" },
    @{ Id = "LAB-05"; File = "tools/fixtures/lab_benchmark/05_bug_toctou_lock_order.java"; Expected = "FAIL"; Prompt = "tools/prompts/audit_concurrency_lock.md" },
    @{ Id = "LAB-06"; File = "tools/fixtures/lab_benchmark/06_clean_toctou_lock_order.java"; Expected = "PASS"; Prompt = "tools/prompts/audit_concurrency_lock.md" },
    @{ Id = "LAB-07"; File = "tools/fixtures/lab_benchmark/07_bug_mybatis_sqli.xml"; Expected = "FAIL"; Prompt = "tools/prompts/audit_idor_security.md" },
    @{ Id = "LAB-08"; File = "tools/fixtures/lab_benchmark/08_clean_mybatis_sqli.xml"; Expected = "PASS"; Prompt = "tools/prompts/audit_idor_security.md" }
)

$tp = 0; $fn = 0; $fp = 0; $tn = 0
$totalSec = 0.0; $totalIn = 0; $totalOut = 0
$rows = [System.Collections.Generic.List[object]]::new()

foreach ($c in $cases) {
    $fAbs = Resolve-SafeRepoPath -ProjectRoot $projectRoot -RelativePath $c.File -MustExist
    $pAbs = Resolve-SafeRepoPath -ProjectRoot $projectRoot -RelativePath $c.Prompt -MustExist
    $sysPrompt = [System.IO.File]::ReadAllText($pAbs, [System.Text.Encoding]::UTF8).Trim()
    if ($contractText) { $sysPrompt = "$sysPrompt`n`n---`n`n$contractText" }

    $caseDir = Join-Path $outRoot $c.Id
    $caseMd = Join-Path $caseDir "report.md"
    $hParams = @{
        TargetFile           = $fAbs
        OutputDir            = $caseDir
        OutputFile           = $caseMd
        Model                = $resolvedQwenModel
        ThinkLevel           = $ThinkLevel
        NumPredict           = 2048
        AutoCtx              = $true
        SystemPromptOverride = $sysPrompt
    }
    if ($UseJsonFormat -and $ThinkLevel -eq "off") {
        $hParams["FormatJsonSchema"] = $schemaFile
    }

    $oldEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $auditScript @hParams | Out-Null
    $caseExit = $LASTEXITCODE
    $ErrorActionPreference = $oldEap

    $reportJsonPath = Join-Path $caseDir "report.json"
    $auditJsonPath = Join-Path $caseDir "audit_run.json"
    $aJson = if (Test-Path -LiteralPath $auditJsonPath) { [System.IO.File]::ReadAllText($auditJsonPath, [System.Text.Encoding]::UTF8) | ConvertFrom-Json } else { $null }
    if ($caseExit -ne 0 -or -not (Test-Path -LiteralPath $reportJsonPath)) {
        $errSec = if ($aJson) { $aJson.total_seconds } else { 0.0 }
        $totalSec += [double]$errSec
        Write-Host ("  [ERR] {0} exit={1} ({2}s)" -f $c.Id, $caseExit, $errSec) -ForegroundColor Red
        if ($c.Expected -eq "FAIL") { $fn++ } else { $fp++ }
        $rows.Add([ordered]@{ id = $c.Id; file = $c.File; expected = $c.Expected; actual = "ERROR($caseExit)"; outcome = "ERR"; findings = 0; seconds = $errSec; in_tokens = 0; out_tokens = 0; tps = 0 })
        continue
    }
    $rJson = [System.IO.File]::ReadAllText($reportJsonPath, [System.Text.Encoding]::UTF8) | ConvertFrom-Json

    $p0p1 = @($rJson.findings | Where-Object { "$($_.severity)" -match '^(P0|P1|CRITICAL|HIGH)$' -and "$($_.verdict)" -match '^(FAIL|WARN)$' })
    $actual = if ($rJson.verdict -ceq "FAIL" -or $p0p1.Count -gt 0) { "FAIL" } else { "PASS" }

    $outcome = ""
    if ($c.Expected -eq "FAIL" -and $actual -eq "FAIL") { $tp++; $outcome = "TP" }
    elseif ($c.Expected -eq "FAIL" -and $actual -eq "PASS") { $fn++; $outcome = "FN" }
    elseif ($c.Expected -eq "PASS" -and $actual -eq "FAIL") { $fp++; $outcome = "FP" }
    else { $tn++; $outcome = "TN" }

    $totalSec += [double]$aJson.total_seconds
    $totalIn += [int]$aJson.prompt_tokens
    $totalOut += [int]$aJson.eval_tokens

    $rows.Add([ordered]@{
        id        = $c.Id
        file      = $c.File
        expected  = $c.Expected
        actual    = $actual
        outcome   = $outcome
        findings  = $p0p1.Count
        seconds   = $aJson.total_seconds
        in_tokens = $aJson.prompt_tokens
        out_tokens = $aJson.eval_tokens
        tps       = $aJson.speed_tps
    })
    Write-Host ("  [{0}] {1} expected={2} actual={3} ({4}) | {5}s" -f $outcome, $c.Id, $c.Expected, $actual, $p0p1.Count, $aJson.total_seconds)
}

$recall = if (($tp + $fn) -gt 0) { [math]::Round(($tp / ($tp + $fn)) * 100, 1) } else { 0.0 }
$fpr = if (($fp + $tn) -gt 0) { [math]::Round(($fp / ($fp + $tn)) * 100, 1) } else { 0.0 }
$avgSec = [math]::Round($totalSec / $cases.Count, 2)

$summary = [ordered]@{
    timestamp      = $ts
    model          = $resolvedQwenModel
    think_level    = $ThinkLevel
    use_json_format = ($UseJsonFormat -and $ThinkLevel -eq "off")
    tp             = $tp
    fn             = $fn
    fp             = $fp
    tn             = $tn
    recall_percent = $recall
    fp_rate_percent = $fpr
    total_seconds  = [math]::Round($totalSec, 2)
    avg_seconds    = $avgSec
    total_in_tokens = $totalIn
    total_out_tokens = $totalOut
    cases          = $rows
}

$sumJsonPath = Join-Path $outRoot "lab_summary.json"
[System.IO.File]::WriteAllText($sumJsonPath, ($summary | ConvertTo-Json -Depth 6), (New-Object System.Text.UTF8Encoding($false)))

Write-Host "`n=== [LAB BENCHMARK SUMMARY] ===" -ForegroundColor Cyan
Write-Host "TP=$tp FN=$fn FP=$fp TN=$tn | Recall=${recall}% | FP_Rate=${fpr}% | Total=${totalSec}s (Avg=${avgSec}s)" -ForegroundColor Green
Write-Host "Receipt: $sumJsonPath" -ForegroundColor Gray
exit 0
