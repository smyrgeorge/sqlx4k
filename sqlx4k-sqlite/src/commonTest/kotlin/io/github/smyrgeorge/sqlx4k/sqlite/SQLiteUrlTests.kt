@file:Suppress("SqlNoDataSourceInspection", "SqlDialectInspection")

package io.github.smyrgeorge.sqlx4k.sqlite

import assertk.assertAll
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFailure
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import io.github.smyrgeorge.sqlx4k.ConnectionPool
import io.github.smyrgeorge.sqlx4k.SQLError
import io.github.smyrgeorge.sqlx4k.impl.extensions.asLong
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith

class SQLiteUrlTests : SQLiteTestBase() {

    private val dir: String = testDirectory

    private fun open(url: String, maxConnections: Int = 1): ISQLite =
        openSQLite(url, ConnectionPool.Options.builder().maxConnections(maxConnections).build())

    private fun freshName(prefix: String): String = "$prefix-${Random.nextLong(0, Long.MAX_VALUE)}.db"
    private suspend fun exists(name: String): Boolean = testFileExists("$dir/$name")
    private suspend fun cleanup(name: String, query: String? = null) {
        listOf("", "-wal", "-shm", "-journal").forEach { deleteTestFile("$dir/$name$it") }
        if (query != null) deleteTestFile("$dir/$name?$query")
    }

    /** `dir` is absolute, so this yields the `sqlite:///abs/path/name.db?...` form from the issue. */
    private fun url(name: String, query: String? = null): String =
        "sqlite://$dir/$name" + (query?.let { "?$it" } ?: "")

    private suspend fun ISQLite.count(): Long =
        fetchAll("select count(*) from t;").getOrThrow().first().get(0).asLong()

    private suspend fun ISQLite.journalMode(): String =
        fetchAll("PRAGMA journal_mode;").getOrThrow().first().get(0).asString().lowercase()

    private suspend fun ISQLite.createAndInsert() {
        execute("create table if not exists t(x integer);").getOrThrow()
        execute("insert into t values (1);").getOrThrow()
    }

    /** Opens `name` with `query`, runs [block], asserts the file was (or was not) created, cleans up. */
    private fun opened(name: String, query: String?, expectFile: Boolean, block: suspend ISQLite.() -> Unit) =
        runSQLiteTest { openedSuspending(name, query, expectFile, block) }

    private suspend fun openedSuspending(
        name: String,
        query: String?,
        expectFile: Boolean,
        block: suspend ISQLite.() -> Unit
    ) {
        val db = open(url(name, query))
        try {
            db.block()
            val fileExists = exists(name)
            val mangledExists = query != null && exists("$name?$query")
            assertAll {
                assertThat(fileExists, "file '$name' exists").isEqualTo(expectFile)
                assertThat(mangledExists, "mangled file exists").isFalse()
            }
        } finally {
            db.close()
            cleanup(name, query)
        }
    }

    /**
     * Opening `name` with `query` must fail and must not create the file. Depending on the platform the
     * failure surfaces either when the driver is constructed (native opens a connection up front) or on
     * the first statement (the JVM, Android and browser pools connect lazily), so both are accepted.
     */
    private fun openingFails(name: String, query: String) = runSQLiteTest {
        val result = runCatching {
            val db = open(url(name, query))
            try {
                db.execute("create table t(x integer);").getOrThrow()
            } finally {
                db.close()
            }
        }
        try {
            val fileExists = exists(name)
            val mangledExists = exists("$name?$query")
            assertAll {
                assertThat(result).isFailure()
                assertThat(fileExists).isFalse()
                assertThat(mangledExists).isFalse()
            }
        } finally {
            cleanup(name, query)
        }
    }

    /** A bad URL fails the same way everywhere: at construction, with an [SQLError] of code `Pool`. */
    private fun urlIsRejected(name: String, query: String) = runSQLiteTest {
        val e = runCatching { open(url(name, query)) }.exceptionOrNull()
        val fileExists = exists(name)
        val mangledExists = exists("$name?$query")
        assertAll {
            assertThat(e is SQLError && e.code == SQLError.Code.Pool, "expected SQLError(Pool) but was: $e").isTrue()
            assertThat(fileExists).isFalse()
            assertThat(mangledExists).isFalse()
        }
    }

