<#
.SYNOPSIS
    Starts online-reader in local development mode with persistent secrets.

.DESCRIPTION
    Loads persistent AUTH_SECRET (64 lowercase hex chars / 32 bytes) and
    SOURCE_STATE_ENC_KEY (Base64 / 32 bytes) from <DataDir>\.dev-env (gitignored
    under /data/). Generates them once on first run with UTF-8 (no BOM) and
    reuses them verbatim on every restart so browser logins and encrypted
    user_source_state records remain valid. Secret values are never printed.

    Default mode runs true hot-reload development:
      - Backend : server\gradlew.bat :app-api:run --no-daemon -Pdev with clean
                  process restart on server/ main-source changes (avoids Windows
                  SQLite WAL and multi-module classloader reload leaks).
      - Frontend: Vite HMR dev server on 127.0.0.1:<FrontendPort>, proxying /api
                  (including SSE /api/search/stream) to the backend.

    Use -Jar (optionally with -Build) for the previous single-process shadowJar
    preview serving web\dist.

.PARAMETER Jar
    Runs single-process java -jar preview mode (serving web\dist) instead of
    Vite HMR + Gradle Ktor dev mode.

.PARAMETER Build
    Rebuilds web (npm run build) and backend (:app-api:shadowJar) before launch
    (typically combined with -Jar).

.PARAMETER BackendOnly
    Starts only the backend dev server (or JAR server when combined with -Jar).

.PARAMETER FrontendOnly
    Starts only the Vite HMR frontend dev server.

.PARAMETER NoStart
    Generates/verifies <DataDir>\.dev-env, checks required runtimes, and prints
    resolved non-secret config without binding ports or launching servers.

.PARAMETER DataDir
    Optional override for the data directory (defaults to <repo>\data).

.PARAMETER BackendPort
    Backend listening port (defaults to 8080 when PORT is not overridden in
    caller env or <DataDir>\.dev-env).

.PARAMETER FrontendPort
    Vite dev server listening port on 127.0.0.1 (defaults to 5173).
#>
[CmdletBinding()]
param(
    [switch]$Jar,
    [switch]$Build,
    [switch]$BackendOnly,
    [switch]$FrontendOnly,
    [switch]$NoStart,
    [string]$DataDir,
    [int]$BackendPort = 8080,
    [int]$FrontendPort = 5173
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

if ($BackendOnly -and $FrontendOnly) {
    throw 'Cannot combine -BackendOnly and -FrontendOnly.'
}
if ($Jar -and $FrontendOnly) {
    throw 'Cannot combine -Jar and -FrontendOnly.'
}
if ($BackendPort -lt 1 -or $BackendPort -gt 65535) {
    throw "BackendPort must be between 1 and 65535 (got $BackendPort)."
}
if ($FrontendPort -lt 1 -or $FrontendPort -gt 65535) {
    throw "FrontendPort must be between 1 and 65535 (got $FrontendPort)."
}

$script:RepoRoot = [System.IO.Path]::GetFullPath((Split-Path -Parent $PSScriptRoot))
$script:Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$script:JarRelativePath = 'server\app-api\build\libs\online-reader-server-all.jar'
$script:SecretKeyNames = @('AUTH_SECRET', 'SOURCE_STATE_ENC_KEY')
$script:SafeDisplayKeys = @(
    'HOST',
    'PORT',
    'DB_TYPE',
    'DATA_DIR',
    'STATIC_WEB_DIR',
    'REQUIRE_INVITE_CODE',
    'SSRF_ALLOW_FAKE_IP',
    'AUTO_SUBSCRIPTION_SYNC_ENABLED',
    'AUTO_PROBE_ENABLED',
    'TOKEN_TTL_SECONDS'
)
$script:WatchedExtensions = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
foreach ($ext in @('.kt', '.java', '.xml', '.properties', '.json', '.yaml', '.yml', '.sql', '.conf', '.txt')) {
    [void]$script:WatchedExtensions.Add($ext)
}

function Resolve-FullPath {
    param([Parameter(Mandatory = $true)][string]$PathValue)
    if ([System.IO.Path]::IsPathRooted($PathValue)) {
        return [System.IO.Path]::GetFullPath($PathValue)
    }
    return [System.IO.Path]::GetFullPath((Join-Path $PWD.ProviderPath $PathValue))
}

function New-RandomHexSecret {
    param([Parameter(Mandatory = $true)][int]$ByteLength)
    $bytes = New-Object byte[] $ByteLength
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
        return ([System.BitConverter]::ToString($bytes).Replace('-', '').ToLowerInvariant())
    }
    finally {
        [System.Array]::Clear($bytes, 0, $bytes.Length)
        $rng.Dispose()
    }
}

