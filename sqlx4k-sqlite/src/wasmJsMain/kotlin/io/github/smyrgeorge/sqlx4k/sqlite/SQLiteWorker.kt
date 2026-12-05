@file:OptIn(ExperimentalWasmJsInterop::class)

package io.github.smyrgeorge.sqlx4k.sqlite

import io.github.smyrgeorge.sqlx4k.SQLError
import kotlinx.coroutines.CompletableDeferred

/**
 * The Web Worker that runs SQLite for the whole page (see [WORKER_SCRIPT]), and the requests it answers.
 *
 * It is started on the first request. Every request is a message with a fresh id; the caller suspends until the
 * worker answers that id. The worker answers its requests one at a time, in the order they were sent, so the
 * statements of one connection run in the order they were issued.
 *
 * Every SQLite database of the page lives in this one worker: OPFS lets only one owner hold a database file, and the
 * `opfs-sahpool` VFS keeps the files of all of them in one pool.
 */
internal object SQLiteWorker {
    /** The name of the VFS that stores the databases, and the OPFS directory of its pool. */
    private const val VFS_NAME = "sqlx4k-opfs-sahpool"
    private const val VFS_DIRECTORY = ".sqlx4k-opfs-sahpool"

    private var worker: JsAny? = null
    private var failure: String? = null
    private var nextId = 1
    private val pending = HashMap<Int, CompletableDeferred<JsAny?>>()

    /**
     * Sends [message] and returns the worker's answer.
     *
     * @throws SQLError the failure the worker reported, with SQLite's extended result code when SQLite reported it.
     */
    suspend fun request(message: JsAny): JsAny? {
        failure?.let { workerFailed(it).raise() }
        val worker = worker ?: start()
        val id = nextId++
        val answer = CompletableDeferred<JsAny?>()
        pending[id] = answer
        setRequestId(message, id)
        try {
            postMessage(worker, message)
        } catch (e: Throwable) {
            pending.remove(id)
            SQLError(SQLError.Code.Database, "Cannot send the request to the SQLite Web Worker: ${e.message}", e).raise()
        }
        return answer.await()
    }

    private fun start(): JsAny {
        val worker = try {
            createWorker(WORKER_SCRIPT)
        } catch (e: Throwable) {
            SQLError(SQLError.Code.Pool, "Cannot start the SQLite Web Worker: ${e.message}", e).raise()
        }
        listen(worker, ::onAnswer, ::onFailure)
        this.worker = worker
        // The worker loads SQLite from these URLs on the first request that needs it. Webpack resolves them at build
        // time (see sqliteModuleUrl) and bundles the files they name.
        val init = initRequest(sqliteModuleUrl(), sqliteWasmUrl(), VFS_NAME, VFS_DIRECTORY)
        setRequestId(init, 0)
        postMessage(worker, init)
        return worker
    }

    private fun onAnswer(answer: JsAny) {
        val deferred = pending.remove(answerId(answer)) ?: return
        val error = answerError(answer)
        if (error == null) deferred.complete(answerResult(answer))
        else deferred.completeExceptionally(sqliteError(errorCode(error).takeIf { it >= 0 }, errorMessage(error)))
    }

    // The worker itself failed (its script did not load, ...): every request fails from then on.
    private fun onFailure(message: String) {
        failure = message
        val error = workerFailed(message)
        pending.values.forEach { it.completeExceptionally(error) }
        pending.clear()
    }

    private fun workerFailed(message: String): SQLError =
        SQLError(SQLError.Code.Database, "The SQLite Web Worker failed: $message")
}

/** Reports a failure the worker answered as an [SQLError], classified by SQLite's extended result code. */
internal fun sqliteError(nativeCode: Int?, message: String): SQLError = SQLError(
    code = SQLError.Code.Database,
    message = message,
    sqlState = null,
    nativeCode = nativeCode,
    kind = sqliteKindOf(nativeCode),
)

// ---- The worker -------------------------------------------------------------------------------------------------

