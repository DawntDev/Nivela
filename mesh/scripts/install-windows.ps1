<#
.SYNOPSIS
  Instala nivela-mesh.exe y la mini CLI `nivela` en Windows como servicio silencioso en segundo plano.

.EXAMPLE
  .\install-windows.ps1 -Server "https://nivela.example.com" -Code "ABC123"
  .\install-windows.ps1 -Server "https://nivela.example.com" -Token "niv_dev_..."
  .\install-windows.ps1 -Update       (actualiza un nodo ya instalado con su misma configuración)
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
  [string]$RelayKey = "",
  [string]$Binary = "",
  [string]$Repo = "DawntDev/Nivela",
  [string]$Tag = "",
  [switch]$Update,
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
# Windows PowerShell 5.1 solo reconoce UTF-8 si el archivo lleva BOM; sin él, los acentos y símbolos rompen el script
$Utf8Bom = New-Object System.Text.UTF8Encoding($true)
$AssetName = "nivela-mesh-windows-x86_64.exe"

function Remove-FromUserPath([string]$Dir) {
  $cur = [Environment]::GetEnvironmentVariable("Path", "User")
  if ([string]::IsNullOrWhiteSpace($cur)) { return }
  $parts = $cur -split ';' | Where-Object { $_ -and ($_.TrimEnd('\') -ine $Dir.TrimEnd('\')) }
  [Environment]::SetEnvironmentVariable("Path", ($parts -join ';'), "User")
}

function Resolve-LatestMeshTag([string]$RepoName) {
  $releases = Invoke-RestMethod -Uri "https://api.github.com/repos/$RepoName/releases?per_page=30" `
    -Headers @{ "User-Agent" = "nivela-mesh-installer" } -TimeoutSec 20
  $latest = $releases | Where-Object { -not $_.draft -and -not $_.prerelease -and $_.tag_name -like "mesh-v*" } | Select-Object -First 1
  if (-not $latest) { throw "No se encontró ninguna versión de Nivela Mesh en GitHub." }
  return $latest.tag_name
}

# Descarga un archivo de la versión indicada y comprueba su suma SHA-256
function Save-VerifiedAsset([string]$BaseUrl, [string]$File, [string]$OutFile) {
  $ProgressPreference = "SilentlyContinue"
  $sumsFile = "$OutFile.sums"
  try {
    Invoke-WebRequest -UseBasicParsing -Uri "$BaseUrl/SHA256SUMS.txt" -OutFile $sumsFile
    Invoke-WebRequest -UseBasicParsing -Uri "$BaseUrl/$File" -OutFile $OutFile
    $line = Get-Content $sumsFile | Where-Object { ($_ -split '\s+\*?', 2)[1] -eq $File } | Select-Object -First 1
    $actual = (Get-FileHash -Algorithm SHA256 $OutFile).Hash
    if (-not $line -or ($line -split '\s+')[0] -ne $actual) {
      Remove-Item -Force $OutFile -ErrorAction SilentlyContinue
      throw "$File no coincide con su suma SHA-256. No se cambió nada."
    }
  } finally {
    Remove-Item -Force $sumsFile -ErrorAction SilentlyContinue
  }
}

# Primero el lanzador: si no, volvería a abrir el nodo a los pocos segundos
function Stop-MeshProcesses {
  Get-CimInstance Win32_Process -Filter "Name='cmd.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like "*NivelaMesh\start-node.cmd*" } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
  Stop-Process -Name "nivela-mesh" -Force -ErrorAction SilentlyContinue
}

# Valor de una variable guardada en start-node.cmd (también con el formato de la v0.2.0)
function Get-LauncherValue([string]$Key) {
  if (-not (Test-Path $LauncherCmd)) { return "" }
  foreach ($line in [System.IO.File]::ReadAllLines($LauncherCmd)) {
    if ($line -match "^set `"?$Key=(.*?)`"?$") { return $Matches[1].Replace("%%", "%") }
  }
  return ""
}

# Línea `set` segura: las comillas evitan que & | < > se ejecuten, y %% evita que se expanda una variable
function Format-SetLine([string]$Key, [string]$Value) {
  $clean = ($Value -replace '[\r\n"]', '').Trim().Replace("%", "%%")
  return "set `"$Key=$clean`""
}

function Broadcast-EnvChange {
  try {
    Add-Type -Namespace Win32 -Name NativeEnv -MemberDefinition @'
[DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Auto)]
public static extern IntPtr SendMessageTimeout(IntPtr hWnd, uint Msg, UIntPtr wParam, string lParam, uint fuFlags, uint uTimeout, out UIntPtr lpdwResult);
'@ -ErrorAction SilentlyContinue | Out-Null
    $result = [UIntPtr]::Zero
    [Win32.NativeEnv]::SendMessageTimeout([IntPtr]0xffff, 0x001A, [UIntPtr]::Zero, "Environment", 2, 2000, [ref]$result) | Out-Null
  } catch { }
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
    Broadcast-EnvChange
  }
  if (-not (($env:Path -split ';') | Where-Object { $_.TrimEnd('\') -ieq $Dir.TrimEnd('\') })) {
    $env:Path = "$env:Path;$Dir"
  }
}

if ($Uninstall) {
  Stop-MeshProcesses
  Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction SilentlyContinue
  if (Test-Path $StartupVbs) { Remove-Item -Force $StartupVbs -ErrorAction SilentlyContinue }
  Remove-FromUserPath $InstallDir
  if (Test-Path $InstallDir) { Remove-Item -Recurse -Force $InstallDir -ErrorAction SilentlyContinue }
  Write-Host "Nivela Mesh desinstalado sin dejar rastro." -ForegroundColor Green
  exit 0
}

if ($Update) {
  if (-not (Test-Path $ConfigPath)) { throw "Nivela Mesh no está instalado en este equipo: falta $ConfigPath." }
  $Old = Get-Content -Raw -Encoding UTF8 $ConfigPath | ConvertFrom-Json
  $Server = $Old.server
  $Token = $Old.token
  $NodeId = $Old.nodeId
  $Name = $Old.name
  $Room = $Old.room
  if ($Old.repo) { $Repo = $Old.repo }
}

# Al reinstalar el mismo nodo se conservan los ajustes que solo están en el lanzador
if ($Token -ne "" -and (Get-LauncherValue "NIVELA_API_SECRET") -eq $Token) {
  if ($WatchSensors -eq "") { $WatchSensors = Get-LauncherValue "NIVELA_WATCH_SENSORS" }
  if ($RelayAddr -eq "") { $RelayAddr = Get-LauncherValue "NIVELA_RELAY_ADDR" }
  if ($RelayKey -eq "") { $RelayKey = Get-LauncherValue "NIVELA_RELAY_KEY" }
}

$Server = $Server.TrimEnd('/')

if ($Code -eq "" -and ($Token -eq "" -or -not $Token.StartsWith("niv_dev_"))) {
  throw "Se requiere un token de Nodo Mesh (niv_dev_...) o un código de 6 caracteres (-Code). El secreto maestro de administrador no se acepta en nodos Mesh."
}

New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null

# El binario se descarga y comprueba ANTES de canjear el código de un solo uso y de detener el nodo actual
$NewExe = "$ExePath.new"
if ($Binary -ne "") {
  Copy-Item -Force $Binary $NewExe
} else {
  if ($Tag -eq "") { $Tag = Resolve-LatestMeshTag $Repo }
  Write-Host "Descargando $Tag ($AssetName)..."
  Save-VerifiedAsset "https://github.com/$Repo/releases/download/$Tag" $AssetName $NewExe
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

$NewRelayKey = $false
if ($RelayAddr -ne "" -and $RelayKey -eq "") {
  $bytes = New-Object byte[] 16
  [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
  $RelayKey = -join ($bytes | ForEach-Object { $_.ToString("x2") })
  $NewRelayKey = $true
}

# Cambiar el binario. Windows tarda un momento en soltar el archivo de un proceso recién cerrado.
Stop-MeshProcesses
for ($i = 1; ; $i++) {
  try {
    Move-Item -Force $NewExe $ExePath
    break
  } catch {
    if ($i -ge 20) {
      Remove-Item -Force $NewExe -ErrorAction SilentlyContinue
      if ((Test-Path $ExePath) -and (Test-Path $RunnerVbs)) { Start-Process -FilePath "wscript.exe" -ArgumentList "`"$RunnerVbs`"" }
      throw "No se pudo reemplazar $ExePath. Sigue instalada la versión anterior."
    }
    Start-Sleep -Milliseconds 500
  }
}

