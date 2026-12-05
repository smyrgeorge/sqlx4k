@file:OptIn(ExperimentalWasmJsInterop::class)
@file:Suppress("SqlSourceToSinkFlow", "SqlNoDataSourceInspection", "DuplicatedCode")

package io.github.smyrgeorge.sqlx4k.sqlite

import io.github.smyrgeorge.sqlx4k.Connection
import io.github.smyrgeorge.sqlx4k.ConnectionPool
import io.github.smyrgeorge.sqlx4k.Dialect
import io.github.smyrgeorge.sqlx4k.ExecuteResult
import io.github.smyrgeorge.sqlx4k.ResultSet
import io.github.smyrgeorge.sqlx4k.SQLError
import io.github.smyrgeorge.sqlx4k.Statement
import io.github.smyrgeorge.sqlx4k.Transaction
import io.github.smyrgeorge.sqlx4k.Transaction.IsolationLevel
import io.github.smyrgeorge.sqlx4k.ValueEncoderRegistry
import io.github.smyrgeorge.sqlx4k.impl.migrate.Migration
import io.github.smyrgeorge.sqlx4k.impl.migrate.MigrationFile
import io.github.smyrgeorge.sqlx4k.impl.migrate.Migrator
import io.github.smyrgeorge.sqlx4k.sqlite.pool.PooledTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * SQLite in the browser (Kotlin/Wasm): the official SQLite WebAssembly build (`@sqlite.org/sqlite-wasm`), run in a
 * Web Worker, with the databases stored in the Origin Private File System (OPFS).
 *
 * The URL uses the same sqlx-style format as the other targets:
 * - `sqlite::memory:` - An in-memory database, gone once closed.
 * - `sqlite://data.db` / `sqlite:data.db` / `sqlite:///data.db` - The database file `/data.db` of the OPFS pool:
 *   created when missing. Relative and absolute names name the same file, as the pool has no working directory.
 * - `sqlite://data.db?mode=ro` - Opened read-only. `mode` may be `ro`, `rw` (never creates), `rwc` or `memory`.
 *   `cache` is accepted but ignored. Any other parameter (`immutable`, `vfs`, ...) is rejected.
 *
 * In the browser:
 * - **One connection.** A database is used through a single connection, whatever [ConnectionPool.Options.maxConnections]
 *   says: OPFS storage (the `opfs-sahpool` VFS) has no locking, so two connections could not safely share a file.
 *   [acquire] hands the connection to one caller at a time, the others wait for it (up to
 *   [ConnectionPool.Options.acquireTimeout]); a transaction holds it until it ends. Every statement still runs off the
 *   main thread, in the worker.
 * - **One tab.** OPFS lets one page hold the database files at a time: open the database in one tab only.
 * - **A rollback journal.** The storage has no shared memory, so no WAL (`PRAGMA journal_mode` reports `delete`).
 * - **The database is opened on first use**, not when this instance is created: a database that cannot be opened (a
 *   missing file with `mode=ro`, OPFS unavailable as in some private browsing modes, ...) fails the first statement.
 * - **Migrations are given in code** (`migrate(files = ...)`): a web page has no directory to read SQL files from.
 *
 * Database files can be imported, exported, listed and deleted with [importSQLite], [exportSQLite], [listSQLite] and
 * [deleteSQLite], e.g. to install a database downloaded from a server and open it with `mode=ro`.
 *
 * @param url The URL of the SQLite database to connect to.
 * @param options Pool configuration: only [ConnectionPool.Options.acquireTimeout] applies (see above).
 * @param encoders Optional registry of value encoders to use for encoding query parameters.
 */
