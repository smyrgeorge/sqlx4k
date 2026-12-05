package io.github.smyrgeorge.sqlx4k.sqlite

/**
 * The source of the Web Worker that runs SQLite (see [SQLiteWorker]). It is started from a Blob, so an app ships no
 * file of its own for it: the worker loads the `@sqlite.org/sqlite-wasm` module and its `sqlite3.wasm` from the
 * URLs the first message gives it.
 *
 * The worker hosts every database of the page: each `open` returns the id of a connection, which later requests
 * name. Requests are answered one at a time, in the order they arrive, each by its `id`: `{id, result}` or
 * `{id, error: {code, message}}`, `code` being SQLite's extended result code when SQLite reported the failure.
 *
 * Statements go through SQLite's C API (prepare, bind, step) rather than the oo1 helpers, so that:
 * - every statement of a script runs, split by SQLite itself;
 * - a REAL is bound as a REAL even when its value is integral (oo1 binds `3.0` as an INTEGER);
 * - every value is read with its storage class, an INTEGER as the decimal text of its 64-bit value.
 *
 * Values sent to the worker: `null`, a BigInt (INTEGER), `{d: number}` (REAL), a string (TEXT), a Uint8Array (BLOB).
 * Values sent back: rows of `[type, value]` pairs flattened per row, `type` being SQLite's storage class
 * (1 INTEGER as a decimal string, 2 REAL as a number, 3 TEXT as a string, 4 BLOB as a Uint8Array, 5 NULL).
 *
 * Databases are files of an `opfs-sahpool` VFS (persisted in the Origin Private File System), installed on the
 * first use of a file, so that `:memory:` databases work also where OPFS is missing. The pool grows as needed.
 */
