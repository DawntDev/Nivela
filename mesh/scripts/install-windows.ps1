<#
.SYNOPSIS
  Instala nivela-mesh.exe en Windows como servicio silencioso en segundo plano (sin Docker ni consola).

.EXAMPLE
  .\install-windows.ps1 -Server "https://nivela.example.com" -Code "ABC123"
  .\install-windows.ps1 -Server "https://nivela.example.com" -Token "niv_dev_..."
  .\install-windows.ps1 -Uninstall
#>
param(
  [string]$Server = "https://nivela.example.com",
  [string]$Code = "",
  [Alias("Secret")]
  [string]$Token = "",
  [string]$NodeId = ($env:COMPUTERNAME.ToLower() -replace '[^a-z0-9\-_]', '-'),
  [string]$Name = "",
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

$Server = $Server.TrimEnd('/')

if ($Code -ne "") {
  Write-Host "Canjeando código de vinculación Mesh en $Server..."
  $Body = @{ code = $Code.Trim().ToUpper() } | ConvertTo-Json -Compress
  $Redeemed = Invoke-RestMethod -Method Post `
    -Uri "$Server/api/nivela/devices/redeem" `
    -ContentType "application/json" `
    -Body $Body
  if ($Redeemed.role -ne "mesh-node") {
    throw "El código corresponde a '$($Redeemed.role)', no a un Nodo Mesh. Genera un código con rol 'Nodo Mesh' en la web."
  }
  $Token = $Redeemed.deviceToken
  if ($Room -eq "" -and $Redeemed.room) { $Room = $Redeemed.room }
  if ($Name -eq "" -and $Redeemed.label) { $Name = $Redeemed.label }
}

if ($Token -eq "" -or -not $Token.StartsWith("niv_dev_")) {
  throw "Se requiere un token de Nodo Mesh (niv_dev_...) o un código de 6 caracteres (-Code). El secreto maestro de administrador no se acepta en nodos Mesh."
}

if ($Name -eq "") { $Name = $env:COMPUTERNAME }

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
  "set NIVELA_API_SECRET=$Token",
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
