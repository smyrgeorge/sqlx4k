@file:OptIn(ExperimentalWasmJsInterop::class, ExperimentalTime::class, ExperimentalUuidApi::class)

package io.github.smyrgeorge.sqlx4k.sqlite

import io.github.smyrgeorge.sqlx4k.Connection
import io.github.smyrgeorge.sqlx4k.ConnectionPool
import io.github.smyrgeorge.sqlx4k.Dialect
import io.github.smyrgeorge.sqlx4k.ExecuteResult
import io.github.smyrgeorge.sqlx4k.ResultSet
import io.github.smyrgeorge.sqlx4k.SQLError
import io.github.smyrgeorge.sqlx4k.Statement
import io.github.smyrgeorge.sqlx4k.ValueEncoderRegistry
import io.github.smyrgeorge.sqlx4k.impl.extensions.isInsertStatement
import io.github.smyrgeorge.sqlx4k.impl.extensions.isUpsertStatement
import io.github.smyrgeorge.sqlx4k.impl.extensions.toTimeString
import io.github.smyrgeorge.sqlx4k.impl.extensions.toTimestampString
import io.github.smyrgeorge.sqlx4k.impl.types.SqlRawLiteral
import io.github.smyrgeorge.sqlx4k.impl.types.TypedNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Reports a failure as an [SQLError] (a cancellation stays a cancellation, an [SQLError] stays as it is). */
internal fun Throwable.toSQLError(code: SQLError.Code = SQLError.Code.Database): SQLError =
    this as? SQLError ?: SQLError(code = code, message = message, cause = this)

/** Runs [block], reporting a driver failure as the matching [SQLError] (a cancellation stays a cancellation). */
internal inline fun <T> rethrowAsSQLError(block: () -> T): T =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.toSQLError().raise()
    }

/** Runs [block] on a connection acquired from the pool and closes (releases) the connection afterwards. */
internal suspend inline fun <T> ConnectionPool.withConnection(block: Connection.() -> T): Result<T> = runCatching {
    val connection = acquire().getOrThrow()
    try {
        rethrowAsSQLError { connection.block() }
    } finally {
        // Released also when the caller is cancelled, so the connection always goes back to the pool.
        withContext(NonCancellable) { connection.close() }
    }
}

/**
 * Collects the flow of [block] on a connection acquired from the pool. The connection is held for the whole
 * collection and released when the flow completes, fails or is cancelled.
 */
internal fun <T> ConnectionPool.flowWithConnection(block: Connection.() -> Flow<T>): Flow<T> = flow {
    val connection = acquire().getOrThrow()
    try {
        emitAll(connection.block())
    } finally {
        withContext(NonCancellable) { connection.close() }
    }
}

/** Runs [block] while holding the lock, once [assertIsOpen] passes. */
internal suspend inline fun <T> Mutex.withLockCatching(
    assertIsOpen: () -> Unit,
    block: () -> T
): Result<T> = runCatching {
    withLock {
        assertIsOpen()
        rethrowAsSQLError(block)
    }
}

/** Collects the flow of [block] while holding the lock (for the whole collection), once [assertIsOpen] passes. */
internal fun <T> Mutex.flowWithLock(
    assertIsOpen: () -> Unit,
    block: () -> Flow<T>
): Flow<T> = flow {
    withLock {
        assertIsOpen()
        emitAll(block())
    }
}

/**
 * Renders the statement for SQLite. Rendering runs before the driver call, outside its error mapping, so a
 * rendering failure is reported as it is.
 */
internal fun Statement.render(encoders: ValueEncoderRegistry): Result<Statement.NativeQuery> =
    runCatching { renderNativeQuery(Dialect.SQLite, encoders) }

/**
 * The values of the query, as the worker binds them. Mirrors the other targets: `Char`, `Instant`, `LocalDate*` and
 * `Uuid` are folded down to text, `ByteArray` to a BLOB, the integral types to an INTEGER (64 bits, never through a
 * JS number) and `Float`/`Double` to a REAL.
 */
internal fun Statement.NativeQuery.params(): JsAny? = values.toParams()

internal fun List<Any?>.toParams(): JsAny? {
    if (isEmpty()) return null
    val params = JsParams()
    forEach { value ->
        when (value) {
            null -> params.addNull()
            is TypedNull -> params.addNull()
            is Boolean -> params.addLong(if (value) 1L else 0L)
            is Byte -> params.addLong(value.toLong())
            is Short -> params.addLong(value.toLong())
            is Int -> params.addLong(value.toLong())
            is Long -> params.addLong(value)
            is Float -> params.addDouble(value.toDouble())
            is Double -> params.addDouble(value)
            is String -> params.addString(value)
            is Char -> params.addString(value.toString())
            is ByteArray -> params.addBytes(value)
            // SQLite stores dates/times as text; match the canonical `yyyy-MM-dd HH:mm:ss.uuuuuu` shape so
            // round-trips through the `asInstant()` / `asLocalDate*()` decoders work.
            is Instant -> params.addString(value.toTimestampString())
            is LocalDate -> params.addString(value.toString())
            is LocalTime -> params.addString(value.toTimeString())
            is LocalDateTime -> params.addString(value.toTimestampString())
            is Uuid -> params.addString(value.toString())
            is SqlRawLiteral -> params.addString(value.sql)
            else -> SQLError(
                code = SQLError.Code.MissingValueConverter,
                message = "Cannot bind value of type ${value::class.simpleName} as a SQLite parameter"
            ).raise()
        }
    }
    return params.array
}

/**
 * One connection to a database, opened in the [SQLiteWorker]. Its statements run there one at a time, in the order
 * they were sent; it is not safe to use from two callers at once (a transaction of one would take in the statements
 * of the other): [SQLite] hands it to one caller at a time.
 */
