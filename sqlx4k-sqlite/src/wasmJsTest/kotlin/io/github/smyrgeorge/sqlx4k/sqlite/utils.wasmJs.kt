@file:OptIn(ExperimentalWasmJsInterop::class)

package io.github.smyrgeorge.sqlx4k.sqlite

import io.github.smyrgeorge.sqlx4k.ConnectionPool
import io.github.smyrgeorge.sqlx4k.ValueEncoderRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal actual val testPlatform: TestPlatform = TestPlatform.Wasm

internal actual val isWindows: Boolean = false

actual abstract class SQLiteTestBase actual constructor()

/** A directory of the OPFS pool (its file names are paths: any prefix makes a directory). */
internal actual val testDirectory: String = "/sqlx4k-tests"

// The databases opened since the last test completed: closed once the running test completes (see runSQLiteTest).
private val opened = mutableListOf<ISQLite>()

// The browser has a single connection: a test waiting for a second one, while it holds the first, would wait forever.
// It times out instead.
private fun ConnectionPool.Options.withTimeout(): ConnectionPool.Options =
    if (acquireTimeout != null) this else copy(acquireTimeout = 10.seconds)

internal actual fun openSQLite(url: String, options: ConnectionPool.Options, encoders: ValueEncoderRegistry): ISQLite =
    sqlite(url = url, options = options.withTimeout(), encoders = encoders).also { opened += it }

// The file is deleted by the worker, when the database is opened (on first use).
internal actual fun openEmptySQLite(path: String, options: ConnectionPool.Options, encoders: ValueEncoderRegistry): ISQLite =
    SQLite("sqlite://$path", options.withTimeout(), encoders, reset = true).also { opened += it }

// On the event loop (Dispatchers.Default) rather than runTest's virtual time: the tests wait for the worker, and for
// timeouts that must really elapse.
internal actual fun runSQLiteTest(block: suspend CoroutineScope.() -> Unit): TestResult = runTest(timeout = 5.minutes) {
    withContext(Dispatchers.Default) {
        try {
            block()
        } finally {
            withContext(NonCancellable) {
                val databases = opened.toList()
                opened.clear()
                databases.forEach { it.close() }
            }
        }
    }
}

// runSQLiteTest closes it: an @AfterTest function cannot wait in the browser.
internal actual fun closeAfterTest(db: ISQLite) {}

// The file names of the pool, unlike URLs, carry no query: `name?mode=rwc` is a name of its own.
private fun poolPath(path: String): String = "/" + path.removePrefix("./").trimStart('/')

internal actual suspend fun testFileExists(path: String): Boolean = poolPath(path) in listSQLite().getOrThrow()

internal actual suspend fun deleteTestFile(path: String) {
    SQLiteWorker.request(deleteRequest(poolPath(path)))
}
