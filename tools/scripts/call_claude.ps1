<#
.SYNOPSIS
    Thin Wrapper -> Shared Quality Engine (call_claude.ps1)
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false, Position = 0)]
    [string]$Prompt,

    [Parameter(Mandatory = $false)]
    [string]$PromptFile,

    [Parameter(Mandatory = $false)]
    [string]$ContextFile,

    [Parameter(Mandatory = $false)]
    [string]$System = "",

    [Parameter(Mandatory = $false)]
    [string]$Model = "claude-sonnet-5-5",

    [Parameter(Mandatory = $false)]
    [int]$MaxTokens = 32768,

    [Parameter(Mandatory = $false)]
    [int]$TimeoutSeconds = 180,

    [Parameter(Mandatory = $false)]
    [string]$ProjectRoot = "",

    [Parameter(Mandatory = $false)]
    [switch]$ExplicitApproval,

    [Parameter(Mandatory = $false)]
    [switch]$Quiet
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$engineRoot = if (-not [string]::IsNullOrWhiteSpace($env:QUALITY_ENGINE_ROOT)) {
    $env:QUALITY_ENGINE_ROOT
} else {
    Join-Path $env:USERPROFILE '.gemini\quality-engine'
}
$sharedScript = Join-Path $engineRoot 'call_claude.ps1'
if (-not (Test-Path -LiteralPath $sharedScript)) {
    throw "SHARED_ENGINE_NOT_FOUND: $sharedScript"
}

if (-not $ProjectRoot) {
    $ProjectRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
}

$forward = @{
    Model          = $Model
    MaxTokens      = $MaxTokens
    TimeoutSeconds = $TimeoutSeconds
    ProjectRoot    = $ProjectRoot
}
if ($PSBoundParameters.ContainsKey('Prompt')) { $forward['Prompt'] = $Prompt }
if ($PromptFile) { $forward['PromptFile'] = $PromptFile }
if ($ContextFile) { $forward['ContextFile'] = $ContextFile }
if ($System) { $forward['System'] = $System }
if ($ExplicitApproval -or $env:KINTAI_L2_APPROVAL -eq '1') { $forward['ExplicitApproval'] = $true }
if ($Quiet) { $forward['Quiet'] = $true }

& $sharedScript @forward
exit $LASTEXITCODE
