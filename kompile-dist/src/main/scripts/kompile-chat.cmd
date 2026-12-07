@echo off
setlocal enabledelayedexpansion

REM Launch Kompile Chat (full kompile-chat.jar or slim kompile-chat-harness.jar) on Windows.

set "SCRIPT_DIR=%~dp0"
for %%I in ("%SCRIPT_DIR%..") do set "DIST_HOME=%%~fI"

set "PORT=%KOMPILE_CHAT_PORT%"
if "%PORT%"=="" set "PORT=8081"
set "HEAP=%KOMPILE_CHAT_HEAP%"
if "%HEAP%"=="" set "HEAP=-Xmx4g"

set "KOMPILE_HOME_DIR=%KOMPILE_HOME%"
if "%KOMPILE_HOME_DIR%"=="" set "KOMPILE_HOME_DIR=%USERPROFILE%\.kompile"
set "KOMPILE_TMP_DIR=%KOMPILE_HOME_DIR%\tmp"
if not exist "%KOMPILE_TMP_DIR%" mkdir "%KOMPILE_TMP_DIR%" 2>nul
set "TMPDIR=%KOMPILE_TMP_DIR%"
set "TMP=%KOMPILE_TMP_DIR%"
set "TEMP=%KOMPILE_TMP_DIR%"

set "NATIVE_BIN=%DIST_HOME%\bin\kompile-chat.exe"
if exist "%NATIVE_BIN%" if not "%KOMPILE_FORCE_JVM%"=="1" if not "%KOMPILE_PREFER_JVM%"=="1" (
    "%NATIVE_BIN%" "-Djava.io.tmpdir=%KOMPILE_TMP_DIR%" "-Dkompile.dist.home=%DIST_HOME%" "-Dspring.config.additional-location=optional:file:%DIST_HOME%/conf/" "--server.port=%PORT%" %*
    exit /b !ERRORLEVEL!
)

set "JAR=%DIST_HOME%\lib\kompile-chat.jar"
if not exist "%JAR%" if exist "%DIST_HOME%\lib\kompile-chat-harness.jar" (
    set "JAR=%DIST_HOME%\lib\kompile-chat-harness.jar"
)
if not exist "%JAR%" (
    echo error: neither native binary %NATIVE_BIN% nor %DIST_HOME%\lib\kompile-chat.jar / kompile-chat-harness.jar found 1>&2
    exit /b 1
)

set "JAVA_BIN="
if not "%KOMPILE_JAVA%"=="" if exist "%KOMPILE_JAVA%" set "JAVA_BIN=%KOMPILE_JAVA%"
if "%JAVA_BIN%"=="" if exist "%DIST_HOME%\runtime\bin\java.exe" set "JAVA_BIN=%DIST_HOME%\runtime\bin\java.exe"
if "%JAVA_BIN%"=="" if exist "%KOMPILE_HOME_DIR%\runtime\bin\java.exe" set "JAVA_BIN=%KOMPILE_HOME_DIR%\runtime\bin\java.exe"
if "%JAVA_BIN%"=="" if not "%JAVA_HOME%"=="" if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_BIN=%JAVA_HOME%\bin\java.exe"
if "%JAVA_BIN%"=="" (
    where java >nul 2>nul
    if !errorlevel! equ 0 set "JAVA_BIN=java"
)
if "%JAVA_BIN%"=="" if exist "%USERPROFILE%\.jbang\currentjdk\bin\java.exe" set "JAVA_BIN=%USERPROFILE%\.jbang\currentjdk\bin\java.exe"
if "%JAVA_BIN%"=="" if exist "%USERPROFILE%\.jbang\cache\jdks\21\bin\java.exe" set "JAVA_BIN=%USERPROFILE%\.jbang\cache\jdks\21\bin\java.exe"
if "%JAVA_BIN%"=="" if exist "%KOMPILE_HOME_DIR%\runtime\jbang\currentjdk\bin\java.exe" set "JAVA_BIN=%KOMPILE_HOME_DIR%\runtime\jbang\currentjdk\bin\java.exe"
if "%JAVA_BIN%"=="" if exist "%KOMPILE_HOME_DIR%\runtime\jbang\cache\jdks\21\bin\java.exe" set "JAVA_BIN=%KOMPILE_HOME_DIR%\runtime\jbang\cache\jdks\21\bin\java.exe"
if "%JAVA_BIN%"=="" if not "%KOMPILE_NO_AUTO_JAVA%"=="1" (
    set "JBANG_BIN="
    where jbang >nul 2>nul
    if !errorlevel! equ 0 set "JBANG_BIN=jbang"
    if "!JBANG_BIN!"=="" if exist "%USERPROFILE%\.jbang\bin\jbang.cmd" set "JBANG_BIN=%USERPROFILE%\.jbang\bin\jbang.cmd"
    if "!JBANG_BIN!"=="" if exist "%KOMPILE_HOME_DIR%\runtime\jbang\bin\jbang.cmd" set "JBANG_BIN=%KOMPILE_HOME_DIR%\runtime\jbang\bin\jbang.cmd"
    if not "!JBANG_BIN!"=="" (
        echo No Java runtime found - installing Java 21 via JBang... 1>&2
        call "!JBANG_BIN!" jdk install 21 1>&2
        for /f "usebackq delims=" %%J in (`call "!JBANG_BIN!" jdk home 21 2^>nul`) do (
            if exist "%%J\bin\java.exe" set "JAVA_BIN=%%J\bin\java.exe"
        )
    ) else (
        echo No Java runtime found - bootstrapping Java 21 via JBang into %KOMPILE_HOME_DIR%\runtime\jbang... 1>&2
        powershell -NoProfile -ExecutionPolicy Bypass -Command "$env:JBANG_DIR='%KOMPILE_HOME_DIR%\runtime\jbang'; $env:JBANG_DEFAULT_JAVA_VERSION='21'; iex \"& { $(iwr -useb https://ps.jbang.dev) } jdk install 21\"" 1>&2
        if exist "%KOMPILE_HOME_DIR%\runtime\jbang\cache\jdks\21\bin\java.exe" set "JAVA_BIN=%KOMPILE_HOME_DIR%\runtime\jbang\cache\jdks\21\bin\java.exe"
        if "!JAVA_BIN!"=="" if exist "%KOMPILE_HOME_DIR%\runtime\jbang\currentjdk\bin\java.exe" set "JAVA_BIN=%KOMPILE_HOME_DIR%\runtime\jbang\currentjdk\bin\java.exe"
    )
)
if "%JAVA_BIN%"=="" (
    echo error: no Java runtime found and automatic JBang JDK bootstrap failed. Install Java 21+, set JAVA_HOME, or install JBang. 1>&2
    exit /b 1
)
if "%KOMPILE_JAVA%"=="" set "KOMPILE_JAVA=%JAVA_BIN%"

"%JAVA_BIN%" %HEAP% "-Djava.io.tmpdir=%KOMPILE_TMP_DIR%" "-Dkompile.dist.home=%DIST_HOME%" "-Dspring.config.additional-location=optional:file:%DIST_HOME%/conf/" -jar "%JAR%" "--server.port=%PORT%" %*
exit /b %ERRORLEVEL%
