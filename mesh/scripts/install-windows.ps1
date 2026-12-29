<#
.SYNOPSIS
  Instala nivela-mesh.exe en Windows como servicio silencioso en segundo plano (sin Docker ni consola).

.EXAMPLE
  .\install-windows.ps1 -Server "https://nivela.dawnt-lab.dev" -Secret "<API_SECRET>" -Room "Oficina"
  .\install-windows.ps1 -Binary ".\nivela-mesh.exe" -Secret "<API_SECRET>" -Room "Sala"
  .\install-windows.ps1 -Uninstall
#>
param(
  [string]$Server = "https://nivela.dawnt-lab.dev",
  [string]$Secret = "",
  [string]$NodeId = ($env:COMPUTERNAME.ToLower() -replace '[^a-z0-9\-_]', '-'),
  [string]$Name = $env:COMPUTERNAME,
  [string]$Room = "",
  [string]$WatchSensors = "",
  [string]$RelayAddr = "",
  [string]$Binary = "",
  [string]$Repo = "DawntDev/Nivela",
  [switch]$Uninstall
)

$ErrorActionPreference = "Stop"
$InstallDir = Join-Path $env:LOCALAPPDATA "NivelaMesh"
$ExePath = Join-Path $InstallDir "nivela-mesh.exe"
$RunnerVbs = Join-Path $InstallDir "run-hidden.vbs"
$LauncherCmd = Join-Path $InstallDir "start-node.cmd"
$SpoolPath = Join-Path $InstallDir "spool.jsonl"
$LogPath = Join-Path $InstallDir "nivela-mesh.log"
$TaskName = "NivelaMeshNode"

if ($Uninstall) {
  Stop-Process -Name "nivela-mesh" -Force -ErrorAction SilentlyContinue
  Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction SilentlyContinue
  if (Test-Path $InstallDir) { Remove-Item -Recurse -Force $InstallDir }
  Write-Host "Nivela Mesh desinstalado correctamente." -ForegroundColor Green
  exit 0
}

New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
Stop-Process -Name "nivela-mesh" -Force -ErrorAction SilentlyContinue

if ($Binary -ne "") {
  Copy-Item -Force $Binary $ExePath
} else {
  $Url = "https://github.com/$Repo/releases/latest/download/nivela-mesh-windows-x86_64.exe"
  Write-Host "Descargando $Url..."
  Invoke-WebRequest -Uri $Url -OutFile $ExePath
}

$EnvLines = @(
  "@echo off",
  "set NIVELA_SERVER=$Server",
  "set NIVELA_API_SECRET=$Secret",
  "set NIVELA_NODE_ID=$NodeId",
  "set NIVELA_NODE_NAME=$Name",
  "set NIVELA_ROOM=$Room",
  "set NIVELA_HEARTBEAT_SECS=12",
  "set NIVELA_SPOOL_PATH=$SpoolPath"
)
if ($WatchSensors -ne "") { $EnvLines += "set NIVELA_WATCH_SENSORS=$WatchSensors" }
if ($RelayAddr -ne "") { $EnvLines += "set NIVELA_RELAY_ADDR=$RelayAddr" }
$EnvLines += """$ExePath"" >> ""$LogPath"" 2>&1"
$EnvLines | Set-Content -Encoding ASCII $LauncherCmd

# Launcher VBS para correr completamente oculto sin ventana negra de consola
@"
Set WshShell = CreateObject("WScript.Shell")
WshShell.Run Chr(34) & "$LauncherCmd" & Chr(34), 0, False
"@ | Set-Content -Encoding ASCII $RunnerVbs

$Action = New-ScheduledTaskAction -Execute "wscript.exe" -Argument "`"$RunnerVbs`""
$Trigger = New-ScheduledTaskTrigger -AtLogOn
$Settings = New-ScheduledTaskSettingsSet `
  -AllowStartIfOnBatteries `
  -DontStopIfGoingOnBatteries `
  -ExecutionTimeLimit (New-TimeSpan -Seconds 0) `
  -RestartCount 999 `
  -RestartInterval (New-TimeSpan -Minutes 1)

Register-ScheduledTask -TaskName $TaskName -Action $Action -Trigger $Trigger -Settings $Settings -Force | Out-Null
Start-ScheduledTask -TaskName $TaskName

Write-Host ""
Write-Host "Nivela Mesh instalado y corriendo en segundo plano (sin ventana)." -ForegroundColor Green
Write-Host "  Binario: $ExePath"
Write-Host "  Logs:    $LogPath"
Write-Host "  Tarea:   $TaskName (inicia automáticamente al entrar a Windows)"