function New-RandomBase64Key {
    param(
        [Parameter(Mandatory = $true)][int]$ByteLength,
        [string]$AvoidValue = ''
    )
    $bytes = New-Object byte[] $ByteLength
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $avoidLower = $AvoidValue.ToLowerInvariant()
        do {
            $rng.GetBytes($bytes)
            $b64 = [System.Convert]::ToBase64String($bytes)
            $hex = [System.BitConverter]::ToString($bytes).Replace('-', '').ToLowerInvariant()
        } while (-not [string]::IsNullOrEmpty($AvoidValue) -and ($b64 -eq $AvoidValue -or $hex -eq $avoidLower))
        return $b64
    }
    finally {
        [System.Array]::Clear($bytes, 0, $bytes.Length)
        $rng.Dispose()
    }
}

function Parse-DotEnvLine {
    param([Parameter(Mandatory = $true)][string]$Line)
    $trimmed = $Line.Trim()
    if ([string]::IsNullOrEmpty($trimmed) -or $trimmed.StartsWith('#')) {
        return $null
    }
    if ($trimmed.StartsWith('export ')) {
        $trimmed = $trimmed.Substring(7).TrimStart()
    }
    $eqIndex = $trimmed.IndexOf('=')
    if ($eqIndex -lt 1) {
        return $null
    }
    $key = $trimmed.Substring(0, $eqIndex).Trim()
    if ([string]::IsNullOrEmpty($key)) {
        return $null
    }
    $rawValue = $trimmed.Substring($eqIndex + 1).Trim()
    if ($rawValue.Length -ge 2) {
        $first = $rawValue[0]
        $last = $rawValue[$rawValue.Length - 1]
        if (($first -eq '"' -and $last -eq '"') -or ($first -eq "'" -and $last -eq "'")) {
            $rawValue = $rawValue.Substring(1, $rawValue.Length - 2)
        }
    }
    return [pscustomobject]@{
        Key   = $key
        Value = $rawValue
    }
}

