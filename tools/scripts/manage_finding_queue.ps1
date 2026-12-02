<#
.SYNOPSIS
    KINTAI Persistent Finding Queue Manager (manage_finding_queue.ps1) v2.0
.DESCRIPTION
    Manages external audit findings (Qwen, Codex, Claude) in scratch/pending_findings.json.
    Ensures that detected P0/P1 defects are not lost across turns or re-audits without
    explicit, reproducible JUnit or code evidence.
    
    Actions:
      - Register : Adds or updates findings from an external audit JSON report.
      - Resolve  : Marks a finding as RESOLVED with mandatory structured evidence reference.
      - Approve  : Marks the finding queue as author_approved = true.
      - Verify   : Gate check. Fails closed (Exit 1) if any unresolved finding remains
                   or if evidence format/count parity check fails.
      - Status   : Displays current queue summary.
      - Clear    : Removes queue file after confirmed master commit / release.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("Register", "Resolve", "Approve", "Verify", "Status", "Clear")]
    [string]$Action,

    [Parameter(Mandatory = $false)]
    [string]$FindingId = "",

    [Parameter(Mandatory = $false)]
    [string]$Provider = "",

    [Parameter(Mandatory = $false)]
    [string]$Severity = "P1",

    [Parameter(Mandatory = $false)]
    [string]$Rule = "",

    [Parameter(Mandatory = $false)]
    [string]$Description = "",

    [Parameter(Mandatory = $false)]
    [string]$Evidence = "",

    [Parameter(Mandatory = $false)]
    [string]$ReportJsonFile = ""
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$projectRoot = Split-Path -Parent (Split-Path -Parent $scriptDir)
if (-not (Test-Path $projectRoot)) { $projectRoot = (Get-Location).Path }

$scratchDir = Join-Path $projectRoot "scratch"
if (-not (Test-Path $scratchDir)) { New-Item -ItemType Directory -Path $scratchDir -Force | Out-Null }
$queueFile = Join-Path $scratchDir "pending_findings.json"
$dailyLogFile = Join-Path $projectRoot "docs\daily_audit_temp.log"

function Append-AuditLog([string]$entry) {
    try {
        $timestamp = (Get-Date).ToString("yyyy-MM-dd HH:mm:ss")
        $line = "[$timestamp | $entry]"
        [System.IO.File]::AppendAllText($dailyLogFile, "$line`n", [System.Text.Encoding]::UTF8)
    } catch {
        # Fail-silent on log append to not disrupt main transaction
    }
}

function Load-Queue {
    if (Test-Path -LiteralPath $queueFile) {
        $raw = [System.IO.File]::ReadAllText($queueFile, [System.Text.Encoding]::UTF8)
        if (-not [string]::IsNullOrWhiteSpace($raw)) {
            return ($raw | ConvertFrom-Json)
        }
    }
    return [PSCustomObject]@{
        declared_count  = 0
        author_approved = $false
        last_updated    = (Get-Date).ToString("yyyy-MM-ddTHH:mm:ssZ")
        findings        = @()
    }
}

function Save-Queue($queueObj) {
    $queueObj.last_updated = (Get-Date).ToString("yyyy-MM-ddTHH:mm:ssZ")
    $json = $queueObj | ConvertTo-Json -Depth 6
    [System.IO.File]::WriteAllText($queueFile, $json, [System.Text.Encoding]::UTF8)
}

function Test-EvidenceStructure([string]$ev) {
    if ([string]::IsNullOrWhiteSpace($ev)) { return $false }
    # Strict Structured Pattern: [TestClass#method | commit: <sha>] or [path:L<start>-L<end> | commit: <sha>]
    $testPattern = '^\[(?<class>[A-Za-z0-9_.$]+)#(?<method>[A-Za-z0-9_]+)\s*\|\s*commit:\s*(?<commit>[A-Za-z0-9]{7,40}|HEAD)\]$'
    $codePattern = '^\[(?<path>[A-Za-z0-9_.\\/-]+):L?(?<start>\d+)(?:-L?(?<end>\d+))?\s*\|\s*commit:\s*(?<commit>[A-Za-z0-9]{7,40}|HEAD)\]$'

    $commitSha = $null
    if ($ev.Trim() -match $testPattern) {
        $commitSha = $Matches['commit']
    } elseif ($ev.Trim() -match $codePattern) {
        $commitSha = $Matches['commit']
    } else {
        return $false
    }

    $oldEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $null = & git -C $projectRoot rev-parse --verify --quiet "${commitSha}^{commit}" 2>$null
        return ($LASTEXITCODE -eq 0)
    } finally {
        $ErrorActionPreference = $oldEap
    }
}

