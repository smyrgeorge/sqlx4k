package io.github.smyrgeorge.sqlx4k.sqlite

import io.github.smyrgeorge.sqlx4k.ConnectionPool
import io.github.smyrgeorge.sqlx4k.ValueEncoderRegistry
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestResult

internal actual val testPlatform: TestPlatform = TestPlatform.Jvm

internal actual val isWindows: Boolean = System.getProperty("os.name").startsWith("Windows")

actual abstract class SQLiteTestBase actual constructor()

internal actual val testDirectory: String = File("build/tmp/sqlite-tests-jvm").absoluteFile.apply { mkdirs() }.path

internal actual fun openSQLite(url: String, options: ConnectionPool.Options, encoders: ValueEncoderRegistry): ISQLite =
    sqlite(url = url, options = options, encoders = encoders)

internal actual fun runSQLiteTest(block: suspend CoroutineScope.() -> Unit): TestResult = runBlocking { block() }

internal actual fun closeAfterTest(db: ISQLite): Unit = runBlocking { db.close().getOrThrow() }

internal actual suspend fun testFileExists(path: String): Boolean = fileSystemExists(path)

internal actual suspend fun deleteTestFile(path: String): Unit = fileSystemDelete(path)

internal actual fun openEmptySQLite(path: String, options: ConnectionPool.Options, encoders: ValueEncoderRegistry): ISQLite {
    deleteDatabaseFiles(path)
    return openSQLite("sqlite://$path", options, encoders)
}
