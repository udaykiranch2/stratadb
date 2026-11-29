param([ValidateSet('MEMORY', 'SYNC', 'ASYNC')][string]$Engine = 'SYNC',
      [ValidateRange(100, 10000000)][int]$Operations = 10000,
      [string]$FlightRecording)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\..\infrastructure\common.ps1"

$coreClasses = Join-Path $strataRoot 'storage-core\target\classes'
if (-not (Test-Path -LiteralPath $coreClasses)) {
    Build-Strata | ForEach-Object { [Console]::Error.WriteLine($_) }
}
$javac = Join-Path (Split-Path -Parent $strataJava) 'javac.exe'
$classes = Join-Path $PSScriptRoot 'target\native'
$sources = Join-Path $PSScriptRoot 'src\main\java\dev\stratadb\benchmarks'
$results = Join-Path $strataRoot ".local\benchmarks\$([guid]::NewGuid())"
New-Item -ItemType Directory -Force $classes, $results | Out-Null
& $javac --release 21 -encoding UTF-8 -cp $coreClasses -d $classes `
    (Join-Path $sources 'BenchmarkData.java') (Join-Path $sources 'BenchmarkMain.java')
if ($LASTEXITCODE -ne 0) { throw 'Benchmark compilation failed.' }
$jvmOptions = @('-Xmx512m')
$profileArguments = @()
if ($FlightRecording) {
    $jvmOptions += "-Djava.io.tmpdir=$results"
    $profileArguments += $FlightRecording
}
& $strataJava @jvmOptions -cp "$classes;$coreClasses" dev.stratadb.benchmarks.BenchmarkMain $Engine $Operations $results @profileArguments
if ($LASTEXITCODE -ne 0) { throw 'Benchmark failed.' }
