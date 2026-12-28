@powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0remote.ps1" stop
@if errorlevel 1 pause