// A module worker, started from a Blob: an app needs to ship no file of its own for it.
private fun createWorker(source: String): JsAny =
    js("new Worker(URL.createObjectURL(new Blob([source], { type: 'text/javascript' })), { type: 'module' })")

/**
 * The URL of the `@sqlite.org/sqlite-wasm` module. Webpack (which bundles Kotlin/Wasm browser apps) resolves the
 * package from `node_modules` and emits the module as a file of the app: the worker imports it from there.
 */
private fun sqliteModuleUrl(): String = js("new URL('@sqlite.org/sqlite-wasm', import.meta.url).href")

/** The URL of the SQLite WebAssembly binary, emitted by webpack as a file of the app (see [sqliteModuleUrl]). */
private fun sqliteWasmUrl(): String = js("new URL('@sqlite.org/sqlite-wasm/sqlite3.wasm', import.meta.url).href")

private fun listen(worker: JsAny, onAnswer: (JsAny) -> Unit, onFailure: (String) -> Unit): Unit = js(
    """{
    worker.onmessage = (e) => onAnswer(e.data);
    worker.onmessageerror = () => onFailure('An answer of the SQLite Web Worker could not be read.');
    worker.onerror = (e) => {
        e.preventDefault();
        onFailure(e.message || 'The SQLite Web Worker could not be started.');
    };
}"""
)

private fun postMessage(worker: JsAny, message: JsAny): Unit = js("worker.postMessage(message)")

private fun setRequestId(message: JsAny, id: Int): Unit = js("{ message.id = id; }")
private fun answerId(answer: JsAny): Int = js("answer.id")
private fun answerError(answer: JsAny): JsAny? = js("answer.error || null")
private fun answerResult(answer: JsAny): JsAny? = js("answer.result === undefined ? null : answer.result")
private fun errorCode(error: JsAny): Int = js("typeof error.code === 'number' ? error.code : -1")
private fun errorMessage(error: JsAny): String = js("String(error.message)")

// ---- Requests ---------------------------------------------------------------------------------------------------

private fun initRequest(moduleUrl: String, wasmUrl: String, vfsName: String, directory: String): JsAny =
    js("({ op: 'init', config: { moduleUrl: moduleUrl, wasmUrl: wasmUrl, vfsName: vfsName, directory: directory } })")

/** Opens a connection: to an in-memory database when [path] is `null`. [reset] deletes the file first. */
internal fun openRequest(path: String?, mode: String, reset: Boolean): JsAny =
    js("({ op: 'open', memory: path === null, path: path, mode: mode, reset: reset })")

internal fun closeRequest(connection: Int): JsAny = js("({ op: 'close', connection: connection })")

/** Runs every statement of [sql], [params] (see [JsParams]) bound to the first one. */
internal fun runRequest(connection: Int, sql: String, params: JsAny?): JsAny =
    js("({ op: 'run', connection: connection, sql: sql, params: params })")

/** Opens a cursor on the last statement of [sql] (the ones before it run to completion). */
internal fun cursorRequest(connection: Int, sql: String, params: JsAny?): JsAny =
    js("({ op: 'cursor', connection: connection, sql: sql, params: params })")

/** Reads the next [count] rows of the cursor; the cursor is closed once its last row was read. */
internal fun nextRequest(cursor: Int, count: Int): JsAny = js("({ op: 'next', cursor: cursor, count: count })")

internal fun closeCursorRequest(cursor: Int): JsAny = js("({ op: 'closeCursor', cursor: cursor })")

internal fun importRequest(path: String, bytes: JsAny): JsAny = js("({ op: 'import', path: path, bytes: bytes })")
internal fun exportRequest(path: String): JsAny = js("({ op: 'export', path: path })")
internal fun deleteRequest(path: String): JsAny = js("({ op: 'delete', path: path })")
internal fun listRequest(): JsAny = js("({ op: 'list' })")

// ---- Answers ----------------------------------------------------------------------------------------------------

