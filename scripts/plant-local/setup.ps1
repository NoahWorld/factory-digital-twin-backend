[CmdletBinding()]
param([switch]$With3D, [string]$Python)
$ErrorActionPreference='Stop'
$backend = (Resolve-Path "$PSScriptRoot\..\..").Path
$platform = Join-Path (Split-Path $backend) 'factory-digital-twin-platform'
$spp = Join-Path $backend 'scripts\spp'
function Invoke-SetupStep($program, [string[]]$arguments) {
  & $program @arguments
  if ($LASTEXITCODE -ne 0) { throw "执行失败: $program ($LASTEXITCODE)" }
}
if (!(Test-Path "$platform\apps\web\public\samples\Bottling-V2.spp")) { throw '请在同级目录拉取 factory-digital-twin-platform 的 integrated_Plant 分支。' }
if (!$env:JAVA_HOME -or !(Test-Path "$env:JAVA_HOME\bin\javac.exe")) { throw '请设置 JAVA_HOME 指向 JDK 21。' }
Invoke-SetupStep 'node.exe' @('-e','process.exit(Number.parseInt(process.versions.node)<24?1:0)')
Invoke-SetupStep 'docker.exe' @('info','--format','{{.OSType}}')
Invoke-SetupStep 'docker.exe' @('compose','version')
if (![type]::GetTypeFromProgID('Tecnomatix.PlantSimulation.RemoteControl.26.6')) { throw '未找到 Plant Simulation 2606 COM 注册。' }
if ($With3D) {
  $venv = Join-Path $spp '.venv'
  if ($Python) { Invoke-SetupStep $Python @('-m','venv',$venv) }
  else { Invoke-SetupStep 'py.exe' @('-3.12','-m','venv',$venv) }
  Invoke-SetupStep "$venv\Scripts\python.exe" @('-m','pip','install','--only-binary=:all:','-r',"$spp\requirements.txt")
  Invoke-SetupStep "$venv\Scripts\python.exe" @('-I','-B','-c','import ferrojt,numpy,olefile')
}
Push-Location $platform
try { Invoke-SetupStep 'pnpm.cmd' @('install','--frozen-lockfile') } finally { Pop-Location }
Push-Location $backend
try { Invoke-SetupStep 'mvn.cmd' @('-B','clean','verify') } finally { Pop-Location }
Write-Host '准备完成。请在后端根目录运行 node scripts/plant-local/local.mjs start'
