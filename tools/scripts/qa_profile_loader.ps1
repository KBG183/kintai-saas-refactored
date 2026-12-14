<#
.SYNOPSIS
    QA Profile Loader & Trust-Boundary Path/Preset Guard (qa_profile_loader.ps1)
.DESCRIPTION
    Provides Fail-Closed loading and validation for declarative qa-profile.json:
    - Rejects forbidden command_args and restricts deterministic_gate.preset to a safe whitelist.
    - Blocks rooted, UNC, device, drive/ADS colon, '..' traversal, and Windows ReparsePoint paths.
    - Executes whitelisted deterministic gate presets safely without shell string interpolation.
#>

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

function Resolve-SafeRepoPath {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $true)]
        [string]$ProjectRoot,

        [Parameter(Mandatory = $true)]
        [string]$RelativePath,

        [Parameter(Mandatory = $false)]
        [switch]$MustExist
    )

    if ([string]::IsNullOrWhiteSpace($RelativePath)) {
        throw "PATH_VALIDATION_FAIL: Relative path cannot be empty."
    }

    $trimmed = $RelativePath.Trim()
    if ($trimmed.StartsWith('\\') -or $trimmed.StartsWith('//')) {
        throw "PATH_VALIDATION_FAIL: UNC or network paths are forbidden ($trimmed)."
    }
    if ($trimmed -match ':') {
        throw "PATH_VALIDATION_FAIL: Drive letters, device prefixes, and alternate data streams are forbidden ($trimmed)."
    }
    if ([System.IO.Path]::IsPathRooted($trimmed)) {
        throw "PATH_VALIDATION_FAIL: Rooted paths are forbidden ($trimmed)."
    }

    $segments = @($trimmed -split '[/\\]' | Where-Object { $_ -ne '' })
    if ($segments -contains '..') {
        throw "PATH_VALIDATION_FAIL: Parent directory traversal ('..') is forbidden ($trimmed)."
    }

    $rootFull = [System.IO.Path]::GetFullPath($ProjectRoot).TrimEnd('\', '/')
    $rootPrefix = $rootFull + [System.IO.Path]::DirectorySeparatorChar
    $candidate = [System.IO.Path]::GetFullPath((Join-Path $rootFull $trimmed))

    $inRoot = $candidate.Equals($rootFull, [System.StringComparison]::OrdinalIgnoreCase) -or
              $candidate.StartsWith($rootPrefix, [System.StringComparison]::OrdinalIgnoreCase)
    if (-not $inRoot) {
        throw "PATH_VALIDATION_FAIL: Resolved path escapes repository root ($trimmed -> $candidate)."
    }

    # Walk every existing segment from root to target and block Windows ReparsePoints (junctions/symlinks)
    $current = $rootFull
    foreach ($seg in $segments) {
        if ($seg -eq '.') { continue }
        $current = Join-Path $current $seg
        if ([System.IO.File]::Exists($current) -or [System.IO.Directory]::Exists($current)) {
            $attrs = [System.IO.File]::GetAttributes($current)
            if (($attrs -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
                throw "REPARSE_POINT_BLOCKED: Reparse point / junction / symlink detected at '$current'."
            }
        }
    }

    if ($MustExist -and -not (Test-Path -LiteralPath $candidate)) {
        throw "PATH_NOT_FOUND: Required repository path does not exist ($trimmed)."
    }

    return $candidate
}

function Get-QaProfile {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $true)]
        [string]$ProjectRoot,

        [Parameter(Mandatory = $false)]
        [string]$ProfilePath = ""
    )

    $rootFull = [System.IO.Path]::GetFullPath($ProjectRoot).TrimEnd('\', '/')
    if ([string]::IsNullOrWhiteSpace($ProfilePath)) {
        $resolvedProfile = Resolve-SafeRepoPath -ProjectRoot $rootFull -RelativePath "qa-profile.json" -MustExist
    } else {
        $trimmedProf = $ProfilePath.Trim()
        if ([System.IO.Path]::IsPathRooted($trimmedProf)) {
            $rootPrefix = $rootFull + [System.IO.Path]::DirectorySeparatorChar
            $fullProf = [System.IO.Path]::GetFullPath($trimmedProf)
            if (-not $fullProf.StartsWith($rootPrefix, [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "PROFILE_PATH_INVALID: Profile path must reside inside repository root ($trimmedProf)."
            }
            $relProf = $fullProf.Substring($rootPrefix.Length)
            $resolvedProfile = Resolve-SafeRepoPath -ProjectRoot $rootFull -RelativePath $relProf -MustExist
        } else {
            $resolvedProfile = Resolve-SafeRepoPath -ProjectRoot $rootFull -RelativePath $trimmedProf -MustExist
        }
    }

    $rawJson = [System.IO.File]::ReadAllText($resolvedProfile, [System.Text.Encoding]::UTF8)
    $profile = $rawJson | ConvertFrom-Json -ErrorAction Stop
    if ($null -eq $profile) {
        throw "PROFILE_PARSE_FAIL: Empty or invalid JSON in $resolvedProfile."
    }

    # Validate deterministic_gate (ARCH-01: forbid command_args, enforce preset whitelist)
    if ($null -eq $profile.PSObject.Properties['deterministic_gate'] -or $null -eq $profile.deterministic_gate) {
        throw "PROFILE_INVALID: Missing required 'deterministic_gate' section."
    }
    $gate = $profile.deterministic_gate
    if ($null -ne $gate.PSObject.Properties['command_args']) {
        throw "PROFILE_FORBIDDEN_FIELD: command_args is not permitted; use whitelisted preset only."
    }
    $allowedPresets = @("gradle_check", "maven_test", "pytest", "npm_test")
    $presetVal = "$($gate.preset)".Trim()
    if ($presetVal -notin $allowedPresets) {
        throw "PROFILE_INVALID_PRESET: Unsupported deterministic_gate.preset '$presetVal'. Allowed: $($allowedPresets -join ', ')."
    }
    $timeoutVal = [int]$gate.timeout_seconds
    if ($timeoutVal -lt 10 -or $timeoutVal -gt 1800) {
        throw "PROFILE_INVALID_TIMEOUT: deterministic_gate.timeout_seconds ($timeoutVal) must be within 10..1800."
    }

    # Validate target_scope, funnel, sanitization required arrays
    if ($null -eq $profile.PSObject.Properties['target_scope'] -or @($profile.target_scope.include_extensions).Count -eq 0) {
        throw "PROFILE_INVALID: target_scope.include_extensions must be a non-empty array."
    }
    if ($null -eq $profile.PSObject.Properties['funnel'] -or @($profile.funnel.high_risk_patterns).Count -eq 0) {
        throw "PROFILE_INVALID: funnel.high_risk_patterns must be a non-empty array."
    }
    if ($null -ne $profile.funnel.PSObject.Properties['max_batch_files']) {
        $mbf = [int]$profile.funnel.max_batch_files
        if ($mbf -lt 1 -or $mbf -gt 50) {
            throw "PROFILE_INVALID_FUNNEL: funnel.max_batch_files ($mbf) must be within 1..50."
        }
    }
    if ($null -ne $profile.funnel.PSObject.Properties['max_batch_chars']) {
        $mbc = [int]$profile.funnel.max_batch_chars
        if ($mbc -lt 1000 -or $mbc -gt 100000) {
            throw "PROFILE_INVALID_FUNNEL: funnel.max_batch_chars ($mbc) must be within 1000..100000."
        }
    }
    if ($null -ne $profile.funnel.PSObject.Properties['spot_check_percent']) {
        $scp = [int]$profile.funnel.spot_check_percent
        if ($scp -lt 0 -or $scp -gt 100) {
            throw "PROFILE_INVALID_FUNNEL: funnel.spot_check_percent ($scp) must be within 0..100."
        }
    }
    if ($null -eq $profile.PSObject.Properties['sanitization'] -or @($profile.sanitization.citation_extensions).Count -eq 0) {
        throw "PROFILE_INVALID: sanitization.citation_extensions must be a non-empty array."
    }
    if ($null -ne $profile.PSObject.Properties['output_contract_prompt'] -and -not [string]::IsNullOrWhiteSpace("$($profile.output_contract_prompt)")) {
        $null = Resolve-SafeRepoPath -ProjectRoot $rootFull -RelativePath "$($profile.output_contract_prompt)" -MustExist
    }

    # Validate domains and referenced prompt / fallback paths
    if ($null -eq $profile.PSObject.Properties['domains'] -or $null -eq $profile.domains) {
        throw "PROFILE_INVALID: Missing required 'domains' section."
    }
    $allowedThink = @("off", "low", "medium", "xhigh")
    foreach ($dProp in $profile.domains.PSObject.Properties) {
        $dObj = $dProp.Value
        if ($null -eq $dObj) { throw "PROFILE_INVALID: Domain '$($dProp.Name)' is null." }
        if ($null -ne $dObj.PSObject.Properties['path_regex'] -and -not [string]::IsNullOrWhiteSpace("$($dObj.path_regex)")) {
            try {
                $null = [regex]::new("$($dObj.path_regex)", [System.Text.RegularExpressions.RegexOptions]::None, [TimeSpan]::FromSeconds(2))
            } catch {
                throw "PROFILE_INVALID_REGEX: Domain '$($dProp.Name).path_regex' is invalid ($($_.Exception.Message))."
            }
        }
        if ($null -ne $dObj.PSObject.Properties['prompts'] -and $null -ne $dObj.prompts) {
            foreach ($pRel in @($dObj.prompts)) {
                $null = Resolve-SafeRepoPath -ProjectRoot $rootFull -RelativePath "$pRel" -MustExist
            }
        }
        if ($null -ne $dObj.PSObject.Properties['fallback_file'] -and -not [string]::IsNullOrWhiteSpace("$($dObj.fallback_file)")) {
            $null = Resolve-SafeRepoPath -ProjectRoot $rootFull -RelativePath "$($dObj.fallback_file)"
        }
        foreach ($tField in @('think_level_l1', 'think_level_l2')) {
            if ($null -ne $dObj.PSObject.Properties[$tField]) {
                $tv = "$($dObj.$tField)".Trim()
                if ($tv -notin $allowedThink) {
                    throw "PROFILE_INVALID_THINK: Domain '$($dProp.Name).$tField' has invalid think level '$tv'."
                }
            }
        }
    }

    # Validate models section (prevent silent [int]$null -> 0 or empty model tags)
    if ($null -eq $profile.PSObject.Properties['models'] -or $null -eq $profile.models) {
        throw "PROFILE_INVALID: Missing required 'models' section."
    }
    if ($null -ne $profile.models.PSObject.Properties['qwen_model']) {
        $qm = "$($profile.models.qwen_model)".Trim()
        if ([string]::IsNullOrWhiteSpace($qm) -or $qm.ToLowerInvariant() -eq 'auto') {
            throw "PROFILE_INVALID_MODELS: models.qwen_model cannot be empty or 'auto'; omit it to inherit the engine default."
        }
    }
    foreach ($mField in @('claude_model', 'codex_default_model', 'codex_high_risk_model')) {
        if ($null -eq $profile.models.PSObject.Properties[$mField] -or [string]::IsNullOrWhiteSpace("$($profile.models.$mField)")) {
            throw "PROFILE_INVALID_MODELS: models.$mField must be a non-empty string."
        }
    }
    $numCtxVal = if ($null -ne $profile.models.PSObject.Properties['num_ctx']) { [int]$profile.models.num_ctx } else { 0 }
    if ($numCtxVal -lt 4096 -or $numCtxVal -gt 131072) {
        throw "PROFILE_INVALID_MODELS: models.num_ctx ($numCtxVal) must be within 4096..131072."
    }

    # Validate cross_role receipt path
    if ($null -ne $profile.PSObject.Properties['cross_role'] -and $null -ne $profile.cross_role) {
        if ($null -ne $profile.cross_role.PSObject.Properties['mode2_receipt_path'] -and
            -not [string]::IsNullOrWhiteSpace("$($profile.cross_role.mode2_receipt_path)")) {
            $null = Resolve-SafeRepoPath -ProjectRoot $rootFull -RelativePath "$($profile.cross_role.mode2_receipt_path)"
        }
    }

    # Validate optional think_auto_policy
    if ($null -ne $profile.PSObject.Properties['think_auto_policy'] -and $null -ne $profile.think_auto_policy) {
        $tap = $profile.think_auto_policy
        if ($null -ne $tap.PSObject.Properties['promote_diff_lines_threshold']) {
            $thr = [int]$tap.promote_diff_lines_threshold
            if ($thr -lt 10 -or $thr -gt 5000) {
                throw "PROFILE_INVALID_THINK_POLICY: promote_diff_lines_threshold ($thr) must be within 10..5000."
            }
        }
        if ($null -ne $tap.PSObject.Properties['promote_keywords'] -and $null -ne $tap.promote_keywords) {
            if ($tap.promote_keywords -isnot [array]) {
                throw "PROFILE_INVALID_THINK_POLICY: promote_keywords must be an array."
            }
        }
    }

    # Validate optional local_tuning
    if ($null -ne $profile.PSObject.Properties['local_tuning'] -and $null -ne $profile.local_tuning) {
        $lt = $profile.local_tuning
        foreach ($npField in @('stage1_num_predict', 'l1_num_predict', 'l2_num_predict', 'skeptic_num_predict')) {
            if ($null -ne $lt.PSObject.Properties[$npField]) {
                $npVal = [int]$lt.$npField
                if ($npVal -lt 128 -or $npVal -gt 16384) {
                    throw "PROFILE_INVALID_TUNING: local_tuning.$npField ($npVal) must be within 128..16384."
                }
            }
        }
    }

    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $hashBytes = $sha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($rawJson))
        $profileSha = ([System.BitConverter]::ToString($hashBytes).Replace("-", "").ToLowerInvariant()).Substring(0, 12)
    } finally {
        $sha.Dispose()
    }

    $profile | Add-Member -NotePropertyName "ProfileSha256" -NotePropertyValue $profileSha -Force
    $profile | Add-Member -NotePropertyName "ProfileFullPath" -NotePropertyValue $resolvedProfile -Force
    return $profile
}

