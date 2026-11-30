<#
.SYNOPSIS
    KINTAI Environment Sanitization Gate (verify_sanitization.ps1)
.DESCRIPTION
    Strictly verifies that no local absolute user paths, usernames, or private Tailscale IPs
    are leaked into tracked files or staged git diffs.
    Fails closed with exit code 1 upon detection.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false)]
    [string]$TargetDir = "",

    [Parameter(Mandatory = $false)]
    [switch]$StagedOnly
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$projectRoot = Split-Path -Parent (Split-Path -Parent $scriptDir)
if (-not (Test-Path $projectRoot)) { $projectRoot = (Get-Location).Path }

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host " [SANITIZATION GATE] Checking for Private Environment Leaks" -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan

# Forbidden patterns: Username, Windows Users path, Tailscale private IP range
$forbiddenPatterns = @(
    @{ Name = "Local username"; Pattern = "kla" + "d3" },
    @{ Name = "Hardcoded Windows Users path"; Pattern = "C:\\\\Users\\\\" },
    @{ Name = "Private Tailscale IP range"; Pattern = '100\.111\.\d{1,3}\.\d{1,3}' }
)

$violations = [System.Collections.Generic.List[string]]::new()
$dailyLogFile = Join-Path $projectRoot "docs\daily_audit_temp.log"

function Append-AuditLog([string]$entry) {
    try {
        $timestamp = (Get-Date).ToString("yyyy-MM-dd HH:mm:ss")
        $line = "[$timestamp | $entry]"
        [System.IO.File]::AppendAllText($dailyLogFile, "$line`n", [System.Text.Encoding]::UTF8)
    } catch { }
}

if ($StagedOnly) {
    Write-Host ">>> Scanning git staged changes..." -ForegroundColor Yellow
    $stagedDiff = git diff --cached --unified=0 --no-color 2>&1
    foreach ($line in ($stagedDiff -split "`r?`n")) {
        if ($line -match '^\+[^+]') {
            foreach ($p in $forbiddenPatterns) {
                if ($line -match $p.Pattern) {
                    $violations.Add("[STAGED DIFF] [$($p.Name)] $line")
                }
            }
        }
    }
} else {
    Write-Host ">>> Scanning repository tracked files..." -ForegroundColor Yellow
    $scanExtensions = @("*.java", "*.xml", "*.sql", "*.html", "*.yaml", "*.yml", "*.properties", "*.md", "*.ps1", "*.sh")
    $excludeDirs = @("audit_runs", "scratch", "build", ".git", ".gradle")

    $files = Get-ChildItem -Path $projectRoot -Recurse -File -Include $scanExtensions | Where-Object {
        $relPath = $_.FullName.Replace($projectRoot, "").TrimStart("\/")
        $skip = $false
        foreach ($ex in $excludeDirs) {
            if ($relPath -like "$ex*" -or $relPath -like "*\$ex\*") { $skip = $true; break }
        }
        if ($_.Name -like "*_KO*") { $skip = $true }
        if ($_.Name -eq "verify_sanitization.ps1" -or $_.Name -eq "build.gradle") { $skip = $true }
        -not $skip
    }

    foreach ($file in $files) {
        $relPath = $file.FullName.Replace($projectRoot, "").TrimStart("\/")
        $lines = [System.IO.File]::ReadAllLines($file.FullName, [System.Text.Encoding]::UTF8)
        for ($i = 0; $i -lt $lines.Length; $i++) {
            $line = $lines[$i]
            foreach ($p in $forbiddenPatterns) {
                if ($line -match $p.Pattern) {
                    $violations.Add("$relPath`:L$($i + 1) [$($p.Name)]: $($line.Trim())")
                }
            }
        }
    }
}

if ($violations.Count -gt 0) {
    Write-Host "`n[FAIL-CLOSED] Sanitization gate detected private environment leaks ($($violations.Count) items):" -ForegroundColor Red
    foreach ($v in $violations) {
        Write-Host "  - $v" -ForegroundColor Red
    }
    Append-AuditLog "SANITIZATION-GATE-FAIL | Violations: $($violations.Count)"
    exit 1
} else {
    Write-Host "[SANITIZATION GATE] ALL PASS: No private environment identifiers detected." -ForegroundColor Green
    Append-AuditLog "SANITIZATION-GATE-PASS | Clean state verified"
    exit 0
}
