@echo off
rem Builds TranslateServer. See build.ps1 for the flags.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build.ps1" %*
exit /b %ERRORLEVEL%