function Invoke-DeterministicGatePreset {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $true)]
        [string]$ProjectRoot,

        [Parameter(Mandatory = $true)]
        [string]$Preset,

        [Parameter(Mandatory = $false)]
        [int]$TimeoutSeconds = 300
    )

    $allowedPresets = @("gradle_check", "maven_test", "pytest", "npm_test")
    if ($Preset -notin $allowedPresets) {
        throw "UNSUPPORTED_GATE_PRESET: $Preset"
    }

    $rootFull = [System.IO.Path]::GetFullPath($ProjectRoot)
    $isWin = ($env:OS -eq 'Windows_NT')
    $fileName = ""
    $argStr = ""
    switch ($Preset) {
        "gradle_check" {
            if ($isWin) {
                $fileName = "cmd.exe"
                $argStr = "/c gradlew.bat check --no-daemon --quiet"
            } else {
                $fileName = "./gradlew"
                $argStr = "check --no-daemon --quiet"
            }
        }
        "maven_test" { $fileName = "mvn"; $argStr = "-B test" }
        "pytest"     { $fileName = "pytest"; $argStr = "-q" }
        "npm_test"   { $fileName = "npm"; $argStr = "test" }
    }

    $pinfo = New-Object System.Diagnostics.ProcessStartInfo
    $pinfo.FileName = $fileName
    $pinfo.Arguments = $argStr
    $pinfo.WorkingDirectory = $rootFull
    $pinfo.UseShellExecute = $false
    $pinfo.CreateNoWindow = $true
    $pinfo.RedirectStandardOutput = $true
    $pinfo.RedirectStandardError = $true
    $pinfo.StandardOutputEncoding = [System.Text.Encoding]::UTF8
    $pinfo.StandardErrorEncoding = [System.Text.Encoding]::UTF8

    $proc = [System.Diagnostics.Process]::Start($pinfo)
    $stdoutTask = $proc.StandardOutput.ReadToEndAsync()
    $stderrTask = $proc.StandardError.ReadToEndAsync()

    $finished = $proc.WaitForExit($TimeoutSeconds * 1000)
    if (-not $finished) {
        try {
            if ($isWin) {
                & taskkill /T /F /PID $proc.Id 2>&1 | Out-Null
            } else {
                $proc.Kill()
            }
        } catch {
            try { $proc.Kill() } catch {}
        }
        throw "DETERMINISTIC_GATE_TIMEOUT: Preset '$Preset' exceeded ${TimeoutSeconds}s timeout."
    }

    $null = [System.Threading.Tasks.Task]::WaitAll(@($stdoutTask, $stderrTask), 5000)
    $outText = if ($stdoutTask.IsCompleted) { $stdoutTask.Result } else { "" }
    $errText = if ($stderrTask.IsCompleted) { $stderrTask.Result } else { "" }
    $combinedLines = @(($outText + "`n" + $errText) -split "`r?`n" | Where-Object { $_ -ne "" })
    $tailOut = @($combinedLines | Select-Object -Last 500) -join "`n"

    return @{
        ExitCode = [int]$proc.ExitCode
        Output   = $tailOut
    }
}

