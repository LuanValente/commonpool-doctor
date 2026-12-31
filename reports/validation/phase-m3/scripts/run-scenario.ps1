param(
  [Parameter(Mandatory=$true)][string]$Name,
  [string]$Kind = "ratelimit",
  [int]$N = 56,
  [int]$BlockMs = 4000,
  [int]$Requests = 1,
  [int]$Concurrency = 1,
  [switch]$Sequential,
  [int]$Port = 18080,
  [string]$Propagate = "mdc",
  [string]$DumpAtSeconds = "6,16,26",
  [int]$IdleWaitSeconds = 0,
  [string]$ExtraAgentArgs = "",
  [string]$AgentJar = "",
  [string]$CliJar = "",
  [switch]$NoAgent,
  [switch]$OtelBothOrders,
  [string]$OtelJar = "",
  [switch]$OtelFirst,
  [string]$OtelExporter = "none"
)

$ErrorActionPreference = "Stop"
$repo = (Resolve-Path "$PSScriptRoot\..\..\..\..").Path
$m3 = Join-Path $repo "reports\validation\phase-m3"
$jdk = "C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"
$java = Join-Path $jdk "bin\java.exe"
$jcmd = Join-Path $jdk "bin\jcmd.exe"
$harnessJar = Join-Path $m3 "harness\target\phase-m3-harness-1.0.0.jar"
$clientClasses = Join-Path $m3 "client\classes"
if (-not $AgentJar) { $AgentJar = Join-Path $repo "agent\target\commonpool-doctor-agent-0.3.0-SNAPSHOT.jar" }
if (-not $CliJar) { $CliJar = Join-Path $repo "cli\target\commonpool-doctor-cli-0.3.0-SNAPSHOT.jar" }
$out = Join-Path $m3 "artifacts\$Name"
New-Item -ItemType Directory -Force -Path $out | Out-Null
Remove-Item (Join-Path $out "agent.jfr") -Force -ErrorAction SilentlyContinue

$jfr = Join-Path $out "agent.jfr"
$appOut = Join-Path $out "app.log"
$appErr = Join-Path $out "app.err"

$agentArg = ""
if (-not $NoAgent) {
  $agentArg = "-javaagent:$AgentJar=jfr.file=$jfr,propagate=$Propagate,starvation.interval=100ms,starvation.minDuration=500ms$ExtraAgentArgs"
}

$otelArg = ""
$otelProps = @()
if ($OtelJar) {
  $otelArg = "-javaagent:$OtelJar"
  $otelProps = @("-Dotel.service.name=phase-m3-harness", "-Dotel.traces.exporter=$OtelExporter", "-Dotel.metrics.exporter=none", "-Dotel.logs.exporter=none", "-Dotel.javaagent.debug=false")
}
$jvmAgents = @()
if ($OtelFirst -and $otelArg) { $jvmAgents += $otelProps; $jvmAgents += $otelArg }
if ($agentArg) { $jvmAgents += $agentArg }
if (-not $OtelFirst -and $otelArg) { $jvmAgents += $otelProps; $jvmAgents += $otelArg }
Set-Content -Path (Join-Path $out "agents.txt") -Value ($jvmAgents -join [Environment]::NewLine)

function Start-Harness([string[]]$jvmArgs, [int]$port, [string]$stdout, [string]$stderr) {
  $args = @()
  if ($jvmArgs) { $args += $jvmArgs }
  $args += "-jar", $harnessJar, "--server.port=$port"
  return Start-Process -FilePath $java -ArgumentList $args -PassThru -RedirectStandardOutput $stdout -RedirectStandardError $stderr
}

function Wait-Health([int]$port, [int]$seconds) {
  $deadline = (Get-Date).AddSeconds($seconds)
  while ((Get-Date) -lt $deadline) {
    try {
      $r = Invoke-WebRequest -Uri "http://127.0.0.1:$port/health" -UseBasicParsing -TimeoutSec 3
      if ($r.StatusCode -eq 200) { return $true }
    } catch { }
    Start-Sleep -Milliseconds 500
  }
  return $false
}

$app = Start-Harness $jvmAgents $Port $appOut $appErr
$pid_ = $app.Id
$healthy = Wait-Health $Port 60
if (-not $healthy) {
  Write-Host "HARNESS_NOT_HEALTHY pid=$pid_"
  try { Stop-Process -Id $pid_ -Force } catch { }
  exit 90
}
Write-Host "HARNESS_UP pid=$pid_ port=$Port"

