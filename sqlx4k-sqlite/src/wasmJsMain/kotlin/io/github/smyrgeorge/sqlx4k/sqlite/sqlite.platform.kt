package io.github.smyrgeorge.sqlx4k.sqlite

import io.github.smyrgeorge.sqlx4k.ConnectionPool
import io.github.smyrgeorge.sqlx4k.ValueEncoderRegistry

/**
 * Opens the SQLite database of [url] in the browser: see [SQLite] for the URL format and what differs from the other
 * targets (a single connection, OPFS storage, one tab at a time).
 */
actual fun sqlite(
    url: String,
    options: ConnectionPool.Options,
    encoders: ValueEncoderRegistry,
): ISQLite = SQLite(url, options, encoders)
