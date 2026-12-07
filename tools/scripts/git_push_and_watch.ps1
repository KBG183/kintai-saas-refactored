<#
.SYNOPSIS
    Thin Wrapper -> Shared Quality Engine (git_push_and_watch.ps1)
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false)]
    [string]$RepoDir = '',

    [Parameter(Mandatory = $false)]
    [string]$Remote = '',

    [Parameter(Mandatory = $false)]
    [string]$Branch = '',

    [Parameter(Mandatory = $false)]
    [switch]$SkipCiWatch = $false
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$engineRoot = if (-not [string]::IsNullOrWhiteSpace($env:QUALITY_ENGINE_ROOT)) {
    $env:QUALITY_ENGINE_ROOT
} else {
    Join-Path $env:USERPROFILE '.gemini\quality-engine'
}
$sharedScript = Join-Path $engineRoot 'git_push_and_watch.ps1'
if (-not (Test-Path -LiteralPath $sharedScript)) {
    throw "SHARED_ENGINE_NOT_FOUND: $sharedScript"
}

if ([string]::IsNullOrWhiteSpace($RepoDir)) {
    $RepoDir = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
}

$forward = @{ RepoDir = $RepoDir }
if (-not [string]::IsNullOrWhiteSpace($Remote)) { $forward['Remote'] = $Remote }
if (-not [string]::IsNullOrWhiteSpace($Branch)) { $forward['Branch'] = $Branch }
if ($SkipCiWatch) { $forward['SkipCiWatch'] = $true }

& $sharedScript @forward
exit $LASTEXITCODE
