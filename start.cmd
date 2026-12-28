@powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0remote.ps1" start
@if errorlevel 1 pause
