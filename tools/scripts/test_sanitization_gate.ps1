<#
.SYNOPSIS
    Sanitization Gate Regression and Verification Test Suite (SG-12)
.DESCRIPTION
    Creates isolated temporary Git fixtures and verifies that verify_sanitization.ps1
    correctly detects and blocks leaks across Windows/Unix paths, CGNAT IPs, MagicDNS,
    local usernames, UTF-16, untracked/staged diffs, and enforces proper redaction.
#>
[CmdletBinding()]
param()

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$gate = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'verify_sanitization.ps1')).Path
$engine = (Get-Process -Id $PID).Path
$root = Join-Path ([IO.Path]::GetTempPath()) ('gate-test-' + [guid]::NewGuid().ToString('N'))
$repo = Join-Path $root 'fixture_repo'
$utf8 = [Text.UTF8Encoding]::new($false)
$userToken = 'KLaD' + '3'
$hangul = [string][char]0xAC00
$script:checks = 0

function Write-Fixture([string]$name, [string]$value, [Text.Encoding]$encoding = $utf8) {
    $path = Join-Path $repo $name
    [void][IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($path))
    [IO.File]::WriteAllText($path, $value, $encoding)
}

function Invoke-FixtureGit([string[]]$arguments) {
    & git -C $repo @arguments | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Fixture Git operation failed.' }
}

function Assert-Gate(
    [string]$mode, [string]$expected, [string]$label, [string]$target = $repo
) {
    $prevEAP = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $allOutput = @(& $engine -NoProfile -NonInteractive -ExecutionPolicy Bypass `
            -File $gate -Mode $mode -TargetDir $target 2>&1 | ForEach-Object { "$_" })
        $code = $LASTEXITCODE
        $output = $allOutput -join "`n"
        $wantedCode = 1
        if ($expected -eq 'PASS') { $wantedCode = 0 }
        if ($code -ne $wantedCode -or ($output -notmatch "Sanitization $expected")) {
            throw "Unexpected verdict for ${label} (${mode}). Exit: $code, Wanted: $wantedCode, Output: $output"
        }
        if ($expected -eq 'FAIL' -and $output -notmatch '<REDACTED>') {
            throw "Missing redaction for $label."
        }
        foreach ($private in @($userToken, 'PRIVATE_MARKER')) {
            if ($output.IndexOf($private, [StringComparison]::OrdinalIgnoreCase) -ge 0) {
                throw "Diagnostic disclosure for ${label}: leaked raw token in output."
            }
        }
        $script:checks++
    }
    finally {
        $ErrorActionPreference = $prevEAP
    }
}

