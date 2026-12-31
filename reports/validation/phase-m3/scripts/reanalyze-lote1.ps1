param(
  [string]$CliJar = ""
)
$ErrorActionPreference = "Stop"
$repo = (Resolve-Path "$PSScriptRoot\..\..\..\..").Path
$m3 = Join-Path $repo "reports\validation\phase-m3"
$jdk = "C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"
$java = Join-Path $jdk "bin\java.exe"
if (-not $CliJar) { $CliJar = Join-Path $repo "cli\target\commonpool-doctor-cli-0.3.0-SNAPSHOT.jar" }
$schema = Join-Path $repo "cli\src\main\resources\dev\commonpooldoctor\cli\report-schema-v1.json"
$outRoot = Join-Path $m3 "artifacts\lote1-reanalysis"
New-Item -ItemType Directory -Force -Path $outRoot | Out-Null

$inputs = @(
  @{ name = "case-01"; path = Join-Path $m3 "artifacts\case-01\agent.jfr" },
  @{ name = "case-02"; path = Join-Path $m3 "artifacts\case-02\agent.jfr" },
  @{ name = "case-03"; path = Join-Path $m3 "artifacts\case-03\agent.jfr" },
  @{ name = "case-04"; path = Join-Path $m3 "artifacts\case-04\agent.jfr" },
  @{ name = "case-05"; path = Join-Path $m3 "artifacts\case-05\agent.jfr" },
  @{ name = "case-06"; path = Join-Path $m3 "artifacts\case-06\agent.jfr" },
  @{ name = "p6-socket-short"; path = Join-Path $m3 "artifacts\p6-socket-short\agent.jfr" },
  @{ name = "m1"; path = Join-Path $repo "reports\m1\jdk21-temurin\app.jfr" },
  @{ name = "m2-attach"; path = Join-Path $repo "reports\m2\jdk21-temurin-attach\app.jfr" },
  @{ name = "stress-map3"; path = Join-Path $repo "reports\real-world\stress-map3.jfr" }
)

foreach ($i in $inputs) {
  $dir = Join-Path $outRoot $i.name
  New-Item -ItemType Directory -Force -Path $dir | Out-Null
  $reportTxt = Join-Path $dir "report.txt"
  $reportJson = Join-Path $dir "report.json"
  $gateTxt = Join-Path $dir "gate.txt"
  & $java -jar $CliJar report $i.path 2>&1 | ForEach-Object { "$_" } | Set-Content -Path $reportTxt -Encoding UTF8
  & $java -jar $CliJar report $i.path --format json 2>&1 | ForEach-Object { "$_" } | Set-Content -Path $reportJson -Encoding UTF8
  & $java -jar $CliJar gate $i.path --fail-over blockedEvents=0 2>&1 | ForEach-Object { "$_" } | Set-Content -Path $gateTxt -Encoding UTF8
  $gateExit = $LASTEXITCODE
  Set-Content -Path (Join-Path $dir "gate.exit") -Value $gateExit
  $schemaOut = Join-Path $dir "schema.txt"
  python -c "import json,jsonschema,sys; s=json.load(open(sys.argv[1],encoding='utf-8-sig')); d=json.load(open(sys.argv[2],encoding='utf-8-sig')); jsonschema.validate(d,s); print('SCHEMA_VALID')" $schema $reportJson 2>&1 | ForEach-Object { "$_" } | Set-Content -Path $schemaOut -Encoding UTF8
  $schemaText = (Get-Content $schemaOut -ErrorAction SilentlyContinue | Select-Object -First 1)
  Write-Host ("{0}\tgates={1}\tschema={2}" -f $i.name, $gateExit, $schemaText)
}
