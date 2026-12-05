@file:OptIn(ExperimentalWasmJsInterop::class)

package io.github.smyrgeorge.sqlx4k.sqlite

/*
 * The database files of the browser target, stored in the Origin Private File System (OPFS).
 *
 * A file is named like the database of a URL: `data.db`, `/data.db`, `sqlite://data.db` and `sqlite:///data.db` all
 * name the file that `sqlite("sqlite://data.db")` opens.
 */

/**
 * Stores [bytes], the content of an SQLite database file, as the database file [name], replacing the file if it
 * exists. The database can then be opened by its URL, e.g. `sqlite://name.db?mode=ro` for a read-only database
 * downloaded from a server or bundled with the app.
 *
 * Fails if [bytes] is not an SQLite database, or if the database is open.
 */
suspend fun importSQLite(name: String, bytes: ByteArray): Result<Unit> = runCatching {
    SQLiteWorker.request(importRequest(opfsPath(name), bytes.toUint8Array()))
}.map { }

/**
 * The content of the database file [name] (for a backup, a download, ...). Fails if there is no such file.
 *
 * Export a database while no transaction is open on it: the file holds only what was committed.
 */
suspend fun exportSQLite(name: String): Result<ByteArray> = runCatching {
    val answer = SQLiteWorker.request(exportRequest(opfsPath(name)))!!
    uint8ArrayToByteArray(jsProperty(answer, "bytes")!!)
}

/**
 * Deletes the database file [name] (and its journal). Returns whether the file existed. Fails if the database is
 * open.
 */
suspend fun deleteSQLite(name: String): Result<Boolean> = runCatching {
    jsBoolean(SQLiteWorker.request(deleteRequest(opfsPath(name)))!!, "deleted")
}

/** The names of the database files stored, as absolute names (`/data.db`). */
suspend fun listSQLite(): Result<List<String>> = runCatching {
    jsStrings(jsProperty(SQLiteWorker.request(listRequest())!!, "names")!!)
}