function Initialize-DevEnvFile {
    param([Parameter(Mandatory = $true)][string]$DevEnvPath)

    $values = New-Object 'System.Collections.Generic.Dictionary[string,string]' ([System.StringComparer]::OrdinalIgnoreCase)

    if (-not (Test-Path -LiteralPath $DevEnvPath)) {
        $authSecret = New-RandomHexSecret -ByteLength 32
        $encKey = New-RandomBase64Key -ByteLength 32 -AvoidValue $authSecret
        $lines = @(
            '# Local development secrets for online-reader (generated by scripts/dev.ps1).',
            '# Keep this file private (gitignored under /data/). Restrict file permissions on shared machines.',
            '# Reused across restarts so browser logins and encrypted user source states stay valid.',
            "AUTH_SECRET=$authSecret",
            "SOURCE_STATE_ENC_KEY=$encKey",
            ''
        )
        [System.IO.File]::WriteAllText($DevEnvPath, ($lines -join "`n"), $script:Utf8NoBom)
        $values['AUTH_SECRET'] = $authSecret
        $values['SOURCE_STATE_ENC_KEY'] = $encKey
        return [pscustomobject]@{
            Status = 'created'
            Values = $values
        }
    }

    $existingLines = [System.IO.File]::ReadAllLines($DevEnvPath, [System.Text.Encoding]::UTF8)
    foreach ($line in $existingLines) {
        $parsed = Parse-DotEnvLine -Line $line
        if ($null -ne $parsed) {
            $values[$parsed.Key] = $parsed.Value
        }
    }

    $missingSecrets = New-Object 'System.Collections.Generic.List[string]'
    foreach ($secretKey in $script:SecretKeyNames) {
        if (-not $values.ContainsKey($secretKey) -or [string]::IsNullOrWhiteSpace($values[$secretKey])) {
            $missingSecrets.Add($secretKey)
        }
    }

    if ($missingSecrets.Count -eq 0) {
        return [pscustomobject]@{
            Status = 'reused'
            Values = $values
        }
    }

    $generated = @{}
    if ($missingSecrets.Contains('AUTH_SECRET')) {
        $generated['AUTH_SECRET'] = New-RandomHexSecret -ByteLength 32
        $values['AUTH_SECRET'] = $generated['AUTH_SECRET']
    }
    if ($missingSecrets.Contains('SOURCE_STATE_ENC_KEY')) {
        $generated['SOURCE_STATE_ENC_KEY'] = New-RandomBase64Key -ByteLength 32 -AvoidValue $values['AUTH_SECRET']
        $values['SOURCE_STATE_ENC_KEY'] = $generated['SOURCE_STATE_ENC_KEY']
    }

    $updatedLines = New-Object 'System.Collections.Generic.List[string]'
    $written = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
    foreach ($line in $existingLines) {
        $parsed = Parse-DotEnvLine -Line $line
        if ($null -ne $parsed -and $generated.ContainsKey($parsed.Key)) {
            $updatedLines.Add("$($parsed.Key)=$($generated[$parsed.Key])")
            [void]$written.Add($parsed.Key)
        }
        else {
            $updatedLines.Add($line)
        }
    }
    foreach ($secretKey in $script:SecretKeyNames) {
        if ($generated.ContainsKey($secretKey) -and -not $written.Contains($secretKey)) {
            $updatedLines.Add("$secretKey=$($generated[$secretKey])")
        }
    }
    $updatedContent = ($updatedLines -join "`n") + "`n"
    [System.IO.File]::WriteAllText($DevEnvPath, $updatedContent, $script:Utf8NoBom)

    return [pscustomobject]@{
        Status = 'updated'
        Values = $values
    }
}

function Format-UrlHost {
    param([Parameter(Mandatory = $true)][string]$HostValue)
    $trimmed = $HostValue.Trim()
    if ([string]::IsNullOrEmpty($trimmed) -or $trimmed -eq '0.0.0.0') {
        return '127.0.0.1'
    }
    if ($trimmed -eq '::' -or $trimmed -eq '[::]') {
        return '[::1]'
    }
    if ($trimmed.Contains(':') -and -not ($trimmed.StartsWith('[') -and $trimmed.EndsWith(']'))) {
        return "[$trimmed]"
    }
    return $trimmed
}

function Start-ChildProcess {
    param(
        [Parameter(Mandatory = $true)][string]$FileName,
        [Parameter(Mandatory = $true)][string]$Arguments,
        [Parameter(Mandatory = $true)][string]$WorkingDirectory,
        [hashtable]$EnvOverrides = @{}
    )

    $previousEnv = @{}
    foreach ($key in $EnvOverrides.Keys) {
        $previousEnv[$key] = [System.Environment]::GetEnvironmentVariable([string]$key, 'Process')
        [System.Environment]::SetEnvironmentVariable([string]$key, [string]$EnvOverrides[$key], 'Process')
    }

    try {
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $FileName
        $psi.Arguments = $Arguments
        $psi.WorkingDirectory = $WorkingDirectory
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $false
        return [System.Diagnostics.Process]::Start($psi)
    }
    finally {
        foreach ($entry in $previousEnv.GetEnumerator()) {
            [System.Environment]::SetEnvironmentVariable([string]$entry.Key, $entry.Value, 'Process')
        }
    }
}

