<#
.SYNOPSIS
  Instala nivela-mesh.exe (con la CLI `nivela` integrada) en Windows como tarea en segundo plano.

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
$ConfigPath = Join-Path $InstallDir "config.json"
$CliCmd = Join-Path $InstallDir "nivela.cmd"
$SpoolPath = Join-Path $InstallDir "spool.jsonl"
$StatsPath = Join-Path $InstallDir "network"
$LogPath = Join-Path $InstallDir "nivela-mesh.log"
$LegacyLauncherCmd = Join-Path $InstallDir "start-node.cmd"
$LegacyStartupVbs = Join-Path ([Environment]::GetFolderPath("Startup")) "NivelaMesh.vbs"
$TaskName = "NivelaMeshNode"
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$AssetName = "nivela-mesh-windows-x86_64.exe"

# Separa el PATH en carpetas. Hasta la 0.2.3, si solo había una, el instalador pegaba la suya sin `;`: aquí se despegan.
# Quien la llame debe usar @(...): con una sola carpeta PowerShell devuelve un texto, y `+=` lo pegaría otra vez.
function Split-PathList([string]$Value, [string]$Dir) {
  $glued = '(?<=[^;"])(?=' + [regex]::Escape($Dir.TrimEnd('\')) + '(\\?(;|$)|[A-Za-z]:\\))'
  ($Value -replace $glued, ';') -replace ('(?<=' + [regex]::Escape($Dir.TrimEnd('\')) + ')(?=[A-Za-z]:\\)'), ';' -split ';' |
    Where-Object { $_ }
}

function Remove-FromUserPath([string]$Dir) {
  $cur = [Environment]::GetEnvironmentVariable("Path", "User")
  if ([string]::IsNullOrWhiteSpace($cur)) { return }
  $parts = @(Split-PathList $cur $Dir | Where-Object { $_.TrimEnd('\') -ine $Dir.TrimEnd('\') })
  [Environment]::SetEnvironmentVariable("Path", ($parts -join ';'), "User")
}

function Add-ToUserPath([string]$Dir) {
  $cur = [Environment]::GetEnvironmentVariable("Path", "User")
  $parts = @(Split-PathList $cur $Dir | Where-Object { $_.TrimEnd('\') -ine $Dir.TrimEnd('\') })
  $next = ($parts + $Dir) -join ';'
  if ($next -ne $cur) {
    [Environment]::SetEnvironmentVariable("Path", $next, "User")
  }
  if (-not (($env:Path -split ';') | Where-Object { $_.TrimEnd('\') -ieq $Dir.TrimEnd('\') })) {
    $env:Path = "$env:Path;$Dir"
  }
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

function Stop-MeshProcesses {
  # Detener también cualquier lanzador legacy de la v0.2.0/v0.2.1 si existiera
  Get-CimInstance Win32_Process -Filter "Name='cmd.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like "*NivelaMesh\start-node.cmd*" } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
  Stop-Process -Name "nivela-mesh" -Force -ErrorAction SilentlyContinue
}

# Lectura de variables guardadas en instalaciones anteriores (v0.2.0 / v0.2.1)
function Get-LegacyLauncherValue([string]$Key) {
  if (-not (Test-Path $LegacyLauncherCmd)) { return "" }
  foreach ($line in [System.IO.File]::ReadAllLines($LegacyLauncherCmd)) {
    if ($line -match "^set `"?$Key=(.*?)`"?$") { return $Matches[1].Replace("%%", "%") }
  }
  return ""
}

function Remove-LegacyFiles {
  foreach ($old in @("run-hidden.vbs", "start-node.cmd", "nivela-cli.ps1", "nivela-mesh.exe.old")) {
    $p = Join-Path $InstallDir $old
    if (Test-Path $p) { Remove-Item -Force $p -ErrorAction SilentlyContinue }
  }
  if (Test-Path $LegacyStartupVbs) {
    Remove-Item -Force $LegacyStartupVbs -ErrorAction SilentlyContinue
  }
}

if ($Uninstall) {
  Stop-MeshProcesses
  Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction SilentlyContinue
  if (Test-Path $LegacyStartupVbs) { Remove-Item -Force $LegacyStartupVbs -ErrorAction SilentlyContinue }
  Remove-FromUserPath $InstallDir
  if (Test-Path $InstallDir) { Remove-Item -Recurse -Force $InstallDir -ErrorAction SilentlyContinue }
  Write-Host "Nivela Mesh desinstalado." -ForegroundColor Green
  exit 0
}

$ExistingCfg = $null
if (Test-Path $ConfigPath) {
  try { $ExistingCfg = Get-Content -Raw -Encoding UTF8 $ConfigPath | ConvertFrom-Json } catch { }
}

if ($Update) {
  if (-not $ExistingCfg) { throw "Nivela Mesh no está instalado en este equipo: falta $ConfigPath." }
  $Server = $ExistingCfg.server
  $Token = $ExistingCfg.token
  $NodeId = $ExistingCfg.nodeId
  $Name = $ExistingCfg.name
  $Room = $ExistingCfg.room
  if ($ExistingCfg.repo) { $Repo = $ExistingCfg.repo }
}

# Conservar ajustes opcionales al actualizar o reinstalar el mismo nodo
if ($ExistingCfg -and $Token -ne "" -and $ExistingCfg.token -eq $Token) {
  if ($WatchSensors -eq "" -and $ExistingCfg.watchSensors) { $WatchSensors = ($ExistingCfg.watchSensors -join ",") }
  if ($RelayAddr -eq "" -and $ExistingCfg.relayAddr) { $RelayAddr = $ExistingCfg.relayAddr }
  if ($RelayKey -eq "" -and $ExistingCfg.relayKey) { $RelayKey = $ExistingCfg.relayKey }
}
if ($Token -ne "" -and (Get-LegacyLauncherValue "NIVELA_API_SECRET") -eq $Token) {
  if ($WatchSensors -eq "") { $WatchSensors = Get-LegacyLauncherValue "NIVELA_WATCH_SENSORS" }
  if ($RelayAddr -eq "") { $RelayAddr = Get-LegacyLauncherValue "NIVELA_RELAY_ADDR" }
  if ($RelayKey -eq "") { $RelayKey = Get-LegacyLauncherValue "NIVELA_RELAY_KEY" }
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

Stop-MeshProcesses
for ($i = 1; ; $i++) {
  try {
    Move-Item -Force $NewExe $ExePath
    break
  } catch {
    if ($i -ge 20) {
      Remove-Item -Force $NewExe -ErrorAction SilentlyContinue
      throw "No se pudo reemplazar $ExePath. Sigue instalada la versión anterior."
    }
    Start-Sleep -Milliseconds 500
  }
}

Remove-LegacyFiles

$WatchList = @()
if (-not [string]::IsNullOrWhiteSpace($WatchSensors)) {
  $WatchList = @($WatchSensors -split ',' | ForEach-Object { $_.Trim() } | Where-Object { $_ })
}

# Toda la configuración vive en config.json; nivela-mesh.exe la lee directamente sin .cmd ni .vbs
$CfgObj = [ordered]@{
  server = $Server
  token = $Token
  nodeId = $NodeId
  name = $Name
  room = $Room
  repo = $Repo
  watchSensors = $WatchList
  relayAddr = $(if ($RelayAddr -ne "") { $RelayAddr } else { $null })
  relayKey = $RelayKey
  spoolPath = $SpoolPath
  statsPath = $StatsPath
  logPath = $LogPath
  taskName = $TaskName
  heartbeatSecs = 12
}
[System.IO.File]::WriteAllText($ConfigPath, ($CfgObj | ConvertTo-Json -Depth 4), $Utf8NoBom)

# Comando `nivela` delega directamente a los subcomandos integrados de nivela-mesh.exe
$CmdShim = "@echo off`r`nif `"%~1`"==`"`" (`r`n  `"%~dp0nivela-mesh.exe`" --help`r`n) else (`r`n  `"%~dp0nivela-mesh.exe`" %*`r`n)`r`n"
[System.IO.File]::WriteAllText($CliCmd, $CmdShim, $Utf8NoBom)
Add-ToUserPath $InstallDir

$NodeArgs = "--config `"$ConfigPath`" --log-file `"$LogPath`" --background"
$TaskRegistered = $false
try {
  $Action = New-ScheduledTaskAction -Execute $ExePath -Argument $NodeArgs -WorkingDirectory $InstallDir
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
  & $ExePath start
}

if ($NewRelayKey) {
  Write-Host ""
  Write-Host "Clave del relay (cabecera api-secret en los dispositivos que lo usen): $RelayKey" -ForegroundColor Yellow
}

Write-Host ""
Write-Host "Nivela Mesh instalado y corriendo en segundo plano." -ForegroundColor Green
Write-Host "  Binario:  $ExePath"
Write-Host "  Logs:     $LogPath"
if ($TaskRegistered) {
  Write-Host "  Inicio:   Tarea programada '$TaskName' (inicia al entrar a Windows)"
}
Write-Host ""
Write-Host "Comandos disponibles (abre una consola nueva si 'nivela' no aparece al instante):" -ForegroundColor Cyan
Write-Host "  nivela status      Ver si llegó al servidor y cuándo fue el último pulso"
Write-Host "  nivela log -f      Ver los logs en vivo"
Write-Host "  nivela capture     Capturar anuncios BLE en vivo (hex + CRC/bit15)"
Write-Host "  nivela update      Actualizar binario sin reconfigurar"
Write-Host "  nivela --version   Ver la versión instalada"
Write-Host "  nivela deactivate  Detener y quitar configuración e inicio automático"
