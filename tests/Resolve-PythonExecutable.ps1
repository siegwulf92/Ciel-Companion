function Resolve-UsablePython {
    [CmdletBinding()]
    param(
        [string]$ExplicitPath,
        [string]$PythonLocation,
        [string[]]$CommandCandidates = @()
    )

    $checked = [System.Collections.Generic.List[string]]::new()
    $candidates = [System.Collections.Generic.List[string]]::new()
    if ($ExplicitPath) { [void]$candidates.Add($ExplicitPath) }
    if ($PythonLocation) { [void]$candidates.Add((Join-Path $PythonLocation 'python.exe')) }
    foreach ($candidate in $CommandCandidates) {
        if ($candidate) { [void]$candidates.Add($candidate) }
    }

    foreach ($candidate in $candidates) {
        $checked.Add($candidate)
        if (Test-Path -LiteralPath $candidate -PathType Leaf) {
            return (Resolve-Path -LiteralPath $candidate).Path
        }
    }

    $location = if ($PythonLocation) { $PythonLocation } else { '<unset>' }
    $checkedText = if ($checked.Count) { $checked -join '; ' } else { '<none>' }
    throw "No usable Python executable found. Checked: $checkedText. pythonLocation: $location"
}
