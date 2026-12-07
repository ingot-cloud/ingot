@echo off
setlocal EnableExtensions DisableDelayedExpansion
if /i "%~1"=="--help" goto help
if /i "%~1"=="-h" goto help
if /i "%~2"=="--help" goto help
if /i "%~2"=="-h" goto help
for %%I in ("%~dp0..") do set "ROOT=%%~fI"
set "TOOLS=%ROOT%\ingot-plugin\ingot-environment-plugin"
set "JAVA=java.exe"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java.exe"
"%JAVA%" --version >nul 2>&1
if errorlevel 1 (
    echo Install JDK 21 and check JAVA_HOME or PATH. 1>&2
    exit /b 2
)
if exist "%ROOT%\.git" (
    where git.exe >nul 2>&1
    if errorlevel 1 (
        echo Install Git and check PATH. 1>&2
        exit /b 2
    )
)
pushd "%ROOT%" || exit /b 1
call gradlew.bat -q --no-configuration-cache -p ingot-plugin\ingot-environment-plugin :cli:installDist <nul
set "BUILD_RESULT=%errorlevel%"
popd
if not "%BUILD_RESULT%"=="0" exit /b %BUILD_RESULT%
"%JAVA%" -cp "%TOOLS%\cli\build\install\cli\lib\*" com.ingot.env.Main "%ROOT%" %*
exit /b %errorlevel%

:help
echo Ingot DEV setup. See "%~dp0README.md"
echo setup.bat                         Prepare and check DEV from services-env/env.gradle
echo setup.bat setup --env ENV [--env-dir DIR]
echo setup.bat init --env ENV [--env-dir DIR]
echo setup.bat import --env ENV --from-dir DIR --config-dir GROUP [--dry-run] [--env-dir DIR]
echo setup.bat prepare --env ENV [--config-dir GROUP] [--env-dir DIR]
echo setup.bat check --env ENV [--env-dir DIR] [--config-dir GROUP] [--compose-env FILE]
echo setup.bat check --env ENV --process-env --service NAME --config-dir GROUP
echo ENV is dev, test or prod. For test/prod use --env-dir, INGOT_TEST_ENV_DIR / INGOT_PROD_ENV_DIR, or local.gradle.
exit /b 0