    // ── mode ────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `mode=rwc with absolute path creates the file and not one named after the whole query`() =
        opened(freshName("rwc"), "mode=rwc", expectFile = true) {
            createAndInsert()
            assertThat(count()).isEqualTo(1L)
        }

    @Test
    fun `default mode creates the file`() =
        opened(freshName("default"), null, expectFile = true) {
            createAndInsert()
            assertThat(count()).isEqualTo(1L)
        }

    @Test
    fun `mode=ro opens an existing file read-only`() = runSQLiteTest {
        val name = freshName("ro")
        open(url(name, "mode=rwc")).also { it.createAndInsert() }.close()
        openedSuspending(name, "mode=ro", expectFile = true) {
            assertThat(count()).isEqualTo(1L)
            assertThat(execute("insert into t values (2);")).isFailure()
        }
    }

    @Test
    fun `mode=rw opens an existing file read-write`() = runSQLiteTest {
        val name = freshName("rw")
        open(url(name, "mode=rwc")).also { it.createAndInsert() }.close()
        openedSuspending(name, "mode=rw", expectFile = true) {
            execute("insert into t values (2);").getOrThrow()
            assertThat(count()).isEqualTo(2L)
        }
    }

    @Test
    fun `mode=ro does not create a missing file`() = openingFails(freshName("ro-missing"), "mode=ro")

    @Test
    fun `mode=rw does not create a missing file`() = openingFails(freshName("rw-missing"), "mode=rw")

    @Test
    fun `mode=memory does not touch the file system`() =
        opened(freshName("memory-mode"), "mode=memory", expectFile = false) {
            createAndInsert()
            assertThat(count()).isEqualTo(1L)
        }

    // ── in-memory ───────────────────────────────────────────────────────────────────────────────

    @Test
    fun `in-memory database works`() = runSQLiteTest {
        val db = open("sqlite::memory:")
        try {
            db.createAndInsert()
            assertThat(db.count()).isEqualTo(1L)
        } finally {
            db.close()
        }
    }

    @Test
    fun `in-memory database with shared cache works`() = runSQLiteTest {
        val db = open("sqlite::memory:?cache=shared")
        try {
            db.createAndInsert()
            assertThat(db.count()).isEqualTo(1L)
        } finally {
            db.close()
        }
    }

    /** JVM and Android: every connection would get its own database, so a larger pool is refused. */
    @Test
    fun `in-memory database with pool larger than one is rejected`() {
        if (testPlatform == TestPlatform.Native) return
        assertFailsWith<IllegalArgumentException> { open("sqlite::memory:", 2) }
    }

    /** Native: sqlx opens in-memory databases with a shared cache, so pooled connections see one database. */
    @Test
    fun `in-memory database with pool larger than one shares the database`() = runSQLiteTest {
        if (testPlatform != TestPlatform.Native) return@runSQLiteTest
        val db = open("sqlite::memory:", 2)
        try {
            val a = db.acquire().getOrThrow()
            val b = db.acquire().getOrThrow()
            try {
                a.execute("create table t(x integer);").getOrThrow()
                a.execute("insert into t values (1);").getOrThrow()
                assertThat(b.fetchAll("select count(*) from t;").getOrThrow().first().get(0).asLong()).isEqualTo(1L)
            } finally {
                a.close()
                b.close()
            }
        } finally {
            db.close()
        }
    }

    // ── other parameters ────────────────────────────────────────────────────────────────────────

    @Test
    fun `cache parameter on a file database is accepted`() =
        opened(freshName("cache"), "cache=private", expectFile = true) {
            createAndInsert()
            assertThat(count()).isEqualTo(1L)
        }

    /** JVM and native (Android and the browser reject `immutable`). */
    @Test
    fun `immutable opens an existing file read-only`() = runSQLiteTest {
        if (testPlatform == TestPlatform.Android || testPlatform == TestPlatform.Wasm) return@runSQLiteTest
        val name = freshName("immutable")
        open(url(name, "mode=rwc")).also { it.createAndInsert() }.close()
        openedSuspending(name, "immutable=1", expectFile = true) {
            assertThat(count()).isEqualTo(1L)
            assertThat(execute("insert into t values (2);")).isFailure()
        }
    }