internal const val WORKER_SCRIPT: String = """
'use strict';

const SQLITE_ROW = 100;
const SQLITE_DONE = 101;
const SQLITE_CANTOPEN = 14;
const SQLITE_MISUSE = 21;

let config = null;
let sqlite3 = null;
let capi = null;
let wasm = null;
let poolPromise = null;

const connections = new Map();
let nextConnection = 1;
const cursors = new Map();
let nextCursor = 1;

class WorkerError extends Error {
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}

async function init() {
  if (sqlite3) return;
  const module = await import(config.moduleUrl);
  sqlite3 = await module.default({
    locateFile: (file) => (file === 'sqlite3.wasm' && config.wasmUrl) ? config.wasmUrl : file,
    print: () => {},
    printErr: (...args) => console.error(...args),
  });
  capi = sqlite3.capi;
  wasm = sqlite3.wasm;
}

function pool() {
  if (!poolPromise) {
    poolPromise = sqlite3.installOpfsSAHPoolVfs({ name: config.vfsName, directory: config.directory })
      .catch((e) => {
        poolPromise = null;
        throw new WorkerError(SQLITE_CANTOPEN,
          'Cannot open the SQLite database files of this origin (' + (e && e.message ? e.message : String(e)) +
          '). They can be used from one tab at a time, so another tab may hold them; or the browser does not ' +
          'offer the Origin Private File System (private browsing modes may disable it). ' +
          'In-memory databases (sqlite::memory:) still work.');
      });
  }
  return poolPromise;
}

// Keeps a free slot for every open file, plus one for each journal and the file about to be opened.
async function reserveCapacity(p, extra) {
  let openFiles = 0;
  for (const c of connections.values()) if (!c.memory) openFiles++;
  await p.reserveMinimumCapacity(p.getFileCount() + openFiles + extra + 2);
}

// The name the pool gives a file: it keeps the path of a file URL (a space is stored as %20, a query is dropped).
function poolName(path) {
  return new URL(path, 'file://localhost/').pathname;
}

function exists(p, path) {
  return p.getFileNames().includes(path);
}

function isOpen(path) {
  for (const c of connections.values()) if (c.path === path) return true;
  return false;
}

function connection(id) {
  const c = connections.get(id);
  if (!c) throw new WorkerError(SQLITE_MISUSE, 'The SQLite connection is closed.');
  return c;
}

function sqliteError(pDb, rc) {
  const message = pDb ? capi.sqlite3_errmsg(pDb) : capi.sqlite3_errstr(rc);
  return new WorkerError(rc, message);
}

// sqlite3_bind_null answers undefined rather than 0 (SQLITE_OK).
function check(pDb, rc) {
  if (rc !== 0 && rc !== undefined) throw sqliteError(pDb, rc);
}

// Matches SQL that holds no statement: whitespace, semicolons and comments only.
const NO_STATEMENT = /^(?:\s|;|--[^\n]*|\/\*(?:(?!\*\/)[\s\S])*(?:\*\/|(?![\s\S])))*(?![\s\S])/;

// Prepares the statements of the SQL one by one, with SQLite's own parser, and calls fn(pStmt, index, last) for each
// one: `last` tells whether no statement follows it. Each statement is prepared only once the previous one ran, as it
// may depend on it (a table it creates, ...). When fn returns true the statement is kept (not finalized) and
// returned: no other statement is prepared then.
function forEachStatement(pDb, sql, fn) {
  const [pSql, nSql] = wasm.allocCString(sql, true);
  const stack = wasm.pstack.pointer;
  try {
    const [ppStmt, pzTail] = wasm.pstack.allocPtr(2);
    let p = Number(pSql);
    const end = p + nSql;
    let index = 0;
    while (p < end) {
      check(pDb, capi.sqlite3_prepare_v2(pDb, p, end - p, ppStmt, pzTail));
      const pStmt = wasm.peekPtr(ppStmt);
      p = Number(wasm.peekPtr(pzTail));
      if (!pStmt) continue;
      const last = p >= end || NO_STATEMENT.test(wasm.cstrToJs(p));
      let keep = false;
      try {
        keep = fn(pStmt, index++, last) === true;
      } finally {
        if (!keep) capi.sqlite3_finalize(pStmt);
      }
      if (keep) return pStmt;
    }
    return null;
  } finally {
    wasm.pstack.restore(stack);
    wasm.dealloc(pSql);
  }
}

function bind(pDb, pStmt, params) {
  if (!params || params.length === 0) return;
  const count = capi.sqlite3_bind_parameter_count(pStmt);
  if (params.length !== count) {
    throw new WorkerError(SQLITE_MISUSE,
      'The statement has ' + count + ' parameter(s), but ' + params.length + ' value(s) were given.');
  }
  for (let i = 0; i < params.length; i++) {
    const v = params[i];
    const index = i + 1;
    let rc;
    if (v === null || v === undefined) {
      rc = capi.sqlite3_bind_null(pStmt, index);
    } else if (typeof v === 'bigint') {
      rc = capi.sqlite3_bind_int64(pStmt, index, v);
    } else if (typeof v === 'string') {
      const [p, n] = wasm.allocCString(v, true);
      rc = capi.sqlite3_bind_text(pStmt, index, p, n, capi.SQLITE_WASM_DEALLOC);
    } else if (v instanceof Uint8Array) {
      if (v.length === 0) {
        rc = capi.sqlite3_bind_zeroblob(pStmt, index, 0);
      } else {
        const p = wasm.alloc(v.length);
        wasm.heap8u().set(v, Number(p));
        rc = capi.sqlite3_bind_blob(pStmt, index, p, v.length, capi.SQLITE_WASM_DEALLOC);
      }
    } else if (typeof v === 'object' && typeof v.d === 'number') {
      rc = capi.sqlite3_bind_double(pStmt, index, v.d);
    } else {
      throw new WorkerError(SQLITE_MISUSE, 'Cannot bind a value of type ' + (typeof v) + '.');
    }
    check(pDb, rc);
  }
}

function columnNames(pStmt) {
  const n = capi.sqlite3_column_count(pStmt);
  const names = new Array(n);
  for (let i = 0; i < n; i++) names[i] = capi.sqlite3_column_name(pStmt, i);
  return names;
}

// The current row as [type, value] pairs, flattened.
function readRow(pStmt, n) {
  const row = new Array(n * 2);
  for (let i = 0; i < n; i++) {
    const type = capi.sqlite3_column_type(pStmt, i);
    let value = null;
    switch (type) {
      case 1: value = String(capi.sqlite3_column_int64(pStmt, i)); break;
      case 2: value = capi.sqlite3_column_double(pStmt, i); break;
      case 3: value = capi.sqlite3_column_text(pStmt, i); break;
      case 4: {
        const size = capi.sqlite3_column_bytes(pStmt, i);
        const p = Number(capi.sqlite3_column_blob(pStmt, i));
        value = size === 0 ? new Uint8Array(0) : wasm.heap8u().slice(p, p + size);
        break;
      }
      default: value = null;
    }
    row[2 * i] = type;
    row[2 * i + 1] = value;
  }
  return row;
}

// Steps the statement to completion (or for at most `limit` rows), adding its rows to `rows`.
function step(pDb, pStmt, rows, limit) {
  const n = capi.sqlite3_column_count(pStmt);
  let count = 0;
  while (limit === undefined || count < limit) {
    const rc = capi.sqlite3_step(pStmt);
    if (rc === SQLITE_ROW) {
      if (n > 0) rows.push(readRow(pStmt, n));
      count++;
    } else if (rc === SQLITE_DONE) {
      return true;
    } else {
      throw sqliteError(pDb, rc);
    }
  }
  return false;
}

// Runs every statement of the SQL, the parameters bound to the first one. Answers the rows of the statements that
// return rows (with the column names of the first of them), the rows they changed (as sqlite3_changes counts them,
// for the statements that changed any) and the last inserted rowid, before and after.
function run(c, sql, params) {
  const pDb = c.db.pointer;
  const rows = [];
  let columns = null;
  let changes = 0n;
  const before = String(capi.sqlite3_last_insert_rowid(pDb));
  forEachStatement(pDb, sql, (pStmt, index) => {
    if (index === 0) bind(pDb, pStmt, params);
    else if (params && params.length > 0) {
      throw new WorkerError(SQLITE_MISUSE, 'Parameters can only be bound to a single statement.');
    }
    if (columns === null && capi.sqlite3_column_count(pStmt) > 0) columns = columnNames(pStmt);
    const total = BigInt(capi.sqlite3_total_changes64(pDb));
    step(pDb, pStmt, rows);
    if (BigInt(capi.sqlite3_total_changes64(pDb)) !== total) changes += BigInt(capi.sqlite3_changes64(pDb));
  });
  return {
    columns: columns || [],
    rows,
    changes: String(changes),
    lastInsertRowidBefore: before,
    lastInsertRowid: String(capi.sqlite3_last_insert_rowid(pDb)),
  };
}

// Opens a cursor on the last statement of the SQL (the ones before it are run to completion), its rows read in
// pages by `next`.
function openCursor(c, sql, params) {
  const pDb = c.db.pointer;
  let columns = [];
  const pStmt = forEachStatement(pDb, sql, (pStmt, index, last) => {
    if (index === 0) bind(pDb, pStmt, params);
    if (!last) {
      step(pDb, pStmt, []);
      return false;
    }
    columns = columnNames(pStmt);
    return true;
  });
  if (!pStmt) return { cursor: 0, columns };
  const id = nextCursor++;
  cursors.set(id, { pStmt, connection: c.id, done: false });
  return { cursor: id, columns };
}

function closeCursor(id) {
  const cursor = cursors.get(id);
  if (!cursor) return;
  cursors.delete(id);
  capi.sqlite3_finalize(cursor.pStmt);
}

async function handle(m) {
  switch (m.op) {
    case 'init': {
      config = m.config;
      await init();
      return { version: capi.sqlite3_libversion() };
    }
    case 'open': {
      await init();
      let db;
      let path = null;
      if (m.memory) {
        db = new sqlite3.oo1.DB({ filename: ':memory:', flags: 'c' });
      } else {
        const p = await pool();
        path = poolName(m.path);
        if (isOpen(path) && m.reset) {
          throw new WorkerError(SQLITE_MISUSE, 'Cannot reset the database ' + m.path + ': it is open.');
        }
        if (m.reset) {
          for (const suffix of ['', '-journal', '-wal']) p.unlink(path + suffix);
        }
        if (!exists(p, path) && m.mode !== 'rwc') {
          throw new WorkerError(SQLITE_CANTOPEN, 'unable to open database file: ' + m.path + ' does not exist');
        }
        await reserveCapacity(p, 1);
        db = new p.OpfsSAHPoolDb({ filename: path, flags: m.mode === 'ro' ? 'r' : (m.mode === 'rw' ? 'w' : 'c') });
      }
      const pDb = db.pointer;
      capi.sqlite3_extended_result_codes(pDb, 1);
      // Enforce foreign keys, as the other targets do (SQLite leaves them off by default).
      check(pDb, capi.sqlite3_exec(pDb, 'PRAGMA foreign_keys = ON', 0, 0, 0));
      const id = nextConnection++;
      connections.set(id, { id, db, path, memory: !!m.memory });
      return { connection: id };
    }
    case 'close': {
      const c = connections.get(m.connection);
      if (!c) return {};
      for (const [id, cursor] of cursors) if (cursor.connection === c.id) closeCursor(id);
      connections.delete(c.id);
      c.db.close();
      return {};
    }
    case 'run':
      return run(connection(m.connection), m.sql, m.params);
    case 'cursor':
      return openCursor(connection(m.connection), m.sql, m.params);
    case 'next': {
      const cursor = cursors.get(m.cursor);
      if (!cursor) throw new WorkerError(SQLITE_MISUSE, 'The cursor is closed.');
      const c = connection(cursor.connection);
      const rows = [];
      let done;
      try {
        done = step(c.db.pointer, cursor.pStmt, rows, m.count);
      } catch (e) {
        closeCursor(m.cursor);
        throw e;
      }
      if (done) closeCursor(m.cursor);
      return { rows, done };
    }
    case 'closeCursor':
      closeCursor(m.cursor);
      return {};
    case 'import': {
      await init();
      const p = await pool();
      const path = poolName(m.path);
      if (isOpen(path)) throw new WorkerError(SQLITE_MISUSE, 'Cannot import ' + m.path + ': the database is open.');
      await reserveCapacity(p, 1);
      await p.importDb(path, m.bytes);
      return {};
    }
    case 'export': {
      await init();
      const p = await pool();
      const path = poolName(m.path);
      if (!exists(p, path)) {
        throw new WorkerError(SQLITE_CANTOPEN, 'Cannot export ' + m.path + ': the database does not exist.');
      }
      return { bytes: p.exportFile(path) };
    }
    case 'delete': {
      await init();
      const p = await pool();
      const path = poolName(m.path);
      if (isOpen(path)) throw new WorkerError(SQLITE_MISUSE, 'Cannot delete ' + m.path + ': the database is open.');
      const existed = exists(p, path);
      for (const suffix of ['', '-journal', '-wal']) p.unlink(path + suffix);
      return { deleted: existed };
    }
    case 'list': {
      await init();
      const p = await pool();
      const names = p.getFileNames().filter((n) => !n.endsWith('-journal') && !n.endsWith('-wal'));
      return { names: names.map((n) => decodeURIComponent(n)) };
    }
    default:
      throw new WorkerError(SQLITE_MISUSE, 'Unknown request: ' + m.op);
  }
}

let queue = Promise.resolve();
self.onmessage = (event) => {
  const m = event.data;
  queue = queue.then(() => handle(m)).then(
    (result) => self.postMessage({ id: m.id, result }),
    (e) => self.postMessage({
      id: m.id,
      error: {
        code: (e && typeof e.code === 'number') ? e.code
          : ((e && typeof e.resultCode === 'number') ? e.resultCode : null),
        message: (e && e.message) ? e.message : String(e),
      },
    }),
  );
};
"""
