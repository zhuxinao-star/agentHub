@echo off
REM ==========================================================================
REM  Build the offline CodeMirror 6 bundle (web/vendor/cm6/cm6.js).
REM
REM  Source of truth : agenthub\web-src\cm6\entry.js  (this folder)
REM  Build sandbox   : runtime\data\tmp\cmbuild        (node_modules + esbuild)
REM  Output          : agenthub\src\main\resources\web\vendor\cm6\cm6.js
REM
REM  Why a copy step: the sandbox is disposable (tmp), the entry beside this
REM  script is what gets reviewed and committed. The copy is verified with
REM  fc so a stale sandbox can never silently get bundled.
REM
REM  Pure ASCII + CRLF on purpose: this machine runs cmd.exe in a legacy code
REM  page and rejects powershell from batch files. No, do not "improve" this.
REM ==========================================================================
setlocal enabledelayedexpansion

set "HERE=%~dp0"
pushd "%HERE%..\..\.." || goto :norepo
set "REPO=%CD%"
popd

set "SANDBOX=%REPO%\runtime\data\tmp\cmbuild"
set "SRC=%HERE%entry.js"
set "OUT=%REPO%\agenthub\src\main\resources\web\vendor\cm6\cm6.js"
set "ESBUILD=%SANDBOX%\node_modules\esbuild\bin\esbuild"

echo [cm6] repo   = %REPO%
echo [cm6] source = %SRC%
echo [cm6] output = %OUT%

if not exist "%SRC%" echo [cm6] ERROR: entry.js not found & goto :fail
if not exist "%SANDBOX%\package.json" echo [cm6] ERROR: build sandbox missing: %SANDBOX% & goto :fail
if not exist "%ESBUILD%" echo [cm6] ERROR: esbuild not installed in sandbox (npm install there first) & goto :fail
if not exist "%OUT%" echo [cm6] ERROR: output path does not exist: %OUT% & goto :fail

REM 1) refresh the sandbox entry from the reviewed copy
copy /Y "%SRC%" "%SANDBOX%\entry.js" >nul || goto :fail
fc /b "%SRC%" "%SANDBOX%\entry.js" >nul || (echo [cm6] ERROR: sandbox entry.js copy mismatch & goto :fail)

REM 2) bundle: IIFE, global AHCM, minified (same shape as the previous bundle)
pushd "%SANDBOX%" || goto :fail
node "%ESBUILD%" entry.js --bundle --minify --format=iife --global-name=AHCM --legal-comments=none --outfile="%OUT%"
set "RC=%ERRORLEVEL%"
popd
if not "%RC%"=="0" (echo [cm6] ERROR: esbuild rc=%RC% & goto :fail)

REM 3) sanity: the new symbols must be in the bundle
findstr /C:"AHCM" "%OUT%" >nul || (echo [cm6] ERROR: bundle missing global AHCM & goto :fail)

for %%F in ("%OUT%") do echo [cm6] OK: %%~fF  %%~zF bytes
endlocal & exit /b 0

:norepo
echo [cm6] ERROR: cannot resolve repo root from "%HERE%"
exit /b 1

:fail
endlocal & exit /b 1
