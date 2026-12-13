@echo off
rem kotachi launcher for Windows.
rem
rem It exports nothing: Gradle and every other process kotachi starts sees the caller's
rem environment unchanged. Settings reach the JVM as options only.
setlocal EnableExtensions

for %%I in ("%~dp0..") do set "KOTACHI_HOME_DIR=%%~fI"

set "JAVA_CMD="
if defined KOTACHI_JAVA_HOME (
    set "JAVA_CMD=%KOTACHI_JAVA_HOME%\bin\java.exe"
) else if defined JAVA_HOME (
    if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_CMD=%JAVA_HOME%\bin\java.exe"
)
if not defined JAVA_CMD (
    for %%I in (java.exe) do set "JAVA_CMD=%%~$PATH:I"
)
if not defined JAVA_CMD goto :no_java
if not exist "%JAVA_CMD%" goto :no_java

set "JAVA_SPEC="
for /f "tokens=1,2,3" %%A in (' "%JAVA_CMD%" -XshowSettings:properties -version 2^>^&1') do (
    if "%%A"=="java.specification.version" if "%%B"=="=" if not defined JAVA_SPEC set "JAVA_SPEC=%%C"
)
if not defined JAVA_SPEC goto :bad_version

set "JAVA_MAJOR=%JAVA_SPEC%"
if "%JAVA_MAJOR:~0,2%"=="1." set "JAVA_MAJOR=%JAVA_MAJOR:~2%"
for /f "delims=." %%M in ("%JAVA_MAJOR%") do set "JAVA_MAJOR=%%M"
if not defined JAVA_MAJOR goto :bad_version
for /f "delims=0123456789" %%X in ("%JAVA_MAJOR%") do goto :bad_version

if %JAVA_MAJOR% lss 17 goto :old_java

set "UNSAFE_OPT="
if %JAVA_MAJOR% geq 23 set "UNSAFE_OPT=--sun-misc-unsafe-memory-access=allow"

rem A JVM crash report goes to the temp directory, never into the project being analyzed.
set "ERR_DIR=%TEMP%"
if not defined ERR_DIR set "ERR_DIR=%TMP%"
if not defined ERR_DIR set "ERR_DIR=%SystemRoot%\Temp"

set "EXTRA_OPTS=%KOTACHI_OPTS%"

rem Clear launcher variables before starting the JVM so the user's build never sees them.
set "KOTACHI_OPTS=" & set "KOTACHI_JAVA_HOME=" & set "KOTACHI_HOME_DIR=" & set "JAVA_CMD=" & set "JAVA_SPEC=" & set "JAVA_MAJOR=" & set "UNSAFE_OPT=" & set "EXTRA_OPTS=" & set "ERR_DIR=" & "%JAVA_CMD%" -Xss16m -XX:+UseParallelGC "-XX:ErrorFile=%ERR_DIR%\kotachi-hs_err_pid%%p.log" %UNSAFE_OPT% %EXTRA_OPTS% -cp "%KOTACHI_HOME_DIR%\lib\kotachi-classpath.jar" io.github.onemorelint.kotachi.MainKt %*
exit /b %ERRORLEVEL%

:no_java
>&2 echo kotachi: no Java runtime found; install JDK 17 or newer, or set JAVA_HOME (or KOTACHI_JAVA_HOME)
exit /b 2

:bad_version
>&2 echo kotachi: cannot tell the version of %JAVA_CMD%; kotachi needs JDK 17 or newer
exit /b 2

:old_java
>&2 echo kotachi: %JAVA_CMD% is Java %JAVA_SPEC%; kotachi needs JDK 17 or newer (set KOTACHI_JAVA_HOME)
exit /b 2
