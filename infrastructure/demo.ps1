param([switch]$SkipBuild)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\common.ps1"

if (-not $SkipBuild) { Build-Strata }
if (-not (Test-Path -LiteralPath $strataServer) -or -not (Test-Path -LiteralPath $strataClient)) {
    throw 'Server or client JAR missing. Run without -SkipBuild.'
}
$demoDir = Join-Path $strataRoot ".local\demo\$([guid]::NewGuid())"
New-Item -ItemType Directory -Path $demoDir -Force | Out-Null
$demoSettings = @{
    STRATADB_HOST = '127.0.0.1'
    STRATADB_PORT = '0'
    STRATADB_DATA_DIR = (Join-Path $demoDir 'data')
    STRATADB_DURABILITY = 'SYNC'
    STRATADB_MEMTABLE_BYTES = '4194304'
}
$previous = @{}
$serverProcess = $null

function Start-DemoServer([string]$phase) {
    $script:demoLog = Join-Path $demoDir "$phase.log"
    $script:serverProcess = Start-Process -FilePath $strataJava -WindowStyle Hidden -PassThru `
        -ArgumentList @('-jar', ('"' + $strataServer + '"')) `
        -WorkingDirectory $strataRoot -RedirectStandardError $demoLog
    $limit = [DateTime]::UtcNow.AddSeconds(20)
    do {
        $ready = Select-String -LiteralPath $demoLog -Pattern 'event=server_ready host=\S+ port=(\d+)'
        if ($ready) { return [int]$ready.Matches[0].Groups[1].Value }
        Start-Sleep -Milliseconds 100
    } while (-not $serverProcess.HasExited -and [DateTime]::UtcNow -lt $limit)
    throw "Demo server failed to start. See $demoLog."
}

function Stop-DemoServer {
    if ($serverProcess -and -not $serverProcess.HasExited) {
        $serverProcess.Kill()
        if (-not $serverProcess.WaitForExit(10000)) { throw 'Demo server did not exit.' }
    }
}

try {
    foreach ($name in $demoSettings.Keys) {
        $previous[$name] = [Environment]::GetEnvironmentVariable($name)
        [Environment]::SetEnvironmentVariable($name, $demoSettings[$name])
    }
    $port = Start-DemoServer 'before'
    Write-Host "Writing two keys and deleting one on port $port"
    $before = @('PUT retained acknowledged value', 'PUT removed old value', 'DELETE removed', 'EXIT') |
        & $strataJava -jar $strataClient --host 127.0.0.1 --port $port
    $before | Write-Host
    if ($LASTEXITCODE -ne 0 -or ($before -join '|') -ne 'OK|OK|OK') { throw 'Initial writes failed.' }
    Stop-DemoServer
    Write-Host 'Terminated the server without a graceful shutdown. Restarting with the same data.'
    $port = Start-DemoServer 'after'
    $after = @('GET retained', 'GET removed', 'STATS', 'EXIT') |
        & $strataJava -jar $strataClient --host 127.0.0.1 --port $port
    $after | Write-Host
    if ($LASTEXITCODE -ne 0 -or $after.Count -ne 3 -or $after[0] -ne 'VALUE acknowledged value' -or
        $after[1] -ne 'NOT_FOUND' -or $after[2] -notmatch 'replayedRecords=3') {
        throw 'Recovery did not match the acknowledged operations.'
    }
    Write-Host "Recovery verified. Data and logs in $demoDir"
} finally {
    try { Stop-DemoServer } finally {
        foreach ($name in $previous.Keys) { [Environment]::SetEnvironmentVariable($name, $previous[$name]) }
    }
}
