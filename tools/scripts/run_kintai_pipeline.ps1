<#
.SYNOPSIS
    KINTAI Project 3 Unified Hybrid AI QA Pipeline Wrapper (run_kintai_pipeline.ps1)
.DESCRIPTION
    Thin project wrapper delegating L0-L4 Fail-Closed verification to the shared
    universal quality engine (run_pipeline_core.ps1) via project_manifest.json.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false)]
    [string]$Domain = "ALL",

    [Parameter(Mandatory = $false)]
    [ValidateSet("ALL", "L1", "L2")]
    [string]$Track = "ALL",

    [Parameter(Mandatory = $false)]
    [ValidateSet("ALL", "Qwen", "Claude", "Codex")]
    [string]$TargetAI = "ALL",

    [Parameter(Mandatory = $false)]
    [ValidateSet(1, 2)]
    [int]$Mode = 1,

    [Parameter(Mandatory = $false)]
    [switch]$SkipAI = $false,

    [Parameter(Mandatory = $false)]
    [switch]$SkipClaude = $false,

    [Parameter(Mandatory = $false)]
    [switch]$SkipCodex = $false,

    [Parameter(Mandatory = $false)]
    [switch]$SkipQwen = $false,

    [Parameter(Mandatory = $false)]
    [switch]$FullAudit = $false,

    [Parameter(Mandatory = $false)]
    [ValidateSet("auto", "off", "low", "medium", "xhigh")]
    [string]$ThinkLevel = "auto",

    [Parameter(Mandatory = $false)]
    [int]$TimeoutSeconds = 180,

    [Parameter(Mandatory = $false)]
    [string]$ProfilePath = "",

    [Parameter(Mandatory = $false)]
    [switch]$DisableSkeptic = $false,

    [Parameter(Mandatory = $false)]
    [int]$MaxCloudCallsPerRun = 0,

    [Parameter(Mandatory = $false)]
    [string]$HumanOverrideReason = "",

    [Parameter(Mandatory = $false)]
    [switch]$PrintBundleHashOnly = $false,

    [Parameter(Mandatory = $false)]
    [switch]$SkipBuild = $false,

    [Parameter(Mandatory = $false)]
    [string]$BaseRef = "origin/main"
)

if ($PSBoundParameters.ContainsKey('ProfilePath')) {
    throw 'UNSUPPORTED_PARAMETER: -ProfilePath'
}
if ($PSBoundParameters.ContainsKey('Domain') -and $Domain -ne 'ALL') {
    throw 'UNSUPPORTED_PARAMETER: -Domain supports only ALL'
}
if ($PSBoundParameters.ContainsKey('DisableSkeptic')) {
    throw 'UNSUPPORTED_PARAMETER: -DisableSkeptic'
}

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$repoRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))
$manifestPath = Join-Path $repoRoot 'project_manifest.json'
if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) {
    throw "MANIFEST_NOT_FOUND: Missing project_manifest.json at $manifestPath"
}

$engineRoot = if (-not [string]::IsNullOrWhiteSpace($env:QUALITY_ENGINE_ROOT)) {
    $env:QUALITY_ENGINE_ROOT
} else {
    Join-Path $env:USERPROFILE '.gemini\quality-engine'
}
$coreScript = Join-Path $engineRoot 'run_pipeline_core.ps1'
if (-not (Test-Path -LiteralPath $coreScript -PathType Leaf)) {
    throw "QUALITY_ENGINE_NOT_FOUND: Missing run_pipeline_core.ps1 at $coreScript"
}

if ($SkipAI -and $SkipBuild -and -not $PrintBundleHashOnly) {
    throw 'INVALID_FLAGS: -SkipAI and -SkipBuild cannot be combined without -PrintBundleHashOnly.'
}
if ($SkipAI -and -not $PrintBundleHashOnly) {
    Push-Location -LiteralPath $repoRoot
    try {
        & cmd /c gradlew.bat check --no-daemon
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    } finally {
        Pop-Location
    }
    Write-Host "[KINTAI-WRAPPER] Deterministic check completed (-SkipAI)." -ForegroundColor Green
    exit 0
}