class SQLite internal constructor(
    url: String,
    options: ConnectionPool.Options,
    override val encoders: ValueEncoderRegistry,
    // Deletes the database file before opening it (for the tests, which start from an empty database).
    private val reset: Boolean,
) : ISQLite {
    constructor(
        url: String,
        options: ConnectionPool.Options = ConnectionPool.Options(),
        encoders: ValueEncoderRegistry = ValueEncoderRegistry(),
    ) : this(url, options, encoders, reset = false)

    private val target: Target = Target.of(url, options)
    private val acquireTimeout: Duration? = options.acquireTimeout

    // The single connection: one permit, taken by acquire() and given back when the lease is closed.
    private val permit = Semaphore(1)

    // Guards opening and closing the connection.
    private val lifecycle = Mutex()
    private var connection: WorkerConnection? = null
    private var closed = false

    override suspend fun migrate(
        path: String,
        table: String,
        schema: String?,
        createSchema: Boolean,
        afterStatementExecution: suspend (Statement, Duration) -> Unit,
        afterFileMigration: suspend (Migration, Duration) -> Unit
    ): Result<Migrator.Results> = Migrator.migrate(
        db = this,
        path = path,
        table = table,
        schema = null, // SQLite does not support schemas.
        createSchema = false, // SQLite does not support schemas.
        dialect = Dialect.SQLite,
        afterStatementExecution = afterStatementExecution,
        afterFileMigration = afterFileMigration
    )

    override suspend fun migrate(
        supplier: () -> List<MigrationFile>,
        table: String,
        schema: String?,
        createSchema: Boolean,
        afterStatementExecution: suspend (Statement, Duration) -> Unit,
        afterFileMigration: suspend (Migration, Duration) -> Unit
    ): Result<Migrator.Results> = Migrator.migrate(
        db = this,
        supplier = supplier,
        table = table,
        schema = null, // SQLite does not support schemas.
        createSchema = false, // SQLite does not support schemas.
        dialect = Dialect.SQLite,
        afterStatementExecution = afterStatementExecution,
        afterFileMigration = afterFileMigration
    )

    override suspend fun migrate(
        files: List<MigrationFile>,
        table: String,
        schema: String?,
        createSchema: Boolean,
        afterStatementExecution: suspend (Statement, Duration) -> Unit,
        afterFileMigration: suspend (Migration, Duration) -> Unit
    ): Result<Migrator.Results> = Migrator.migrate(
        db = this,
        files = files,
        table = table,
        schema = null, // SQLite does not support schemas.
        createSchema = false, // SQLite does not support schemas.
        dialect = Dialect.SQLite,
        afterStatementExecution = afterStatementExecution,
        afterFileMigration = afterFileMigration
    )

    /**
     * Closes the connection. A lease still held stays usable no more: its next statement fails. Callers waiting for
     * the connection fail with [SQLError.Code.PoolClosed] once it is released.
     */
    override suspend fun close(): Result<Unit> = runCatching {
        withContext(NonCancellable) {
            lifecycle.withLock {
                if (closed) return@withLock
                closed = true
                val connection = connection ?: return@withLock
                this@SQLite.connection = null
                connection.close()
            }
        }
    }

    override fun poolSize(): Int = if (connection != null && !closed) 1 else 0
    override fun poolIdleSize(): Int = if (connection != null && !closed && permit.availablePermits > 0) 1 else 0

    override suspend fun acquire(): Result<Connection> = runCatching {
        if (closed) poolClosed()
        takePermit()
        try {
            Lease(open())
        } catch (e: Throwable) {
            permit.release()
            throw e
        }
    }

    /** Takes the connection's permit, waiting at most [acquireTimeout] for it. */
    private suspend fun takePermit() {
        val timeout = acquireTimeout
        if (timeout == null) {
            permit.acquire()
        } else {
            // Whether the permit was taken is recorded in the block: withTimeoutOrNull returns null when the timeout
            // fires after acquire() returned, and a permit taken but reported as timed out would never be given back.
            var taken = false
            try {
                withTimeoutOrNull(timeout) {
                    permit.acquire()
                    taken = true
                }
            } catch (e: CancellationException) {
                if (taken) permit.release()
                throw e
            }
            if (!taken) SQLError(SQLError.Code.PoolTimedOut, "Timed out waiting for a connection").raise()
        }
        // Closed while waiting.
        if (closed) {
            permit.release()
            poolClosed()
        }
    }

    /** The connection, opened on first use (to completion also when the caller is cancelled meanwhile). */
    private suspend fun open(): WorkerConnection = lifecycle.withLock {
        if (closed) poolClosed()
        connection ?: withContext(NonCancellable) {
            val answer = SQLiteWorker.request(openRequest(target.path, target.mode, reset))!!
            WorkerConnection(jsInt(answer, "connection"))
        }.also { connection = it }
    }

    private fun poolClosed(): Nothing = SQLError(SQLError.Code.PoolClosed, "Connection pool is closed").raise()

    override suspend fun execute(sql: String): Result<Long> = executeWithResult(sql).map { it.rowsAffected }

    override suspend fun executeWithResult(sql: String): Result<ExecuteResult> =
        withConnection { executeWithResult(sql).getOrThrow() }

    override suspend fun fetchAll(sql: String): Result<ResultSet> =
        withConnection { fetchAll(sql).getOrThrow() }

    override suspend fun execute(statement: Statement): Result<Long> =
        executeWithResult(statement).map { it.rowsAffected }

    override suspend fun executeWithResult(statement: Statement): Result<ExecuteResult> =
        withConnection { executeWithResult(statement).getOrThrow() }

    override suspend fun fetchAll(statement: Statement): Result<ResultSet> =
        withConnection { fetchAll(statement).getOrThrow() }

    override fun fetch(sql: String, fetchSize: Int): Flow<ResultSet.Row> =
        flowWithConnection { fetch(sql, fetchSize) }

    override fun fetch(statement: Statement, fetchSize: Int): Flow<ResultSet.Row> =
        flowWithConnection { fetch(statement, fetchSize) }

    override suspend fun begin(): Result<Transaction> = runCatching {
        val connection = acquire().getOrThrow()
        try {
            val tx = connection.begin().getOrThrow()
            // Wrap the transaction to ensure the connection is released.
            PooledTransaction(tx, connection)
        } catch (e: Exception) {
            withContext(NonCancellable) { connection.close() }
            throw e.toSQLError()
        }
    }

    /**
     * One acquisition of the connection. Closing it gives the connection back (rolling back a transaction begun
     * through it and never ended); from then on it stays closed.
     */
    private inner class Lease(private val connection: WorkerConnection) : Connection {
        private val mutex = Mutex()
        override val encoders: ValueEncoderRegistry get() = this@SQLite.encoders
        override var status: Connection.Status = Connection.Status.Open
            private set
        override val transactionIsolationLevel: IsolationLevel? = null

        // The last transaction begun through this lease: a begin() nests in it (or in the one it is nested in) while
        // it is open.
        private var transaction: WasmTransaction? = null

        private fun openTransaction(): WasmTransaction? {
            var tx = transaction
            while (tx != null && tx.status != Transaction.Status.Open) tx = tx.parent
            return tx
        }

        // Runs to completion also when the caller is cancelled, so the connection always goes back.
        override suspend fun close(): Result<Unit> = runCatching {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (status == Connection.Status.Closed) return@withLock
                    status = Connection.Status.Closed
                    try {
                        // A transaction begun through this lease and never ended must not follow the connection to
                        // its next caller: its statements would run in it.
                        var outermost = openTransaction()
                        while (outermost?.parent?.status == Transaction.Status.Open) outermost = outermost.parent
                        outermost?.rollback()
                    } finally {
                        transaction = null
                        permit.release()
                    }
                }
            }
        }

        override suspend fun setTransactionIsolationLevel(level: IsolationLevel): Result<Unit> {
            // SQLite does not support setting the transaction isolation level.
            return Result.success(Unit)
        }

        override suspend fun execute(sql: String): Result<Long> = executeWithResult(sql).map { it.rowsAffected }

        override suspend fun executeWithResult(sql: String): Result<ExecuteResult> =
            mutex.withLockCatching(::assertIsOpen) { connection.executeForResult(sql) }

        override suspend fun fetchAll(sql: String): Result<ResultSet> =
            mutex.withLockCatching(::assertIsOpen) { connection.fetchAll(sql) }

        override suspend fun execute(statement: Statement): Result<Long> =
            executeWithResult(statement).map { it.rowsAffected }

        override suspend fun executeWithResult(statement: Statement): Result<ExecuteResult> {
            val query = statement.render(encoders).getOrElse { return Result.failure(it) }
            return mutex.withLockCatching(::assertIsOpen) { connection.executeForResult(query) }
        }

        override suspend fun fetchAll(statement: Statement): Result<ResultSet> {
            val query = statement.render(encoders).getOrElse { return Result.failure(it) }
            return mutex.withLockCatching(::assertIsOpen) { connection.fetchAll(query) }
        }

        // The connection is held (its mutex locked) for the whole collection.
        override fun fetch(sql: String, fetchSize: Int): Flow<ResultSet.Row> =
            mutex.flowWithLock(::assertIsOpen) { connection.fetch(sql, null, fetchSize) }

        override fun fetch(statement: Statement, fetchSize: Int): Flow<ResultSet.Row> =
            mutex.flowWithLock(::assertIsOpen) {
                connection.fetch(statement.renderNativeQuery(Dialect.SQLite, encoders), fetchSize)
            }

        // A begin() while a transaction is open nests in it, as a savepoint, as on the JVM and native drivers.
        override suspend fun begin(): Result<Transaction> = mutex.withLockCatching(::assertIsOpen) {
            // Begun to completion also when the caller is cancelled meanwhile: dropped, the transaction would stay
            // open on the connection, and be the one a later begin() nests in.
            withContext(NonCancellable) {
                val parent = openTransaction()
                if (parent == null) {
                    connection.execute("BEGIN")
                    WasmTransaction(connection, encoders)
                } else {
                    val savepoint = "sqlx4k_savepoint_${parent.depth}"
                    connection.execute("SAVEPOINT $savepoint")
                    WasmTransaction(connection, encoders, savepoint, parent).also { parent.child = it }
                }.also { transaction = it }
            }
        }.mapCatching { tx ->
            // A caller cancelled meanwhile never receives it: it is rolled back.
            if (!currentCoroutineContext().isActive) {
                tx.rollback()
                currentCoroutineContext().ensureActive()
            }
            tx
        }
    }

    /**
     * A transaction on the connection: `BEGIN` ... `COMMIT`/`ROLLBACK`, or, for one begun while another one is open
     * on the connection, a savepoint of it.
     */
    class WasmTransaction internal constructor(
        private val connection: WorkerConnection,
        override val encoders: ValueEncoderRegistry,
        // For a transaction nested in another one: its savepoint, and the transaction it is nested in.
        private val savepoint: String? = null,
        internal val parent: WasmTransaction? = null,
    ) : Transaction {
        private val mutex = Mutex()

        // The transaction nested in this one, if any.
        internal var child: WasmTransaction? = null
        internal val depth: Int get() = (parent?.depth ?: 0) + 1

        override var status: Transaction.Status = Transaction.Status.Open
            private set
        override var commited: Boolean = false
            private set
        override var rollbacked: Boolean = false
            private set

        // Runs to completion also when the caller is cancelled (e.g. from the finally block of a cancelled scope).
        override suspend fun commit(): Result<Unit> = runCatching {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (commited) return@withLock
                    assertIsOpen()
                    // Its work is part of this one's: ending this one first would leave it (its savepoint) dangling,
                    // and left open, this one held the connection: both are rolled back.
                    if (child?.status == Transaction.Status.Open) {
                        rollbackLocked()
                        SQLError(
                            SQLError.Code.Database,
                            "The transaction was rolled back: one nested in it was still open when it was committed."
                        ).raise()
                    }
                    status = Transaction.Status.Closed
                    if (savepoint != null) {
                        rethrowAsSQLError { connection.execute("RELEASE SAVEPOINT $savepoint") }
                    } else {
                        try {
                            rethrowAsSQLError { connection.execute("COMMIT") }
                        } catch (e: Throwable) {
                            // SQLite keeps the transaction open when the COMMIT fails (a deferred foreign key
                            // violated, ...): roll it back, as the other drivers do, or the next statements on the
                            // connection would run in it.
                            runCatching { connection.execute("ROLLBACK") }.onFailure(e::addSuppressed)
                            throw e
                        }
                    }
                    commited = true
                }
            }
        }

        override suspend fun rollback(): Result<Unit> = runCatching {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (rollbacked) return@withLock
                    assertIsOpen()
                    rollbackLocked()
                }
            }
        }

        /** Rolls the transaction back, the one nested in it first; its lock is held. */
        private suspend fun rollbackLocked() {
            child?.let { if (it.status == Transaction.Status.Open) it.rollback().getOrThrow() }
            status = Transaction.Status.Closed
            rethrowAsSQLError {
                if (savepoint != null) connection.execute("ROLLBACK TO SAVEPOINT $savepoint; RELEASE SAVEPOINT $savepoint")
                else connection.execute("ROLLBACK")
            }
            rollbacked = true
        }

        override suspend fun execute(sql: String): Result<Long> = executeWithResult(sql).map { it.rowsAffected }

        override suspend fun executeWithResult(sql: String): Result<ExecuteResult> =
            mutex.withLockCatching(::assertIsOpen) { connection.executeForResult(sql) }

        override suspend fun fetchAll(sql: String): Result<ResultSet> =
            mutex.withLockCatching(::assertIsOpen) { connection.fetchAll(sql) }

        override suspend fun execute(statement: Statement): Result<Long> =
            executeWithResult(statement).map { it.rowsAffected }

        override suspend fun executeWithResult(statement: Statement): Result<ExecuteResult> {
            val query = statement.render(encoders).getOrElse { return Result.failure(it) }
            return mutex.withLockCatching(::assertIsOpen) { connection.executeForResult(query) }
        }

        override suspend fun fetchAll(statement: Statement): Result<ResultSet> {
            val query = statement.render(encoders).getOrElse { return Result.failure(it) }
            return mutex.withLockCatching(::assertIsOpen) { connection.fetchAll(query) }
        }

        // The transaction is held (its mutex locked) for the whole collection.
        override fun fetch(sql: String, fetchSize: Int): Flow<ResultSet.Row> =
            mutex.flowWithLock(::assertIsOpen) { connection.fetch(sql, null, fetchSize) }

        override fun fetch(statement: Statement, fetchSize: Int): Flow<ResultSet.Row> =
            mutex.flowWithLock(::assertIsOpen) {
                connection.fetch(statement.renderNativeQuery(Dialect.SQLite, encoders), fetchSize)
            }
    }

    /** Where the URL points: an in-memory database ([path] `null`) or a file of the OPFS pool, opened with [mode]. */
    private class Target(val path: String?, val mode: String) {
        companion object {
            fun of(url: String, options: ConnectionPool.Options): Target {
                val parsed = SQLiteUrl.parse(url)
                parsed.params.keys.firstOrNull { it != SQLiteUrl.PARAM_MODE && it != SQLiteUrl.PARAM_CACHE }?.let {
                    SQLError(
                        SQLError.Code.Pool,
                        "Unsupported SQLite URL parameter `$it` in the browser (in '$url'). " +
                                "Only `mode` is honoured (`cache` is accepted and ignored)."
                    ).raise()
                }
                if (parsed.isInMemory) {
                    // As on the JVM and Android, where each pooled connection would get its own database: rejected
                    // here as well (although there is a single connection), so the same options work everywhere.
                    require(options.maxConnections <= 1) {
                        "SQLite in-memory databases cannot be used with connection pools larger than 1. " +
                                "Each connection creates a separate in-memory database instance. " +
                                "Please set ConnectionPool.Options(minConnections = 1, maxConnections = 1) for in-memory databases."
                    }
                    return Target(null, SQLiteUrl.MODE_MEMORY)
                }
                return Target(opfsPath(parsed.database), parsed.mode ?: SQLiteUrl.MODE_RWC)
            }
        }
    }
}

/**
 * The name of a database file in the OPFS pool, for the database of a URL or a name: `data.db`, `./data.db`,
 * `/data.db`, `file:data.db`, `sqlite://data.db` and `sqlite:///data.db` all name `/data.db`, as the pool has no
 * working directory.
 */
internal fun opfsPath(name: String): String {
    val database = SQLiteUrl.parse(name).database.removePrefix(SQLiteUrl.FILE_PREFIX)
    val path = "/" + database.removePrefix("./").trimStart('/')
    if (path == "/") SQLError(SQLError.Code.Pool, "No database file named in '$name'.").raise()
    return path
}
