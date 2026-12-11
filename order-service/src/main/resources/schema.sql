CREATE TABLE IF NOT EXISTS orders (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  book_id INTEGER NOT NULL,
  title TEXT NOT NULL,
  purchased_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS order_operations (
  operation_id TEXT PRIMARY KEY NOT NULL,
  order_id TEXT UNIQUE NOT NULL,
  book_id INTEGER NOT NULL CHECK (book_id > 0),
  state TEXT NOT NULL,
  title TEXT,
  purchased_at TEXT,
  error_status INTEGER,
  error TEXT
);

CREATE INDEX IF NOT EXISTS order_operations_state ON order_operations(state);