switch ($Action) {
    "Register" {
        $queue = Load-Queue
        $findingsList = [System.Collections.Generic.List[object]]::new()
        if ($queue.findings) {
            foreach ($item in $queue.findings) { $findingsList.Add($item) }
        }

        # 1. Register from report JSON file if provided (HARNESS-011)
        if ($ReportJsonFile -and (Test-Path -LiteralPath $ReportJsonFile)) {
            $repRaw = [System.IO.File]::ReadAllText($ReportJsonFile, [System.Text.Encoding]::UTF8)
            $repObj = $repRaw | ConvertFrom-Json
            if ($repObj.findings) {
                foreach ($f in $repObj.findings) {
                    $fid = if ($f.finding_id) { $f.finding_id } else { $f.id }
                    if (-not $fid) { $fid = "FINDING-" + [Guid]::NewGuid().ToString().Substring(0, 8).ToUpper() }
                    
                    $existing = $findingsList | Where-Object { $_.id -eq $fid }
                    if ($null -eq $existing) {
                        $newItem = [PSCustomObject]@{
                            id            = $fid
                            provider      = if ($f.provider) { $f.provider } else { $Provider }
                            severity      = if ($f.severity) { $f.severity } else { "P1" }
                            rule          = if ($f.rule) { $f.rule } else { $Rule }
                            description   = if ($f.description) { $f.description } else { $f.scenario }
                            status        = "PENDING"
                            evidence      = ""
                            registered_at = (Get-Date).ToString("yyyy-MM-ddTHH:mm:ssZ")
                            resolved_at   = ""
                        }
                        $findingsList.Add($newItem)
                        Write-Host "[QUEUE] Registered finding from report: $fid ($($newItem.severity))" -ForegroundColor Yellow
                    }
                }
            }
        } elseif ($FindingId) {
            # 2. Register single finding
            $existing = $findingsList | Where-Object { $_.id -eq $FindingId }
            if ($null -eq $existing) {
                $newItem = [PSCustomObject]@{
                    id            = $FindingId
                    provider      = $Provider
                    severity      = $Severity
                    rule          = $Rule
                    description   = $Description
                    status        = "PENDING"
                    evidence      = ""
                    registered_at = (Get-Date).ToString("yyyy-MM-ddTHH:mm:ssZ")
                    resolved_at   = ""
                }
                $findingsList.Add($newItem)
                Write-Host "[QUEUE] Registered single finding: $FindingId ($Severity)" -ForegroundColor Yellow
            }
        }

        $queue.findings = $findingsList.ToArray()
        $queue.declared_count = $findingsList.Count
        $queue.author_approved = $false
        Save-Queue $queue
        Append-AuditLog "QUEUE-REGISTER | Total: $($queue.declared_count) | LastRegistered: $FindingId"
        Write-Host "[QUEUE] Queue updated. Total registered: $($queue.declared_count)" -ForegroundColor Cyan
    }

    "Resolve" {
        if (-not $FindingId) { throw "MISSING_PARAM: -FindingId is required for Resolve action." }
        
        # Enforce Structured Evidence Pattern (HARNESS-010)
        if (-not (Test-EvidenceStructure $Evidence)) {
            Write-Host "[FAIL-CLOSED] Invalid evidence format! Must match structured pattern:" -ForegroundColor Red
            Write-Host "  Example: '[com.example.AttendanceServiceTest#testIdor | commit: abc1234]'" -ForegroundColor Yellow
            Write-Host "  Example: '[src/main/java/Service.java:L42-L50 | commit: abc1234]'" -ForegroundColor Yellow
            throw "INSUFFICIENT_EVIDENCE: Concrete test/commit reference is required. Arbitrary strings rejected."
        }

        $queue = Load-Queue
        $target = $queue.findings | Where-Object { $_.id -eq $FindingId }
        if ($null -eq $target) {
            throw "FINDING_NOT_FOUND: Finding ID '$FindingId' does not exist in queue."
        }
        $target.status = "RESOLVED"
        $target.evidence = $Evidence
        $target.resolved_at = (Get-Date).ToString("yyyy-MM-ddTHH:mm:ssZ")
        Save-Queue $queue
        Append-AuditLog "QUEUE-RESOLVE | FindingId: $FindingId | Evidence: $Evidence"
        Write-Host "[QUEUE] Successfully marked finding as RESOLVED: $FindingId" -ForegroundColor Green
        Write-Host "        Evidence: $Evidence" -ForegroundColor Gray
    }

    "Approve" {
        $queue = Load-Queue
        $queue.author_approved = $true
        Save-Queue $queue
        Append-AuditLog "QUEUE-APPROVE | author_approved = true | TotalFindings: $($queue.declared_count)"
        Write-Host "[QUEUE] Queue author approval granted: author_approved = true" -ForegroundColor Green
    }

    "Verify" {
        Write-Host "==========================================================" -ForegroundColor Cyan
        Write-Host " [FINDING QUEUE GATE] Verifying External Finding Queue" -ForegroundColor Cyan
        Write-Host "==========================================================" -ForegroundColor Cyan

        if (-not (Test-Path -LiteralPath $queueFile)) {
            Write-Host "[FINDING QUEUE GATE] PASS: No pending findings queue found (Clean state)." -ForegroundColor Green
            Append-AuditLog "QUEUE-GATE-PASS | State: Clean"
            exit 0
        }

        $queue = Load-Queue
        $items = @($queue.findings)
        $declaredCount = [int]$queue.declared_count

        if ($declaredCount -ne $items.Count) {
            Write-Host "[FAIL-CLOSED] declared_count ($declaredCount) != actual findings count ($($items.Count))!" -ForegroundColor Red
            Append-AuditLog "QUEUE-GATE-FAIL | CountMismatch: declared=$declaredCount, actual=$($items.Count)"
            exit 1
        }

        if (-not $queue.author_approved) {
            Write-Host "[FAIL-CLOSED] author_approved != true! Explicit author approval is required before promotion." -ForegroundColor Red
            Append-AuditLog "QUEUE-GATE-FAIL | Unapproved: author_approved=false"
            exit 1
        }

        $unresolved = @($items | Where-Object { $_.status -ne "RESOLVED" })
        if ($unresolved.Count -gt 0) {
            Write-Host "[FAIL-CLOSED] $($unresolved.Count) unresolved findings remain in queue:" -ForegroundColor Red
            foreach ($u in $unresolved) {
                Write-Host "  - [$($u.id)] [$($u.severity)] $($u.description)" -ForegroundColor Red
            }
            Append-AuditLog "QUEUE-GATE-FAIL | UnresolvedCount: $($unresolved.Count)"
            exit 1
        }

        $invalidEvidence = @($items | Where-Object { -not (Test-EvidenceStructure $_.evidence) })
        if ($invalidEvidence.Count -gt 0) {
            Write-Host "[FAIL-CLOSED] $($invalidEvidence.Count) resolved findings lack structured test/commit evidence:" -ForegroundColor Red
            foreach ($e in $invalidEvidence) {
                Write-Host "  - [$($e.id)] Invalid evidence format: '$($e.evidence)'" -ForegroundColor Red
            }
            Append-AuditLog "QUEUE-GATE-FAIL | InvalidEvidenceCount: $($invalidEvidence.Count)"
            exit 1
        }

        Write-Host "[FINDING QUEUE GATE] ALL PASS: All $($items.Count) findings are RESOLVED with structured test evidence." -ForegroundColor Green
        Append-AuditLog "QUEUE-GATE-PASS | ResolvedAll: $($items.Count) findings verified"
        exit 0
    }

    "Status" {
        if (-not (Test-Path -LiteralPath $queueFile)) {
            Write-Host "[QUEUE STATUS] No queue file found (Clean)." -ForegroundColor Green
            exit 0
        }
        $queue = Load-Queue
        $items = @($queue.findings)
        Write-Host "==========================================================" -ForegroundColor Cyan
        Write-Host " [EXTERNAL FINDING QUEUE STATUS]" -ForegroundColor Cyan
        Write-Host " Declared Count   : $($queue.declared_count)" -ForegroundColor Cyan
        Write-Host " Author Approved  : $($queue.author_approved)" -ForegroundColor Cyan
        Write-Host " Last Updated     : $($queue.last_updated)" -ForegroundColor Cyan
        Write-Host "----------------------------------------------------------" -ForegroundColor Cyan
        foreach ($f in $items) {
            $color = if ($f.status -eq "RESOLVED") { "Green" } else { "Yellow" }
            Write-Host " - [$($f.id)] [$($f.severity)] Status: $($f.status)" -ForegroundColor $color
            Write-Host "   Description: $($f.description)" -ForegroundColor Gray
            if ($f.evidence) { Write-Host "   Evidence   : $($f.evidence)" -ForegroundColor Gray }
        }
        Write-Host "==========================================================" -ForegroundColor Cyan
    }

    "Clear" {
        if (Test-Path -LiteralPath $queueFile) {
            Remove-Item $queueFile -Force
            Append-AuditLog "QUEUE-CLEAR | Removed queue file"
            Write-Host "[QUEUE] Removed pending findings queue file." -ForegroundColor Green
        }
    }
}
