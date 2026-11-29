param([switch]$SkipBuild)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\common.ps1"

if (-not $SkipBuild) { Build-Strata }
if (-not (Test-Path -LiteralPath $strataServer)) { throw 'Server JAR missing. Run without -SkipBuild.' }
Push-Location $strataRoot
try {
    & $strataJava -jar $strataServer
    if ($LASTEXITCODE -ne 0) { throw "StrataDB exited with code $LASTEXITCODE." }
} finally { Pop-Location }