[void][IO.Directory]::CreateDirectory($repo)
$passed = $false
try {
    $manifestPath = Join-Path $PSScriptRoot '../../project_manifest.json'
    $manifestRules = (Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json).sanitization.forbidden_patterns
    $quotedCases = @(
        @{ Line = 'spring.datasource.password="fixture only"'; Detected = $true },
        @{ Line = "secret: 'fixture only'"; Detected = $true },
        @{ Line = '{"password":"fixture only"}'; Detected = $true },
        @{ Line = 'spring.datasource.password="${DB_PASSWORD}"'; Detected = $false },
        @{ Line = '{"secret":"${SECRET_NAME}"}'; Detected = $false },
        @{ Line = 'secret: ""'; Detected = $false }
    )
    for ($i = 0; $i -lt $quotedCases.Count; $i++) {
        $case = $quotedCases[$i]
        $matchesRule = @($manifestRules | Where-Object { $case.Line -match $_ }).Count -gt 0
        if ($matchesRule -ne $case.Detected) { throw "Unexpected manifest pattern verdict for fixture $i." }
        $script:checks++
    }

    Invoke-FixtureGit @('init', '-q')
    Write-Fixture '.gitignore' "/audit/`n"
    Write-Fixture 'baseline.txt' "original`n"
    Invoke-FixtureGit @('add', '--', '.gitignore', 'baseline.txt')
    Invoke-FixtureGit @(
        '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
        '-c', 'commit.gpgsign=false', 'commit', '-qm', 'baseline'
    )

    $win = 'D:' + '\\Users\\PRIVATE_MARKER'
    $unix = 'value=' + '/ho' + 'me/PRIVATE_MARKER'
    $dns = 'PRIVATE_MARKER ' + 'host-name.' + 'ts.net'
    $cases = @(
        @{ Name = 'buildSrc/example.gradle'; Content = ('++ ' + $userToken) },
        @{ Name = 'scratchpad/example.json'; Content = $win },
        @{ Name = 'build.gradle'; Content = $unix },
        @{ Name = '.env'; Content = $dns },
        @{ Name = 'nested/settings.toml'; Content = ('100.' + '64.0.1') },
        @{ Name = 'nested/settings.conf'; Content = ('100.' + '127.255.255') },
        @{ Name = 'arbitrary_KO.ini'; Content = $hangul },
        @{ Name = 'translation_KO.md'; Content = $userToken },
        @{ Name = 'copy/verify_sanitization.ps1'; Content = $userToken },
        @{ Name = 'script.sh'; Content = ('x="' + '/Us' + 'ers/PRIVATE_MARKER') },
        @{ Name = 'script.bat'; Content = ('z:' + '/Users/PRIVATE_MARKER') }
    )

    foreach ($case in $cases) {
        $name = $case.Name
        Write-Fixture $name ($case.Content + "`n")
        Assert-Gate Full FAIL "untracked $name"
        Invoke-FixtureGit @('add', '--', $name)
        Write-Fixture $name "clean`n"
        Assert-Gate Staged FAIL "index $name"
        Assert-Gate Full PASS "working tree $name"
        Invoke-FixtureGit @('rm', '-q', '--cached', '-f', '--', $name)
        [IO.File]::Delete((Join-Path $repo $name))
    }

    foreach ($encoding in @(
        [Text.UnicodeEncoding]::new($false, $true),
        [Text.UnicodeEncoding]::new($true, $true),
        [Text.UnicodeEncoding]::new($false, $false),
        [Text.UnicodeEncoding]::new($true, $false)
    )) {
        Write-Fixture 'encoded.txt' "header`n$userToken`n" $encoding
        Invoke-FixtureGit @('add', '--', 'encoded.txt')
        Assert-Gate Full FAIL 'UTF-16 disk'
        Assert-Gate Staged FAIL 'UTF-16 index'
        Invoke-FixtureGit @('rm', '-q', '-f', '--', 'encoded.txt')
    }

    Write-Fixture 'manual_KO.md' $hangul
    $jamo = [string][char]0x1100
    Write-Fixture 'jamo_leak.txt' $jamo
    Assert-Gate Full FAIL 'Hangul Jamo untracked'
    Invoke-FixtureGit @('add', '--', 'jamo_leak.txt')
    Assert-Gate Staged FAIL 'Hangul Jamo staged'
    Invoke-FixtureGit @('rm', '-q', '-f', '--', 'jamo_leak.txt')
    Write-Fixture 'sub/build/ignored.txt' $userToken
    Write-Fixture 'scratch/ignored.txt' $userToken
    Write-Fixture 'tools/scripts/verify_sanitization.ps1' $userToken
    Write-Fixture 'image.png' $userToken
    Write-Fixture 'boundaries.txt' (
        '100.' + '63.0.1 100.' + '128.0.1 prefix' + $userToken + 'suffix'
    )
    [IO.File]::WriteAllBytes(
        (Join-Path $repo 'binary.unknown'),
        [byte[]](@(0, 0, 255, 1) + $utf8.GetBytes($userToken))
    )
    Invoke-FixtureGit @('add', '-A')
    Assert-Gate Full PASS 'clean exclusions and token boundaries'
    Assert-Gate Staged PASS 'clean exclusions and token boundaries'

    # Commit a preexisting finding, then stage an unrelated clean addition.
    Write-Fixture 'history.txt' "$userToken`n"
    Invoke-FixtureGit @('add', '--', 'history.txt')
    Invoke-FixtureGit @(
        '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
        '-c', 'commit.gpgsign=false', 'commit', '-qm', 'history fixture'
    )
    Write-Fixture 'history.txt' "$userToken`nclean addition`n"
    Invoke-FixtureGit @('add', '--', 'history.txt')
    Assert-Gate Staged PASS 'unchanged historical line'
    Assert-Gate Full FAIL 'historical line in full scan'

    Assert-Gate Staged ERROR 'nonrepository staged' $root
    Assert-Gate Full ERROR 'nonrepository full' $root

    $passed = $true
}
finally {
    if ($passed) {
        $actual = [IO.Path]::GetFullPath($root)
        $parent = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\', '/')
        if ([IO.Path]::GetDirectoryName($actual) -eq $parent -and
            [IO.Path]::GetFileName($actual) -match '^gate-test-[0-9a-f]{32}$') {
            Remove-Item -LiteralPath $actual -Recurse -Force -ErrorAction SilentlyContinue
        }
    }
}
Write-Host "PASS: $script:checks sanitization gate regression checks completed successfully." -ForegroundColor Green
