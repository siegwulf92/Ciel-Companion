@echo off
set "CIEL_ROOT=%~dp0"
if not exist "%CIEL_ROOT%tools\startup\Start-Ciel.ps1" goto incomplete
if not exist "%CIEL_ROOT%OpenJarvis-main\openjarvis.py" goto incomplete
REM Use the same guarded launcher as Task Scheduler. It selects the current
REM reviewed JAR, enforces the single-instance lock, and records startup
REM failures instead of leaving a second Java process behind.
powershell.exe -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -File "%CIEL_ROOT%tools\startup\Start-Ciel.ps1"
exit /b %ERRORLEVEL%

:incomplete
>&2 echo This download is missing the Ciel launcher or Python core.
>&2 echo Use a complete Ciel installation before running this launcher.
exit /b 2
