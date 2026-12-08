<#
.SYNOPSIS
    Local / Remote Qwen 27B Invocation Forwarder (Redirected to Unified call_ai.ps1)
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false)]
    [string]$Prompt,

    [Parameter(Mandatory = $false)]
    [string]$PromptFile,

    [Parameter(Mandatory = $false)]
    [string]$System = "",

    [Parameter(Mandatory = $false)]
    [string]$Model = "",

    [Parameter(Mandatory = $false)]
    [int]$TimeoutSeconds = 300,

    [Parameter(Mandatory = $false)]
    [double]$Temperature = 0.1,

    [Parameter(Mandatory = $false)]
    [int]$Seed = 42,

    [Parameter(Mandatory = $false)]
    [ValidateSet("off", "low", "medium", "xhigh")]
    [string]$ThinkLevel = "off",

    [Parameter(Mandatory = $false)]
    [switch]$NoContract,

    [Parameter(Mandatory = $false)]
    [switch]$Quiet
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$projectRoot = Split-Path -Parent (Split-Path -Parent $scriptDir)
$unifiedRunner = Join-Path $scriptDir "call_ai.ps1"

$effectiveSystem = $System
$effectivePrompt = $Prompt
$effectivePromptFile = $PromptFile
$tempPromptFile = ""

if (-not $NoContract) {
    $profilePath = Join-Path $projectRoot "qa-profile.json"
    $contractRelPath = "tools/prompts/output_contract_hermes_v2.md"
    if (Test-Path -LiteralPath $profilePath) {
        $qaProfile = Get-Content -LiteralPath $profilePath -Raw -Encoding UTF8 | ConvertFrom-Json
        if ($qaProfile.PSObject.Properties['output_contract_prompt'] -and -not [string]::IsNullOrWhiteSpace([string]$qaProfile.output_contract_prompt)) {
            $contractRelPath = [string]$qaProfile.output_contract_prompt
        }
    }
    $contractPath = Join-Path $projectRoot $contractRelPath
    if (-not (Test-Path -LiteralPath $contractPath)) {
        throw "CONTRACT_PROMPT_NOT_FOUND: $contractPath"
    }
    $alreadyHasContract = ($effectiveSystem -match 'HERMES-CONTRACT-v2') -or ($effectivePrompt -match 'HERMES-CONTRACT-v2')
    $promptFileText = ""
    if ($effectivePromptFile -and (Test-Path -LiteralPath $effectivePromptFile)) {
        $promptFileText = [System.IO.File]::ReadAllText($effectivePromptFile, [System.Text.Encoding]::UTF8)
        if ($promptFileText -match 'HERMES-CONTRACT-v2') {
            $alreadyHasContract = $true
        }
    }
    if (-not $alreadyHasContract) {
        $contractText = [System.IO.File]::ReadAllText($contractPath, [System.Text.Encoding]::UTF8)
        if ($effectivePromptFile -and (Test-Path -LiteralPath $effectivePromptFile)) {
            $tempPromptFile = Join-Path ([System.IO.Path]::GetTempPath()) ("qwen_contract_" + [System.Guid]::NewGuid().ToString("N") + ".txt")
            [System.IO.File]::WriteAllText($tempPromptFile, ($promptFileText + "`r`n`r`n" + $contractText), (New-Object System.Text.UTF8Encoding($false)))
            $effectivePromptFile = $tempPromptFile
        } else {
            $effectivePrompt = ($effectivePrompt + "`r`n`r`n" + $contractText).Trim()
        }
    }
}

$runnerParams = @{
    Provider       = "Qwen"
    TimeoutSeconds = $TimeoutSeconds
    ThinkLevel     = $ThinkLevel
}
if ($NoContract) {
    $runnerParams["RequireJson"] = $false
    $runnerParams["NoContract"] = $true
}
if (-not [string]::IsNullOrWhiteSpace($Model)) { $runnerParams["Model"] = $Model }
if ($effectivePrompt) { $runnerParams["Prompt"] = $effectivePrompt }
if ($effectivePromptFile) { $runnerParams["PromptFile"] = $effectivePromptFile }
if ($effectiveSystem) { $runnerParams["SystemPrompt"] = $effectiveSystem }
if ($Quiet) { $runnerParams["Quiet"] = $true }

try {
    & $unifiedRunner @runnerParams
    exit $LASTEXITCODE
} finally {
    if ($tempPromptFile -and (Test-Path -LiteralPath $tempPromptFile)) {
        Remove-Item -LiteralPath $tempPromptFile -Force -ErrorAction SilentlyContinue
    }
}
