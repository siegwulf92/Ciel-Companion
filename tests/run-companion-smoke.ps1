param([Parameter(Mandatory)][string]$Jar)
$ErrorActionPreference = 'Stop'
$jarPath = (Resolve-Path -LiteralPath $Jar).Path
$classes = New-Item -ItemType Directory -Path (Join-Path ([IO.Path]::GetTempPath()) ('ciel-smoke-' + [guid]::NewGuid()))
$cases = 'SystemPressureRegression','PhonokanaRetryRegression'
foreach ($case in $cases) {
    & javac -encoding UTF-8 -cp $jarPath -d $classes.FullName (Join-Path $PSScriptRoot "$case.java")
    if ($LASTEXITCODE) { throw "Could not compile $case" }
    & java -cp ($classes.FullName + [IO.Path]::PathSeparator + $jarPath) $case
    if ($LASTEXITCODE) { throw "$case failed" }
}
