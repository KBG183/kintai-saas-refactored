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
    [switch]$VerboseOutput = $false
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$sharedScript = Join-Path $env:USERPROFILE ".gemini\quality-engine\call_codex.ps1"
if (-not (Test-Path -LiteralPath $sharedScript)) {
    throw "SHARED_ENGINE_NOT_FOUND: $sharedScript"
}

if (-not $ProjectRoot) {
    $ProjectRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
}

$forward = @{
    TimeoutSeconds = $TimeoutSeconds
    ProjectRoot    = $ProjectRoot
    Mode           = $Mode
}
if ($Prompt) { $forward['Prompt'] = $Prompt }
if ($PromptFile) { $forward['PromptFile'] = $PromptFile }
if ($ContextFile) { $forward['ContextFile'] = $ContextFile }
if ($Model) { $forward['Model'] = $Model }
if ($VerboseOutput) { $forward['VerboseOutput'] = $true }

& $sharedScript @forward
exit $LASTEXITCODE