$coreParams = @{
    ManifestPath  = $manifestPath
    OperationMode = "Mode$Mode"
}
foreach ($parameterName in @('SkipClaude', 'SkipCodex', 'SkipQwen', 'TargetAI', 'MaxCloudCallsPerRun', 'TimeoutSeconds', 'ThinkLevel')) {
    if ($PSBoundParameters.ContainsKey($parameterName)) {
        $coreParams[$parameterName] = $PSBoundParameters[$parameterName]
    }
}
if ($PrintBundleHashOnly) {
    $coreParams['PrintBundleHashOnly'] = $true
} else {
    if ($SkipBuild) { $coreParams['SkipBuild'] = $true }
    if ($FullAudit) { $coreParams['FullAudit'] = $true }
    if ($Track -eq 'L2' -and ($TargetAI -eq 'Qwen' -or ($SkipClaude -and $SkipCodex))) {
        throw 'INVALID_FLAGS: -Track L2 cannot be combined with local-only AI flags (-TargetAI Qwen or -SkipClaude -SkipCodex).'
    }
    if ($Track -eq 'L1' -or $TargetAI -eq 'Qwen' -or ($SkipClaude -and $SkipCodex)) {
        $coreParams['LocalOnly'] = $true
    } elseif ($Track -eq 'L2') {
        $coreParams['FullAudit'] = $true
    }
    if (-not $SkipClaude -and $TargetAI -in @('ALL', 'Claude')) {
        $coreParams['IncludeClaude'] = $true
    }
    if (-not [string]::IsNullOrWhiteSpace($HumanOverrideReason)) {
        $coreParams['HumanOverrideReason'] = $HumanOverrideReason
    }
}

$pipelineStartUtc = [DateTime]::UtcNow.AddSeconds(-2)
& $coreScript @coreParams
$coreExit = $LASTEXITCODE

# DEFECT-INFRA-05: Non-blocking advisory triage (diff_new vs legacy vs unknown)
try {
    $runsRoot = Join-Path $repoRoot 'audit\runs'
    if (Test-Path -LiteralPath $runsRoot -PathType Container) {
        $latestRun = Get-ChildItem -LiteralPath $runsRoot -Directory |
            Where-Object { $_.Name -notlike '*_lab_benchmark' -and $_.LastWriteTimeUtc -ge $pipelineStartUtc } |
            Sort-Object LastWriteTimeUtc -Descending |
            Select-Object -First 1
        if ($latestRun) {
            $diffSet = @{}
            Push-Location -LiteralPath $repoRoot
            try {
                foreach ($p in @(git diff --name-only 2>$null)) { if (-not [string]::IsNullOrWhiteSpace($p)) { $diffSet[($p -replace '\\', '/').Trim()] = $true } }
                foreach ($p in @(git diff --cached --name-only 2>$null)) { if (-not [string]::IsNullOrWhiteSpace($p)) { $diffSet[($p -replace '\\', '/').Trim()] = $true } }
                $mergeBase = (git merge-base $BaseRef HEAD 2>$null | Select-Object -First 1)
                if (-not [string]::IsNullOrWhiteSpace($mergeBase)) {
                    foreach ($p in @(git diff --name-only "$mergeBase..HEAD" 2>$null)) { if (-not [string]::IsNullOrWhiteSpace($p)) { $diffSet[($p -replace '\\', '/').Trim()] = $true } }
                }
            } finally {
                Pop-Location
            }
            $triaged = @()
            foreach ($fname in @('l4_confirmed_findings.json', 'l4_advisory_findings.json', 'l1_advisory_findings.json')) {
                $fpath = Join-Path $latestRun.FullName $fname
                if (Test-Path -LiteralPath $fpath -PathType Leaf) {
                    $parsed = [System.IO.File]::ReadAllText($fpath, [System.Text.Encoding]::UTF8) | ConvertFrom-Json
                    if ($parsed -and $parsed.findings) {
                        foreach ($item in $parsed.findings) {
                            $normFile = if ($item.file) { (("$($item.file)" -replace '\\', '/').Trim() -replace '^\./', '') } else { "" }
                            $triageClass = if ([string]::IsNullOrWhiteSpace($normFile)) {
                                'unknown'
                            } elseif ($diffSet.ContainsKey($normFile)) {
                                'diff_new'
                            } elseif (Test-Path -LiteralPath (Join-Path $repoRoot $normFile) -PathType Leaf) {
                                'legacy'
                            } else {
                                'unknown'
                            }
                            $triaged += [ordered]@{
                                source   = $fname
                                file     = $normFile
                                line     = $item.line
                                severity = $item.severity
                                triage   = $triageClass
                            }
                        }
                    }
                }
            }
            $triageOut = [ordered]@{
                schema_version = '1.0'
                base_ref       = $BaseRef
                diff_files     = @($diffSet.Keys | Sort-Object)
                counts         = [ordered]@{
                    diff_new = @($triaged | Where-Object { $_.triage -eq 'diff_new' }).Count
                    legacy   = @($triaged | Where-Object { $_.triage -eq 'legacy' }).Count
                    unknown  = @($triaged | Where-Object { $_.triage -eq 'unknown' }).Count
                }
                findings       = @($triaged)
            } | ConvertTo-Json -Depth 5
            $triagePath = Join-Path $latestRun.FullName 'l4_triage_advisory.json'
            [System.IO.File]::WriteAllText($triagePath, $triageOut, (New-Object System.Text.UTF8Encoding($false)))
        }
    }
} catch {
    Write-Warning "[DEFECT-INFRA-05] Advisory triage skipped: $($_.Exception.Message)"
}

exit $coreExit