    /**
     * JVM and native (Android and the browser reject `vfs`), with the `unix` VFS (the default VFS is `win32` on
     * Windows).
     */
    @Test
    fun `vfs parameter is honoured`() = runSQLiteTest {
        if (testPlatform == TestPlatform.Android || testPlatform == TestPlatform.Wasm || isWindows) {
            return@runSQLiteTest
        }
        openedSuspending(freshName("vfs"), "vfs=unix&mode=rwc", expectFile = true) {
            createAndInsert()
            assertThat(count()).isEqualTo(1L)
        }
    }

    /**
     * JVM and native (Android and the browser reject `vfs`): a VFS that does not exist proves the parameter reaches
     * SQLite.
     */
    @Test
    fun `unknown vfs is rejected`() = runSQLiteTest {
        if (testPlatform == TestPlatform.Android || testPlatform == TestPlatform.Wasm) return@runSQLiteTest
        val name = freshName("bad-vfs")
        val query = "vfs=sqlx4k-no-such-vfs"
        val result = runCatching {
            val db = open(url(name, query))
            try {
                db.execute("create table t(x integer);").getOrThrow()
            } finally {
                db.close()
            }
        }
        try {
            assertThat(result).isFailure()
            assertThat(exists(name)).isFalse()
        } finally {
            cleanup(name, query)
        }
    }

    // ── journal mode ────────────────────────────────────────────────────────────────────────────

    /** The browser's OPFS storage (the `opfs-sahpool` VFS) has no shared memory, so no WAL: a rollback journal. */
    @Test
    fun `writable file database uses WAL`() =
        opened(freshName("wal"), "mode=rwc", expectFile = true) {
            createAndInsert()
            assertThat(journalMode()).isEqualTo(if (testPlatform == TestPlatform.Wasm) "delete" else "wal")
        }

    /** The WAL switch must be skipped for `mode=ro`: it writes to the header, which read-only cannot. */
    @Test
    fun `mode=ro works on a database that is not in WAL mode`() = runSQLiteTest {
        val name = freshName("ro-rollback")
        open(url(name, "mode=rwc")).also {
            it.createAndInsert()
            assertThat(it.fetchAll("PRAGMA journal_mode=DELETE;").getOrThrow().first().get(0).asString().lowercase())
                .isEqualTo("delete")
        }.close()
        openedSuspending(name, "mode=ro", expectFile = true) {
            assertThat(journalMode()).isEqualTo("delete")
            assertThat(count()).isEqualTo(1L)
            assertThat(execute("insert into t values (2);")).isFailure()
        }
    }

    // ── paths ───────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `path with a space works`() =
        opened("with space-${Random.nextLong(0, Long.MAX_VALUE)}.db", "mode=rwc", expectFile = true) {
            createAndInsert()
            assertThat(count()).isEqualTo(1L)
        }

    /**
     * JVM and native (Android resolves relative names to the app's databases directory). In the browser, a relative
     * name is a file at the root of the OPFS pool.
     */
    @Test
    fun `relative path is resolved against the working directory`() = runSQLiteTest {
        if (testPlatform == TestPlatform.Android) return@runSQLiteTest
        val name = freshName("relative")
        val db = open("sqlite:$name?mode=rwc")
        try {
            db.createAndInsert()
            val count = db.count()
            val fileExists = testFileExists(name)
            val mangledExists = testFileExists("$name?mode=rwc")
            assertAll {
                assertThat(count).isEqualTo(1L)
                assertThat(fileExists).isTrue()
                assertThat(mangledExists).isFalse()
            }
        } finally {
            db.close()
            listOf("", "-wal", "-shm", "-journal", "?mode=rwc").forEach { deleteTestFile("$name$it") }
        }
    }

    // ── errors ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `invalid mode is rejected`() = urlIsRejected(freshName("bad-mode"), "mode=bogus")

    @Test
    fun `unknown parameter is rejected`() = urlIsRejected(freshName("bad-param"), "foo=bar")
}