internal class WorkerConnection(private val id: Int) {

    /** Runs every statement of [sql], [params] bound to the first one. */
    private suspend fun run(sql: String, params: JsAny?): JsAny =
        SQLiteWorker.request(runRequest(id, sql, params))!!

    suspend fun execute(sql: String, params: JsAny? = null) {
        run(sql, params)
    }

    /**
     * Runs [sql] and reports the rows it changed and the rowid it generated. SQLite keeps the last inserted rowid
     * per connection, so it is the statement's own only for an `INSERT` that inserted rows; an UPSERT that updated
     * the row instead of inserting it leaves it as it was (an earlier insert's).
     */
    suspend fun executeForResult(sql: String, params: JsAny? = null): ExecuteResult {
        val result = run(sql, params)
        val rowsAffected = jsString(result, "changes").toLong()
        val before = jsString(result, "lastInsertRowidBefore").toLong()
        val after = jsString(result, "lastInsertRowid").toLong()
        val lastInsertId = when {
            rowsAffected <= 0 || !sql.isInsertStatement() -> null
            sql.isUpsertStatement() -> after.takeIf { it != before }
            else -> after
        }
        return ExecuteResult(rowsAffected = rowsAffected, lastInsertId = lastInsertId)
    }

    suspend fun executeForResult(query: Statement.NativeQuery): ExecuteResult =
        executeForResult(query.sql, query.params())

    suspend fun fetchAll(sql: String, params: JsAny? = null): ResultSet {
        val result = run(sql, params)
        val columns = jsStrings(jsProperty(result, "columns")!!)
        val rows = jsProperty(result, "rows")!!
        val decoded = List(jsLength(rows)) { decodeRow(columns, jsElement(rows, it)!!) }
        return resultSetOf(columns, decoded)
    }

    suspend fun fetchAll(query: Statement.NativeQuery): ResultSet = fetchAll(query.sql, query.params())

    /**
     * Streams the rows of the last statement of [sql] (the ones before it run to completion first). They are read
     * from a cursor of the worker, [fetchSize] rows at a time; the cursor is closed when the flow completes, fails or
     * is cancelled. A failure fails the collection with the matching [SQLError].
     */
    fun fetch(sql: String, params: JsAny?, fetchSize: Int): Flow<ResultSet.Row> = flow {
        // Opened to completion also when the collector is cancelled meanwhile: its id is needed to close it.
        val opened = withContext(NonCancellable) { SQLiteWorker.request(cursorRequest(id, sql, params))!! }
        val cursor = jsInt(opened, "cursor")
        if (cursor == 0) return@flow // No statement.
        val columns = jsStrings(jsProperty(opened, "columns")!!)
        var done = false
        try {
            while (!done) {
                val page = SQLiteWorker.request(nextRequest(cursor, fetchSize.coerceAtLeast(1)))!!
                done = jsBoolean(page, "done")
                val rows = jsProperty(page, "rows")!!
                for (i in 0 until jsLength(rows)) emit(decodeRow(columns, jsElement(rows, i)!!))
            }
        } finally {
            if (!done) withContext(NonCancellable) { runCatching { SQLiteWorker.request(closeCursorRequest(cursor)) } }
        }
    }.catch { e -> throw e.toSQLError() }

    fun fetch(query: Statement.NativeQuery, fetchSize: Int): Flow<ResultSet.Row> =
        fetch(query.sql, query.params(), fetchSize)

    suspend fun close() {
        SQLiteWorker.request(closeRequest(id))
    }
}

/**
 * Decodes a row the worker read: `[type, value]` pairs, `type` being the value's storage class. The columns carry
 * the same type names and texts as on the other targets: an INTEGER as its decimal text, a REAL rendered by
 * [formatSqliteReal], a BLOB as bytes.
 */
private fun decodeRow(columns: List<String>, row: JsAny): ResultSet.Row {
    val values = List(columns.size) { i ->
        val name = columns[i]
        when (jsIntElement(row, 2 * i)) {
            SQLITE_INTEGER -> ResultSet.Row.Column(i, name, "INTEGER", jsStringElement(row, 2 * i + 1))
            SQLITE_FLOAT -> ResultSet.Row.Column(i, name, "REAL", formatSqliteReal(jsDoubleElement(row, 2 * i + 1)))
            SQLITE_TEXT -> ResultSet.Row.Column(i, name, "TEXT", jsStringElement(row, 2 * i + 1))
            SQLITE_BLOB -> ResultSet.Row.Column(
                ordinal = i,
                name = name,
                type = "BLOB",
                value = null,
                bytes = uint8ArrayToByteArray(jsElement(row, 2 * i + 1)!!)
            )

            else -> ResultSet.Row.Column(i, name, "NULL", null)
        }
    }
    return ResultSet.Row(values)
}

/**
 * The result set of [rows]. Its metadata is derived from the first row when there is one; on an empty result the
 * columns are still named, but SQLite types are per value, so their type is reported as `UNKNOWN` (as on Android).
 */
private fun resultSetOf(columns: List<String>, rows: List<ResultSet.Row>): ResultSet {
    val meta = rows.firstOrNull()?.toMetadata() ?: ResultSet.Metadata(
        columns.mapIndexed { i, name -> ResultSet.Metadata.Column(ordinal = i, name = name, type = "UNKNOWN") }
    )
    return ResultSet(rows, null, meta)
}

// SQLite's storage classes (sqlite3_column_type).
private const val SQLITE_INTEGER = 1
private const val SQLITE_FLOAT = 2
private const val SQLITE_TEXT = 3
private const val SQLITE_BLOB = 4
