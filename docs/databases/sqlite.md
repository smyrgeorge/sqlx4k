# SQLite

```kotlin
implementation("io.github.smyrgeorge:sqlx4k-sqlite:x.y.z")
```

The SQLite driver runs on every [supported target](../platforms.md), including Android and the browser:

| Platform | Backed by                                                                                                   |
|----------|-------------------------------------------------------------------------------------------------------------|
| Native   | [sqlx](https://github.com/launchbadge/sqlx) (Rust), through Kotlin/Native FFI.                              |
| JVM      | [xerial/sqlite-jdbc](https://github.com/xerial/sqlite-jdbc), pooled with HikariCP (transitive dependencies). |
| Android  | The platform's `android.database.sqlite`, so no native libraries need to be added (minSdk 26).              |
| Browser  | [`@sqlite.org/sqlite-wasm`](https://www.npmjs.com/package/@sqlite.org/sqlite-wasm) in a Web Worker, files in OPFS (see [Browser](#browser-wasmjs)). |

Need encryption? See [SQLCipher](sqlcipher.md).

## Connecting

```kotlin
val db = SQLite(
    url = "sqlite://test.db", // If the `test.db` file is not found, a new db will be created.
    options = options // see Connection pool
)
```

In a multiplatform setup, use the `sqlite(url, options)` function instead. On Android, use the
`sqlite(context, url, options)` overload (or `SQLite(context, url, options)`): the `Context` resolves a relative
database filename into the app's databases directory.

## URL format

Every target accepts the same sqlx-style URL, so a single string works everywhere:

| URL                              | Opens                                         |
|----------------------------------|-----------------------------------------------|
| `sqlite::memory:`                | An in-memory database.                        |
| `sqlite:data.db`                 | The file `data.db` in the current directory.  |
| `sqlite://data.db`               | Same as above.                                |
| `sqlite:///abs/path/data.db`     | The file at an absolute path.                 |
| `sqlite://data.db?mode=ro`       | `data.db` for read-only access.               |
| `sqlite:///abs/data.db?mode=rwc` | Read-write, creating the file if missing.     |
| `sqlite::memory:?cache=shared`   | An in-memory database with a shared cache.    |

The query parameters are the ones SQLite defines for URI filenames: `mode` (`ro`, `rw`, `rwc`, `memory`), `cache`
(`shared`, `private`), `immutable` and `vfs`. Any other parameter is rejected, so a bad URL fails the same way on every
target.

- **JVM:** a `jdbc:sqlite:` URL is accepted as well and skips that check, so JDBC-style URLs with driver-specific
  parameters (e.g. xerial pragmas such as `?journal_mode=WAL`) keep working. HikariCP raises timeouts below its
  minimums: `acquireTimeout` to 250 ms, `idleTimeout` to 10 seconds and `maxLifetime` to 30 seconds.
- **Android:** a relative filename lives in the app's databases directory (`Context.getDatabasePath`). `cache` is
  accepted but ignored, and `immutable` and `vfs` cannot be honoured, so they are rejected. A URL without the
  `sqlite:` prefix is prefixed automatically.
- **Browser:** a filename names a file of the origin's OPFS storage; `data.db`, `./data.db` and `/data.db` are the same
  file. `cache` is accepted but ignored, and `immutable` and `vfs` are rejected.

## In-memory databases

An in-memory SQLite database is private to the connection that opened it, so an in-memory database must use a pool of
a single connection; on the JVM, Android and the browser a larger pool is rejected:

```kotlin
val db = SQLite(
    url = "sqlite::memory:",
    options = ConnectionPool.Options(minConnections = 1, maxConnections = 1)
)
```

## WAL mode

File-based databases are opened in [Write-Ahead Logging (WAL)](https://www.sqlite.org/wal.html) mode, which lets
readers run concurrently with a writer. In-memory databases do not support WAL, and neither does the browser target,
which keeps SQLite's default rollback journal (`journal_mode` is `delete`).

## Tips and limitations

- **Write concurrency:** SQLite locks the whole database for a write, so writes are serialized whatever the pool size.
  A larger pool helps read-heavy workloads; a write-heavy workload gains little from more connections.
- **Batch writes in transactions:** many small writes are much faster inside a single
  [transaction](../guide/transactions.md).
- **`executeWithResult`** reports the rowid of an inserted row; for a multi-row insert, the last one.
- **Foreign keys in migrations:** see the note in [Migrations](../guide/migrations.md).
- **Android:** savepoints (`savepoint`/`releaseSavepoint`/`rollbackToSavepoint`) are not supported, because
  `android.database.sqlite` intercepts `ROLLBACK TO SAVEPOINT` and ends the whole transaction. Use
  [SQLCipher](sqlcipher.md) (`sqlx4k-sqlite-cipher`) if you need savepoints on Android.

## Browser (wasmJs)

In a Kotlin/Wasm browser app, `sqlite(url, options)` opens the database in a Web Worker that runs
[`@sqlite.org/sqlite-wasm`](https://www.npmjs.com/package/@sqlite.org/sqlite-wasm), and the database files are kept in
the origin's [OPFS](https://developer.mozilla.org/en-US/docs/Web/API/File_System_API/Origin_private_file_system), so
they persist across reloads. The npm package is a dependency of `sqlx4k-sqlite`, and webpack bundles it with the app;
there is no file to copy and no server header to set. See [Supported targets](../platforms.md#browser-wasmjs) for the
browser requirements.

```kotlin
val db = sqlite(
    url = "sqlite://app.db",
    options = ConnectionPool.Options(maxConnections = 1)
)
db.migrate(files = listOf(MigrationFile("1_init.sql", "create table notes(id integer primary key, body text);")))
```

What differs from the other targets:

- **One connection:** each database has a single connection, opened on first use. It is handed to one caller at a
  time (a transaction holds it until it ends); other callers wait for it, up to `acquireTimeout`. `maxConnections`
  above 1 is accepted for a file database but makes no difference; an in-memory database rejects it.
- **One tab:** the file databases can be used from one tab of the origin at a time.
- **Rollback journal**, not WAL (see [WAL mode](#wal-mode)).
- **Transactions** nest as savepoints, as on the JVM and native targets; `savepoint`, `releaseSavepoint` and
  `rollbackToSavepoint` are supported.
- **Migrations** are passed in code (as `MigrationFile`s): the browser has no file system to read a migrations
  directory from, so `migrate(path = ...)` fails.
- **Errors** carry SQLite's extended result code in `SQLError.nativeCode`, as on the other targets.

### Importing and exporting database files

The browser target adds functions to manage the database files of the origin. A file is named like the database of a
URL: `data.db`, `/data.db`, `sqlite://data.db` and `sqlite:///data.db` all name the file `sqlite("sqlite://data.db")`
opens.

| Function                                           | Does                                                                          |
|----------------------------------------------------|-------------------------------------------------------------------------------|
| `importSQLite(name, bytes): Result<Unit>`          | Stores `bytes` (an SQLite database file) as `name`, replacing it if it exists. |
| `exportSQLite(name): Result<ByteArray>`            | The content of the file, e.g. for a backup or a download.                     |
| `deleteSQLite(name): Result<Boolean>`              | Deletes the file and its journal; returns whether it existed.                 |
| `listSQLite(): Result<List<String>>`               | The names of the stored files, as absolute names (`/data.db`).                |

Importing over or deleting a database that is open fails (close it first), and importing bytes that are not an SQLite
database fails. Export a database while no transaction is open on it: the file holds only what was committed.

A read-only database shipped with the app, or downloaded from a server, is imported once and opened with `mode=ro`:

```kotlin
importSQLite("catalog.db", bytes).getOrThrow()
val catalog = sqlite("sqlite://catalog.db?mode=ro", ConnectionPool.Options(maxConnections = 1))
```

For complete working examples, see [examples/sqlite](https://github.com/smyrgeorge/sqlx4k/tree/main/examples/sqlite).
