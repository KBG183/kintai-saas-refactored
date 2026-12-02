<#
.SYNOPSIS
    Acceptance & Regression Test Suite for qa-profile.json & qa_profile_loader.ps1
.DESCRIPTION
    Verifies ARCH-01 (forbid command_args, enforce preset whitelist),
    ARCH-02 (block traversal, UNC, ADS, and Windows ReparsePoint/Junction escapes),
    and ARCH-03 (.properties and .yaml high-risk routing parity).
#>
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$projectRoot = Split-Path -Parent (Split-Path -Parent $scriptDir)
$loaderPath = Join-Path $scriptDir "qa_profile_loader.ps1"
. $loaderPath

$scratchDir = Join-Path $projectRoot "scratch"
if (-not (Test-Path -LiteralPath $scratchDir)) {
    [void][System.IO.Directory]::CreateDirectory($scratchDir)
}

function Assert-True([bool]$condition, [string]$message) {
    if (-not $condition) {
        throw "ASSERTION FAILED: $message"
    }
}

function Assert-Throws([scriptblock]$action, [string]$expectedPattern, [string]$testName) {
    $threw = $false
    $errMsg = ""
    try {
        & $action
    } catch {
        $threw = $true
        $errMsg = $_.Exception.Message
    }
    if (-not $threw) {
        throw "ASSERTION FAILED [$testName]: Expected exception matching '$expectedPattern', but succeeded."
    }
    if ($errMsg -notmatch $expectedPattern) {
        throw "ASSERTION FAILED [$testName]: Exception '$errMsg' did not match '$expectedPattern'."
    }
}

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host " [QA PROFILE GATE] Running Phase 1 Acceptance Tests" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan

# Test 1: Valid root qa-profile.json + .properties / .yaml parity
$prof = Get-QaProfile -ProjectRoot $projectRoot
Assert-True ($prof.deterministic_gate.preset -ceq "gradle_check") "Preset must be gradle_check"
Assert-True ($prof.ProfileSha256.Length -eq 12) "ProfileSha256 must be 12 chars"
Assert-True (@($prof.target_scope.include_extensions) -contains ".properties") "include_extensions must contain .properties"
Assert-True (@($prof.target_scope.include_extensions) -contains ".yaml") "include_extensions must contain .yaml"
Assert-True (@($prof.funnel.high_risk_patterns) -contains "application*.properties") "high_risk_patterns must contain application*.properties"
Assert-True (@($prof.funnel.high_risk_patterns) -contains "application*.yaml") "high_risk_patterns must contain application*.yaml"
Assert-True (@($prof.sanitization.citation_extensions) -contains "properties") "citation_extensions must contain properties"
Assert-True (@($prof.sanitization.citation_extensions) -contains "yaml") "citation_extensions must contain yaml"
Write-Host "  [PASS] Test 1: Root qa-profile.json schema & .properties/.yaml parity" -ForegroundColor Green

# Test 2 (ARCH-01): Reject command_args and non-whitelisted preset
$badArgsProfile = Join-Path $scratchDir "test_profile_invalid_args.json"
$badPresetProfile = Join-Path $scratchDir "test_profile_invalid_preset.json"
try {
    $badArgsJson = $prof | ConvertTo-Json -Depth 10 | ConvertFrom-Json
    $badArgsJson.deterministic_gate | Add-Member -NotePropertyName "command_args" -NotePropertyValue @("calc.exe") -Force
    [System.IO.File]::WriteAllText($badArgsProfile, ($badArgsJson | ConvertTo-Json -Depth 10), (New-Object System.Text.UTF8Encoding($false)))
    Assert-Throws { Get-QaProfile -ProjectRoot $projectRoot -ProfilePath "scratch/test_profile_invalid_args.json" } "PROFILE_FORBIDDEN_FIELD" "Reject command_args"

    $badPresetJson = $prof | ConvertTo-Json -Depth 10 | ConvertFrom-Json
    $badPresetJson.deterministic_gate.preset = "powershell"
    [System.IO.File]::WriteAllText($badPresetProfile, ($badPresetJson | ConvertTo-Json -Depth 10), (New-Object System.Text.UTF8Encoding($false)))
    Assert-Throws { Get-QaProfile -ProjectRoot $projectRoot -ProfilePath "scratch/test_profile_invalid_preset.json" } "PROFILE_INVALID_PRESET" "Reject invalid preset"
    Write-Host "  [PASS] Test 2: ARCH-01 command_args & preset whitelist enforcement" -ForegroundColor Green
} finally {
    if (Test-Path -LiteralPath $badArgsProfile) { Remove-Item -LiteralPath $badArgsProfile -Force }
    if (Test-Path -LiteralPath $badPresetProfile) { Remove-Item -LiteralPath $badPresetProfile -Force }
}