$EnvLines = @(
  "@echo off",
  "chcp 65001 >nul",
  (Format-SetLine "NIVELA_SERVER" $Server),
  (Format-SetLine "NIVELA_API_SECRET" $Token),
  (Format-SetLine "NIVELA_NODE_ID" $NodeId),
  (Format-SetLine "NIVELA_NODE_NAME" $Name),
  (Format-SetLine "NIVELA_ROOM" $Room),
  (Format-SetLine "NIVELA_HEARTBEAT_SECS" "12"),
  (Format-SetLine "NIVELA_SPOOL_PATH" $SpoolPath),
  (Format-SetLine "NIVELA_STATS_PATH" (Join-Path $InstallDir "network"))
)
if ($WatchSensors -ne "") { $EnvLines += (Format-SetLine "NIVELA_WATCH_SENSORS" $WatchSensors) }
if ($RelayAddr -ne "") {
  $EnvLines += (Format-SetLine "NIVELA_RELAY_ADDR" $RelayAddr)
  $EnvLines += (Format-SetLine "NIVELA_RELAY_KEY" $RelayKey)
}
# Si el nodo se cierra solo, vuelve a abrirse a los 5 segundos
$EnvLines += ":run"
$EnvLines += """%~dp0nivela-mesh.exe"" >> ""%~dp0nivela-mesh.log"" 2>&1"
$EnvLines += "ping -n 6 127.0.0.1 >nul"
$EnvLines += "goto run"
[System.IO.File]::WriteAllLines($LauncherCmd, $EnvLines, $Utf8NoBom)

# Guardar configuración estructurada para la mini CLI `nivela`
$CfgObj = @{
  server = $Server
  token = $Token
  nodeId = $NodeId
  name = $Name
  room = $Room
  repo = $Repo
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
[System.IO.File]::WriteAllText($RunnerVbs, $VbsContent, [System.Text.Encoding]::Unicode)

# Mini CLI: nivela status | log [-f] [-n 50] | start | stop | restart | deactivate
$CliContent = @'
param(
  [Parameter(Position = 0)]
  [string]$Command = "help",
  [Parameter(ValueFromRemainingArguments = $true)]
  [string[]]$ExtraArgs
)

$ErrorActionPreference = "SilentlyContinue"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$ConfigPath = Join-Path $PSScriptRoot "config.json"
if (-not (Test-Path $ConfigPath)) {
  Write-Host ""
  Write-Host "  ✗ Nivela Mesh no está configurado en este equipo." -ForegroundColor Red
  Write-Host ""
  exit 1
}
$Cfg = Get-Content -Raw -Encoding UTF8 $ConfigPath | ConvertFrom-Json

function Write-Banner([string]$Subtitle = "mesh") {
  Write-Host ""
  Write-Host "  ╭────────────────────────────────────────────╮" -ForegroundColor DarkCyan
  Write-Host "  │  " -NoNewline -ForegroundColor DarkCyan
  Write-Host "n" -NoNewline -ForegroundColor Blue
  Write-Host "  nivela " -NoNewline -ForegroundColor White
  Write-Host $Subtitle.PadRight(32) -NoNewline -ForegroundColor Cyan
  Write-Host "│" -ForegroundColor DarkCyan
  Write-Host "  ╰────────────────────────────────────────────╯" -ForegroundColor DarkCyan
  Write-Host ""
}

function Write-Row([string]$Label, [string]$Value, [string]$Color = "White") {
  Write-Host ("  {0,-12}" -f $Label) -NoNewline -ForegroundColor DarkGray
  Write-Host $Value -ForegroundColor $Color
}

function Format-Age([int]$Sec) {
  if ($Sec -lt 60) { return "hace $Sec s" }
  if ($Sec -lt 3600) { return "hace $([int]($Sec / 60)) min" }
  return "hace $([int]($Sec / 3600)) h"
}

function Format-Signal([int]$Rssi) {
  if ($Rssi -ge -60) { return "$Rssi dBm · excelente" }
  if ($Rssi -ge -75) { return "$Rssi dBm · buena" }
  return "$Rssi dBm · débil"
}

function Show-Help {
  Write-Banner "cli"
  Write-Host "  Comandos disponibles" -ForegroundColor White
  Write-Host ""
  Write-Host "  nivela status            " -NoNewline -ForegroundColor Cyan; Write-Host "Estado del nodo y último pulso en el servidor" -ForegroundColor Gray
  Write-Host "  nivela log [-f] [-n 50]  " -NoNewline -ForegroundColor Cyan; Write-Host "Ver los logs (-f para seguir en vivo)" -ForegroundColor Gray
  Write-Host "  nivela start             " -NoNewline -ForegroundColor Cyan; Write-Host "Iniciar el nodo en segundo plano" -ForegroundColor Gray
  Write-Host "  nivela stop              " -NoNewline -ForegroundColor Cyan; Write-Host "Detener el nodo" -ForegroundColor Gray
  Write-Host "  nivela restart           " -NoNewline -ForegroundColor Cyan; Write-Host "Reiniciar el nodo" -ForegroundColor Gray
  Write-Host "  nivela update            " -NoNewline -ForegroundColor Cyan; Write-Host "Actualizar binario y CLI conservando tu configuración" -ForegroundColor Gray
  Write-Host "  nivela deactivate        " -NoNewline -ForegroundColor Red;  Write-Host "Desinstalar por completo sin dejar rastro" -ForegroundColor Gray
  Write-Host ""
}

function Start-MeshNode {
  $running = Get-Process -Name "nivela-mesh" -ErrorAction SilentlyContinue
  if ($running) {
    Write-Host "  ● Nivela Mesh ya está corriendo (PID $($running[0].Id))." -ForegroundColor Yellow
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
    Write-Host "  ✓ Nivela Mesh iniciado (PID $($proc[0].Id))." -ForegroundColor Green
  } else {
    Write-Host "  ▲ Se lanzó Nivela Mesh; revisa 'nivela log' si no arranca." -ForegroundColor Yellow
  }
}

function Stop-MeshProcesses {
  # Primero el lanzador: si no, volvería a abrir el nodo a los pocos segundos
  Get-CimInstance Win32_Process -Filter "Name='cmd.exe'" |
    Where-Object { $_.CommandLine -like "*NivelaMesh\start-node.cmd*" } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
  Stop-Process -Name "nivela-mesh" -Force
}

function Stop-MeshNode {
  Stop-MeshProcesses
  Write-Host "  ○ Nivela Mesh detenido." -ForegroundColor Yellow
}

function Format-Bytes([double]$Bytes) {
  $units = "B", "KB", "MB", "GB", "TB"
  $i = 0
  while ($Bytes -ge 1024 -and $i -lt 4) { $Bytes /= 1024; $i++ }
  if ($i -eq 0) { return "{0:N0} B" -f $Bytes }
  return "{0:N1} {1}" -f $Bytes, $units[$i]
}

# CPU y RAM se las pregunta a Windows; la red la apunta el propio nodo cada pocos segundos
function Show-Usage($Proc, [double]$CpuBefore, [datetime]$Since) {
  Start-Sleep -Seconds 1
  $Proc.Refresh()
  $cpu = [Math]::Max(0, $Proc.TotalProcessorTime.TotalMilliseconds - $CpuBefore) * 100 / ((Get-Date) - $Since).TotalMilliseconds
  Write-Row "CPU" ("{0:N1} % de un núcleo" -f $cpu)
  Write-Row "RAM" (Format-Bytes $Proc.WorkingSet64)
  $net = @{}
  $statsPath = Join-Path $PSScriptRoot "network"
  if (Test-Path $statsPath) {
    foreach ($line in Get-Content $statsPath) { $k, $v = $line -split "=", 2; $net[$k] = $v }
  }
  if ($net["pid"] -eq "$($Proc.Id)") {
    Write-Row "Red" ("↑ {0}/s  ↓ {1}/s (media del último minuto)" -f (Format-Bytes $net["up_rate"]), (Format-Bytes $net["down_rate"]))
    Write-Row "" ("↑ {0}  ↓ {1} desde que arrancó" -f (Format-Bytes $net["up"]), (Format-Bytes $net["down"]))
  } else {
    Write-Row "Red" "Sin datos todavía"
  }
}

function Show-Status {
  Write-Banner "mesh status"
  $proc = @(Get-Process -Name "nivela-mesh" -ErrorAction SilentlyContinue)
  if ($proc) {
    $cpuBefore = $proc[0].TotalProcessorTime.TotalMilliseconds
    $cpuSince = Get-Date
  }

  $mine = $null
  $serverErr = $null
  try {
    $nodes = Invoke-RestMethod -Method Get `
      -Uri "$($Cfg.server)/api/nivela/mesh/nodes" `
      -Headers @{ "api-secret" = $Cfg.token } `
      -TimeoutSec 8 `
      -ErrorAction Stop
    $mine = @($nodes) | Where-Object { $_.nodeId -eq $Cfg.nodeId } | Select-Object -First 1
  } catch {
    $serverErr = $_.Exception.Message
  }

  # Resumen principal
  if ($mine) {
    $lastMs = [int64]$mine.lastSeenMs
    $dt = [DateTimeOffset]::FromUnixTimeMilliseconds($lastMs).ToLocalTime()
    $ageSec = [Math]::Max(0, [int](([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - $lastMs) / 1000))
    $ageText = Format-Age $ageSec
    if ($proc -and $ageSec -le 90) {
      Write-Host "  ● En línea · llegó al servidor $ageText" -ForegroundColor Green
    } elseif ($ageSec -le 90) {
      Write-Host "  ▲ Llegó al servidor $ageText (proceso local detenido)" -ForegroundColor Yellow
    } else {
      Write-Host "  ▲ Sin pulso reciente · último $ageText" -ForegroundColor Yellow
    }
  } elseif ($serverErr) {
    Write-Host "  ✗ Sin conexión con el servidor" -ForegroundColor Red
  } elseif ($proc) {
    Write-Host "  ▲ Corriendo · esperando el primer pulso en el servidor" -ForegroundColor Yellow
  } else {
    Write-Host "  ✗ Detenido · nunca ha reportado al servidor" -ForegroundColor Red
  }

  Write-Host ""
  Write-Row "Nodo" ("{0} ({1})" -f $Cfg.name, $Cfg.nodeId) "White"
  if ($Cfg.room) { Write-Row "Habitación" $Cfg.room "White" }
  Write-Row "Servidor" $Cfg.server "Cyan"
  if ($proc) {
    Write-Row "Proceso" ("✓ Corriendo (PID {0})" -f $proc[0].Id) "Green"
    Show-Usage $proc[0] $cpuBefore $cpuSince
  } else {
    Write-Row "Proceso" "✗ Detenido" "Red"
  }

  if ($mine) {
    Write-Row "Últ. pulso" ("{0} ({1})" -f $dt.ToString("yyyy-MM-dd HH:mm:ss"), $ageText) $(if ($ageSec -le 90) { "Green" } else { "Yellow" })
    if ($mine.version) { Write-Row "Versión" $mine.version "White" }
    if ($mine.lastSensorId) {
      $sig = if ($null -ne $mine.lastRssi) { " · $(Format-Signal ([int]$mine.lastRssi))" } else { "" }
      Write-Row "Sensor" ("{0}{1}" -f $mine.lastSensorId, $sig) "White"
    }
    $relayed = if ($null -ne $mine.entriesRelayed) { $mine.entriesRelayed } else { $mine.entriesIngested }
    if ($null -ne $relayed) {
      Write-Row "Lecturas" ("{0} enviadas" -f $relayed) "White"
    }
  } elseif ($serverErr) {
    Write-Row "Error" $serverErr "Red"
  }

  if (Test-Path $Cfg.logPath) {
    $lastLine = Get-Content -Tail 1 $Cfg.logPath -ErrorAction SilentlyContinue
    if ($lastLine) {
      Write-Host ""
      Write-Host "  Último log" -ForegroundColor DarkGray
      Write-Host "  › $lastLine" -ForegroundColor Gray
    }
  }
  Write-Host ""
}

function Write-ColorLogLine([string]$Line) {
  if ($Line -match "\bERROR\b|error|failed|panicked") {
    Write-Host "  $Line" -ForegroundColor Red
  } elseif ($Line -match "\bWARN\b|warn") {
    Write-Host "  $Line" -ForegroundColor Yellow
  } elseif ($Line -match "\bINFO\b|heartbeat|started|connected") {
    Write-Host "  $Line" -ForegroundColor Cyan
  } else {
    Write-Host "  $Line" -ForegroundColor Gray
  }
}

function Show-Logs {
  if (-not (Test-Path $Cfg.logPath)) {
    Write-Host "  ▲ Todavía no hay logs en $($Cfg.logPath)" -ForegroundColor Yellow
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
  Write-Banner $(if ($follow) { "logs (en vivo · Ctrl+C para salir)" } else { "logs (últimas $lines líneas)" })
  if ($follow) {
    Get-Content -Tail $lines -Wait $Cfg.logPath | ForEach-Object { Write-ColorLogLine $_ }
  } else {
    Get-Content -Tail $lines $Cfg.logPath | ForEach-Object { Write-ColorLogLine $_ }
    Write-Host ""
  }
}

function Invoke-Update {
  Write-Banner "update"
  $ErrorActionPreference = "Stop"
  $ProgressPreference = "SilentlyContinue"
  $repo = if ($Cfg.repo) { $Cfg.repo } else { "DawntDev/Nivela" }
  $script = "install-windows.ps1"
  $tmpDir = Join-Path $env:TEMP ("nivela-update-" + [guid]::NewGuid().ToString("N"))
  try {
    if (Test-Path $Cfg.exePath) { Write-Row "Actual" (& $Cfg.exePath --version | Select-Object -First 1) "Gray" }
    $rels = Invoke-RestMethod -Uri "https://api.github.com/repos/$repo/releases?per_page=30" -Headers @{ "User-Agent" = "nivela-cli" } -TimeoutSec 20
    $tag = ($rels | Where-Object { -not $_.draft -and -not $_.prerelease -and $_.tag_name -like "mesh-v*" } | Select-Object -First 1).tag_name
    if (-not $tag) { throw "No se encontró ninguna versión de Nivela Mesh en GitHub." }
    Write-Row "Última" $tag "Cyan"
    Write-Host ""
    Write-Host "  › Descargando y comprobando..." -ForegroundColor Cyan
    New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null
    $tmpScript = Join-Path $tmpDir $script
    $tmpSums = Join-Path $tmpDir "SHA256SUMS.txt"
    $url = "https://github.com/$repo/releases/download/$tag"
    Invoke-WebRequest -UseBasicParsing -Uri "$url/$script" -OutFile $tmpScript
    Invoke-WebRequest -UseBasicParsing -Uri "$url/SHA256SUMS.txt" -OutFile $tmpSums
    $line = Get-Content $tmpSums | Where-Object { ($_ -split '\s+\*?', 2)[1] -eq $script } | Select-Object -First 1
    if (-not $line -or ($line -split '\s+')[0] -ne (Get-FileHash -Algorithm SHA256 $tmpScript).Hash) {
      throw "El instalador no coincide con su suma SHA-256. No se cambió nada."
    }
    & powershell -NoProfile -ExecutionPolicy Bypass -File $tmpScript -Update -Tag $tag
    if ($LASTEXITCODE -ne 0) { throw "La actualización falló." }
    Write-Host ("  ✓ Actualizado correctamente ({0})" -f (& $Cfg.exePath --version | Select-Object -First 1)) -ForegroundColor Green
    Write-Host ""
  } catch {
    Write-Host "  ✗ $($_.Exception.Message)" -ForegroundColor Red
    Write-Host ""
    exit 1
  } finally {
    Remove-Item -Recurse -Force $tmpDir -ErrorAction SilentlyContinue
  }
}

function Invoke-Deactivate {
  Write-Banner "deactivate"
  Stop-MeshProcesses
  Write-Host "  ✓ Proceso detenido" -ForegroundColor Green

  Unregister-ScheduledTask -TaskName $Cfg.taskName -Confirm:$false -ErrorAction SilentlyContinue
  if ($Cfg.startupVbs -and (Test-Path $Cfg.startupVbs)) {
    Remove-Item -Force $Cfg.startupVbs -ErrorAction SilentlyContinue
  }
  Write-Host "  ✓ Inicio automático eliminado" -ForegroundColor Green

  $tmpInstaller = Join-Path $env:TEMP "install-windows.ps1"
  if (Test-Path $tmpInstaller) { Remove-Item -Force $tmpInstaller -ErrorAction SilentlyContinue }

  $cur = [Environment]::GetEnvironmentVariable("Path", "User")
  if (-not [string]::IsNullOrWhiteSpace($cur)) {
    $parts = $cur -split ';' | Where-Object { $_ -and ($_.TrimEnd('\') -ine $Cfg.installDir.TrimEnd('\')) }
    [Environment]::SetEnvironmentVariable("Path", ($parts -join ';'), "User")
  }
  Write-Host "  ✓ Comando 'nivela' retirado del PATH" -ForegroundColor Green

  $dir = $Cfg.installDir
  Start-Process -WindowStyle Hidden -FilePath "cmd.exe" -ArgumentList "/c ping -n 3 127.0.0.1 >nul & rmdir /s /q `"$dir`""
  Write-Host "  ✓ Carpeta de binarios, config y logs borrada sin rastro" -ForegroundColor Green
  Write-Host ""
  Write-Host "  Tip: si quieres invalidar también su token en el servidor, revócalo en la web o la app." -ForegroundColor DarkGray
  Write-Host ""
}

switch ($Command.ToLower()) {
  "status"     { Show-Status }
  "log"        { Show-Logs }
  "logs"       { Show-Logs }
  "start"      { Start-MeshNode }
  "stop"       { Stop-MeshNode }
  "restart"    { Stop-MeshNode; Start-Sleep -Milliseconds 400; Start-MeshNode }
  "update"     { Invoke-Update }
  "deactivate" { Invoke-Deactivate }
  "uninstall"  { Invoke-Deactivate }
  default      { Show-Help }
}
'@
[System.IO.File]::WriteAllText($CliPs1, $CliContent, $Utf8Bom)

$CmdShim = "@echo off`r`nchcp 65001 >nul`r`npowershell -NoProfile -ExecutionPolicy Bypass -File `"%~dp0nivela-cli.ps1`" %*`r`n"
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

if ($NewRelayKey) {
  Write-Host ""
  Write-Host "Clave del relay (cabecera api-secret en los dispositivos que lo usen): $RelayKey" -ForegroundColor Yellow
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
Write-Host "  nivela update      Actualizar binario y CLI sin reconfigurar"
Write-Host "  nivela deactivate  Desinstalar por completo sin dejar rastro"
