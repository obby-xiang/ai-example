@echo off
rem Direct production-class Redis harness; no HTTP service and no project tests.
setlocal enabledelayedexpansion
set "SCRIPT_DIR=%~dp0"
set "REPO_ROOT=%SCRIPT_DIR%..\..\.."
set "BACKEND=%REPO_ROOT%\backend"
if "%MVN%"=="" set "MVN=mvn"
if "%PERF_MVN_MODE%"=="" set "PERF_MVN_MODE=online"
set "MVN_OFFLINE_FLAG="
if /i "%PERF_MVN_MODE%"=="online" goto :mvn_mode_ok
if /i "%PERF_MVN_MODE%"=="offline" (
  set "MVN_OFFLINE_FLAG=-o"
  goto :mvn_mode_ok
)
echo PERF_MVN_MODE must be online or offline
exit /b 2
:mvn_mode_ok
cd /d "%BACKEND%"
call "%MVN%" %MVN_OFFLINE_FLAG% -q dependency:build-classpath -Dmdep.includeScope=test -Dmdep.includeOptional=true -Dmdep.outputFile=target\redis-production-classpath.txt
if errorlevel 1 exit /b 1
set "FRESH=target\redis-production-fresh-classes"
set "TEST_CLASSES=target\redis-production-test-classes"
if exist "%FRESH%" rmdir /s /q "%FRESH%"
mkdir "%FRESH%"
if exist target\redis-production-main-sources.txt del target\redis-production-main-sources.txt
for /r "src\main\java" %%f in (*.java) do (
  set "SRC_FILE=%%f"
  >> target\redis-production-main-sources.txt echo !SRC_FILE:\=/!
)
set "PS_OPTIONS=$d=(Get-Location).Path; $cp=(Get-Content -Raw 'target\redis-production-classpath.txt').Trim().Replace([char]92,[char]47); $q=[char]34; $nl=[Environment]::NewLine; [IO.File]::WriteAllText((Join-Path $d 'target\redis-production-javac-main.options'), '-cp ' + $q + $cp + $q + $nl); [IO.File]::WriteAllText((Join-Path $d 'target\redis-production-javac-test.options'), '-cp ' + $q + 'target/redis-production-fresh-classes;' + $cp + $q + $nl); [IO.File]::WriteAllText((Join-Path $d 'target\redis-production-java.options'), '-cp ' + $q + 'target/redis-production-test-classes;target/redis-production-fresh-classes;' + $cp + $q + $nl)"
powershell -NoProfile -ExecutionPolicy Bypass -Command "%PS_OPTIONS%"
if errorlevel 1 exit /b 1
javac -encoding UTF-8 -proc:full -d "%FRESH%" @target\redis-production-javac-main.options @target\redis-production-main-sources.txt
if errorlevel 1 exit /b 1
if exist src\main\resources xcopy /E /I /Y src\main\resources "%FRESH%" >nul
if exist "%TEST_CLASSES%" rmdir /s /q "%TEST_CLASSES%"
mkdir "%TEST_CLASSES%"
if exist target\redis-production-sources.txt del target\redis-production-sources.txt
for /r "src\test\java\com\example\configmgr\perf\redis" %%f in (*.java) do (
  echo %%~nxf | findstr /i /v "Test.java" >nul && (
    set "SRC_FILE=%%f"
    >> target\redis-production-sources.txt echo !SRC_FILE:\=/!
  )
)
for /r "src\test\java\com\example\configmgr\perf\production" %%f in (*.java) do (
  echo %%~nxf | findstr /i /v "Test.java" >nul && (
    set "SRC_FILE=%%f"
    >> target\redis-production-sources.txt echo !SRC_FILE:\=/!
  )
)
echo src/test/java/com/example/configmgr/ai/run/TestRunIds.java>> target\redis-production-sources.txt
javac -encoding UTF-8 -proc:none -d "%TEST_CLASSES%" @target\redis-production-javac-test.options @target\redis-production-sources.txt
if errorlevel 1 exit /b 1
set "PERF_CLASSES_DIR=%CD%\%FRESH%"
set "PERF_TEST_CLASSES_DIR=%CD%\%TEST_CLASSES%"
java @target\redis-production-java.options com.example.configmgr.perf.production.ProductionHarnessMain %*
exit /b %errorlevel%
