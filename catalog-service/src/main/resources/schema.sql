CREATE TABLE IF NOT EXISTS books (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  title TEXT NOT NULL,
  topic TEXT NOT NULL,
  quantity INTEGER NOT NULL DEFAULT 0,
  price REAL NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_books_topic ON books(topic);

CREATE TABLE IF NOT EXISTS catalog_versions (
  book_id INTEGER PRIMARY KEY,
  version INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS catalog_writes (
  operation_id TEXT PRIMARY KEY,
  book_id INTEGER NOT NULL,
  request_quantity INTEGER,
  request_price REAL,
  base_version INTEGER NOT NULL,
  version INTEGER NOT NULL,
  title TEXT NOT NULL,
  quantity INTEGER NOT NULL,
  price REAL NOT NULL,
  phase TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_catalog_writes_book_phase ON catalog_writes(book_id, phase);

CREATE TABLE IF NOT EXISTS catalog_applies (
  operation_id TEXT PRIMARY KEY,
  book_id INTEGER NOT NULL,
  base_version INTEGER NOT NULL,
  version INTEGER NOT NULL,
  price REAL NOT NULL,
  quantity INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS catalog_cache_session (
  singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
  epoch TEXT NOT NULL
);
