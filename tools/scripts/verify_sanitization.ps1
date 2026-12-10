<#
.SYNOPSIS
    Deterministic Enterprise Sanitization and Zero-Leak Hard Gate
.DESCRIPTION
    Strictly verifies that no local absolute user paths, private Tailscale CGNAT IPs,
    or forbidden private environment identifiers are present in version control.
    Supports both Full repository inspection and Staged index inspection.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false)]
    [ValidateSet('Staged', 'Full')]
    [string]$Mode = 'Full',

    [Parameter(Mandatory = $false)]
    [switch]$StagedOnly,

    [Parameter(Mandatory = $false)]
    [ValidateNotNullOrEmpty()]
    [string]$TargetDir
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

if ($StagedOnly) {
    $Mode = 'Staged'
}

$utf8 = [System.Text.UTF8Encoding]::new($false, $true)
$excludedDirectories = @('.git', '.gradle', 'build', 'scratch')
$binaryExtensions = @(
    '.exe', '.dll', '.jar', '.png', '.jpg', '.jpeg',
    '.gif', '.zip', '.tar', '.gz', '.class', '.pyc'
)
$rules = [ordered]@{
    WindowsProfile = '(?i)[A-Za-z]:[\\/]+Users[\\/]+'
    UnixProfile    = '(?i)(?:^|[\s"''=:(])/(?:Users|home)/[^\s"''<>]+'
    CgnatAddress   = '(?<!\d)100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d{1,3}\.\d{1,3}(?!\d)'
    MagicDns       = '(?i)\b[a-z0-9-]+\.ts\.net\b'
    LocalUsername  = '(?i)\bklad\x33\b'
    KoreanText     = '[\u1100-\u11FF\u3130-\u318F\uA960-\uA97F\uAC00-\uD7A3\uD7B0-\uD7FF\uFFA0-\uFFDC]'
}
$script:violations = 0
$script:fileNumber = 0

