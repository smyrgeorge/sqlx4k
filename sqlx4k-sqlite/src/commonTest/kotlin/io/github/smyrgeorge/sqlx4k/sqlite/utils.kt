package io.github.smyrgeorge.sqlx4k.sqlite

import io.github.smyrgeorge.sqlx4k.ConnectionPool
import io.github.smyrgeorge.sqlx4k.ResultSet
import io.github.smyrgeorge.sqlx4k.ValueEncoder
import io.github.smyrgeorge.sqlx4k.ValueEncoderRegistry
import io.github.smyrgeorge.sqlx4k.impl.extensions.asInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestResult
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/** The platform the tests run on, for the few behaviours that differ between the drivers. */
internal enum class TestPlatform { Jvm, Native, Android, Wasm }

/**
 * Runs the body of a database test. It blocks on the JVM, Android and native; in the browser, where nothing can
 * block, the test returns a Promise the test framework waits for, and the databases the test opened are closed once
 * it completes (see [closeAfterTest]).
 */
internal expect fun runSQLiteTest(block: suspend CoroutineScope.() -> Unit): TestResult

/**
 * Closes [db], from an `@AfterTest` function. In the browser, where an `@AfterTest` function cannot wait, the
 * databases a test opened are closed by [runSQLiteTest] instead, once the test completes.
 */
internal expect fun closeAfterTest(db: ISQLite)

/** Whether the database file [path] exists (in the browser: in the Origin Private File System). */
internal expect suspend fun testFileExists(path: String): Boolean

/** Deletes the database file [path] if it exists (in the browser: from the Origin Private File System). */
internal expect suspend fun deleteTestFile(path: String)

/** Opens the database file [path], emptied first: the file (and its journals) deleted. */
internal expect fun openEmptySQLite(path: String, options: ConnectionPool.Options, encoders: ValueEncoderRegistry): ISQLite

/** Deletes the database file [path] and its journals from the file system, where there is one. */
internal fun deleteDatabaseFiles(path: String) {
    listOf("", "-wal", "-shm", "-journal").forEach { SystemFileSystem.delete(Path("$path$it"), mustExist = false) }
}

internal fun fileSystemExists(path: String): Boolean = SystemFileSystem.exists(Path(path))

internal fun fileSystemDelete(path: String): Unit = SystemFileSystem.delete(Path(path), mustExist = false)

internal expect val testPlatform: TestPlatform

internal expect val isWindows: Boolean

/**
 * Whether a database has a single connection, whatever the pool options say (the browser: see the wasmJs `SQLite`).
 * Tests that read through another connection while they hold one cannot do so there.
 */
internal val singleConnection: Boolean get() = testPlatform == TestPlatform.Wasm

/**
 * Base class of the database tests. On Android it runs them under Robolectric, since the driver needs a
 * Context; JUnit's `@RunWith` is inherited, so the test classes need no annotation of their own.
 */
expect abstract class SQLiteTestBase()

/** An absolute directory the tests may create database files in. */
internal expect val testDirectory: String

/** Opens [url] with the platform's driver (Android needs a Context). */
internal expect fun openSQLite(
    url: String,
    options: ConnectionPool.Options,
    encoders: ValueEncoderRegistry = ValueEncoderRegistry(),
): ISQLite

/** Opens an empty database file named after the suite, or an in-memory database. */
internal fun testSQLite(
    name: String,
    options: ConnectionPool.Options = ConnectionPool.Options.builder().maxConnections(2).build(),
    encoders: ValueEncoderRegistry = ValueEncoderRegistry(),
    inMemory: Boolean = false,
): ISQLite {
    if (inMemory) return openSQLite("sqlite::memory:", options, encoders)
    return openEmptySQLite("$testDirectory/$name.db", options, encoders)
}

// ---- Custom types for testing encoder resolution ----

/** A simple custom type that encodes to its [amount] as an Int. */
data class Money(val amount: Int, val currency: String)

object MoneyEncoder : ValueEncoder<Money> {
    override fun encode(value: Money): Any = value.amount
    override fun decode(value: ResultSet.Row.Column): Money =
        Money(value.asInt(), "USD")
}

/** A simple custom type that encodes to its [name] as a String. */
data class Tag(val name: String)

object TagEncoder : ValueEncoder<Tag> {
    override fun encode(value: Tag): Any = value.name
    override fun decode(value: ResultSet.Row.Column): Tag =
        Tag(value.asString())
}

/** Enum for testing enum-as-parameter resolution. */
enum class TestStatus { ACTIVE, INACTIVE }
