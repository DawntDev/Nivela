<#
.SYNOPSIS
  Instala nivela-mesh.exe y la mini CLI `nivela` en Windows como servicio silencioso en segundo plano.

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
$ConfigPath = Join-Path $InstallDir "config.json"
$CliPs1 = Join-Path $InstallDir "nivela-cli.ps1"
$CliCmd = Join-Path $InstallDir "nivela.cmd"
$SpoolPath = Join-Path $InstallDir "spool.jsonl"
$LogPath = Join-Path $InstallDir "nivela-mesh.log"
$TaskName = "NivelaMeshNode"
$StartupVbs = Join-Path ([Environment]::GetFolderPath("Startup")) "NivelaMesh.vbs"
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)

function Remove-FromUserPath([string]$Dir) {
  $cur = [Environment]::GetEnvironmentVariable("Path", "User")
  if ([string]::IsNullOrWhiteSpace($cur)) { return }
  $parts = $cur -split ';' | Where-Object { $_ -and ($_.TrimEnd('\') -ine $Dir.TrimEnd('\')) }
  [Environment]::SetEnvironmentVariable("Path", ($parts -join ';'), "User")
}

function Add-ToUserPath([string]$Dir) {
  $cur = [Environment]::GetEnvironmentVariable("Path", "User")
  $parts = @()
  if (-not [string]::IsNullOrWhiteSpace($cur)) {
    $parts = $cur -split ';' | Where-Object { $_ }
  }
  $exists = $parts | Where-Object { $_.TrimEnd('\') -ieq $Dir.TrimEnd('\') }
  if (-not $exists) {
    $parts += $Dir
    [Environment]::SetEnvironmentVariable("Path", ($parts -join ';'), "User")
  }
  if (-not (($env:Path -split ';') | Where-Object { $_.TrimEnd('\') -ieq $Dir.TrimEnd('\') })) {
    $env:Path = "$env:Path;$Dir"
  }
}

if ($Uninstall) {
  Stop-Process -Name "nivela-mesh" -Force -ErrorAction SilentlyContinue
  Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction SilentlyContinue
  if (Test-Path $StartupVbs) { Remove-Item -Force $StartupVbs -ErrorAction SilentlyContinue }
  Remove-FromUserPath $InstallDir
  if (Test-Path $InstallDir) { Remove-Item -Recurse -Force $InstallDir -ErrorAction SilentlyContinue }
  Write-Host "Nivela Mesh desinstalado sin dejar rastro." -ForegroundColor Green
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
[System.IO.File]::WriteAllLines($LauncherCmd, $EnvLines, $Utf8NoBom)

# Guardar configuración estructurada para la mini CLI `nivela`
$CfgObj = @{
  server = $Server
  token = $Token
  nodeId = $NodeId
  name = $Name
  room = $Room
  installDir = $InstallDir
  exePath = $ExePath
  launcherCmd = $LauncherCmd
  runnerVbs = $RunnerVbs
  logPath = $LogPath
  taskName = $TaskName
  startupVbs = $StartupVbs
}
[System.IO.File]::WriteAllText($ConfigPath, ($CfgObj | ConvertTo-Json -Depth 4), $Utf8NoBom)

# Launcher VBS para correr completamente oculto sin ventana negra de consola
$VbsContent = @"
Set WshShell = CreateObject("WScript.Shell")
WshShell.Run Chr(34) & "$LauncherCmd" & Chr(34), 0, False
"@
[System.IO.File]::WriteAllText($RunnerVbs, $VbsContent, $Utf8NoBom)

# Mini CLI: nivela status | log [-f] [-n 50] | start | stop | restart | deactivate
$CliContent = @'
param(
  [Parameter(Position = 0)]
  [string]$Command = "help",
  [Parameter(ValueFromRemainingArguments = $true)]
  [string[]]$ExtraArgs
)

$ErrorActionPreference = "SilentlyContinue"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$ConfigPath = Join-Path $PSScriptRoot "config.json"
if (-not (Test-Path $ConfigPath)) {
  Write-Host "Nivela Mesh no está configurado en este equipo." -ForegroundColor Red
  exit 1
}
$Cfg = Get-Content -Raw -Encoding UTF8 $ConfigPath | ConvertFrom-Json

function Show-Help {
  Write-Host ""
  Write-Host "Nivela Mesh CLI" -ForegroundColor Cyan
  Write-Host "  nivela status            Muestra si el nodo corre y cuándo llegó su último pulso al servidor"
  Write-Host "  nivela log [-f] [-n 50]  Muestra los logs del nodo (-f para seguir en vivo)"
  Write-Host "  nivela start             Inicia el nodo en segundo plano"
  Write-Host "  nivela stop              Detiene el nodo"
  Write-Host "  nivela restart           Reinicia el nodo"
  Write-Host "  nivela deactivate        Detiene y borra por completo Nivela Mesh sin dejar rastro"
  Write-Host ""
}

function Start-MeshNode {
  $running = Get-Process -Name "nivela-mesh" -ErrorAction SilentlyContinue
  if ($running) {
    Write-Host "Nivela Mesh ya está corriendo (PID $($running[0].Id))." -ForegroundColor Yellow
    return
  }
  $task = Get-ScheduledTask -TaskName $Cfg.taskName -ErrorAction SilentlyContinue
  if ($task) {
    Start-ScheduledTask -TaskName $Cfg.taskName
  } else {
    Start-Process -FilePath "wscript.exe" -ArgumentList "`"$($Cfg.runnerVbs)`""
  }
  Start-Sleep -Milliseconds 800
  $proc = Get-Process -Name "nivela-mesh" -ErrorAction SilentlyContinue
  if ($proc) {
    Write-Host "Nivela Mesh iniciado (PID $($proc[0].Id))." -ForegroundColor Green
  } else {
    Write-Host "Se lanzó Nivela Mesh; revisa 'nivela log' si no arranca." -ForegroundColor Yellow
  }
}

function Stop-MeshNode {
  Stop-Process -Name "nivela-mesh" -Force -ErrorAction SilentlyContinue
  Write-Host "Nivela Mesh detenido." -ForegroundColor Yellow
}

function Show-Status {
  $proc = Get-Process -Name "nivela-mesh" -ErrorAction SilentlyContinue
  Write-Host ""
  Write-Host "=== Nivela Mesh Status ===" -ForegroundColor Cyan
  Write-Host ("  Nodo:       {0} ({1})" -f $Cfg.name, $Cfg.nodeId)
  if ($Cfg.room) { Write-Host ("  Habitación: {0}" -f $Cfg.room) }
  Write-Host ("  Servidor:   {0}" -f $Cfg.server)
  if ($proc) {
    Write-Host ("  Proceso:    Corriendo (PID {0})" -f $proc[0].Id) -ForegroundColor Green
  } else {
    Write-Host "  Proceso:    Detenido" -ForegroundColor Red
  }

  try {
    $nodes = Invoke-RestMethod -Method Get `
      -Uri "$($Cfg.server)/api/nivela/mesh/nodes" `
      -Headers @{ "api-secret" = $Cfg.token } `
      -TimeoutSec 8 `
      -ErrorAction Stop
    $mine = @($nodes) | Where-Object { $_.nodeId -eq $Cfg.nodeId } | Select-Object -First 1
    if ($mine) {
      $lastMs = [int64]$mine.lastSeenMs
      $dt = [DateTimeOffset]::FromUnixTimeMilliseconds($lastMs).ToLocalTime()
      $ageSec = [Math]::Max(0, [int](([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - $lastMs) / 1000))
      $ageText = if ($ageSec -lt 60) { "hace $ageSec s" } elseif ($ageSec -lt 3600) { "hace $([int]($ageSec / 60)) min" } else { "hace $([int]($ageSec / 3600)) h" }
      $online = $ageSec -le 90
      Write-Host ("  En server:  Sí llegó ({0})" -f ($(if ($online) { "en línea" } else { "sin señal reciente" }))) -ForegroundColor $(if ($online) { "Green" } else { "Yellow" })
      Write-Host ("  Últ. pulso: {0} ({1})" -f $dt.ToString("yyyy-MM-dd HH:mm:ss"), $ageText)
      if ($mine.lastSensorId) {
        $rssiTxt = if ($null -ne $mine.lastRssi) { " · $($mine.lastRssi) dBm" } else { "" }
        Write-Host ("  Sensor:     {0}{1}" -f $mine.lastSensorId, $rssiTxt)
      }
      if ($null -ne $mine.entriesIngested) {
        Write-Host ("  Lecturas:   {0} recibidas" -f $mine.entriesIngested)
      }
    } else {
      Write-Host "  En server:  Conectado al servidor, pero este nodo aún no ha enviado pulso" -ForegroundColor Yellow
    }
  } catch {
    Write-Host ("  En server:  No se pudo consultar ({0})" -f $_.Exception.Message) -ForegroundColor Red
  }

  if (Test-Path $Cfg.logPath) {
    $lastLine = Get-Content -Tail 1 $Cfg.logPath -ErrorAction SilentlyContinue
    if ($lastLine) {
      Write-Host ("  Últ. log:   {0}" -f $lastLine) -ForegroundColor DarkGray
    }
  }
  Write-Host ""
}

function Show-Logs {
  if (-not (Test-Path $Cfg.logPath)) {
    Write-Host "Todavía no hay archivo de log en $($Cfg.logPath)" -ForegroundColor Yellow
    return
  }
  $follow = $false
  $lines = 50
  for ($i = 0; $i -lt $ExtraArgs.Count; $i++) {
    $a = $ExtraArgs[$i]
    if ($a -eq "-f" -or $a -eq "--follow") { $follow = $true }
    elseif (($a -eq "-n" -or $a -eq "--lines") -and ($i + 1) -lt $ExtraArgs.Count) {
      $lines = [int]$ExtraArgs[$i + 1]
      $i++
    }
  }
  if ($follow) {
    Get-Content -Tail $lines -Wait $Cfg.logPath
  } else {
    Get-Content -Tail $lines $Cfg.logPath
  }
}

function Invoke-Deactivate {
  Write-Host "Desactivando y borrando Nivela Mesh sin dejar rastro..." -ForegroundColor Yellow
  Stop-Process -Name "nivela-mesh" -Force -ErrorAction SilentlyContinue
  Unregister-ScheduledTask -TaskName $Cfg.taskName -Confirm:$false -ErrorAction SilentlyContinue
  if ($Cfg.startupVbs -and (Test-Path $Cfg.startupVbs)) {
    Remove-Item -Force $Cfg.startupVbs -ErrorAction SilentlyContinue
  }
  $tmpInstaller = Join-Path $env:TEMP "install-windows.ps1"
  if (Test-Path $tmpInstaller) { Remove-Item -Force $tmpInstaller -ErrorAction SilentlyContinue }

  # Quitar carpeta del PATH de usuario
  $cur = [Environment]::GetEnvironmentVariable("Path", "User")
  if (-not [string]::IsNullOrWhiteSpace($cur)) {
    $parts = $cur -split ';' | Where-Object { $_ -and ($_.TrimEnd('\') -ine $Cfg.installDir.TrimEnd('\')) }
    [Environment]::SetEnvironmentVariable("Path", ($parts -join ';'), "User")
  }

  # Auto-borrado completo de la carpeta tras salir del script
  $dir = $Cfg.installDir
  Start-Process -WindowStyle Hidden -FilePath "cmd.exe" -ArgumentList "/c ping -n 3 127.0.0.1 >nul & rmdir /s /q `"$dir`""
  Write-Host "Nivela Mesh desactivado y borrado por completo (servicio, binarios, logs y PATH)." -ForegroundColor Green
  Write-Host "Tip: si quieres invalidar también su token en el servidor, revócalo desde la web o la app." -ForegroundColor DarkGray
}

switch ($Command.ToLower()) {
  "status"     { Show-Status }
  "log"        { Show-Logs }
  "logs"       { Show-Logs }
  "start"      { Start-MeshNode }
  "stop"       { Stop-MeshNode }
  "restart"    { Stop-MeshNode; Start-Sleep -Milliseconds 400; Start-MeshNode }
  "deactivate" { Invoke-Deactivate }
  "uninstall"  { Invoke-Deactivate }
  default      { Show-Help }
}
'@
[System.IO.File]::WriteAllText($CliPs1, $CliContent, $Utf8NoBom)

$CmdShim = "@echo off`r`npowershell -NoProfile -ExecutionPolicy Bypass -File `"%~dp0nivela-cli.ps1`" %*`r`n"
[System.IO.File]::WriteAllText($CliCmd, $CmdShim, $Utf8NoBom)
Add-ToUserPath $InstallDir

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
Write-Host "  Binario:  $ExePath"
Write-Host "  Logs:     $LogPath"
if ($TaskRegistered) {
  Write-Host "  Inicio:   Tarea programada '$TaskName' (inicia al entrar a Windows)"
} else {
  Write-Host "  Inicio:   Carpeta Inicio de Windows ($StartupVbs)"
}
Write-Host ""
Write-Host "Comandos disponibles (abre una consola nueva si 'nivela' no aparece al instante):" -ForegroundColor Cyan
Write-Host "  nivela status      Ver si llegó al servidor y cuándo fue el último pulso"
Write-Host "  nivela log -f      Ver los logs en vivo"
Write-Host "  nivela deactivate  Desinstalar por completo sin dejar rastro"
