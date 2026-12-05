@file:Suppress("SqlNoDataSourceInspection", "SqlDialectInspection")

package io.github.smyrgeorge.sqlx4k.sqlite

import assertk.assertAll
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFailure
import assertk.assertions.isSuccess
import io.github.smyrgeorge.sqlx4k.SQLError
import io.github.smyrgeorge.sqlx4k.impl.extensions.asLong
import io.github.smyrgeorge.sqlx4k.impl.migrate.MigrationFile
import io.github.smyrgeorge.sqlx4k.impl.migrate.Migrator
import kotlin.math.absoluteValue
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

class SQLiteMigratorTests : SQLiteTestBase() {

    private val db = testSQLite("SQLiteMigratorTests")

    @AfterTest
    fun tearDown() = closeAfterTest(db)

    private val fs = SystemFileSystem

    // The browser has no file system to read migrations from: there they are given in code, as the files written
    // here (see migrate).
    private val hasFileSystem = testPlatform != TestPlatform.Wasm
    private val written = mutableMapOf<String, MutableList<MigrationFile>>()

    private fun newTempDir(prefix: String): Path {
        val dir = Path(("./build/tmp/migrator-tests/$prefix-${Random.nextLong().absoluteValue}"))
        if (hasFileSystem) fs.createDirectories(dir, mustCreate = false)
        return dir
    }

    private fun write(dir: Path, name: String, content: String) {
        written.getOrPut(dir.toString()) { mutableListOf() } += MigrationFile(name, content)
        if (!hasFileSystem) return
        val p = Path("$dir/$name")
        val buffer = Buffer().also { it.write(content.encodeToByteArray()) }
        val sink = fs.sink(p)
        sink.write(buffer, buffer.size)
        sink.flush()
        sink.close()
        buffer.close()
    }

    /** Applies the migrations of [dir]: read from the directory, or in the browser given as the files written. */
    private suspend fun migrate(dir: Path, table: String): Result<Migrator.Results> =
        if (hasFileSystem) db.migrate(path = dir.toString(), table = table)
        else db.migrate(files = written[dir.toString()].orEmpty(), table = table)

    private suspend fun listApplied(table: String): List<Long> = run {
        val rows = db.fetchAll("SELECT version FROM $table ORDER BY version;").getOrThrow()
        rows.map { it.get(0).asLong() }
    }

    private suspend fun countUsers(table: String): Long = run {
        db.fetchAll("SELECT count(*) FROM $table;").getOrThrow().first().get(0).asLong()
    }

    @Test
    fun `migrate happy path and idempotent`() = runSQLiteTest {
        // A table of its own: the JVM and native suites run in parallel against the same database.
        val users = "t_users_${Random.nextInt(1_000_000)}"
        val table = "_sqlx4k_migr_sqlite_${Random.nextInt(100000)}"
        // Pre-clean
        runCatching { db.execute("DROP TABLE IF EXISTS $users;").getOrThrow() }
        runCatching { db.execute("DROP TABLE IF EXISTS $table;").getOrThrow() }
        try {
            val dir = newTempDir("sqlite-happy")
            write(
                dir, "1_create_table.sql", """
            CREATE TABLE IF NOT EXISTS $users (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL
            );
        """.trimIndent()
            )
            write(
                dir, "2_insert.sql", """
            INSERT INTO $users(name) VALUES ('alice');
            INSERT INTO $users(name) VALUES ('bob');
        """.trimIndent()
            )

            assertThat(migrate(dir, table)).isSuccess()
            assertAll {
                assertThat(listApplied(table)).containsExactly(1L, 2L)
                assertThat(countUsers(users)).isEqualTo(2L)
            }

            // Re-run should be idempotent
            assertThat(migrate(dir, table)).isSuccess()
            assertAll {
                assertThat(listApplied(table)).containsExactly(1L, 2L)
                assertThat(countUsers(users)).isEqualTo(2L)
            }
        } finally {
            runCatching { db.execute("DROP TABLE IF EXISTS $users;").getOrThrow() }
            runCatching { db.execute("DROP TABLE IF EXISTS $table;").getOrThrow() }
        }
    }

    @Test
    fun `duplicate version files should fail`() = runSQLiteTest {
        val dir = newTempDir("sqlite-dup")
        write(dir, "1_a.sql", "select 1;")
        write(dir, "1_b.sql", "select 1;")
        val table = "_sqlx4k_migr_sqlite_${Random.nextInt(100000)}"
        val res = migrate(dir, table)
        runCatching { db.execute("DROP TABLE IF EXISTS $table;").getOrThrow() }
        assertThat(res).isFailure()
        val ex = res.exceptionOrNull() as SQLError
        assertThat(ex.code).isEqualTo(SQLError.Code.Migrate)
    }

