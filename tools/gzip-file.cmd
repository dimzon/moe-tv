@echo off
setlocal EnableExtensions EnableDelayedExpansion
cd /d "%~dp0.."

rem ---------------------------------------------------------------------------
rem  Gzip a file: tools\gzip-file.cmd <source> <dest.gz>
rem
rem  R8 mapping.txt files are ~100 MB per release and compress ~15x, so the
rem  archive stores .txt.gz copies. PowerShell's GzipStream is built into every
rem  Windows 10+ machine; no extra tools required.
rem ---------------------------------------------------------------------------

if "%~2"=="" (
    echo Usage: tools\gzip-file.cmd ^<source^> ^<dest.gz^>
    exit /b 2
)
if not exist "%~1" (
    echo ERROR: source not found: %~1
    exit /b 1
)

powershell -NoProfile -ExecutionPolicy Bypass -Command "try { $src='%~1'; $dst='%~2'; $in=[IO.File]::OpenRead($src); $out=[IO.File]::Create($dst); $gs=New-Object IO.Compression.GzipStream($out,[IO.Compression.CompressionLevel]::Optimal); $in.CopyTo($gs); $gs.Close(); $out.Close(); $in.Close() } catch { Write-Error $_; exit 1 }"
if errorlevel 1 (
    echo ERROR: gzip failed: %~1 -^> %~2
    exit /b 1
)
exit /b 0
