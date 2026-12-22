param([Parameter(Mandatory)][string]$Jar, [string]$Python)

$ErrorActionPreference = 'Stop'
$resolver = Join-Path $PSScriptRoot 'Resolve-PythonExecutable.ps1'
if (!(Test-Path -LiteralPath $resolver -PathType Leaf)) {
    throw "Python resolver is missing: $resolver"
}
. $resolver
$jarPath = (Resolve-Path -LiteralPath $Jar).Path
$cases = @(
    'AstronomyVisibilityRegression',
    'LocationPrivacyRegression',
    'com.cielcompanion.service.GameLaunchDeliveryRegression',
    'com.cielcompanion.service.GameWindowClassifierRegression',
    'MediaObservationRegression',
    'MusicMediaRegression',
    'PhonokanaRetryRegression',
    'SpeechPulseRegression',
    'SystemGuardianProcessRegression',
    'SystemPressureRegression',
    'ViewingProgressRegression',
    'DeviceProfileRegression',
    'UpsCapabilityRegression',
    'ApcUpsServiceTimestampRegression',
    'UpsEventTimestampJvmRegression'
)
$jvmOptions = @()
if ([Environment]::OSVersion.Platform -eq 'Win32NT') {
    $commandCandidates = @()
    foreach ($name in @('python.exe', 'py.exe')) {
        try {
            $command = Get-Command $name -CommandType Application -ErrorAction Stop
            if ($command.Source) { $commandCandidates += $command.Source }
        } catch { }
    }
    $pythonPath = Resolve-UsablePython `
        -ExplicitPath $Python `
        -PythonLocation $env:pythonLocation `
        -CommandCandidates $commandCandidates
    $jvmOptions += "-Dciel.python=$pythonPath"
    $cases += 'WindowlessProcessRegression'
}
$sources = foreach ($case in $cases) {
    $file = ($case -split '\.')[-1] + '.java'
    (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot $file)).Path
}

$tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath())
# Keep this compatible with Windows PowerShell 5.1, whose .NET surface does
# not include TrimEndingDirectorySeparator.  Do not trim a filesystem root
# such as `C:\`; only remove a redundant trailing separator from a longer
# path.
if ($tempRoot.Length -gt 3 -and ($tempRoot.EndsWith('\') -or $tempRoot.EndsWith('/'))) {
    $tempRoot = $tempRoot.Substring(0, $tempRoot.Length - 1)
}
$profileFixture = 'IdleAutoLockRegression'
$sources += (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'LocalRouterAuthRegression.java')).Path
$sources += (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot "$profileFixture.java")).Path
$classes = [IO.Path]::GetFullPath((Join-Path $tempRoot ('ciel-smoke-' + [guid]::NewGuid().ToString('N'))))
if ([IO.Path]::GetDirectoryName($classes) -ne $tempRoot) {
    throw 'Smoke test directory is outside the temporary directory'
}
[IO.Directory]::CreateDirectory($classes) | Out-Null
try {
    & javac -encoding UTF-8 -cp $jarPath -d $classes @sources
    if ($LASTEXITCODE) { throw 'Could not compile the companion smoke checks' }
    $classpath = $classes + [IO.Path]::PathSeparator + $jarPath
    foreach ($case in $cases) {
        & java @jvmOptions -cp $classpath $case
        if ($LASTEXITCODE) { throw "$case failed" }
    }
    $profileRoot = Join-Path $classes 'public-profile'
    [IO.Directory]::CreateDirectory((Join-Path $profileRoot '.local')) | Out-Null
    [IO.File]::WriteAllText((Join-Path $profileRoot '.local/public-runtime'), 'public')
    $savedProfile = $env:CIEL_PROFILE_PATH
    $savedSecrets = $env:CIEL_SECRETS_PATH
    try {
        $env:CIEL_PROFILE_PATH = Join-Path $profileRoot 'profile.properties'
        $env:CIEL_SECRETS_PATH = Join-Path $profileRoot 'secrets.properties'
        & java "-Dciel.root=$profileRoot" -cp $classpath LocalRouterAuthRegression
        if ($LASTEXITCODE) { throw 'Public router credential transport regression failed' }
        & java "-Dciel.root=$profileRoot" -cp $classpath $profileFixture false
        if ($LASTEXITCODE) { throw 'Public profile enabled automatic lock by default' }
        [IO.File]::WriteAllText($env:CIEL_PROFILE_PATH, "ciel.idleAutoLock.enabled=true")
        & java "-Dciel.root=$profileRoot" -cp $classpath $profileFixture true
        if ($LASTEXITCODE) { throw 'Public profile failed to honor explicit lock opt-in' }
    } finally {
        $env:CIEL_PROFILE_PATH = $savedProfile
        $env:CIEL_SECRETS_PATH = $savedSecrets
    }
    Write-Output "Companion smoke checks passed: $($cases.Count + 3)"
} finally {
    [IO.Directory]::Delete($classes, $true)
}
