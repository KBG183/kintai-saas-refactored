<#
.SYNOPSIS
    Deterministic Universal Project Manifest Loader
.DESCRIPTION
    Validates project_manifest.json against project_manifest.schema.json using native PowerShell
    schema traversal (no external module requirements), confines paths to project root,
    and returns a structured project configuration object with helper methods.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false, Position = 0)]
    [string] $ManifestPath = 'project_manifest.json'
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
$utf8 = New-Object System.Text.UTF8Encoding($false, $true)

function Read-JsonFile([string] $Path) {
    $raw = [IO.File]::ReadAllText($Path, $utf8)
    if ([string]::IsNullOrWhiteSpace($raw)) { throw "Empty JSON file: $Path" }
    return ConvertFrom-Json -InputObject $raw -ErrorAction Stop
}

function Has-Property($Object, [string] $Name) {
    return $null -ne $Object.PSObject.Properties[$Name]
}

function Assert-Node($Value, $Rule, [string] $Location) {
    if (Has-Property $Rule '$ref') {
        $ref = $Rule.'$ref'
        if ($ref -cnotmatch '^#/\$defs/([A-Za-z0-9_]+)$') {
            throw "Unsupported schema reference: $ref"
        }
        Assert-Node $Value $schema.'$defs'.($Matches[1]) $Location
        return
    }
    if (Has-Property $Rule 'const') {
        if ($Value -isnot [string] -or $Value -cne $Rule.const) {
            throw "Invalid constant at $Location"
        }
        return
    }
    if ($null -eq $Value) { throw "Null value at $Location" }

    switch -CaseSensitive ($Rule.type) {
        'object' {
            if ($Value -isnot [pscustomobject]) { throw "Expected object at $Location" }
            $names = @($Value.PSObject.Properties.Name)
            foreach ($key in $Rule.required) {
                if ($names -cnotcontains $key) { throw "Missing $Location.$key" }
            }
            foreach ($key in $names) {
                if (@($Rule.properties.PSObject.Properties.Name) -cnotcontains $key) {
                    throw "Unknown field $Location.$key"
                }
                Assert-Node $Value.$key $Rule.properties.$key "$Location.$key"
            }
        }
        'array' {
            if ($Value -isnot [array]) { throw "Expected array at $Location" }
            if ((Has-Property $Rule 'minItems') -and $Value.Count -lt $Rule.minItems) {
                throw "Too few items at $Location"
            }
            $seen = New-Object 'System.Collections.Generic.HashSet[string]'
            for ($i = 0; $i -lt $Value.Count; $i++) {
                Assert-Node $Value[$i] $Rule.items "$Location[$i]"
                if ((Has-Property $Rule 'uniqueItems') -and !$seen.Add([string]$Value[$i])) {
                    throw "Duplicate item at $Location"
                }
            }
        }
        'string' {
            if ($Value -isnot [string]) { throw "Expected string at $Location" }
            if ((Has-Property $Rule 'minLength') -and $Value.Length -lt $Rule.minLength) {
                throw "Short string at $Location"
            }
            if ((Has-Property $Rule 'pattern') -and
                ![regex]::IsMatch($Value, $Rule.pattern)) {
                throw "Invalid string at $Location"
            }
        }
        'boolean' {
            if ($Value -isnot [bool]) { throw "Expected boolean at $Location" }
        }
        { $_ -in 'integer', 'number' } {
            $integral = $Value -is [int] -or $Value -is [long]
            if (!$integral -and ($Rule.type -eq 'integer' -or
                ($Value -isnot [double] -and $Value -isnot [decimal]))) {
                throw "Invalid numeric type at $Location"
            }
            if ($Value -lt $Rule.minimum -or $Value -gt $Rule.maximum) {
                throw "Number outside allowed range at $Location"
            }
        }
        default { throw "Unsupported schema type at $Location" }
    }
}

