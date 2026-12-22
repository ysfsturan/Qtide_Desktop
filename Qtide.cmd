@echo off
rem ---------------------------------------------------------------------------
rem Qtide desktop launcher for Windows.
rem
rem Finds a JDK (JAVA_HOME or Android Studio's bundled JBR), builds the desktop
rem distribution on first use, then starts the app:
rem   Qtide.cmd                 -> opens the control panel (no console window)
rem   Qtide.cmd --demo          -> dummy backends, no accounts needed
rem   Qtide.cmd --headless      -> server only, stays in this console (Ctrl+C stops)
rem   Qtide.cmd --python-setup  -> create the Python environment for Appel/Amazin
rem   Qtide.cmd --python-check  -> show the detected Python runtime
rem   Qtide.cmd --version
rem ---------------------------------------------------------------------------
setlocal EnableExtensions
set "ROOT=%~dp0"
set "DIST=%ROOT%desktop\build\install\Qtide"

rem A JAVA_HOME that does not contain a JDK is ignored instead of failing later.
if defined JAVA_HOME if not exist "%JAVA_HOME%\bin\java.exe" set "JAVA_HOME="
if not defined JAVA_HOME (
  if exist "%ProgramFiles%\Android\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=%ProgramFiles%\Android\Android Studio\jbr"
)
if not defined JAVA_HOME (
  where java >nul 2>nul
  if errorlevel 1 (
    echo Java 17+ was not found. Install a JDK or Android Studio and set JAVA_HOME.
    exit /b 1
  )
)
if defined JAVA_HOME (
  set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
  set "JAVAW_EXE=%JAVA_HOME%\bin\javaw.exe"
) else (
  set "JAVA_EXE=java"
  set "JAVAW_EXE=javaw"
)

if not exist "%DIST%\lib\qtide-desktop.jar" (
  echo Building the Qtide desktop distribution...
  call "%ROOT%gradlew.bat" :desktop:installDist --console=plain
  if errorlevel 1 exit /b 1
)

rem Console flags print to this window; everything else opens the window with javaw.
set "CONSOLE="
for %%A in (%*) do (
  if /I "%%~A"=="--headless" set "CONSOLE=1"
  if /I "%%~A"=="--version" set "CONSOLE=1"
  if /I "%%~A"=="--python-check" set "CONSOLE=1"
  if /I "%%~A"=="--python-setup" set "CONSOLE=1"
  if /I "%%~A"=="--python-selftest" set "CONSOLE=1"
)
if defined CONSOLE (
  "%JAVA_EXE%" -Dfile.encoding=UTF-8 -Xmx512m -cp "%DIST%\lib\*" com.qtide.desktop.MainKt %*
  exit /b %ERRORLEVEL%
)
start "" "%JAVAW_EXE%" -Dfile.encoding=UTF-8 -Xmx512m -cp "%DIST%\lib\*" com.qtide.desktop.MainKt %*
exit /b 0
