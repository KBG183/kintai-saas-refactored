<#
.SYNOPSIS
    Thin Adapter Wrapper -> Shared Quality Engine (call_ai.ps1)
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("Codex", "Claude", "Qwen")]
    [string]$Provider,

    [Parameter(Mandatory = $false)]
    [string]$Prompt,

    [Parameter(Mandatory = $false)]
    [string]$PromptFile,

    [Parameter(Mandatory = $false)]
    [string]$ContextFile,

    [Parameter(Mandatory = $false)]
    [string]$Model = "",

    [Parameter(Mandatory = $false)]
    [string]$SystemPrompt = "",

    [Parameter(Mandatory = $false)]
    [ValidateSet("off", "low", "medium", "xhigh")]
    [string]$ThinkLevel = "off",

    [Parameter(Mandatory = $false)]
    [int]$MaxTokens = 32768,

    [Parameter(Mandatory = $false)]
    [int]$TimeoutSeconds = 180,

    [Parameter(Mandatory = $false)]
    [int]$NumPredict = 0,

    [Parameter(Mandatory = $false)]
    [switch]$AutoCtx,

    [Parameter(Mandatory = $false)]
    [string]$FormatJsonSchema = "",

    [Parameter(Mandatory = $false)]
    [string]$ProjectRoot = "",

    [Parameter(Mandatory = $false)]
    [string]$EndpointUrl = "",

    [Parameter(Mandatory = $false)]
    [string]$AdapterScript = "",

    [Parameter(Mandatory = $false)]
    [string]$StructuredOutputPath = "",

    [Parameter(Mandatory = $false)]
    [double]$MaxCostUsd = 0,

    [Parameter(Mandatory = $false)]
    [bool]$RequireJson = $true,

    [Parameter(Mandatory = $false)]
    [int]$NumCtx = 32768,

    [Parameter(Mandatory = $false)]
    [switch]$ExplicitApproval,

    [Parameter(Mandatory = $false)]
    [int]$MaxPromptChars = 240000,

    [Parameter(Mandatory = $false)]
    [string]$ReplayFromFile = "",

    [Parameter(Mandatory = $false)]
    [switch]$Quiet
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$sharedScript = Join-Path $env:USERPROFILE ".gemini\quality-engine\call_ai.ps1"
if (-not (Test-Path -LiteralPath $sharedScript)) {
    throw "SHARED_ENGINE_NOT_FOUND: $sharedScript"
}

if (-not $ProjectRoot) {
    $ProjectRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
}

$effectiveRequireJson = if ($PSBoundParameters.ContainsKey('RequireJson')) {
    $RequireJson
} elseif (-not [string]::IsNullOrWhiteSpace($FormatJsonSchema)) {
    $true
} elseif ($Provider -eq 'Qwen') {
    $false
} else {
    $true
}

$forward = @{
    Provider       = $Provider
    MaxTokens      = $MaxTokens
    TimeoutSeconds = $TimeoutSeconds
    ProjectRoot    = $ProjectRoot
    RequireJson    = $effectiveRequireJson
    NumCtx         = $NumCtx
}
if ($PSBoundParameters.ContainsKey('Prompt')) { $forward['Prompt'] = $Prompt }
if ($PromptFile) { $forward['PromptFile'] = $PromptFile }
if ($ContextFile) { $forward['ContextFile'] = $ContextFile }
if ($Model) { $forward['Model'] = $Model }
if ($SystemPrompt) { $forward['SystemPrompt'] = $SystemPrompt }
if ($EndpointUrl) { $forward['EndpointUrl'] = $EndpointUrl }
if ($AdapterScript) { $forward['AdapterScript'] = $AdapterScript }
if ($StructuredOutputPath) { $forward['StructuredOutputPath'] = $StructuredOutputPath }
if ($MaxCostUsd -gt 0) { $forward['MaxCostUsd'] = $MaxCostUsd }
if ($ExplicitApproval) { $forward['ExplicitApproval'] = $true }
if ($PSBoundParameters.ContainsKey('MaxPromptChars')) { $forward['MaxPromptChars'] = $MaxPromptChars }
if ($ReplayFromFile) { $forward['ReplayFromFile'] = $ReplayFromFile }
if ($Quiet) { $forward['Quiet'] = $true }

& $sharedScript @forward
exit $LASTEXITCODE
