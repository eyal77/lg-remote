# Starts or stops the TV remote server in the background. Used by start.cmd and stop.cmd.
param([Parameter(Mandatory)][ValidateSet('start', 'stop')][string]$Action)
$port = if ($env:PORT) { [int]$env:PORT } else { 8090 }

function Get-Listener {
  $c = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction Ignore | Select-Object -First 1
  if ($c) { Get-CimInstance Win32_Process -Filter "ProcessId=$($c.OwningProcess)" }
}

$p = Get-Listener
# Never touch another program that happens to use this port.
if ($p -and -not ($p.Name -eq 'node.exe' -and $p.CommandLine -match 'server\.mjs')) {
  Write-Host "Port $port is used by another program: $($p.Name) (PID $($p.ProcessId))"; exit 1
}

if ($Action -eq 'stop') {
  if (-not $p) { Write-Host 'Not running'; exit 0 }
  Stop-Process -Id $p.ProcessId -Force -ErrorAction Stop
  Write-Host 'Stopped'; exit 0
}

if ($p) { Write-Host "Already running: http://localhost:$port"; exit 0 }
Start-Process node -ArgumentList 'server.mjs' -WorkingDirectory $PSScriptRoot -WindowStyle Hidden -ErrorAction Stop
for ($i = 0; $i -lt 20; $i++) {
  Start-Sleep -Milliseconds 250
  if (Get-Listener) { Write-Host "Started: http://localhost:$port"; exit 0 }
}
Write-Host 'Failed to start. Run "node server.mjs" to see the error.'; exit 1
