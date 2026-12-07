<#
.SYNOPSIS
    Thin Wrapper -> Shared Quality Engine (call_codex.ps1)
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false, Position = 0)]
    [string]$Prompt = "",

    [Parameter(Mandatory = $false)]
    [string]$PromptFile = "",

    [Parameter(Mandatory = $false)]
    [string]$ContextFile = "",

    [Parameter(Mandatory = $false)]
    [string]$Model = "",

    [Parameter(Mandatory = $false)]
    [int]$TimeoutSeconds = 180,

    [Parameter(Mandatory = $false)]
    [string]$ProjectRoot = "",

    [Parameter(Mandatory = $false)]
    [ValidateSet("Audit", "Implement")]
    [string]$Mode = "Audit",

    [Parameter(Mandatory = $false)]
    [ValidateSet("", "low", "medium", "high")]
    [string]$ReasoningEffort = "",

    [Parameter(Mandatory = $false)]
    [switch]$VerboseOutput = $false,

    [Parameter(Mandatory = $false)]
    [switch]$AllowShortTimeout = $false,

    [Parameter(Mandatory = $false)]
    [switch]$AllowSlowVerify = $false,

    [Parameter(Mandatory = $false)]
    [switch]$SummaryOutput = $false,

    [Parameter(Mandatory = $false)]
    [switch]$NoAutoJsonContract = $false,

    [Parameter(Mandatory = $false)]
    [ValidateSet("Default", "PreDesign", "PostDiff")]
    [string]$Phase = "Default",

    [Parameter(Mandatory = $false)]
    [ValidateSet("None", "Shadow")]
    [string]$TriageMode = "None"
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$engineRoot = if (-not [string]::IsNullOrWhiteSpace($env:QUALITY_ENGINE_ROOT)) {
    $env:QUALITY_ENGINE_ROOT
} else {
    Join-Path $env:USERPROFILE '.gemini\quality-engine'
}
$sharedScript = Join-Path $engineRoot 'call_codex.ps1'
if (-not (Test-Path -LiteralPath $sharedScript)) {
    throw "SHARED_ENGINE_NOT_FOUND: $sharedScript"
}

if (-not $ProjectRoot) {
    $ProjectRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
}

$forward = @{
    TimeoutSeconds  = $TimeoutSeconds
    ProjectRoot     = $ProjectRoot
    Mode            = $Mode
    ReasoningEffort = $ReasoningEffort
}
if ($Prompt) { $forward['Prompt'] = $Prompt }
if ($PromptFile) { $forward['PromptFile'] = $PromptFile }
if ($ContextFile) { $forward['ContextFile'] = $ContextFile }
if ($Model) { $forward['Model'] = $Model }
if ($VerboseOutput) { $forward['VerboseOutput'] = $true }
if ($AllowShortTimeout) { $forward['AllowShortTimeout'] = $true }
if ($AllowSlowVerify) { $forward['AllowSlowVerify'] = $true }
if ($SummaryOutput) { $forward['SummaryOutput'] = $true }
if ($NoAutoJsonContract) { $forward['NoAutoJsonContract'] = $true }
if ($Phase -ne "Default") { $forward['Phase'] = $Phase }
if ($TriageMode -ne "None") { $forward['TriageMode'] = $TriageMode }

& $sharedScript @forward
exit $LASTEXITCODE