function Test-ScannableFile([string]$relPath) {
    $normalized = $relPath.Replace('\', '/')
    $parts = $normalized.Split('/')
    for ($i = 0; $i -lt $parts.Length - 1; $i++) {
        if ($excludedDirectories -contains $parts[$i]) {
            return $false
        }
    }

    if ($normalized -ceq 'tools/scripts/verify_sanitization.ps1' -or $normalized -ceq 'tools/scripts/test_sanitization_gate.ps1') {
        return $false
    }

    return $binaryExtensions -notcontains [IO.Path]::GetExtension($normalized)
}

function ConvertTo-NativeArgument([string]$value) {
    $escaped = [regex]::Replace($value, '(\\*)"', '$1$1\"')
    $escaped = [regex]::Replace($escaped, '(\\+)$', '$1$1')
    return '"' + $escaped + '"'
}

function Invoke-RepoGit([string[]]$arguments) {
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.FileName = $gitPath
    $argv = @('-C', $projectRoot, '--literal-pathspecs', '--no-pager') + $arguments
    $info.Arguments = ($argv | ForEach-Object { ConvertTo-NativeArgument $_ }) -join ' '
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true

    $info.EnvironmentVariables['GIT_OPTIONAL_LOCKS'] = '0'

    $process = [Diagnostics.Process]::new()
    $buffer = [IO.MemoryStream]::new()
    try {
        $process.StartInfo = $info
        [void]$process.Start()
        $errors = $process.StandardError.ReadToEndAsync()
        $process.StandardOutput.BaseStream.CopyTo($buffer)
        $process.WaitForExit()
        [void]$errors.GetAwaiter().GetResult()

        $LASTEXITCODE = $process.ExitCode
        if ($LASTEXITCODE -ne 0) {
            throw "Git command failed with exit code $LASTEXITCODE."
        }
        return ,$buffer.ToArray()
    }
    finally {
        $buffer.Dispose()
        $process.Dispose()
    }
}

function Get-DecodedContent([byte[]]$bytes) {
    $encoding = $utf8
    $offset = 0
    $wide = $false
    if ($bytes.Length -ge 2 -and (
        ($bytes[0] -eq 255 -and $bytes[1] -eq 254) -or
        ($bytes[0] -eq 254 -and $bytes[1] -eq 255)
    )) {
        $encoding = [Text.UnicodeEncoding]::new(($bytes[0] -eq 254), $false, $true)
        $offset = 2
        $wide = $true
    }
    elseif ([Array]::IndexOf($bytes, [byte]0) -ge 0) {
        if ($bytes.Length % 2 -ne 0) { return }
        $even = 0
        $odd = 0
        for ($i = 0; $i -lt $bytes.Length; $i += 2) {
            if ($bytes[$i] -eq 0) { $even++ }
            if ($bytes[$i + 1] -eq 0) { $odd++ }
        }
        if (($even -gt 0) -eq ($odd -gt 0)) { return }
        $encoding = [Text.UnicodeEncoding]::new(($even -gt 0), $false, $true)
        $wide = $true
    }
    elseif ($bytes.Length -ge 3 -and $bytes[0] -eq 239 -and
        $bytes[1] -eq 187 -and $bytes[2] -eq 191) {
        $offset = 3
    }

    $value = $encoding.GetString($bytes, $offset, $bytes.Length - $offset)
    if ($wide -and $offset -eq 0 -and $value -match '[\x00-\x08\x0B\x0E-\x1F]') {
        return
    }
    return [pscustomobject]@{ Text = $value; Wide = $wide }
}

function Test-Line([string]$line, [int]$number, [bool]$allowKorean) {
    foreach ($name in $rules.Keys) {
        if ($allowKorean -and $name -eq 'KoreanText') { continue }
        if ($line -match $rules[$name]) {
            $script:violations++
            $msg = 'File #{0}, line {1}, rule {2}: <REDACTED>' -f $script:fileNumber, $number, $name
            [Console]::Error.WriteLine($msg)
        }
    }
}

function Test-Text([string]$value, [bool]$allowKorean) {
    $number = 0
    foreach ($line in [regex]::Split($value, '\r\n|\n|\r')) {
        $number++
        Test-Line $line $number $allowKorean
    }
}

function Test-StagedPatch([string]$patch, [bool]$allowKorean) {
    $inHunk = $false
    $number = 0
    foreach ($line in $patch.Split([char]10)) {
        if ($line -match '^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@') {
            $number = [int]$Matches[1]
            $inHunk = $true
            continue
        }
        if (!$inHunk) { continue }
        if ($line.StartsWith('+')) {
            foreach ($part in $line.Substring(1).TrimEnd([char]13).Split([char]13)) {
                Test-Line $part $number $allowKorean
            }
            $number++
        }
        elseif ($line.StartsWith(' ')) {
            $number++
        }
        elseif ($line.StartsWith('diff --git ')) {
            $inHunk = $false
        }
    }
}

function Append-AuditLog([string]$status) {
    $stream = $null
    try {
        $directory = [IO.Path]::Combine($projectRoot, 'audit', 'runs')
        [void][IO.Directory]::CreateDirectory($directory)
        $id = [Guid]::NewGuid().ToString('N')
        $path = [IO.Path]::Combine($directory, "sanitization-$id.json")
        $record = [ordered]@{
            utc = [DateTime]::UtcNow.ToString('o')
            mode = $Mode
            status = $status
            files = $script:fileNumber
            findings = $script:violations
        }
        $data = $utf8.GetBytes((ConvertTo-Json $record -Compress) + "`n")
        $stream = [IO.File]::Open(
            $path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read
        )
        $stream.Write($data, 0, $data.Length)
        $stream.Flush()
    }
    catch {
        [Console]::Error.WriteLine('Warning: audit receipt could not be written.')
    }
    finally {
        if ($null -ne $stream) { $stream.Dispose() }
    }
}

$projectRoot = $null
$status = 'ERROR'
try {
    if (!$PSBoundParameters.ContainsKey('TargetDir')) {
        $TargetDir = Join-Path $PSScriptRoot '../..'
    }
    $projectRoot = (Resolve-Path -LiteralPath $TargetDir).Path
    $gitPath = @(Get-Command git -CommandType Application -ErrorAction Stop)[0].Source

    $prefix = $utf8.GetString((Invoke-RepoGit @('rev-parse', '--show-prefix')))
    if ($prefix.TrimEnd([char]13, [char]10).Length -ne 0) {
        throw 'Target must be the repository root.'
    }

    if ($Mode -eq 'Staged') {
        $argsList = @(
            'diff', '--cached', '--no-renames', '--name-only', '-z',
            '--diff-filter=ACMT', '--'
        )
    }
    else {
        $argsList = @('ls-files', '-z', '--cached', '--others', '--exclude-standard', '--')
    }
    $names = $utf8.GetString((Invoke-RepoGit $argsList))
    foreach ($relative in $names.Split([char]0)) {
        if (!$relative -or !(Test-ScannableFile $relative)) { continue }
        $script:fileNumber++
        $allowKorean = [IO.Path]::GetFileName($relative) -clike '*_KO.md'

        if ($Mode -eq 'Full') {
            $path = [IO.Path]::Combine($projectRoot, $relative)
            if (![IO.File]::Exists($path)) {
                $deleted = Invoke-RepoGit @('ls-files', '--deleted', '-z', '--', $relative)
                if ($deleted.Length -gt 0) { continue }
                throw 'Listed file unavailable.'
            }
            $content = Get-DecodedContent ([IO.File]::ReadAllBytes($path))
            if ($null -ne $content) { Test-Text $content.Text $allowKorean }
            continue
        }

        $blob = Invoke-RepoGit @('cat-file', 'blob', ":$relative")
        $content = Get-DecodedContent $blob
        if ($null -eq $content) { continue }
        if ($content.Wide) {
            Test-Text $content.Text $allowKorean
            continue
        }

        $diff = Invoke-RepoGit @(
            'diff', '--cached', '--no-renames', '--no-color', '--no-ext-diff',
            '--no-textconv', '--unified=0', '--', $relative
        )
        $patch = [Text.Encoding]::UTF8.GetString($diff)
        if ($patch -match '(?m)^Binary files ') {
            Test-Text $content.Text $allowKorean
        }
        else {
            Test-StagedPatch $patch $allowKorean
        }
    }

    # Verify relative markdown links in tracked docs point to non-ignored tracked/untracked files
    $trackedList = $utf8.GetString((Invoke-RepoGit @('ls-files', '-z', '--cached', '--others', '--exclude-standard', '--')))
    $trackedSet = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::OrdinalIgnoreCase)
    foreach ($item in $trackedList.Split([char]0)) {
        if ($item) { [void]$trackedSet.Add($item.Replace('\', '/')) }
    }
    foreach ($relative in $names.Split([char]0)) {
        if (!$relative -or ($relative -notmatch '(?i)\.md$') -or ([IO.Path]::GetFileName($relative) -clike '*_KO.md')) { continue }
        $mdText = $null
        if ($Mode -eq 'Full') {
            $mdPath = [IO.Path]::Combine($projectRoot, $relative)
            if ([IO.File]::Exists($mdPath)) {
                $dec = Get-DecodedContent ([IO.File]::ReadAllBytes($mdPath))
                if ($null -ne $dec) { $mdText = $dec.Text }
            }
        } else {
            $blob = Invoke-RepoGit @('cat-file', 'blob', ":$relative")
            $dec = Get-DecodedContent $blob
            if ($null -ne $dec) { $mdText = $dec.Text }
        }
        if ([string]::IsNullOrEmpty($mdText)) { continue }
        $mdDir = [IO.Path]::GetDirectoryName([IO.Path]::Combine($projectRoot, $relative))
        $matches = [regex]::Matches($mdText, '\[[^\]]+\]\(([^)\s]+)(?:\s+"[^"]*")?\)')
        foreach ($m in $matches) {
            $rawTarget = $m.Groups[1].Value
            if ($rawTarget -match '^(?i)(https?://|mailto:|file://|#)') { continue }
            $pathOnly = ($rawTarget -split '#')[0]
            if ([string]::IsNullOrWhiteSpace($pathOnly)) { continue }
            $resolvedFull = [IO.Path]::GetFullPath([IO.Path]::Combine($mdDir, $pathOnly))
            if (-not $resolvedFull.StartsWith($projectRoot + [IO.Path]::DirectorySeparatorChar, [System.StringComparison]::OrdinalIgnoreCase) -and ($resolvedFull -ine $projectRoot)) {
                $script:violations++
                [Console]::Error.WriteLine(("Broken/escaped link in {0}: {1}" -f $relative, $rawTarget))
                continue
            }
            $repoRel = $resolvedFull.Substring($projectRoot.Length).TrimStart('\', '/').Replace('\', '/')
            if ($repoRel -and (-not $trackedSet.Contains($repoRel)) -and (-not [IO.Directory]::Exists($resolvedFull))) {
                $script:violations++
                [Console]::Error.WriteLine(("Missing or gitignored link target in {0}: {1}" -f $relative, $rawTarget))
            }
        }
    }

    if ($script:violations -gt 0) { $status = 'FAIL' }
    else { $status = 'PASS' }
}
catch {
    [Console]::Error.WriteLine("Sanitization scan could not complete: $_")
}
if ($null -ne $projectRoot) { Append-AuditLog $status }
[Console]::WriteLine("Sanitization $status")
if ($status -eq 'PASS') { exit 0 }
exit 1