# Test 3 (ARCH-02): Path traversal, UNC, rooted, ADS, and Windows NTFS Junction escape blocking
Assert-Throws { Resolve-SafeRepoPath -ProjectRoot $projectRoot -RelativePath "..\outside.txt" } "PATH_VALIDATION_FAIL" "Block parent traversal"
Assert-Throws { Resolve-SafeRepoPath -ProjectRoot $projectRoot -RelativePath "\\server\share\file.txt" } "PATH_VALIDATION_FAIL" "Block UNC path"
Assert-Throws { Resolve-SafeRepoPath -ProjectRoot $projectRoot -RelativePath "C:\Windows\System32\drivers\etc\hosts" } "PATH_VALIDATION_FAIL" "Block rooted path"
Assert-Throws { Resolve-SafeRepoPath -ProjectRoot $projectRoot -RelativePath "README.md:ads" } "PATH_VALIDATION_FAIL" "Block NTFS ADS colon"

$extTarget = Join-Path ([System.IO.Path]::GetTempPath()) ("qa_junction_target_" + [guid]::NewGuid().ToString("N").Substring(0, 8))
$junctionPath = Join-Path $scratchDir ("test_junction_escape_" + [guid]::NewGuid().ToString("N").Substring(0, 8))
$junctionRel = "scratch/" + (Split-Path -Leaf $junctionPath) + "/secret.txt"
try {
    [void][System.IO.Directory]::CreateDirectory($extTarget)
    [System.IO.File]::WriteAllText((Join-Path $extTarget "secret.txt"), "outside", (New-Object System.Text.UTF8Encoding($false)))
    $mkOut = & cmd.exe /c "mklink /J `"$junctionPath`" `"$extTarget`" 2>&1"
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to create test junction: $($mkOut -join ' ')"
    }
    Assert-Throws { Resolve-SafeRepoPath -ProjectRoot $projectRoot -RelativePath $junctionRel } "REPARSE_POINT_BLOCKED" "Block Windows NTFS Junction"
    Write-Host "  [PASS] Test 3: ARCH-02 traversal, UNC, rooted, ADS & NTFS Junction blocking" -ForegroundColor Green
} finally {
    if (Test-Path -LiteralPath $junctionPath) {
        & cmd.exe /c "rmdir `"$junctionPath`"" | Out-Null
    }
    if (Test-Path -LiteralPath $extTarget) {
        Remove-Item -LiteralPath $extTarget -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# Test 4 (ARCH-03): Funnel high-risk promotion for .properties and .yaml
$funnelScript = Join-Path $scriptDir "run_funnel_audit.ps1"
$funnelOut = & powershell -NoProfile -ExecutionPolicy Bypass -File $funnelScript -TargetFiles "src/main/resources/application.properties,src/main/resources/application-prod.yaml" -DryRun 2>&1
$funnelExit = $LASTEXITCODE
$funnelText = ($funnelOut -join "`n")
Assert-True ($funnelExit -eq 0) "run_funnel_audit.ps1 -DryRun exited with $funnelExit"
Assert-True ($funnelText -match 'High-Risk Domain Files \(100% L2/L3 Auto-Promote\)\s*:\s*2') "Both .properties and .yaml must be promoted as High-Risk (got: $funnelText)"
Write-Host "  [PASS] Test 4: ARCH-03 .properties & .yaml high-risk funnel promotion" -ForegroundColor Green

# Test 5: Auto ThinkLevel Policy (INFRA_QA + diff_lines + keyword promotion)
$t5a = Resolve-AutoThinkLevel -QaProfile $prof -ProjectRoot $projectRoot -RequestedThinkLevel "auto" -Track "L1" -ChunkName "PAYROLL" -ChunkFiles @("src/main/java/PayrollService.java")
Assert-True (($t5a.Level -ceq "off") -and ($t5a.Reason -ceq "track_l1")) "Test 5a failed: got Level=$($t5a.Level), Reason=$($t5a.Reason)"

$t5b = Resolve-AutoThinkLevel -QaProfile $prof -ProjectRoot $projectRoot -RequestedThinkLevel "auto" -Track "ALL" -ChunkName "INFRA_QA" -ChunkFiles @("tools/scripts/qa_profile_loader.ps1")
Assert-True (($t5b.Level -ceq "low") -and ($t5b.Reason -like "domain:*")) "Test 5b failed: got Level=$($t5b.Level), Reason=$($t5b.Reason)"

$plainRel = "scratch/test_plain_low_risk.txt"
$plainAbs = Join-Path $projectRoot $plainRel
try {
    [System.IO.File]::WriteAllText($plainAbs, "simple helper text", (New-Object System.Text.UTF8Encoding($false)))

    $t5c = Resolve-AutoThinkLevel -QaProfile $prof -ProjectRoot $projectRoot -RequestedThinkLevel "auto" -Track "ALL" -ChunkName "OTHER" -ChunkFiles @($plainRel) -DiffLineCount 10
    Assert-True (($t5c.Level -ceq "off") -and ($t5c.Reason -ceq "low_risk_default")) "Test 5c failed: got Level=$($t5c.Level), Reason=$($t5c.Reason)"

    $t5d = Resolve-AutoThinkLevel -QaProfile $prof -ProjectRoot $projectRoot -RequestedThinkLevel "auto" -Track "ALL" -ChunkName "OTHER" -ChunkFiles @($plainRel) -DiffLineCount 200
    Assert-True (($t5d.Level -ceq "low") -and ($t5d.Reason -like "diff_lines:*")) "Test 5d failed: got Level=$($t5d.Level), Reason=$($t5d.Reason)"
} finally {
    if (Test-Path -LiteralPath $plainAbs) { Remove-Item -LiteralPath $plainAbs -Force }
}

$t5e = Resolve-AutoThinkLevel -QaProfile $prof -ProjectRoot $projectRoot -RequestedThinkLevel "auto" -Track "ALL" -ChunkName "OTHER" -ChunkFiles @("tools/scripts/qa_profile_loader.ps1") -DiffLineCount 5
Assert-True (($t5e.Level -ceq "low") -and ($t5e.Reason -like "keyword:*")) "Test 5e failed: got Level=$($t5e.Level), Reason=$($t5e.Reason)"
Write-Host "  [PASS] Test 5: Auto ThinkLevel policy (L1/INFRA_QA/diff_lines/keyword)" -ForegroundColor Green

# Test 6: Invalid regex, invalid funnel bounds, INFRA_QA prompt, and commit-msg hook script
$badRegexProfile = Join-Path $scratchDir "test_profile_invalid_regex.json"
$badFunnelProfile = Join-Path $scratchDir "test_profile_invalid_funnel.json"
$commitMsgTmp = Join-Path $scratchDir "test_commit_msg.txt"
try {
    $badRxObj = $prof | ConvertTo-Json -Depth 10 | ConvertFrom-Json
    $badRxObj.domains.PAYROLL.path_regex = "[unclosed"
    [System.IO.File]::WriteAllText($badRegexProfile, ($badRxObj | ConvertTo-Json -Depth 10), (New-Object System.Text.UTF8Encoding($false)))
    Assert-Throws { Get-QaProfile -ProjectRoot $projectRoot -ProfilePath "scratch/test_profile_invalid_regex.json" } "PROFILE_INVALID_REGEX" "Reject invalid domain path_regex"

    $badFnObj = $prof | ConvertTo-Json -Depth 10 | ConvertFrom-Json
    $badFnObj.funnel.spot_check_percent = 150
    [System.IO.File]::WriteAllText($badFunnelProfile, ($badFnObj | ConvertTo-Json -Depth 10), (New-Object System.Text.UTF8Encoding($false)))
    Assert-Throws { Get-QaProfile -ProjectRoot $projectRoot -ProfilePath "scratch/test_profile_invalid_funnel.json" } "PROFILE_INVALID_FUNNEL" "Reject invalid spot_check_percent"

    Assert-True (@($prof.domains.INFRA_QA.prompts) -contains "tools/prompts/audit_infra_qa.md") "INFRA_QA must configure audit_infra_qa.md"

    $commitMsgVerifier = Join-Path $scriptDir "verify_commit_msg.ps1"
    [System.IO.File]::WriteAllText($commitMsgTmp, ("feat(qa): " + [string][char]0xD55C + [string][char]0xAE00 + "`n# comment"), (New-Object System.Text.UTF8Encoding($false)))
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $null = & powershell -NoProfile -ExecutionPolicy Bypass -File $commitMsgVerifier -MessageFile $commitMsgTmp 2>&1
    $koExit = $LASTEXITCODE
    $jaMsg = "chore(qa): QA" + ([string][char]0x30D1 + [char]0x30A4 + [char]0x30D7 + [char]0x30E9 + [char]0x30A4 + [char]0x30F3 + [char]0x691C + [char]0x8A3C + [char]0x5F37 + [char]0x5316) + "`n# comment"
    [System.IO.File]::WriteAllText($commitMsgTmp, $jaMsg, (New-Object System.Text.UTF8Encoding($false)))
    $null = & powershell -NoProfile -ExecutionPolicy Bypass -File $commitMsgVerifier -MessageFile $commitMsgTmp 2>&1
    $jaExit = $LASTEXITCODE
    $ErrorActionPreference = $prevEap
    Assert-True ($koExit -ne 0) "verify_commit_msg.ps1 must reject Korean commit messages"
    Assert-True ($jaExit -eq 0) "verify_commit_msg.ps1 must accept Japanese commit messages"
    Write-Host "  [PASS] Test 6: Regex/funnel validation, INFRA_QA prompt & commit-msg gate" -ForegroundColor Green
} finally {
    foreach ($tmp in @($badRegexProfile, $badFunnelProfile, $commitMsgTmp)) {
        if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp -Force }
    }
}

Write-Host "`n[VERDICT: PASS] All 6 Phase 1/2 QA profile acceptance tests passed." -ForegroundColor Green
exit 0
