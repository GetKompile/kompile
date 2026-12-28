@echo off
setlocal enabledelayedexpansion

REM Launch the Kompile CLI uber JAR on Windows (platform-neutral JVM launcher).
REM Automatically detects optional lib\kompile-local-runtime.jar companion overlay.

set "SCRIPT_DIR=%~dp0"
for %%I in ("%SCRIPT_DIR%..") do set "DIST_HOME=%%~fI"

set "CLI_JAR=%DIST_HOME%\lib\kompile-cli.jar"
set "IS_REMOTE_ONLY_JAR=false"
if not exist "%CLI_JAR%" (
    if exist "%DIST_HOME%\lib\kompile-cli-harness.jar" (
        set "CLI_JAR=%DIST_HOME%\lib\kompile-cli-harness.jar"
    ) else if exist "%DIST_HOME%\lib\kompile-remote.jar" (
        set "CLI_JAR=%DIST_HOME%\lib\kompile-remote.jar"
        set "IS_REMOTE_ONLY_JAR=true"
    ) else (
        echo error: Kompile CLI uber JAR not found: %DIST_HOME%\lib\kompile-cli.jar 1>&2
        exit /b 1
    )
)

set "KOMPILE_HOME_DIR=%KOMPILE_HOME%"
if "%KOMPILE_HOME_DIR%"=="" set "KOMPILE_HOME_DIR=%USERPROFILE%\.kompile"
set "KOMPILE_TMP_DIR=%KOMPILE_HOME_DIR%\tmp"
if not exist "%KOMPILE_TMP_DIR%" mkdir "%KOMPILE_TMP_DIR%" 2>nul
set "TMPDIR=%KOMPILE_TMP_DIR%"
set "TMP=%KOMPILE_TMP_DIR%"
set "TEMP=%KOMPILE_TMP_DIR%"

set "HAS_EMBEDDED_LOCAL_RUNTIME=false"
for %%F in ("%CLI_JAR%") do (
    if %%~zF GEQ 419430400 set "HAS_EMBEDDED_LOCAL_RUNTIME=true"
)
set "LOCAL_RUNTIME_JAR="
if "%IS_REMOTE_ONLY_JAR%"=="false" if "%HAS_EMBEDDED_LOCAL_RUNTIME%"=="false" if "%KOMPILE_CLI_REMOTE_ONLY%"=="" (
    if exist "%DIST_HOME%\lib\kompile-local-runtime.jar" (
        set "LOCAL_RUNTIME_JAR=%DIST_HOME%\lib\kompile-local-runtime.jar"
    ) else if exist "%KOMPILE_HOME_DIR%\lib\kompile-local-runtime.jar" (
        set "LOCAL_RUNTIME_JAR=%KOMPILE_HOME_DIR%\lib\kompile-local-runtime.jar"
    ) else if exist "%DIST_HOME%\components\kompile-local-runtime" (
        for /r "%DIST_HOME%\components\kompile-local-runtime" %%F in (*.jar) do set "LOCAL_RUNTIME_JAR=%%F"
    ) else if exist "%KOMPILE_HOME_DIR%\components\kompile-local-runtime" (
        for /r "%KOMPILE_HOME_DIR%\components\kompile-local-runtime" %%F in (*.jar) do set "LOCAL_RUNTIME_JAR=%%F"
    )
)

set "EXTRA_CP="
if not "%LOCAL_RUNTIME_JAR%"=="" set "EXTRA_CP=%LOCAL_RUNTIME_JAR%"

REM Optional drop-in physical extension JARs (CliExtension / CliToolProvider via ServiceLoader).
REM Set KOMPILE_NO_EXTENSION_JARS=1 (or run `kompile extension remove <id>`) to bypass for recovery.
set "SKIP_EXTENSION_JARS=false"
if "%KOMPILE_NO_EXTENSION_JARS%"=="1" set "SKIP_EXTENSION_JARS=true"
if /i "%~1"=="extension" if /i "%~2"=="remove" set "SKIP_EXTENSION_JARS=true"
if "%IS_REMOTE_ONLY_JAR%"=="false" if "%SKIP_EXTENSION_JARS%"=="false" (
    for %%D in ("%DIST_HOME%\lib\extensions" "%KOMPILE_HOME_DIR%\extensions\jars") do (
        if exist "%%~D" (
            for %%J in ("%%~D\*.jar") do (
                if exist "%%~fJ" (
                    if "!EXTRA_CP!"=="" (
                        set "EXTRA_CP=%%~fJ"
                    ) else (
                        set "EXTRA_CP=!EXTRA_CP!;%%~fJ"
                    )
                )
            )
        )
    )
)

if "%KOMPILE_INSTALL_DIR%"=="" set "KOMPILE_INSTALL_DIR=%DIST_HOME%"
if "%KOMPILE_DIST_HOME%"=="" set "KOMPILE_DIST_HOME=%DIST_HOME%"

