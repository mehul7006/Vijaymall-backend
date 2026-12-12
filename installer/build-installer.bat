@echo off
rem Double-click to build the installer. Add "skip" to reuse the last backend jar and web build:  build-installer.bat skip
if /i "%~1"=="skip" (set "ARG=-SkipBuild") else (set "ARG=")
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build-installer.ps1" %ARG%
pause
