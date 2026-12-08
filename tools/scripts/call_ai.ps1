<#
.SYNOPSIS
    Thin Adapter Wrapper -> Shared Quality Engine (call_ai.ps1)
#>
[CmdletBinding(PositionalBinding = $false)]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("Codex", "Claude", "Qwen")]
    [string]$Provider,

    [Parameter(Mandatory = $false)]
    [string]$FormatJsonSchema = "",

    [Parameter(Mandatory = $false)]
    [string]$ProjectRoot = "",

    [Parameter(Mandatory = $false)]
    [bool]$RequireJson = $true,

    [Parameter(Mandatory = $false)]
    [switch]$NoContract,

    # Legacy wrapper-only options absorbed for backward compatibility
    [Parameter(Mandatory = $false)]
    [ValidateSet("off", "low", "medium", "xhigh")]
    [string]$ThinkLevel = "off",

    [Parameter(Mandatory = $false)]
    [int]$NumPredict = 0,

    [Parameter(Mandatory = $false)]
    [switch]$AutoCtx,

    [Parameter(ValueFromRemainingArguments = $true)]
    [object[]]$RemainingArgs = @()
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$engineRoot = if (-not [string]::IsNullOrWhiteSpace($env:QUALITY_ENGINE_ROOT)) {
    $env:QUALITY_ENGINE_ROOT
} else {
    Join-Path $env:USERPROFILE '.gemini\quality-engine'
}
$sharedScript = Join-Path $engineRoot 'call_ai.ps1'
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
    Provider    = $Provider
    ProjectRoot = $ProjectRoot
    RequireJson = $effectiveRequireJson
}
if ($NoContract) { $forward['NoContract'] = $true }

$sharedParams = (Get-Command -Name $sharedScript).Parameters
for ($i = 0; $i -lt $RemainingArgs.Count; $i++) {
    $token = [string]$RemainingArgs[$i]
    if ($token -match '^-([A-Za-z0-9_]+)(?::(.*))?$') {
        $paramName = $Matches[1]
        $inlineVal = $Matches[2]
        if (-not $sharedParams.ContainsKey($paramName)) {
            throw "UNKNOWN_ENGINE_PARAMETER: -$paramName"
        }
        $meta = $sharedParams[$paramName]
        if ($meta.SwitchParameter) {
            if ($null -ne $inlineVal -and $inlineVal -ne '') {
                $forward[$paramName] = ($inlineVal -notmatch '^(?i:false|\$false|0)$')
            } else {
                $forward[$paramName] = $true
            }
        } else {
            if ($null -ne $inlineVal -and $inlineVal -ne '') {
                $forward[$paramName] = $inlineVal
            } else {
                if ($i + 1 -ge $RemainingArgs.Count) {
                    throw "MISSING_PARAMETER_VALUE: -$paramName"
                }
                $i++
                $forward[$paramName] = $RemainingArgs[$i]
            }
        }
    } else {
        throw "UNEXPECTED_POSITIONAL_ARGUMENT: $token"
    }
}

& $sharedScript @forward
exit $LASTEXITCODE
