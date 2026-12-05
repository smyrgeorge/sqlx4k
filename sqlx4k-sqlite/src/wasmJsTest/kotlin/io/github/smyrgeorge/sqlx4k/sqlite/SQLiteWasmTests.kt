@file:Suppress("SqlNoDataSourceInspection", "SqlDialectInspection")

package io.github.smyrgeorge.sqlx4k.sqlite

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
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

/** What only the browser target has: database files imported, exported, listed and deleted. */
class SQLiteWasmTests {

    private val options = ConnectionPool.Options.builder().maxConnections(1).build()

    private fun freshName(prefix: String): String = "$testDirectory/$prefix-${Random.nextLong(0, Long.MAX_VALUE)}.db"

    /** A database file holding a table `pack` of [rows] rows, exported as bytes (and deleted). */
    private suspend fun packBytes(rows: Int): ByteArray {
        val name = freshName("pack-source")
        val db = openSQLite("sqlite://$name", options)
        db.execute("create table pack(id integer primary key, word text not null);").getOrThrow()
        db.execute(
            "insert into pack(word) with recursive n(i) as (select 1 union all select i + 1 from n where i < $rows) " +
                    "select 'word-' || i from n;"
        ).getOrThrow()
        db.close().getOrThrow()
        return exportSQLite(name).getOrThrow().also { deleteSQLite(name).getOrThrow() }
    }

    private suspend fun ISQLite.count(table: String): Long =
        fetchAll("select count(*) from $table;").getOrThrow().first().get(0).asLong()

    @Test
    fun `an imported database opens read-only`() = runSQLiteTest {
        val bytes = packBytes(rows = 1_000)
        val name = freshName("pack")
        importSQLite("sqlite://$name", bytes).getOrThrow()
        assertThat(listSQLite().getOrThrow()).contains(name)

        val db = openSQLite("sqlite://$name?mode=ro", options)
        try {
            assertThat(db.count("pack")).isEqualTo(1_000L)
            val write = db.execute("insert into pack(word) values ('nope');")
            assertThat(write).isFailure()
            // SQLITE_READONLY
            assertThat((write.exceptionOrNull() as SQLError).nativeCode).isEqualTo(8)
        } finally {
            db.close().getOrThrow()
        }
        assertThat(deleteSQLite(name).getOrThrow()).isTrue()
        assertThat(listSQLite().getOrThrow()).doesNotContain(name)
        assertThat(deleteSQLite(name).getOrThrow()).isFalse()
    }

    @Test
    fun `an exported database round-trips byte for byte`() = runSQLiteTest {
        val bytes = packBytes(rows = 10)
        val name = freshName("roundtrip")
        importSQLite(name, bytes).getOrThrow()
        try {
            assertThat(exportSQLite(name).getOrThrow().contentEquals(bytes)).isTrue()
        } finally {
            deleteSQLite(name).getOrThrow()
        }
    }

    @Test
    fun `importing bytes that are not a database fails`() = runSQLiteTest {
        val name = freshName("garbage")
        assertThat(importSQLite(name, "not a database".encodeToByteArray())).isFailure()
        assertThat(listSQLite().getOrThrow()).doesNotContain(name)
    }

    @Test
    fun `an open database can be neither replaced nor deleted`() = runSQLiteTest {
        val bytes = packBytes(rows = 1)
        val name = freshName("open")
        val db = openSQLite("sqlite://$name", options)
        try {
            db.execute("create table t(x integer);").getOrThrow()
            assertThat(importSQLite(name, bytes)).isFailure()
            assertThat(deleteSQLite(name)).isFailure()
            assertThat(db.count("t")).isEqualTo(0L)
        } finally {
            db.close().getOrThrow()
            deleteSQLite(name).getOrThrow()
        }
    }

    @Test
    fun `exporting a missing database fails`() = runSQLiteTest {
        val result = exportSQLite(freshName("missing"))
        assertThat(result).isFailure()
        // SQLITE_CANTOPEN
        assertThat((result.exceptionOrNull() as SQLError).nativeCode).isEqualTo(14)
    }

    @Test
    fun `a database outlives its connection`() = runSQLiteTest {
        val name = freshName("persisted")
        val first = openSQLite("sqlite://$name", options)
        first.execute("create table t(x integer); insert into t values (1), (2);").getOrThrow()
        first.close().getOrThrow()

        val second = openSQLite("sqlite://$name?mode=rw", options)
        try {
            assertThat(second.count("t")).isEqualTo(2L)
        } finally {
            second.close().getOrThrow()
            deleteSQLite(name).getOrThrow()
        }
    }

    @Test
    fun `relative and absolute names name the same file`() = runSQLiteTest {
        val file = "names-${Random.nextLong(0, Long.MAX_VALUE)}.db"
        val db = openSQLite("sqlite:$file", options)
        db.execute("create table t(x integer);").getOrThrow()
        db.close().getOrThrow()
        try {
            assertThat(listSQLite().getOrThrow()).contains("/$file")
            assertThat(exportSQLite("sqlite:///$file").isSuccess).isTrue()
            assertThat(exportSQLite("./$file").isSuccess).isTrue()
        } finally {
            assertThat(deleteSQLite(file).getOrThrow()).isTrue()
        }
    }

    @Test
    fun `opening a missing database without mode=rwc fails with SQLITE_CANTOPEN`() = runSQLiteTest {
        val name = freshName("missing")
        val db = openSQLite("sqlite://$name?mode=rw", options)
        val result = db.execute("create table t(x integer);")
        assertThat(result).isFailure()
        assertThat((result.exceptionOrNull() as SQLError).nativeCode).isEqualTo(14)
        assertThat(listSQLite().getOrThrow()).doesNotContain(name)
    }

    @Test
    fun `parameters the browser cannot honour are rejected`() {
        for (query in listOf("immutable=1", "vfs=unix")) {
            val e = assertFailsWith<SQLError> { openSQLite("sqlite://${freshName("param")}?$query", options) }
            assertThat(e.code).isEqualTo(SQLError.Code.Pool)
        }
    }

    @Test
    fun `64-bit integers keep every digit`() = runSQLiteTest {
        val db = openSQLite("sqlite::memory:", options)
        val row = db.fetchAll("select ${Long.MAX_VALUE}, ${Long.MIN_VALUE}, 9007199254740993;").getOrThrow().first()
        assertThat(row.get(0).asLong()).isEqualTo(Long.MAX_VALUE)
        assertThat(row.get(1).asLong()).isEqualTo(Long.MIN_VALUE)
        assertThat(row.get(2).asLong()).isEqualTo(9007199254740993L)
    }
}
