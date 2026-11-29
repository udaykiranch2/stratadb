$strataRoot = Split-Path -Parent $PSScriptRoot
$bellSoft = 'C:\Program Files\BellSoft\LibericaJDK-25'
if ($env:STRATADB_JAVA_HOME) {
    $env:JAVA_HOME = $env:STRATADB_JAVA_HOME
} elseif (Test-Path -LiteralPath (Join-Path $bellSoft 'bin\java.exe')) {
    $env:JAVA_HOME = $bellSoft
}
$strataJava = if ($env:JAVA_HOME) {
    Join-Path $env:JAVA_HOME 'bin\java.exe'
} else {
    (Get-Command java -ErrorAction Stop).Source
}
$strataServer = Join-Path $strataRoot 'server\target\stratadb-server.jar'
$strataClient = Join-Path $strataRoot 'client\target\client-0.1.0-SNAPSHOT.jar'

function Build-Strata {
    & mvn -B -ntp -f (Join-Path $strataRoot 'pom.xml') '-DskipTests' package
    if ($LASTEXITCODE -ne 0) { throw "StrataDB build failed (exit $LASTEXITCODE)." }
}
