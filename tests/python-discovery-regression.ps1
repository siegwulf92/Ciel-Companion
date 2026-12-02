$ErrorActionPreference = 'Stop'
$resolver = Join-Path $PSScriptRoot 'Resolve-PythonExecutable.ps1'
. $resolver

$root = Join-Path ([IO.Path]::GetTempPath()) ('ciel-python-discovery-' + [guid]::NewGuid().ToString('N'))
[IO.Directory]::CreateDirectory($root) | Out-Null
try {
    $location = Join-Path $root 'setup-python'
    [IO.Directory]::CreateDirectory($location) | Out-Null
    $installed = Join-Path $location 'python.exe'
    [IO.File]::WriteAllText($installed, 'fixture')
    $stale = Join-Path $root 'WindowsApps\python.exe'
    $selected = Resolve-UsablePython `
        -PythonLocation $location `
        -CommandCandidates @($stale)
    if ($selected -ne (Resolve-Path -LiteralPath $installed).Path) {
        throw "Expected setup-python executable, got: $selected"
    }
    Write-Output 'Python discovery regression passed: setup-python wins over stale WindowsApps alias'
} finally {
    if (Test-Path -LiteralPath $root) { [IO.Directory]::Delete($root, $true) }
}
