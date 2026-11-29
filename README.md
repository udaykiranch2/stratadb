# StrataDB

StrataDB is a persistent, single-node key-value database written in Core Java. A Java NIO TCP server serves the CLI and SDK. The engine uses a checksummed write-ahead log, a sorted MemTable, immutable SSTables, sparse indexes, Bloom filters, and background compaction.

## Run locally

Use JDK 21 or newer and Maven 3.9+. Run the commands from the StrataDB repository. On Windows the scripts select `C:\Program Files\BellSoft\LibericaJDK-25` when available. Set `STRATADB_JAVA_HOME` to choose a different JDK.

Start the server in the first terminal. The default endpoint is `127.0.0.1:7075` and native data lives under `.local/data`.

```powershell
powershell -ExecutionPolicy Bypass -File .\infrastructure\start-local.ps1
```

Open the CLI in a second terminal.

```powershell
powershell -ExecutionPolicy Bypass -File .\infrastructure\cli.ps1
```

On Linux, run `bash infrastructure/start-local.sh` in the first terminal and `bash infrastructure/cli.sh` in the second.

```text
PING
PUT order-104 paid
GET order-104
PUTTTL checkout-lock 60000 active
GET checkout-lock
DELETE order-104
GET order-104
STATS
EXIT
```

`GET` returns `VALUE <value>` for a match or `NOT_FOUND` after a delete or expiry. `PUTTTL` uses milliseconds. The CLI uses single-token keys and accepts spaces in values. The Java SDK supports arbitrary valid UTF-8 keys and values within the [protocol limits](docs/protocol.md). The default timeout includes time waiting for the next command. Reopen the CLI after an idle disconnect. Closing the CLI leaves the server running. Use Ctrl+C in the server terminal to stop the native server. Restart it to open the same database.

### Docker Compose

Start Docker Desktop in Linux container mode on Windows, or use Docker Engine with Compose v2 on Linux. Run:

```sh
docker compose up -d --build
docker compose exec stratadb java -jar /app/stratadb-client.jar --host 127.0.0.1 --port 7075
```

Use `docker compose logs stratadb` for server startup and recovery logs. `docker compose stop` stops the server. The named `strata-data` volume persists across stops and restarts. The host binding defaults to loopback. Copy `.env.example` to `.env` for Compose overrides.

## Crash recovery demo

The demo starts a server on an available port with a fresh database, writes two keys, deletes one, forcibly stops the JVM, and restarts the server. It verifies the retained value, the delete, and three replayed WAL records. Each run saves its data and logs under `.local/demo`.

```powershell
powershell -ExecutionPolicy Bypass -File .\infrastructure\demo.ps1
```

On Linux use `bash infrastructure/demo.sh`. Add `-SkipBuild` on Windows or `--skip-build` on Linux to reuse packaged JARs.

## Java SDK

Use the reactor's `dev.stratadb:client:0.1.0-SNAPSHOT` dependency after installing the project locally with `mvn install`.

```java
import dev.stratadb.client.StrataClient;

try (var db = StrataClient.connect("127.0.0.1", 7075)) {
    db.put("order-104", "paid");
    System.out.println(db.get("order-104").orElse("missing"));
    db.delete("order-104");
}
```

`StrataClient` reuses one connection and serializes requests on that connection. Use multiple clients for parallel exchanges. `java -jar client/target/client-0.1.0-SNAPSHOT.jar --memory` opens the original standalone in-memory CLI. Both executable JARs use an adjacent `lib/` directory.

## Configuration

Native startup reads process environment variables. Compose uses the settings in `.env.example` and sets the internal bind address and data mount.

| Variable | Native default | Purpose |
|---|---:|---|
| `STRATADB_HOST` | `127.0.0.1` | TCP bind address |
| `STRATADB_PORT` | `7075` | TCP port |
| `STRATADB_DATA_DIR` | `.local/data` | One data directory per instance |
| `STRATADB_DURABILITY` | `SYNC` | Force the WAL per mutation, or select buffered `ASYNC` |
| `STRATADB_MEMTABLE_BYTES` | `4194304` | Estimated active MemTable budget in bytes |
| `STRATADB_COMPACTION_THRESHOLD` | `4` | SSTables per compaction group |
| `STRATADB_MAX_CONNECTIONS` | `64` | Concurrent connection limit |
| `STRATADB_IO_TIMEOUT_MS` | `30000` | Deadline per frame read or write |

Use `mvn verify` to run the storage, protocol, CLI, concurrency, and crash recovery tests. See the [design and durability guarantees](docs/design.md), [wire protocol](docs/protocol.md), and [benchmarks and JFR instructions](benchmarks/README.md). The single-node release serves trusted clients over plaintext TCP. Raft replication and a block cache are stretch milestones.
