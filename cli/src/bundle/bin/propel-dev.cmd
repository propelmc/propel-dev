@echo off
rem Propel Dev, on the Java runtime that came with it: it needs no Java on the PATH.
rem The release archive holds bin\ (this), lib\propel-dev.jar and runtime\ (a jlink image).
setlocal
set "ROOT=%~dp0.."
"%ROOT%\runtime\bin\java.exe" --enable-native-access=ALL-UNNAMED -jar "%ROOT%\lib\propel-dev.jar" %*
exit /b %ERRORLEVEL%
