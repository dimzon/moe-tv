@echo off
setlocal EnableExtensions EnableDelayedExpansion
cd /d "%~dp0.."

rem ---------------------------------------------------------------------------
rem  Retrace an obfuscated stack trace with an R8 mapping (.txt or .txt.gz):
rem
rem    tools\retrace.cmd <mapping.txt[.gz]> <stacktrace.txt>
rem    e.g. tools\retrace.cmd build\mapping\universalRelease-1.22_195.txt.gz stack.txt
rem
rem  .gz maps are unpacked to %TEMP% on the fly, so the archive can stay
rem  compressed. R8 jar: %R8_JAR% or the default cmdline-tools path of this machine.
rem ---------------------------------------------------------------------------

if "%~2"=="" goto usage

set "MAP=%~1"
set "STACK=%~2"
set "R8=%R8_JAR%"
if not defined R8 set "R8=C:\Work\tools\androidsdk\cmdline-tools\latest\lib\r8.jar"

if not exist "%R8%" (
    echo ERROR: R8 jar not found: %R8%
    echo        Set R8_JAR to a local copy of r8.jar.
    exit /b 1
)
if not exist "%MAP%" (echo ERROR: mapping not found: %MAP% & exit /b 1)
if not exist "%STACK%" (echo ERROR: stack trace not found: %STACK% & exit /b 1)

set "REAL=%MAP%"
set "CLEAN="
if /I "%MAP:~-3%"==".gz" goto unpack
goto run

:unpack
rem no parentheses here: %REAL% must expand after the set above, not before it
set "REAL=%TEMP%\%~n1"
powershell -NoProfile -ExecutionPolicy Bypass -Command "try { $in=[IO.File]::OpenRead('%MAP%'); $gz=New-Object IO.Compression.GzipStream($in,[IO.Compression.CompressionMode]::Decompress); $out=[IO.File]::Create('%REAL%'); $gz.CopyTo($out); $out.Close(); $gz.Close(); $in.Close() } catch { Write-Error $_; exit 1 }"
if errorlevel 1 (
    echo ERROR: gunzip failed: %MAP%
    exit /b 1
)
set "CLEAN=1"

:run
java -cp "%R8%" com.android.tools.r8.retrace.Retrace "%REAL%" "%STACK%"
set "RC=%ERRORLEVEL%"
if defined CLEAN del /q "%REAL%" >nul
exit /b %RC%

:usage
echo Usage: tools\retrace.cmd ^<mapping.txt[.gz]^> ^<stacktrace.txt^>
echo   e.g. tools\retrace.cmd build\mapping\universalRelease-1.22_195.txt.gz stack.txt
exit /b 2
