package io.github.smyrgeorge.sqlx4k.impl.migrate.utils

import io.github.smyrgeorge.sqlx4k.impl.migrate.MigrationFile

/**
 * Not available in the browser: a web page has no resource directory to list. Give the migrations in code
 * instead, as a list of [MigrationFile]s (see `Migrator.Driver.migrate(files = ...)`).
 */
actual fun readSqlFilesFromResources(path: String): List<Pair<String, String>> =
    unsupported(path)

/**
 * Not available in the browser: a web page has no resource directory to list. Give the migrations in code
 * instead, as a list of [MigrationFile]s (see `Migrator.Driver.migrate(files = ...)`).
 */
actual fun readMigrationFilesFromResources(path: String): List<MigrationFile> =
    unsupported(path)

private fun unsupported(path: String): Nothing = throw UnsupportedOperationException(
    "Cannot read the SQL files of '$path' from resources in the browser: a web page has no resource directory. " +
            "Pass the migrations in code instead, as a list of MigrationFile."
)
