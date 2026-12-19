@echo off
rem Tests the app and builds f-maps.apk in this folder.
rem   build-apk.cmd             build with the timetable that is already there
rem   build-apk.cmd --refresh   download new timetables first
setlocal
cd /d "%~dp0"

if not "%~1"=="" if /i not "%~1"=="--refresh" (
    echo Unknown option: %~1. Use build-apk.cmd or build-apk.cmd --refresh
    exit /b 1
)

rem The JDK set up for this project comes first: JAVA_HOME may point to an older Java.
if exist "%USERPROFILE%\android-build\jdk\bin\java.exe" set "JAVA_HOME=%USERPROFILE%\android-build\jdk"
if not defined JAVA_HOME (
    echo No JDK found. Set JAVA_HOME to JDK 17 or newer.
    exit /b 1
)

if /i "%~1"=="--refresh" (
    python tools\build.py --refresh || goto failed
)

call .\gradlew.bat testDebugUnitTest assembleRelease --console=plain || goto failed
copy /y app\build\outputs\apk\release\app-release.apk f-maps.apk >nul || goto failed

echo.
echo Done: %CD%\f-maps.apk
exit /b 0

:failed
echo.
echo FAILED. f-maps.apk was not updated.
exit /b 1