$sw = [Diagnostics.Stopwatch]::StartNew()
$clientProc = $null
if ($IdleWaitSeconds -gt 0) {
  # cenario ocioso: nenhuma requisicao ao commonPool; so health checks leves
  $dumpTimes = $DumpAtSeconds.Split(",") | ForEach-Object { [int]$_ }
  foreach ($t in $dumpTimes) {
    $wait = $t * 1000 - $sw.ElapsedMilliseconds
    if ($wait -gt 0) { Start-Sleep -Milliseconds $wait }
    & $jcmd $pid_ Thread.print *> (Join-Path $out "dump-$t.txt")
    Write-Host "DUMP t=$t"
  }
  $wait = $IdleWaitSeconds * 1000 - $sw.ElapsedMilliseconds
  if ($wait -gt 0) { Start-Sleep -Milliseconds $wait }
} else {
  $clientLog = Join-Path $out "client.log"
  $clientErr = Join-Path $out "client.err"
  $seqStr = if ($Sequential.IsPresent) { "true" } else { "false" }
  $clientArgs = @("-cp", $clientClasses, "LoadClient", "http://127.0.0.1:$Port", $Name, "$Requests", "$Concurrency", $Kind, "$N", "$BlockMs", (Join-Path $out "requests.csv"), $seqStr)
  $clientProc = Start-Process -FilePath $java -ArgumentList $clientArgs -PassThru -RedirectStandardOutput $clientLog -RedirectStandardError $clientErr
  $dumpTimes = $DumpAtSeconds.Split(",") | ForEach-Object { [int]$_ }
  foreach ($t in $dumpTimes) {
    $wait = $t * 1000 - $sw.ElapsedMilliseconds
    if ($wait -gt 0) { Start-Sleep -Milliseconds $wait }
    & $jcmd $pid_ Thread.print *> (Join-Path $out "dump-$t.txt")
    Write-Host "DUMP t=$t"
  }
  if (-not $clientProc.WaitForExit(240000)) {
    Write-Host "CLIENT_TIMEOUT"
    try { Stop-Process -Id $clientProc.Id -Force } catch { }
  }
  Write-Host "CLIENT_EXIT=$($clientProc.ExitCode)"
  Write-Host (Get-Content $clientLog -ErrorAction SilentlyContinue | Select-Object -Last 3 | Out-String).Trim()
}

# shutdown limpo para o shutdown hook do agente gravar o JFR
try { Invoke-WebRequest -Uri "http://127.0.0.1:$Port/admin/exit" -UseBasicParsing -TimeoutSec 5 | Out-Null } catch { }
if (-not $app.WaitForExit(20000)) {
  try { Stop-Process -Id $pid_ -Force } catch { }
  Write-Host "APP_KILLED"
} else {
  Write-Host "APP_EXIT=$($app.ExitCode)"
}

if (-not (Test-Path $jfr)) {
  Write-Host "NO_JFR"
  exit 91
}

$reportTxt = Join-Path $out "report.txt"
$reportJson = Join-Path $out "report.json"
$reportReq = Join-Path $out "report-requests.txt"
$reportReqJson = Join-Path $out "report-requests.json"
$gateTxt = Join-Path $out "gate.txt"

& $java -jar $CliJar report $jfr 2>&1 | ForEach-Object { "$_" } | Set-Content -Path $reportTxt -Encoding UTF8
& $java -jar $CliJar report $jfr --format json 2>&1 | ForEach-Object { "$_" } | Set-Content -Path $reportJson -Encoding UTF8
& $java -jar $CliJar report $jfr --requests 2>&1 | ForEach-Object { "$_" } | Set-Content -Path $reportReq -Encoding UTF8
& $java -jar $CliJar report $jfr --requests --format json 2>&1 | ForEach-Object { "$_" } | Set-Content -Path $reportReqJson -Encoding UTF8
& $java -jar $CliJar gate $jfr --fail-over blockedEvents=0 2>&1 | ForEach-Object { "$_" } | Set-Content -Path $gateTxt -Encoding UTF8
$gateExit = $LASTEXITCODE
Set-Content -Path (Join-Path $out "gate.exit") -Value $gateExit

$schema = Join-Path $repo "cli\src\main\resources\dev\commonpooldoctor\cli\report-schema-v1.json"
$schemaOut = Join-Path $out "schema.txt"
python -c "import json,jsonschema,sys; s=json.load(open(sys.argv[1],encoding='utf-8-sig')); d=json.load(open(sys.argv[2],encoding='utf-8-sig')); jsonschema.validate(d,s); print('SCHEMA_VALID')" $schema $reportJson 2>&1 | ForEach-Object { "$_" } | Set-Content -Path $schemaOut -Encoding UTF8
Write-Host "GATE_EXIT=$gateExit"
Write-Host (Get-Content $schemaOut -ErrorAction SilentlyContinue | Select-Object -First 2 | Out-String).Trim()
Write-Host "OUT=$out"
