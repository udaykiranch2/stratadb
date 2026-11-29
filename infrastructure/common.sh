strata_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
strata_java_home=${STRATADB_JAVA_HOME:-${JAVA_HOME:-}}
if [[ -n "$strata_java_home" ]]; then
  export JAVA_HOME="$strata_java_home"
  strata_java="$JAVA_HOME/bin/java"
else
  strata_java=java
fi
strata_server="$strata_root/server/target/stratadb-server.jar"
strata_client="$strata_root/client/target/client-0.1.0-SNAPSHOT.jar"

build_strata() {
  mvn -B -ntp -f "$strata_root/pom.xml" -DskipTests package
}