function Stop-ProcessTree {
    param($Process)
    if ($null -eq $Process) {
        return
    }
    try {
        $pidToKill = [int]$Process.Id
        if ($pidToKill -gt 0 -and -not $Process.HasExited) {
            $taskkill = Join-Path $env:SystemRoot 'System32\taskkill.exe'
            if (Test-Path -LiteralPath $taskkill) {
                $killer = Start-Process -FilePath $taskkill -ArgumentList @('/PID', "$pidToKill", '/T', '/F') -WindowStyle Hidden -Wait -PassThru
                if ($null -ne $killer) {
                    $killer.Dispose()
                }
            }
            else {
                $Process.Kill()
            }
            [void]$Process.WaitForExit(5000)
        }
    }
    catch {
        # Process may have already exited while stopping.
    }
    finally {
        try {
            $Process.Dispose()
        }
        catch {
            # Ignore double-dispose.
        }
    }
}

function Get-ServerSourceSnapshot {
    param([Parameter(Mandatory = $true)][string]$ServerDir)

    $snapshot = New-Object 'System.Collections.Generic.Dictionary[string,string]' ([System.StringComparer]::OrdinalIgnoreCase)
    if (-not (Test-Path -LiteralPath $ServerDir)) {
        return $snapshot
    }

    $candidates = New-Object 'System.Collections.Generic.List[string]'
    foreach ($topRel in @('build.gradle.kts', 'settings.gradle.kts', 'gradle.properties', 'gradle\libs.versions.toml')) {
        $topPath = Join-Path $ServerDir $topRel
        if (Test-Path -LiteralPath $topPath) {
            $candidates.Add($topPath)
        }
    }

    foreach ($subDir in [System.IO.Directory]::EnumerateDirectories($ServerDir)) {
        $subBuild = Join-Path $subDir 'build.gradle.kts'
        if (Test-Path -LiteralPath $subBuild) {
            $candidates.Add($subBuild)
        }
        $mainDir = Join-Path $subDir 'src\main'
        if (Test-Path -LiteralPath $mainDir) {
            foreach ($filePath in [System.IO.Directory]::EnumerateFiles($mainDir, '*', [System.IO.SearchOption]::AllDirectories)) {
                $ext = [System.IO.Path]::GetExtension($filePath)
                if ($script:WatchedExtensions.Contains($ext)) {
                    $candidates.Add($filePath)
                }
            }
        }
    }

    $prefixLen = $ServerDir.TrimEnd('\', '/').Length
    foreach ($filePath in $candidates) {
        try {
            $info = New-Object System.IO.FileInfo($filePath)
            if ($info.Exists) {
                $relPath = $info.FullName.Substring($prefixLen).TrimStart('\', '/')
                $snapshot[$relPath] = "$($info.LastWriteTimeUtc.Ticks)|$($info.Length)"
            }
        }
        catch {
            # Ignore transient files removed or locked mid-save by editors.
        }
    }

    return $snapshot
}

function Find-SnapshotDiffSummary {
    param(
        [Parameter(Mandatory = $true)]$Before,
        [Parameter(Mandatory = $true)]$After
    )

    $changed = New-Object 'System.Collections.Generic.List[string]'
    foreach ($key in $After.Keys) {
        if (-not $Before.ContainsKey($key) -or $Before[$key] -ne $After[$key]) {
            $changed.Add($key)
        }
    }
    foreach ($key in $Before.Keys) {
        if (-not $After.ContainsKey($key)) {
            $changed.Add($key)
        }
    }

    if ($changed.Count -eq 0) {
        return $null
    }
    $changed.Sort([System.StringComparer]::OrdinalIgnoreCase)
    if ($changed.Count -eq 1) {
        return $changed[0]
    }
    return "$($changed[0]) (+$($changed.Count - 1) more)"
}

$resolvedDataDir = if ([string]::IsNullOrWhiteSpace($DataDir)) {
    Join-Path $script:RepoRoot 'data'
}
else {
    Resolve-FullPath -PathValue $DataDir
}

if (-not (Test-Path -LiteralPath $resolvedDataDir)) {
    New-Item -ItemType Directory -Path $resolvedDataDir -Force | Out-Null
}

$devEnvPath = Join-Path $resolvedDataDir '.dev-env'
$devEnvResult = Initialize-DevEnvFile -DevEnvPath $devEnvPath
$dotEnvValues = $devEnvResult.Values

$webDir = Join-Path $script:RepoRoot 'web'
$serverDir = Join-Path $script:RepoRoot 'server'
$staticWebDir = Join-Path $script:RepoRoot 'web\dist'
$defaults = [ordered]@{
    'HOST'                           = '127.0.0.1'
    'PORT'                           = '8080'
    'DB_TYPE'                        = 'sqlite'
    'DATA_DIR'                       = $resolvedDataDir
    'STATIC_WEB_DIR'                 = $staticWebDir
    'REQUIRE_INVITE_CODE'            = 'true'
    'SSRF_ALLOW_FAKE_IP'             = 'true'
    'AUTO_SUBSCRIPTION_SYNC_ENABLED' = 'true'
    'AUTO_PROBE_ENABLED'             = 'false'
    'TOKEN_TTL_SECONDS'              = '2592000'
}

# Build resolved environment dictionary:
# - Non-secret values: explicit -BackendPort > caller env > .dev-env > dev defaults
# - AUTH_SECRET / SOURCE_STATE_ENC_KEY: always loaded verbatim from <DataDir>\.dev-env
$resolvedEnv = New-Object 'System.Collections.Generic.Dictionary[string,string]' ([System.StringComparer]::OrdinalIgnoreCase)

foreach ($entry in $defaults.GetEnumerator()) {
    $resolvedEnv[$entry.Key] = [string]$entry.Value
}
foreach ($entry in $dotEnvValues.GetEnumerator()) {
    if ($script:SecretKeyNames -contains $entry.Key) {
        continue
    }
    if (-not [string]::IsNullOrEmpty($entry.Value)) {
        $resolvedEnv[$entry.Key] = [string]$entry.Value
    }
}
foreach ($key in @($resolvedEnv.Keys)) {
    $callerValue = [System.Environment]::GetEnvironmentVariable($key, 'Process')
    if (-not [string]::IsNullOrWhiteSpace($callerValue)) {
        $resolvedEnv[$key] = $callerValue
    }
}
if ($PSBoundParameters.ContainsKey('BackendPort')) {
    $resolvedEnv['PORT'] = [string]$BackendPort
}
foreach ($secretKey in $script:SecretKeyNames) {
    $resolvedEnv[$secretKey] = $dotEnvValues[$secretKey]
}

$parsedBackendPort = 0
if (-not [int]::TryParse($resolvedEnv['PORT'], [ref]$parsedBackendPort) -or $parsedBackendPort -lt 1 -or $parsedBackendPort -gt 65535) {
    throw "Resolved PORT must be an integer between 1 and 65535 (got '$($resolvedEnv['PORT'])')."
}

$devMode = -not $Jar
$runBackend = -not $FrontendOnly
$runFrontend = $devMode -and (-not $BackendOnly)
$proxyHost = Format-UrlHost -HostValue $resolvedEnv['HOST']
$backendUrl = "http://${proxyHost}:${parsedBackendPort}"
$frontendUrl = "http://127.0.0.1:${FrontendPort}"
$modeLabel = if ($Jar) { 'jar-preview' } elseif ($BackendOnly) { 'hot-reload-backend-only' } elseif ($FrontendOnly) { 'hot-reload-frontend-only' } else { 'hot-reload-dev' }
$ktorDevEnabled = ($devMode -and $runBackend)

Write-Output 'online-reader local dev mode'
Write-Output ("  {0,-30}: {1}" -f 'MODE', $modeLabel)
Write-Output "  dev-env file : $devEnvPath ($($devEnvResult.Status))"
if ($devEnvResult.Status -eq 'created') {
    Write-Output '  note         : restrict file permissions on .dev-env if this machine is shared (already gitignored under /data/).'
}
foreach ($secretKey in $script:SecretKeyNames) {
    $state = if (-not [string]::IsNullOrWhiteSpace($resolvedEnv[$secretKey])) { 'set (hidden)' } else { 'unset' }
    Write-Output ("  {0,-30}: {1}" -f $secretKey, $state)
}
foreach ($displayKey in $script:SafeDisplayKeys) {
    $val = if ($resolvedEnv.ContainsKey($displayKey)) { $resolvedEnv[$displayKey] } else { '' }
    Write-Output ("  {0,-30}: {1}" -f $displayKey, $val)
}
if ($runBackend) {
    Write-Output ("  {0,-30}: {1}" -f 'BACKEND_URL', $backendUrl)
    Write-Output ("  {0,-30}: {1}" -f 'KTOR_DEVELOPMENT', $(if ($ktorDevEnabled) { 'true' } else { 'false' }))
    Write-Output ("  {0,-30}: {1}" -f 'BACKEND_WATCH', $(if ($ktorDevEnabled) { 'enabled (clean restart)' } else { 'disabled' }))
}
if ($runFrontend) {
    Write-Output ("  {0,-30}: {1}" -f 'FRONTEND_URL', $frontendUrl)
    Write-Output ("  {0,-30}: {1}" -f 'API_PROXY_TARGET', $backendUrl)
}

if ($Build) {
    Write-Output 'Building frontend (web)...'
    Push-Location $webDir
    try {
        if (-not (Test-Path -LiteralPath (Join-Path $webDir 'node_modules'))) {
            & npm ci
            if ($LASTEXITCODE -ne 0) {
                throw "npm ci failed with exit code $LASTEXITCODE"
            }
        }
        & npm run build
        if ($LASTEXITCODE -ne 0) {
            throw "npm run build failed with exit code $LASTEXITCODE"
        }
    }
    finally {
        Pop-Location
    }

    Write-Output 'Building backend (:app-api:shadowJar)...'
    Push-Location $serverDir
    try {
        & .\gradlew.bat :app-api:shadowJar
        if ($LASTEXITCODE -ne 0) {
            throw "gradlew :app-api:shadowJar failed with exit code $LASTEXITCODE"
        }
    }
    finally {
        Pop-Location
    }
}

$javaCmd = Get-Command java -ErrorAction SilentlyContinue
$nodeCmd = Get-Command node -ErrorAction SilentlyContinue
$npmCmd = Get-Command npm -ErrorAction SilentlyContinue
$gradlewPath = Join-Path $serverDir 'gradlew.bat'
$nodeModulesPath = Join-Path $webDir 'node_modules'
$jarPath = Join-Path $script:RepoRoot $script:JarRelativePath

if ($NoStart) {
    Write-Output ("  {0,-30}: {1}" -f 'java', $(if ($null -ne $javaCmd) { 'found' } else { 'missing' }))
    Write-Output ("  {0,-30}: {1}" -f 'node', $(if ($null -ne $nodeCmd) { 'found' } else { 'missing' }))
    Write-Output ("  {0,-30}: {1}" -f 'npm', $(if ($null -ne $npmCmd) { 'found' } else { 'missing' }))
    if ($Jar) {
        $jarStatus = if (Test-Path -LiteralPath $jarPath) { 'present' } else { 'missing (run with -Jar -Build before starting)' }
        Write-Output ("  {0,-30}: {1}" -f 'JAR', "$script:JarRelativePath ($jarStatus)")
    }
    else {
        $gradleStatus = if (Test-Path -LiteralPath $gradlewPath) { 'present' } else { 'missing' }
        Write-Output ("  {0,-30}: {1}" -f 'gradlew.bat', "server\gradlew.bat ($gradleStatus)")
        $nmStatus = if (Test-Path -LiteralPath $nodeModulesPath) { 'present' } else { 'missing (run: npm --prefix web ci)' }
        Write-Output ("  {0,-30}: {1}" -f 'web/node_modules', $nmStatus)
    }

    if ($runBackend -and $null -eq $javaCmd) {
        throw 'java executable not found on PATH. Install JDK 25+ and try again.'
    }
    if ($runFrontend -and ($null -eq $nodeCmd -or $null -eq $npmCmd)) {
        throw 'node/npm executables not found on PATH. Install Node 20+ and try again.'
    }
    if ($devMode -and $runBackend -and -not (Test-Path -LiteralPath $gradlewPath)) {
        throw "Gradle wrapper not found at '$gradlewPath'."
    }

    Write-Output 'NoStart specified; server was not launched.'
    exit 0
}

if ($Jar) {
    if (-not (Test-Path -LiteralPath $jarPath)) {
        throw "Server JAR not found at '$jarPath'. Run .\scripts\dev.ps1 -Jar -Build to build web and backend first."
    }
    if ($null -eq $javaCmd) {
        throw 'java executable not found on PATH. Install JDK 25+ and try again.'
    }

    $javaArgs = @(
        '--enable-native-access=ALL-UNNAMED',
        '-XX:+UseCompactObjectHeaders',
        '-XX:+UseG1GC',
        '-Xmx512m',
        '-jar',
        $script:JarRelativePath
    )

    Write-Output "Starting online-reader (JAR preview) at $backendUrl ..."

    $previousEnv = @{}
    foreach ($entry in $resolvedEnv.GetEnumerator()) {
        $previousEnv[$entry.Key] = [System.Environment]::GetEnvironmentVariable($entry.Key, 'Process')
        [System.Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process')
    }
    $previousKtorDev = [System.Environment]::GetEnvironmentVariable('KTOR_DEVELOPMENT', 'Process')
    [System.Environment]::SetEnvironmentVariable('KTOR_DEVELOPMENT', $null, 'Process')

    $exitCode = 0
    Push-Location $script:RepoRoot
    try {
        & java @javaArgs
        $exitCode = $LASTEXITCODE
    }
    finally {
        Pop-Location
        [System.Environment]::SetEnvironmentVariable('KTOR_DEVELOPMENT', $previousKtorDev, 'Process')
        foreach ($entry in $previousEnv.GetEnumerator()) {
            [System.Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process')
        }
    }

    exit $exitCode
}

if ($runBackend) {
    if ($null -eq $javaCmd) {
        throw 'java executable not found on PATH. Install JDK 25+ and try again.'
    }
    if (-not (Test-Path -LiteralPath $gradlewPath)) {
        throw "Gradle wrapper not found at '$gradlewPath'."
    }
}
if ($runFrontend) {
    if ($null -eq $nodeCmd -or $null -eq $npmCmd) {
        throw 'node/npm executables not found on PATH. Install Node 20+ and try again.'
    }
    if (-not (Test-Path -LiteralPath $nodeModulesPath)) {
        throw "web/node_modules is missing. Run 'npm --prefix web ci' (or 'cd web; npm ci') first."
    }
}

$comSpec = if (-not [string]::IsNullOrWhiteSpace($env:ComSpec)) {
    $env:ComSpec
}
else {
    Join-Path $env:SystemRoot 'System32\cmd.exe'
}

$backendEnv = @{}
foreach ($entry in $resolvedEnv.GetEnumerator()) {
    $backendEnv[$entry.Key] = $entry.Value
}
$backendEnv['KTOR_DEVELOPMENT'] = 'true'

# Do not pass backend secrets (AUTH_SECRET / SOURCE_STATE_ENC_KEY) to the Vite process.
$frontendEnv = @{
    'VITE_API_PROXY_TARGET' = $backendUrl
}

$backendArgs = '/d /s /c "gradlew.bat :app-api:run --no-daemon -Pdev --console=plain"'
$frontendArgs = "/d /s /c ""npm run dev -- --host 127.0.0.1 --port $FrontendPort --strictPort"""

$backendProc = $null
$frontendProc = $null
$exitCode = 0

try {
    $baselineSnapshot = $null
    $pendingChangeUtc = $null
    $pendingChangeLabel = $null
    $backendExitedNotified = $false

    if ($runBackend) {
        $baselineSnapshot = Get-ServerSourceSnapshot -ServerDir $serverDir
        Write-Output "[backend] Starting Gradle Ktor dev server at $backendUrl (watching server/ for changes)..."
        $backendProc = Start-ChildProcess -FileName $comSpec -Arguments $backendArgs -WorkingDirectory $serverDir -EnvOverrides $backendEnv
    }

    if ($runFrontend) {
        Write-Output "[frontend] Starting Vite HMR dev server at $frontendUrl (proxying /api -> $backendUrl)..."
        $frontendProc = Start-ChildProcess -FileName $comSpec -Arguments $frontendArgs -WorkingDirectory $webDir -EnvOverrides $frontendEnv
    }

    if ($runBackend -and $runFrontend) {
        Write-Output "Dev servers launching: frontend=$frontendUrl | backend=$backendUrl (Ctrl+C stops both)"
    }
    elseif ($runBackend) {
        Write-Output "Backend dev server launching: $backendUrl (Ctrl+C stops)"
    }
    else {
        Write-Output "Frontend dev server launching: $frontendUrl (proxy -> $backendUrl, Ctrl+C stops)"
    }

    $nextScanUtc = [DateTime]::UtcNow.AddMilliseconds(750)
    while ($true) {
        Start-Sleep -Milliseconds 250

        if ($runFrontend -and $null -ne $frontendProc -and $frontendProc.HasExited) {
            $feCode = $frontendProc.ExitCode
            Write-Output "[frontend] Exited with code $feCode; stopping dev session."
            $exitCode = if ($null -ne $feCode) { [int]$feCode } else { 1 }
            break
        }

        if ($runBackend) {
            if ($null -ne $backendProc -and $backendProc.HasExited -and -not $backendExitedNotified) {
                $beCode = $backendProc.ExitCode
                Write-Output "[backend] Exited with code $beCode; waiting for server/ source changes to rebuild and restart (Ctrl+C to stop)."
                $backendExitedNotified = $true
            }

            $nowUtc = [DateTime]::UtcNow
            if ($nowUtc -ge $nextScanUtc) {
                $nextScanUtc = $nowUtc.AddMilliseconds(750)
                $latestSnapshot = Get-ServerSourceSnapshot -ServerDir $serverDir
                $diffSummary = Find-SnapshotDiffSummary -Before $baselineSnapshot -After $latestSnapshot
                if ($null -ne $diffSummary) {
                    $baselineSnapshot = $latestSnapshot
                    $pendingChangeUtc = $nowUtc
                    $pendingChangeLabel = $diffSummary
                }
            }

            if ($null -ne $pendingChangeUtc -and ([DateTime]::UtcNow - $pendingChangeUtc).TotalMilliseconds -ge 800) {
                $label = $pendingChangeLabel
                $pendingChangeUtc = $null
                $pendingChangeLabel = $null
                Write-Output "[backend] Source change detected ($label); restarting backend..."
                Stop-ProcessTree -Process $backendProc
                $backendProc = $null
                $backendExitedNotified = $false
                $backendProc = Start-ChildProcess -FileName $comSpec -Arguments $backendArgs -WorkingDirectory $serverDir -EnvOverrides $backendEnv
            }
        }
    }
}
finally {
    if ($null -ne $frontendProc) {
        Write-Output '[frontend] Stopping...'
        Stop-ProcessTree -Process $frontendProc
    }
    if ($null -ne $backendProc) {
        Write-Output '[backend] Stopping...'
        Stop-ProcessTree -Process $backendProc
    }
}

exit $exitCode
