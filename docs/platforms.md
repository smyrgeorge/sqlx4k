# Supported targets

- jvm
- android (`sqlx4k-sqlite` and `sqlx4k-sqlite-cipher` only, minSdk 26)
- iosArm64
- iosSimulatorArm64
- androidNativeX64
- androidNativeArm64
- macosArm64
- linuxArm64
- linuxX64
- mingwX64
- wasmJs (browser; `sqlx4k-sqlite` only, see [Browser](#browser-wasmjs))
- wasmWasi (potential future candidate)

On native targets the drivers are backed by [sqlx](https://github.com/launchbadge/sqlx) (Rust), through Kotlin/Native
FFI. On the JVM they use R2DBC (PostgreSQL, MySQL) and JDBC (SQLite). In the browser, SQLite runs as WebAssembly. See
each [database](databases/postgresql.md) page for the details.

## Browser (wasmJs)

Only SQLite is available in the browser: `sqlx4k-sqlite` (and `sqlx4k`, the core it depends on) publish a `wasmJs`
target, the PostgreSQL, MySQL, SQLCipher and Arrow modules do not. The same `sqlite(url, options)` entry point and the
same generated repositories work there; the [SQLite](databases/sqlite.md#browser-wasmjs) page lists what differs.

- **Engine:** the official [`@sqlite.org/sqlite-wasm`](https://www.npmjs.com/package/@sqlite.org/sqlite-wasm) build,
  run in a dedicated Web Worker so that the page's thread never blocks on the database. The npm dependency comes with
  `sqlx4k-sqlite`; webpack (which Kotlin/Wasm browser apps are bundled with) emits the SQLite module and its `.wasm`
  binary as files of the app, so there is nothing to set up.
- **Storage:** database files live in the
  [Origin Private File System (OPFS)](https://developer.mozilla.org/en-US/docs/Web/API/File_System_API/Origin_private_file_system),
  through SQLite's `opfs-sahpool` VFS: they persist across reloads, per origin. `sqlite::memory:` works as well.
- **Browsers:** Kotlin/Wasm needs WebAssembly GC (Chrome/Edge 119+, Firefox 120+, Safari 18.2+), and file databases
  need OPFS in a Web Worker. Some browsers do not offer OPFS in private windows; opening a file database there fails
  with `SQLITE_CANTOPEN` (in-memory databases still work).
- **One tab:** `opfs-sahpool` holds its files exclusively, so the file databases can be used from one tab of the origin
  at a time: while one tab holds them, opening one in another tab fails with `SQLITE_CANTOPEN`.

Building and testing the target locally:

```shell
./gradlew :sqlx4k-sqlite:wasmJsBrowserTest -Ptargets=jvm,wasmJs
```

The browser tests run in headless Chrome (Karma), so a Chrome or Chromium must be installed (or `CHROME_BIN` set).

## Windows

If you are building your project on Windows, for target mingwX64, and you encounter the following error:

```text
lld-link: error: -exclude-symbols:___chkstk_ms is not allowed in .drectve
```

Please look at this issue: [#18](https://github.com/smyrgeorge/sqlx4k/issues/18)
