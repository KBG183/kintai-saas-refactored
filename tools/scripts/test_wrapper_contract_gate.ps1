<#
.SYNOPSIS
    Regression Gate for PowerShell AI Wrapper Parameter Forwarding (call_qwen.ps1 & call_ai.ps1)
.DESCRIPTION
    Verifies -NoContract, RequireJson, HERMES-CONTRACT-v2 injection, and non-zero exit propagation
    using an isolated child process and per-run mock QUALITY_ENGINE_ROOT without network calls.
#>
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$projectRoot = Split-Path -Parent (Split-Path -Parent $scriptDir)
$callQwenPath = Join-Path $scriptDir "call_qwen.ps1"
$callAiPath = Join-Path $scriptDir "call_ai.ps1"

function Assert-True([bool]$Condition, [string]$Message) {
    if (-not $Condition) {
        throw "ASSERTION FAILED: $Message"
    }
}

$psExe = if ($IsLinux -or $IsMacOS) { "pwsh" } else { "powershell.exe" }
$mockRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("wrapper_gate_" + [System.Guid]::NewGuid().ToString("N"))
$promptPath = Join-Path $mockRoot "sample_prompt.txt"
$recordFile = Join-Path $mockRoot "captured_args.json"
$mockCallAi = Join-Path $mockRoot "call_ai.ps1"

try {
    [void][System.IO.Directory]::CreateDirectory($mockRoot)
    [System.IO.File]::WriteAllText($promptPath, "Sample audit prompt.", (New-Object System.Text.UTF8Encoding($false)))

    # Strict parameter contract in dummy engine call_ai.ps1 (no RemainingArgs swallow)
    $dummyEngineScript = @'
[CmdletBinding(PositionalBinding = $false)]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("Codex", "Claude", "Qwen")]
    [string]$Provider,

    [Parameter(Mandatory = $false)]
    [string]$ProjectRoot = "",

    [Parameter(Mandatory = $false)]
    [bool]$RequireJson = $true,

    [Parameter(Mandatory = $false)]
    [switch]$NoContract,

    [Parameter(Mandatory = $false)]
    [int]$TimeoutSeconds = 300,

    [Parameter(Mandatory = $false)]
    [string]$ThinkLevel = "off",

    [Parameter(Mandatory = $false)]
    [string]$Prompt = "",

    [Parameter(Mandatory = $false)]
    [string]$PromptFile = ""
)
$ErrorActionPreference = 'Stop'
$promptBody = if ($PromptFile -and (Test-Path -LiteralPath $PromptFile)) {
    [System.IO.File]::ReadAllText($PromptFile, [System.Text.Encoding]::UTF8)
} else {
    $Prompt
}
$payload = [ordered]@{
    Provider       = $Provider
    RequireJson    = $RequireJson
    NoContract     = [bool]$NoContract
    TimeoutSeconds = $TimeoutSeconds
    ThinkLevel     = $ThinkLevel
    HasContract    = ($promptBody -match 'HERMES-CONTRACT-v2')
} | ConvertTo-Json -Compress
[System.IO.File]::WriteAllText($env:WRAPPER_GATE_RECORD, $payload, (New-Object System.Text.UTF8Encoding($false)))
if ($env:WRAPPER_GATE_FORCE_EXIT -eq "1") {
    exit 1
}
exit 0
'@
    [System.IO.File]::WriteAllText($mockCallAi, $dummyEngineScript, (New-Object System.Text.UTF8Encoding($false)))

    function Invoke-IsolatedWrapper([string]$WrapperFile, [string[]]$ArgsList, [string]$ForceExit = "0") {
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $psExe
        $psi.WorkingDirectory = $projectRoot
        $psi.UseShellExecute = $false
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $true
        $psi.Environment["QUALITY_ENGINE_ROOT"] = $mockRoot
        $psi.Environment["WRAPPER_GATE_RECORD"] = $recordFile
        $psi.Environment["WRAPPER_GATE_FORCE_EXIT"] = $ForceExit
        $argStr = "-NoProfile -NonInteractive -ExecutionPolicy Bypass -File `"$WrapperFile`" " + ($ArgsList -join " ")
        $psi.Arguments = $argStr
        $p = [System.Diagnostics.Process]::Start($psi)
        $out = $p.StandardOutput.ReadToEnd()
        $err = $p.StandardError.ReadToEnd()
        $p.WaitForExit()
        return @{ ExitCode = $p.ExitCode; StdOut = $out; StdErr = $err }
    }

    # Case 1: call_qwen.ps1 -NoContract
    $r1 = Invoke-IsolatedWrapper $callQwenPath @("-PromptFile", "`"$promptPath`"", "-NoContract", "-TimeoutSeconds", "90")
    Assert-True ($r1.ExitCode -eq 0) "Case 1 failed (exit=$($r1.ExitCode)): $($r1.StdErr) $($r1.StdOut)"
    $c1 = [System.IO.File]::ReadAllText($recordFile, [System.Text.Encoding]::UTF8) | ConvertFrom-Json
    Assert-True ($c1.Provider -eq "Qwen") "Case 1 Provider must be Qwen"
    Assert-True ($c1.RequireJson -eq $false) "Case 1 RequireJson must be false"
    Assert-True ($c1.NoContract -eq $true) "Case 1 NoContract must be true"
    Assert-True ($c1.HasContract -eq $false) "Case 1 must not inject HERMES-CONTRACT-v2"

    # Case 2: call_qwen.ps1 default contract mode
    $r2 = Invoke-IsolatedWrapper $callQwenPath @("-PromptFile", "`"$promptPath`"")
    Assert-True ($r2.ExitCode -eq 0) "Case 2 failed (exit=$($r2.ExitCode)): $($r2.StdErr) $($r2.StdOut)"
    $c2 = [System.IO.File]::ReadAllText($recordFile, [System.Text.Encoding]::UTF8) | ConvertFrom-Json
    Assert-True ($c2.NoContract -eq $false) "Case 2 NoContract must be false"
    Assert-True ($c2.HasContract -eq $true) "Case 2 must inject HERMES-CONTRACT-v2"

    # Case 3: call_ai.ps1 -Provider Qwen -NoContract
    $r3 = Invoke-IsolatedWrapper $callAiPath @("-Provider", "Qwen", "-PromptFile", "`"$promptPath`"", "-NoContract")
    Assert-True ($r3.ExitCode -eq 0) "Case 3 failed (exit=$($r3.ExitCode)): $($r3.StdErr) $($r3.StdOut)"
    $c3 = [System.IO.File]::ReadAllText($recordFile, [System.Text.Encoding]::UTF8) | ConvertFrom-Json
    Assert-True ($c3.NoContract -eq $true) "Case 3 NoContract must be true"

    # Case 4: Non-zero exit code propagation
    $r4 = Invoke-IsolatedWrapper $callQwenPath @("-PromptFile", "`"$promptPath`"", "-NoContract") "1"
    Assert-True ($r4.ExitCode -eq 1) "Case 4 must propagate non-zero exit code"

    Write-Host "[WRAPPER CONTRACT GATE] ALL 4 ASSERTION SUITES PASSED" -ForegroundColor Green
} finally {
    if (Test-Path -LiteralPath $mockRoot) {
        Remove-Item -LiteralPath $mockRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}
exit 0
