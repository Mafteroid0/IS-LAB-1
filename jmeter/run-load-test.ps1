param(
    [ValidateRange(2, 100)]
    [int]$Users = 10,
    [string]$HostName = "localhost",
    [int]$Port = 8080,
    [switch]$SkipApiCheck
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
$JmeterVersion = "5.6.3"

function Resolve-JmeterBat {
    $cmd = Get-Command jmeter.bat -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $cmd = Get-Command jmeter -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    if ($env:JMETER_HOME) {
        $candidate = Join-Path $env:JMETER_HOME "bin\jmeter.bat"
        if (Test-Path $candidate) { return $candidate }
    }
    $localBat = Join-Path $RepoRoot ".tools\apache-jmeter-$JmeterVersion\bin\jmeter.bat"
    if (Test-Path $localBat) { return $localBat }

    $toolsDir = Join-Path $RepoRoot ".tools"
    New-Item -ItemType Directory -Force -Path $toolsDir | Out-Null
    $zipPath = Join-Path $toolsDir "apache-jmeter-$JmeterVersion.zip"
    $url = "https://archive.apache.org/dist/jmeter/binaries/apache-jmeter-$JmeterVersion.zip"
    Write-Host "Apache JMeter not found in PATH. Downloading $url ..."
    Invoke-WebRequest -Uri $url -OutFile $zipPath -UseBasicParsing
    Expand-Archive -Path $zipPath -DestinationPath $toolsDir -Force
    Remove-Item $zipPath -Force
    return $localBat
}

$JmeterBat = Resolve-JmeterBat
$OutDir = Join-Path $RepoRoot "target\jmeter-local-$Users"
$JtlFile = Join-Path $OutDir "run.jtl"
$LogFile = Join-Path $OutDir "jmeter.log"
$ReportDir = Join-Path $OutDir "report"

if (Test-Path $OutDir) {
    Remove-Item -Recurse -Force $OutDir
}
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$JmxPath = Join-Path $PSScriptRoot "routes-concurrency.jmx"
Write-Host "Running JMeter ($Users parallel CRUD/import users) against http://${HostName}:${Port}/routes ..."
& $JmeterBat -n -t $JmxPath -l $JtlFile -j $LogFile `
    "-Jhost=$HostName" "-Jport=$Port" "-Jusers=$Users" `
    -e -o $ReportDir
if ($LASTEXITCODE -ne 0) {
    throw "JMeter exited with code $LASTEXITCODE"
}

Write-Host "Verifying JTL results ..."
& python (Join-Path $PSScriptRoot "check_results.py") $JtlFile
if ($LASTEXITCODE -ne 0) {
    throw "check_results.py detected failed or incomplete samples"
}

if (-not $SkipApiCheck) {
    Write-Host "Running additional concurrency & MinIO/L2-cache API check ..."
    $env:BASE_URL = "http://${HostName}:${Port}/routes/api"
    & python (Join-Path $PSScriptRoot "concurrency_check.py")
    if ($LASTEXITCODE -ne 0) {
        throw "concurrency_check.py failed"
    }
}

Write-Host "Load test passed. HTML report: $ReportDir\index.html"
