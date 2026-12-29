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
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$InstallDir = Join-Path $env:LOCALAPPDATA "NivelaMesh"
$ExePath = Join-Path $InstallDir "nivela-mesh.exe"
$RunnerVbs = Join-Path $InstallDir "run-hidden.vbs"
$LauncherCmd = Join-Path $InstallDir "start-node.cmd"
$SpoolPath = Join-Path $InstallDir "spool.jsonl"
$LogPath = Join-Path $InstallDir "nivela-mesh.log"
$TaskName = "NivelaMeshNode"

$StartupVbs = Join-Path ([Environment]::GetFolderPath("Startup")) "NivelaMesh.vbs"

if ($Uninstall) {
  Stop-Process -Name "nivela-mesh" -Force -ErrorAction SilentlyContinue
  Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction SilentlyContinue
  if (Test-Path $StartupVbs) { Remove-Item -Force $StartupVbs -ErrorAction SilentlyContinue }
  if (Test-Path $InstallDir) { Remove-Item -Recurse -Force $InstallDir }
  Write-Host "Nivela Mesh desinstalado correctamente." -ForegroundColor Green
  exit 0
}

$Server = $Server.TrimEnd('/')

if ($Code -eq "" -and ($Token -eq "" -or -not $Token.StartsWith("niv_dev_"))) {
  throw "Se requiere un token de Nodo Mesh (niv_dev_...) o un código de 6 caracteres (-Code). El secreto maestro de administrador no se acepta en nodos Mesh."
}

New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
Stop-Process -Name "nivela-mesh" -Force -ErrorAction SilentlyContinue

# Descargar el binario ANTES de canjear el código de un solo uso para no quemarlo si falla la descarga
if ($Binary -ne "") {
  Copy-Item -Force $Binary $ExePath
} else {
  $Url = "https://github.com/$Repo/releases/latest/download/nivela-mesh-windows-x86_64.exe"
  Write-Host "Descargando $Url..."
  Invoke-WebRequest -Uri $Url -OutFile $ExePath
}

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

$EnvLines = @(
  "@echo off",
  "chcp 65001 >nul",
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
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllLines($LauncherCmd, $EnvLines, $Utf8NoBom)

# Launcher VBS para correr completamente oculto sin ventana negra de consola
$VbsContent = @"
Set WshShell = CreateObject("WScript.Shell")
WshShell.Run Chr(34) & "$LauncherCmd" & Chr(34), 0, False
"@
[System.IO.File]::WriteAllText($RunnerVbs, $VbsContent, $Utf8NoBom)

# Intentar registrar tarea programada para el usuario actual (no requiere Admin); si falla, usar carpeta Inicio
$TaskRegistered = $false
try {
  $Action = New-ScheduledTaskAction -Execute "wscript.exe" -Argument "`"$RunnerVbs`""
  $Trigger = New-ScheduledTaskTrigger -AtLogOn -User "$env:USERDOMAIN\$env:USERNAME"
  $Settings = New-ScheduledTaskSettingsSet `
    -AllowStartIfOnBatteries `
    -DontStopIfGoingOnBatteries `
    -ExecutionTimeLimit (New-TimeSpan -Seconds 0) `
    -RestartCount 999 `
    -RestartInterval (New-TimeSpan -Minutes 1)
  Register-ScheduledTask -TaskName $TaskName -Action $Action -Trigger $Trigger -Settings $Settings -Force | Out-Null
  Start-ScheduledTask -TaskName $TaskName
  $TaskRegistered = $true
} catch {
  Copy-Item -Force $RunnerVbs $StartupVbs
  Start-Process -FilePath "wscript.exe" -ArgumentList "`"$RunnerVbs`""
}

Write-Host ""
Write-Host "Nivela Mesh instalado y corriendo en segundo plano (sin ventana)." -ForegroundColor Green
Write-Host "  Binario: $ExePath"
Write-Host "  Logs:    $LogPath"
if ($TaskRegistered) {
  Write-Host "  Inicio:  Tarea programada '$TaskName' (inicia al entrar a Windows)"
} else {
  Write-Host "  Inicio:  Carpeta Inicio de Windows ($StartupVbs)"
}