internal fun jsInt(o: JsAny, name: String): Int = js("o[name]")
internal fun jsString(o: JsAny, name: String): String = js("String(o[name])")
internal fun jsBoolean(o: JsAny, name: String): Boolean = js("!!o[name]")
internal fun jsProperty(o: JsAny, name: String): JsAny? = js("o[name] === undefined ? null : o[name]")
internal fun jsLength(array: JsAny): Int = js("array.length")
internal fun jsElement(array: JsAny, index: Int): JsAny? = js("array[index] === undefined ? null : array[index]")
internal fun jsIntElement(array: JsAny, index: Int): Int = js("array[index]")
internal fun jsStringElement(array: JsAny, index: Int): String = js("String(array[index])")
internal fun jsDoubleElement(array: JsAny, index: Int): Double = js("array[index]")

internal fun jsStrings(array: JsAny): List<String> = List(jsLength(array)) { jsStringElement(array, it) }

// ---- Values -----------------------------------------------------------------------------------------------------

/** The values bound to a statement, as the worker reads them (see [WORKER_SCRIPT]). */
internal class JsParams {
    val array: JsAny = newArray()

    fun addNull(): Unit = pushNull(array)
    fun addLong(value: Long): Unit = pushBigInt(array, value)
    fun addDouble(value: Double): Unit = pushDouble(array, value)
    fun addString(value: String): Unit = pushString(array, value)
    fun addBytes(value: ByteArray): Unit = pushValue(array, value.toUint8Array())
}

private fun newArray(): JsAny = js("[]")
private fun pushNull(array: JsAny): Unit = js("{ array.push(null); }")
private fun pushBigInt(array: JsAny, value: Long): Unit = js("{ array.push(value); }")
private fun pushDouble(array: JsAny, value: Double): Unit = js("{ array.push({ d: value }); }")
private fun pushString(array: JsAny, value: String): Unit = js("{ array.push(value); }")
private fun pushValue(array: JsAny, value: JsAny): Unit = js("{ array.push(value); }")

/** Copies the bytes into a new `Uint8Array`, four at a time. */
internal fun ByteArray.toUint8Array(): JsAny {
    val view = newDataView(size)
    var i = 0
    while (i + 4 <= size) {
        val word = (this[i].toInt() and 0xff) or
                ((this[i + 1].toInt() and 0xff) shl 8) or
                ((this[i + 2].toInt() and 0xff) shl 16) or
                ((this[i + 3].toInt() and 0xff) shl 24)
        setInt32(view, i, word)
        i += 4
    }
    while (i < size) {
        setInt8(view, i, this[i])
        i++
    }
    return uint8ArrayOf(view, size)
}

/** Copies the bytes of a `Uint8Array` into a new [ByteArray], four at a time. */
internal fun uint8ArrayToByteArray(array: JsAny): ByteArray {
    val size = jsLength(array)
    val view = dataViewOf(array)
    val bytes = ByteArray(size)
    var i = 0
    while (i + 4 <= size) {
        val word = getInt32(view, i)
        bytes[i] = word.toByte()
        bytes[i + 1] = (word shr 8).toByte()
        bytes[i + 2] = (word shr 16).toByte()
        bytes[i + 3] = (word shr 24).toByte()
        i += 4
    }
    while (i < size) {
        bytes[i] = getInt8(view, i)
        i++
    }
    return bytes
}

private fun newDataView(size: Int): JsAny = js("new DataView(new ArrayBuffer(size))")
private fun uint8ArrayOf(view: JsAny, size: Int): JsAny = js("new Uint8Array(view.buffer, 0, size)")
private fun dataViewOf(array: JsAny): JsAny = js("new DataView(array.buffer, array.byteOffset, array.byteLength)")
private fun setInt32(view: JsAny, offset: Int, value: Int): Unit = js("{ view.setInt32(offset, value, true); }")
private fun setInt8(view: JsAny, offset: Int, value: Byte): Unit = js("{ view.setInt8(offset, value); }")
private fun getInt32(view: JsAny, offset: Int): Int = js("view.getInt32(offset, true)")
private fun getInt8(view: JsAny, offset: Int): Byte = js("view.getInt8(offset)")