function Resolve-AutoThinkLevel {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $true)]
        $QaProfile,

        [Parameter(Mandatory = $true)]
        [string]$ProjectRoot,

        [Parameter(Mandatory = $true)]
        [string]$RequestedThinkLevel,

        [Parameter(Mandatory = $true)]
        [string]$Track,

        [Parameter(Mandatory = $false)]
        [string]$Domain = "ALL",

        [Parameter(Mandatory = $false)]
        [string]$ChunkName = "ALL",

        [Parameter(Mandatory = $false)]
        [string[]]$ChunkFiles = @(),

        [Parameter(Mandatory = $false)]
        [int]$DiffLineCount = -1
    )

    if ($RequestedThinkLevel -ne "auto") {
        return [pscustomobject]@{ Level = $RequestedThinkLevel; Reason = "explicit" }
    }

    if ($Track -eq "L1") {
        $lvl = "off"
        if ($ChunkName -ne "ALL" -and $null -ne $QaProfile.domains.PSObject.Properties[$ChunkName]) {
            $dObj = $QaProfile.domains.PSObject.Properties[$ChunkName].Value
            if ($null -ne $dObj.PSObject.Properties['think_level_l1']) { $lvl = "$($dObj.think_level_l1)" }
        }
        return [pscustomobject]@{ Level = $lvl; Reason = "track_l1" }
    }

    # Resolve L2 / ALL domain level
    $rank = @{ "off" = 0; "low" = 1; "medium" = 2; "xhigh" = 3 }
    $resolved = "off"
    $matchedDomain = ""

    if ($ChunkName -ne "ALL" -and $null -ne $QaProfile.domains.PSObject.Properties[$ChunkName]) {
        $dObj = $QaProfile.domains.PSObject.Properties[$ChunkName].Value
        if ($null -ne $dObj.PSObject.Properties['think_level_l2']) {
            $resolved = "$($dObj.think_level_l2)"
            $matchedDomain = $ChunkName
        }
    } else {
        if ($Domain -ne "ALL" -and $null -ne $QaProfile.domains.PSObject.Properties[$Domain]) {
            $dObj = $QaProfile.domains.PSObject.Properties[$Domain].Value
            if ($null -ne $dObj.PSObject.Properties['think_level_l2']) {
                $resolved = "$($dObj.think_level_l2)"
                $matchedDomain = $Domain
            }
        }
        foreach ($cf in $ChunkFiles) {
            $normCf = "$cf".Replace('\', '/')
            $dk = "OTHER"
            foreach ($dProp in $QaProfile.domains.PSObject.Properties) {
                if ($dProp.Name -eq "OTHER") { continue }
                $rx = "$($dProp.Value.path_regex)"
                if (-not [string]::IsNullOrWhiteSpace($rx) -and ($normCf -match $rx)) {
                    $dk = $dProp.Name
                    break
                }
            }
            $dObj = $QaProfile.domains.PSObject.Properties[$dk].Value
            if ($null -ne $dObj -and $null -ne $dObj.PSObject.Properties['think_level_l2']) {
                $candLevel = "$($dObj.think_level_l2)"
                if ($rank[$candLevel] -gt $rank[$resolved]) {
                    $resolved = $candLevel
                    $matchedDomain = $dk
                }
            }
        }
    }

    if ($resolved -in @("low", "medium", "xhigh")) {
        return [pscustomobject]@{ Level = $resolved; Reason = "domain:$matchedDomain" }
    }

    # Evaluate think_auto_policy promotion for low-risk / OTHER files
    if ($null -ne $QaProfile.PSObject.Properties['think_auto_policy'] -and $null -ne $QaProfile.think_auto_policy) {
        $tap = $QaProfile.think_auto_policy
        $threshold = if ($null -ne $tap.PSObject.Properties['promote_diff_lines_threshold']) {
            [int]$tap.promote_diff_lines_threshold
        } else { 150 }

        $effectiveDiffLines = $DiffLineCount
        if ($effectiveDiffLines -lt 0) {
            $effectiveDiffLines = 0
            try {
                if ($ChunkFiles.Count -gt 0) {
                    $gitArgs = @('-C', $ProjectRoot, 'diff', '--numstat', 'HEAD', '--') + $ChunkFiles
                    $numstat = & git @gitArgs 2>$null
                    foreach ($line in @($numstat)) {
                        if ($line -match '^(\d+)\s+(\d+)\s+') {
                            $effectiveDiffLines += ([int]$Matches[1] + [int]$Matches[2])
                        }
                    }
                    $untracked = @(& git -C $ProjectRoot ls-files --others --exclude-standard 2>$null)
                    foreach ($cf in $ChunkFiles) {
                        try {
                            $normCf = "$cf".Replace('\', '/')
                            if ($untracked -contains $normCf) {
                                $abs = Resolve-SafeRepoPath -ProjectRoot $ProjectRoot -RelativePath $normCf
                                if (Test-Path -LiteralPath $abs -PathType Leaf) {
                                    $effectiveDiffLines += ([System.IO.File]::ReadAllLines($abs, [System.Text.Encoding]::UTF8)).Length
                                }
                            }
                        } catch { }
                    }
                }
            } catch {
                $effectiveDiffLines = 0
            }
        }

        if ($effectiveDiffLines -ge $threshold) {
            return [pscustomobject]@{ Level = "low"; Reason = "diff_lines:${effectiveDiffLines}>=${threshold}" }
        }

        if ($null -ne $tap.PSObject.Properties['promote_keywords'] -and $null -ne $tap.promote_keywords) {
            $keywords = @($tap.promote_keywords)
            foreach ($cf in $ChunkFiles) {
                try {
                    $abs = Resolve-SafeRepoPath -ProjectRoot $ProjectRoot -RelativePath $cf
                    if (Test-Path -LiteralPath $abs -PathType Leaf) {
                        $content = [System.IO.File]::ReadAllText($abs, [System.Text.Encoding]::UTF8)
                        foreach ($kw in $keywords) {
                            if (-not [string]::IsNullOrWhiteSpace("$kw") -and ($content -match [regex]::Escape("$kw"))) {
                                return [pscustomobject]@{ Level = "low"; Reason = "keyword:$kw" }
                            }
                        }
                    }
                } catch { }
            }
        }
    }

    return [pscustomobject]@{ Level = "off"; Reason = "low_risk_default" }
}

function Resolve-QwenModelName {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $false)]
        [string]$ConfiguredModel = "",

        [Parameter(Mandatory = $false)]
        [string]$EndpointUrl = ""
    )

    if (-not [string]::IsNullOrWhiteSpace($ConfiguredModel) -and ($ConfiguredModel.Trim() -ne "auto")) {
        return $ConfiguredModel.Trim()
    }

    $engineRoot = if (-not [string]::IsNullOrWhiteSpace($env:QUALITY_ENGINE_ROOT)) {
        $env:QUALITY_ENGINE_ROOT
    } else {
        Join-Path $env:USERPROFILE ".gemini\quality-engine"
    }
    $commonPath = Join-Path $engineRoot "engine_common.ps1"
    if (-not (Get-Command -Name "Resolve-OllamaQwenModel" -ErrorAction SilentlyContinue)) {
        if (-not (Test-Path -LiteralPath $commonPath -PathType Leaf)) {
            throw "SHARED_ENGINE_COMMON_NOT_FOUND: $commonPath"
        }
        . $commonPath
    }

    $probeUrl = if (-not [string]::IsNullOrWhiteSpace($EndpointUrl)) {
        $EndpointUrl
    } elseif (-not [string]::IsNullOrWhiteSpace($env:QUALITY_ENGINE_OLLAMA_URL)) {
        $env:QUALITY_ENGINE_OLLAMA_URL
    } else {
        "http://localhost:11434/api/chat"
    }

    return (Resolve-OllamaQwenModel -EndpointUrl $probeUrl)
}