set "JAVA_BIN="
if not "%KOMPILE_JAVA%"=="" if exist "%KOMPILE_JAVA%" set "JAVA_BIN=%KOMPILE_JAVA%"
if "%JAVA_BIN%"=="" if not "%JAVA_HOME%"=="" if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_BIN=%JAVA_HOME%\bin\java.exe"
if "%JAVA_BIN%"=="" (
    where java >nul 2>nul
    if !errorlevel! equ 0 set "JAVA_BIN=java"
)
if "%JAVA_BIN%"=="" if exist "%DIST_HOME%\runtime\bin\java.exe" set "JAVA_BIN=%DIST_HOME%\runtime\bin\java.exe"
if "%JAVA_BIN%"=="" if exist "%KOMPILE_HOME_DIR%\runtime\bin\java.exe" set "JAVA_BIN=%KOMPILE_HOME_DIR%\runtime\bin\java.exe"
if "%JAVA_BIN%"=="" if exist "%USERPROFILE%\.jbang\currentjdk\bin\java.exe" set "JAVA_BIN=%USERPROFILE%\.jbang\currentjdk\bin\java.exe"
if "%JAVA_BIN%"=="" if exist "%USERPROFILE%\.jbang\cache\jdks\21\bin\java.exe" set "JAVA_BIN=%USERPROFILE%\.jbang\cache\jdks\21\bin\java.exe"
if "%JAVA_BIN%"=="" if exist "%KOMPILE_HOME_DIR%\runtime\jbang\currentjdk\bin\java.exe" set "JAVA_BIN=%KOMPILE_HOME_DIR%\runtime\jbang\currentjdk\bin\java.exe"
if "%JAVA_BIN%"=="" if exist "%KOMPILE_HOME_DIR%\runtime\jbang\cache\jdks\21\bin\java.exe" set "JAVA_BIN=%KOMPILE_HOME_DIR%\runtime\jbang\cache\jdks\21\bin\java.exe"
if not "%JAVA_BIN%"=="" goto :java_ready
if "%KOMPILE_NO_AUTO_JAVA%"=="1" goto :java_ready

set "JBANG_BIN="
where jbang >nul 2>nul
if %errorlevel% equ 0 set "JBANG_BIN=jbang"
if "%JBANG_BIN%"=="" if exist "%USERPROFILE%\.jbang\bin\jbang.cmd" set "JBANG_BIN=%USERPROFILE%\.jbang\bin\jbang.cmd"
if "%JBANG_BIN%"=="" if exist "%KOMPILE_HOME_DIR%\runtime\jbang\bin\jbang.cmd" set "JBANG_BIN=%KOMPILE_HOME_DIR%\runtime\jbang\bin\jbang.cmd"
if "%JBANG_BIN%"=="" goto :jbang_bootstrap

echo No Java runtime found - installing Java 21 via JBang... 1>&2
call "%JBANG_BIN%" jdk install 21 1>&2
for /f "usebackq delims=" %%J in (`call "%JBANG_BIN%" jdk home 21 2^>nul`) do (
    if exist "%%J\bin\java.exe" set "JAVA_BIN=%%J\bin\java.exe"
)
goto :java_ready

:jbang_bootstrap
echo No Java runtime found - bootstrapping Java 21 via JBang into %KOMPILE_HOME_DIR%\runtime\jbang... 1>&2
powershell -NoProfile -ExecutionPolicy Bypass -Command "$env:JBANG_DIR='%KOMPILE_HOME_DIR%\runtime\jbang'; $env:JBANG_DEFAULT_JAVA_VERSION='21'; & ([scriptblock]::Create((irm https://ps.jbang.dev))) jdk install 21" 1>&2
if exist "%KOMPILE_HOME_DIR%\runtime\jbang\cache\jdks\21\bin\java.exe" set "JAVA_BIN=%KOMPILE_HOME_DIR%\runtime\jbang\cache\jdks\21\bin\java.exe"
if "%JAVA_BIN%"=="" if exist "%KOMPILE_HOME_DIR%\runtime\jbang\currentjdk\bin\java.exe" set "JAVA_BIN=%KOMPILE_HOME_DIR%\runtime\jbang\currentjdk\bin\java.exe"

:java_ready
if "%JAVA_BIN%"=="" (
    echo error: no Java runtime found and automatic JBang JDK bootstrap failed. Install Java 17+, set JAVA_HOME, or install JBang. 1>&2
    exit /b 1
)
if "%KOMPILE_JAVA%"=="" set "KOMPILE_JAVA=%JAVA_BIN%"

set "INIT_HEAP=%KOMPILE_CLI_INITIAL_HEAP%"
if "%INIT_HEAP%"=="" set "INIT_HEAP=64m"
set "MAX_HEAP_ARG="
if not "%KOMPILE_CLI_MAX_HEAP%"=="" (
    if /i not "%KOMPILE_CLI_MAX_HEAP%"=="off" set "MAX_HEAP_ARG=-Xmx%KOMPILE_CLI_MAX_HEAP%"
) else (
    set "MAX_HEAP_ARG=-Xmx2048m"
)

if not "%EXTRA_CP%"=="" (
    "%JAVA_BIN%" -Xms%INIT_HEAP% %MAX_HEAP_ARG% -Xlog:disable -Xlog:all=warning:stderr -Dfile.encoding=UTF-8 "-Djava.io.tmpdir=%KOMPILE_TMP_DIR%" "-Dkompile.dist.home=%DIST_HOME%" -cp "%CLI_JAR%;%EXTRA_CP%" ai.kompile.cli.main.MainCommand %*
) else (
    "%JAVA_BIN%" -Xms%INIT_HEAP% %MAX_HEAP_ARG% -Xlog:disable -Xlog:all=warning:stderr -Dfile.encoding=UTF-8 "-Djava.io.tmpdir=%KOMPILE_TMP_DIR%" "-Dkompile.dist.home=%DIST_HOME%" -jar "%CLI_JAR%" %*
)
exit /b %ERRORLEVEL%
