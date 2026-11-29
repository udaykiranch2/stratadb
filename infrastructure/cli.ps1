param([string]$DatabaseHost = '127.0.0.1', [ValidateRange(1, 65535)][int]$Port = 7075)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\common.ps1"

if (-not (Test-Path -LiteralPath $strataClient)) { throw 'Client JAR missing. Build StrataDB first.' }
if ($MyInvocation.ExpectingInput) {
    $input | & $strataJava -jar $strataClient --host $DatabaseHost --port $Port
} else {
    & $strataJava -jar $strataClient --host $DatabaseHost --port $Port
}
if ($LASTEXITCODE -ne 0) { throw "StrataDB CLI exited with code $LASTEXITCODE." }