function Resolve-ProjectPath([string] $Relative, [string] $Root) {
    $full = [IO.Path]::GetFullPath([IO.Path]::Combine($Root, $Relative))
    $prefix = $Root.TrimEnd('\', '/') + [IO.Path]::DirectorySeparatorChar
    if (!$full.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase) -and ($full -ne $Root.TrimEnd('\', '/'))) {
        throw "Path leaves project root: $Relative"
    }
    return $full
}

# Resolve project root from manifest location
$manifestFullPath = [IO.Path]::GetFullPath($ManifestPath)
if (-not (Test-Path -LiteralPath $manifestFullPath)) {
    throw "Manifest file not found: $manifestFullPath"
}
$manifestFile = (Get-Item -LiteralPath $manifestFullPath).FullName
$projectRoot = [IO.Path]::GetDirectoryName($manifestFile)

$schemaPath = Join-Path $projectRoot 'project_manifest.schema.json'
if (-not (Test-Path -LiteralPath $schemaPath)) {
    throw "Manifest schema not found at project root: $schemaPath"
}

$schema = Read-JsonFile $schemaPath
$manifest = Read-JsonFile $manifestFile
Assert-Node $manifest $schema 'manifest'

# Validate domain rules uniqueness and resolve paths
$ids = @{}
foreach ($rule in $manifest.domain_rules) {
    if ($ids.ContainsKey($rule.id)) { throw "Duplicate rule ID: $($rule.id)" }
    $ids[$rule.id] = $true
    $rule.prompt_path = Resolve-ProjectPath $rule.prompt_path $projectRoot
    if (![IO.File]::Exists($rule.prompt_path)) { throw "Missing prompt file for rule $($rule.id): $($rule.prompt_path)" }
}

# Validate commands and proof tests
$ids = @{}
$commands = @($manifest.build_and_test.compile, $manifest.build_and_test.test, $manifest.build_and_test.check)
foreach ($proof in $manifest.governance.proof_tests) {
    if ($ids.ContainsKey($proof.id)) { throw "Duplicate proof ID: $($proof.id)" }
    $ids[$proof.id] = $true
    $commands += $proof.command
}
foreach ($command in $commands) {
    if ($command.executable.Contains('/')) {
        $path = Resolve-ProjectPath $command.executable $projectRoot
        if ($env:OS -eq 'Windows_NT' -and [IO.File]::Exists("$path.bat")) {
            $path += '.bat'
        }
        if (![IO.File]::Exists($path)) { throw "Missing executable: $path" }
        $command.executable = $path
    }
}

# Resolve governance paths
foreach ($key in 'finding_queue_path', 'audit_log_path', 'evidence_path') {
    $manifest.governance.$key = Resolve-ProjectPath $manifest.governance.$key $projectRoot
}
if ($manifest.governance.finding_queue_path -eq $manifest.governance.audit_log_path) {
    throw 'Queue and log paths must differ.'
}

# Validate AI endpoints
foreach ($name in 'qwen', 'claude') {
    $uri = [uri]$manifest.ai_endpoints.$name.url
    if (!$uri.IsAbsoluteUri -or !$uri.Host -or $uri.UserInfo -or
        $uri.Fragment -or $uri.Query -or $uri.Scheme -notin 'http', 'https') {
        throw "Invalid endpoint: $name"
    }
    if ($name -eq 'claude' -and $uri.Scheme -ne 'https') {
        throw 'The authenticated Claude endpoint requires HTTPS.'
    }
}

# Compile sanitization regexes
$regexes = foreach ($pattern in $manifest.sanitization.forbidden_patterns) {
    [regex]::new($pattern, [Text.RegularExpressions.RegexOptions]::CultureInvariant,
        [TimeSpan]::FromSeconds(2))
}

$result = [pscustomobject]@{
    ProjectRoot      = $projectRoot
    ManifestPath     = $manifestFile
    Manifest         = $manifest
    ForbiddenRegexes = @($regexes)
}

$result | Add-Member ScriptMethod MatchesPattern {
    param([string] $Path, [string[]] $Patterns)
    $pathText = $Path.Replace('\', '/')
    foreach ($pattern in $Patterns) {
        $candidate = $pathText
        if (!$pattern.Contains('/')) { $candidate = [IO.Path]::GetFileName($pathText) }
        if ($candidate -like $pattern) { return $true }
    }
    return $false
}

$result | Add-Member ScriptMethod TestHighRiskFile {
    param([string] $Path)
    return $this.MatchesPattern($Path, $this.Manifest.risk_routing.high_risk_patterns)
}

$result | Add-Member ScriptMethod GetDomainPromptForFile {
    param([string] $Path)
    $matched = @()
    foreach ($rule in $this.Manifest.domain_rules) {
        if ($this.MatchesPattern($Path, $rule.target_patterns)) {
            $matched += $rule.prompt_path
        }
    }
    return $matched
}

return $result