    @Test
    fun `non-monotonic versions should fail`() = runSQLiteTest {
        val dir = newTempDir("sqlite-gap")
        write(dir, "1_a.sql", "select 1;")
        write(dir, "3_c.sql", "select 1;")
        val table = "_sqlx4k_migr_sqlite_${Random.nextInt(100000)}"
        val res = migrate(dir, table)
        runCatching { db.execute("DROP TABLE IF EXISTS $table;").getOrThrow() }
        assertThat(res).isFailure()
        val ex = res.exceptionOrNull() as SQLError
        assertThat(ex.code).isEqualTo(SQLError.Code.Migrate)
    }

    @Test
    fun `empty migration file should fail`() = runSQLiteTest {
        val dir = newTempDir("sqlite-empty")
        write(dir, "1_empty.sql", "\n   \n\t\n")
        val table = "_sqlx4k_migr_sqlite_${Random.nextInt(100000)}"
        val res = migrate(dir, table)
        runCatching { db.execute("DROP TABLE IF EXISTS $table;").getOrThrow() }
        assertThat(res).isFailure()
        val ex = res.exceptionOrNull() as SQLError
        assertThat(ex.code).isEqualTo(SQLError.Code.Migrate)
    }

    // A migration retired by leaving only a comment in its file (the versions may have no gap) is still applied on a
    // new database.
    @Test
    fun `migration file of only comments is applied`() = runSQLiteTest {
        val users = "t_users_${Random.nextInt(1_000_000)}"
        val dir = newTempDir("sqlite-comments")
        write(dir, "1_a.sql", "CREATE TABLE $users (id INTEGER PRIMARY KEY);")
        write(dir, "2_retired.sql", "-- Retired: the table it created is no longer used.\n/* nothing; to run */\n")
        write(dir, "3_c.sql", "INSERT INTO $users(id) VALUES (1);")
        val table = "_sqlx4k_migr_sqlite_${Random.nextInt(100000)}"
        try {
            assertThat(migrate(dir, table)).isSuccess()
            assertAll {
                assertThat(listApplied(table)).containsExactly(1L, 2L, 3L)
                assertThat(countUsers(users)).isEqualTo(1L)
            }
        } finally {
            runCatching { db.execute("DROP TABLE IF EXISTS $users;").getOrThrow() }
            runCatching { db.execute("DROP TABLE IF EXISTS $table;").getOrThrow() }
        }
    }

    @Test
    fun `checksum mismatch should fail on re-run`() = runSQLiteTest {
        // A table of its own: the JVM and native suites run in parallel against the same database.
        val users = "t_users_${Random.nextInt(1_000_000)}"
        val table = "_sqlx4k_migr_sqlite_${Random.nextInt(100000)}"
        // Pre-clean
        runCatching { db.execute("DROP TABLE IF EXISTS $users;").getOrThrow() }
        runCatching { db.execute("DROP TABLE IF EXISTS $table;").getOrThrow() }
        try {
            val dir = newTempDir("sqlite-chk")
            write(
                dir = dir,
                name = "1_create.sql",
                content = "create table if not exists $users (id integer primary key autoincrement, name text not null);"
            )
            migrate(dir, table).getOrThrow()

            write(
                dir = dir,
                name = "1_create.sql",
                content = "create table if not exists $users (id integer primary key autoincrement, name text not null); -- changed\n"
            )

            val res = migrate(dir, table)
            assertThat(res).isFailure()
            val ex = res.exceptionOrNull() as SQLError
            assertThat(ex.code).isEqualTo(SQLError.Code.Migrate)
        } finally {
            runCatching { db.execute("DROP TABLE IF EXISTS $users;").getOrThrow() }
            runCatching { db.execute("DROP TABLE IF EXISTS $table;").getOrThrow() }
        }
    }

    // A trigger's body holds several statements separated by `;`: the migration must keep it in one statement.
    @Test
    fun `migration with a trigger body`() = runSQLiteTest {
        val rnd = Random.nextInt(1_000_000)
        val table = "_sqlx4k_migr_sqlite_trg_$rnd"
        val dir = newTempDir("sqlite-trigger")
        write(
            dir, "1_trigger.sql", """
            CREATE TABLE t_items_$rnd (id INTEGER PRIMARY KEY, name TEXT NOT NULL);
            CREATE TABLE t_audit_$rnd (n INTEGER NOT NULL);
            INSERT INTO t_audit_$rnd (n) VALUES (0);
            CREATE TRIGGER t_count_$rnd AFTER INSERT ON t_items_$rnd
            BEGIN
                UPDATE t_audit_$rnd SET n = n + 1;
                UPDATE t_audit_$rnd SET n = n + CASE WHEN NEW.name = 'b' THEN 10 ELSE 0 END;
            END;
            -- a trailing comment;
        """.trimIndent()
        )

        assertThat(migrate(dir, table)).isSuccess()
        db.execute("INSERT INTO t_items_$rnd (name) VALUES ('a'), ('b');").getOrThrow()
        assertThat(db.fetchAll("SELECT n FROM t_audit_$rnd;").getOrThrow().first().get(0).asLong()).isEqualTo(12L)
    }
}
