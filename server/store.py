import re
import sqlite3
import time
import uuid
from contextlib import contextmanager

SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (
    key TEXT PRIMARY KEY,
    value INTEGER NOT NULL
);
INSERT OR IGNORE INTO meta(key, value) VALUES('sync_version', 0);
CREATE TABLE IF NOT EXISTS captures (
    id INTEGER PRIMARY KEY,
    request_id TEXT NOT NULL UNIQUE,
    text TEXT NOT NULL,
    received_at REAL NOT NULL,
    state TEXT NOT NULL CHECK(state IN ('queued','processing','done','failed')),
    error TEXT,
    attempts INTEGER NOT NULL DEFAULT 0,
    available_at REAL NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS items (
    id INTEGER PRIMARY KEY,
    capture_id INTEGER NOT NULL REFERENCES captures(id),
    kind TEXT NOT NULL CHECK(kind IN ('question','idea')),
    title TEXT NOT NULL,
    details TEXT NOT NULL,
    resolved INTEGER NOT NULL DEFAULT 0 CHECK(resolved IN (0,1)),
    updated_at REAL NOT NULL DEFAULT 0,
    revision INTEGER NOT NULL DEFAULT 0,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK(deleted IN (0,1))
);
CREATE TABLE IF NOT EXISTS item_mentions (
    item_id INTEGER NOT NULL REFERENCES items(id),
    capture_id INTEGER NOT NULL REFERENCES captures(id),
    title TEXT NOT NULL,
    details TEXT NOT NULL,
    PRIMARY KEY (item_id, capture_id)
);
CREATE INDEX IF NOT EXISTS mentions_capture ON item_mentions(capture_id);
CREATE INDEX IF NOT EXISTS items_kind_title ON items(kind,title);
CREATE INDEX IF NOT EXISTS items_capture ON items(capture_id);
CREATE INDEX IF NOT EXISTS captures_state ON captures(state,id);
CREATE TABLE IF NOT EXISTS sessions (
    token_hash TEXT PRIMARY KEY,
    channel TEXT NOT NULL,
    expires_at INTEGER NOT NULL
);
"""

ITEM_SELECT = """SELECT i.id,i.kind,i.title,i.details,i.resolved,c.received_at,
                        i.updated_at,i.revision,i.deleted,
                        1 + (SELECT count(*) FROM item_mentions m WHERE m.item_id=i.id) AS source_count
                 FROM items i JOIN captures c ON i.capture_id=c.id"""


class HistoryChanged(Exception):
    pass


def search_terms(text):
    words = set(re.findall(r"[a-z0-9]+", text.casefold()))
    for span in re.findall(r"[㐀-鿿]+", text):
        words.update(span[i:i + 2] for i in range(len(span) - 1))
    return words


class Store:
    def __init__(self, path):
        self.path = path
        with self.connection() as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript(SCHEMA)
            capture_columns = {row["name"] for row in db.execute("PRAGMA table_info(captures)")}
            if "attempts" not in capture_columns:
                db.execute("ALTER TABLE captures ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0")
            if "available_at" not in capture_columns:
                db.execute("ALTER TABLE captures ADD COLUMN available_at REAL NOT NULL DEFAULT 0")
            item_columns = {row["name"] for row in db.execute("PRAGMA table_info(items)")}
            if "updated_at" not in item_columns:
                db.execute("ALTER TABLE items ADD COLUMN updated_at REAL NOT NULL DEFAULT 0")
            if "revision" not in item_columns:
                db.execute("ALTER TABLE items ADD COLUMN revision INTEGER NOT NULL DEFAULT 0")
            if "deleted" not in item_columns:
                db.execute("ALTER TABLE items ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0")
            db.execute("CREATE INDEX IF NOT EXISTS items_revision ON items(revision)")
            db.execute("CREATE INDEX IF NOT EXISTS items_deleted ON items(deleted,id)")
            # Backfill legacy items created before sync_version existed.
            db.execute(
                """UPDATE items
                   SET updated_at=coalesce((SELECT c.received_at FROM captures c WHERE c.id=items.capture_id), 0)
                   WHERE updated_at=0"""
            )
            unversioned = [row["id"] for row in db.execute("SELECT id FROM items WHERE revision=0 ORDER BY id")]
            if unversioned:
                version = self._sync_version(db)
                for item_id in unversioned:
                    version += 1
                    db.execute("UPDATE items SET revision=? WHERE id=?", (version, item_id))
                db.execute("UPDATE meta SET value=? WHERE key='sync_version'", (version,))
            # One server process owns the database and its worker.
            db.execute(
                "UPDATE captures SET state='queued',attempts=max(attempts-1,0) WHERE state='processing'"
            )

    @contextmanager
    def connection(self):
        db = sqlite3.connect(self.path, timeout=5)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA foreign_keys=ON")
        try:
            with db:
                yield db
        finally:
            db.close()

    @staticmethod
    def _sync_version(db):
        row = db.execute("SELECT value FROM meta WHERE key='sync_version'").fetchone()
        return int(row["value"]) if row else 0

    @staticmethod
    def _bump_version(db):
        row = db.execute(
            "UPDATE meta SET value=value+1 WHERE key='sync_version' RETURNING value"
        ).fetchone()
        return int(row["value"])

    @staticmethod
    def _get_item(db, item_id):
        row = db.execute(f"{ITEM_SELECT} WHERE i.id=?", (item_id,)).fetchone()
        return dict(row) if row else None

    def capture(self, request_id, text):
        with self.connection() as db:
            db.execute(
                """INSERT INTO captures(request_id,text,received_at,state) VALUES(?,?,?,'queued')
                   ON CONFLICT(request_id) DO NOTHING""",
                (request_id, text, time.time()),
            )
            return dict(db.execute("SELECT * FROM captures WHERE request_id=?", (request_id,)).fetchone())

    def capture_status(self, capture_id):
        with self.connection() as db:
            row = db.execute(
                """SELECT c.id,c.state,c.error,
                          (SELECT count(*) FROM items i WHERE i.capture_id=c.id AND i.deleted=0) AS created_count,
                          (SELECT count(*) FROM item_mentions m
                           JOIN items i ON i.id=m.item_id
                           WHERE m.capture_id=c.id AND i.deleted=0) AS reused_count
                   FROM captures c WHERE c.id=?""", (capture_id,)
            ).fetchone()
            if row is None:
                return None
            result = dict(row)
            result["count"] = result["created_count"] + result["reused_count"]
            return result

    def outstanding(self):
        with self.connection() as db:
            db.execute("BEGIN")
            captures = [dict(row) for row in db.execute(
                """SELECT id,text,received_at,state,error FROM captures
                   WHERE state!='done' ORDER BY received_at DESC,id DESC"""
            )]
            revision = self._sync_version(db)
            return {"captures": captures, "revision": revision}

    def sync(self, since=0):
        with self.connection() as db:
            db.execute("BEGIN")
            version = self._sync_version(db)
            full = since <= 0 or since > version
            if full:
                items = [dict(row) for row in db.execute(
                    f"{ITEM_SELECT} WHERE i.deleted=0 ORDER BY c.received_at DESC,i.id ASC"
                )]
            else:
                items = [dict(row) for row in db.execute(
                    f"{ITEM_SELECT} WHERE i.revision>? ORDER BY i.revision ASC,i.id ASC",
                    (since,),
                )]
            captures = [dict(row) for row in db.execute(
                """SELECT id,text,received_at,state,error FROM captures
                   WHERE state!='done' ORDER BY received_at DESC,id DESC"""
            )]
            return {
                "sync_version": version,
                "full": full,
                "items": items,
                "pending_captures": captures,
            }

    def claim(self):
        with self.connection() as db:
            row = db.execute(
                """UPDATE captures SET state='processing',attempts=attempts+1,error=NULL
                   WHERE id=(SELECT id FROM captures WHERE state='queued' AND available_at<=?
                             ORDER BY id LIMIT 1)
                   RETURNING id,text,received_at,attempts""",
                (time.time(),),
            ).fetchone()
            return dict(row) if row else None

    def context(self, text):
        with self.connection() as db:
            db.execute("BEGIN")
            records = {row["id"]: dict(row, updates=[]) for row in db.execute(
                """SELECT i.id,i.kind,i.title,i.details,i.resolved,
                          max(i.capture_id,coalesce(
                              (SELECT max(m.capture_id) FROM item_mentions m WHERE m.item_id=i.id),0
                          )) AS latest
                   FROM items i WHERE i.deleted=0 ORDER BY latest DESC,i.id DESC"""
            )}
            for row in db.execute(
                """SELECT item_id,title,details FROM (
                       SELECT m.item_id,m.title,m.details,
                              row_number() OVER (PARTITION BY m.item_id ORDER BY max(m.capture_id) DESC) AS position
                       FROM item_mentions m JOIN items i ON i.id=m.item_id
                       WHERE i.deleted=0 AND (m.title!=i.title OR m.details!=i.details)
                       GROUP BY m.item_id,m.title,m.details
                   ) WHERE position<=3 ORDER BY position"""
            ):
                records[row["item_id"]]["updates"].append({"title": row["title"], "details": row["details"]})
        terms = search_terms(text)

        def relevance(row):
            titles = " ".join([row["title"], *(note["title"] for note in row["updates"])])
            details = " ".join([row["details"], *(note["details"] for note in row["updates"])])
            return 3 * len(search_terms(titles) & terms) + len(search_terms(details) & terms)

        ordered = list(records.values())
        ranked = [(relevance(row), row) for row in ordered]
        ranked.sort(key=lambda pair: pair[0], reverse=True)
        selected = {row["id"]: row for score, row in ranked[:12] if score > 0}
        for row in ordered[:4]:
            selected.setdefault(row["id"], row)
        return list(selected.values())

    def complete(self, capture_id, items, candidates=()):
        suggested = {row["id"]: row for row in candidates}
        now = time.time()
        with self.connection() as db:
            db.execute("BEGIN IMMEDIATE")
            state = db.execute("SELECT state FROM captures WHERE id=?", (capture_id,)).fetchone()
            if state is None or state["state"] != "processing":
                return
            for item in items:
                values = item["kind"], item["title"], item["details"]
                existing_id = item.get("existing_id")
                if existing_id is not None:
                    snapshot = suggested.get(existing_id)
                    current = db.execute(
                        "SELECT kind,title,details,resolved,deleted FROM items WHERE id=?",
                        (existing_id,),
                    ).fetchone()
                    if (snapshot is None or current is None or current["deleted"]
                            or item["kind"] != current["kind"]
                            or tuple(current)[:4] != tuple(snapshot[key] for key in ("kind", "title", "details", "resolved"))):
                        raise HistoryChanged
                else:
                    row = db.execute(
                        """SELECT id FROM items WHERE deleted=0 AND kind=? AND title=? AND details=?
                           ORDER BY id LIMIT 1""", values
                    ).fetchone()
                    if row is None:
                        rev = self._bump_version(db)
                        db.execute(
                            """INSERT INTO items(capture_id,kind,title,details,updated_at,revision,deleted)
                               VALUES(?,?,?,?,?,?,0)""",
                            (capture_id, *values, now, rev),
                        )
                        continue
                    existing_id = row["id"]
                # The founding raw note is already available through items.capture_id.
                # Repeated decisions for the same item inside this capture share one source.
                changed = db.execute(
                    """INSERT INTO item_mentions(item_id,capture_id,title,details)
                       SELECT id,?,?,? FROM items WHERE id=? AND deleted=0 AND capture_id!=?
                       ON CONFLICT(item_id,capture_id) DO NOTHING""",
                    (capture_id, item["title"], item["details"], existing_id, capture_id),
                ).rowcount
                if changed:
                    rev = self._bump_version(db)
                    db.execute(
                        "UPDATE items SET updated_at=?,revision=? WHERE id=?",
                        (now, rev, existing_id),
                    )
            db.execute("UPDATE captures SET state='done',error=NULL WHERE id=?", (capture_id,))

    def create_item(self, kind, title, details):
        now = time.time()
        raw_text = title if not details else f"{title}\n{details}"
        request_id = "manual-" + uuid.uuid4().hex
        with self.connection() as db:
            db.execute("BEGIN IMMEDIATE")
            cursor = db.execute(
                "INSERT INTO captures(request_id,text,received_at,state) VALUES(?,?,?,'done')",
                (request_id, raw_text, now),
            )
            capture_id = cursor.lastrowid
            rev = self._bump_version(db)
            item_cursor = db.execute(
                """INSERT INTO items(capture_id,kind,title,details,updated_at,revision,deleted)
                   VALUES(?,?,?,?,?,?,0)""",
                (capture_id, kind, title, details, now, rev),
            )
            return self._get_item(db, item_cursor.lastrowid), rev

    def sources(self, item_id, before=None):
        with self.connection() as db:
            if db.execute("SELECT 1 FROM items WHERE id=? AND deleted=0", (item_id,)).fetchone() is None:
                return None
            return [dict(row) for row in db.execute(
                """SELECT c.id,c.text,c.received_at,r.title,r.details
                   FROM captures c JOIN (
                       SELECT capture_id,title,details FROM items WHERE id=?
                       UNION ALL
                       SELECT capture_id,title,details FROM item_mentions WHERE item_id=?
                   ) r ON r.capture_id=c.id
                   WHERE (? IS NULL OR c.id<?)
                   ORDER BY c.id DESC LIMIT 21""", (item_id, item_id, before, before)
            )]

    def fail(self, capture_id, error):
        with self.connection() as db:
            db.execute("UPDATE captures SET state='failed',error=? WHERE id=?", (error, capture_id))

    def schedule_retry(self, capture_id, delay, message="整理服务暂时繁忙，等待自动重试。"):
        with self.connection() as db:
            db.execute(
                "UPDATE captures SET state='queued',error=?,available_at=? WHERE id=?",
                (message, time.time() + delay, capture_id),
            )

    def retry(self, capture_id):
        with self.connection() as db:
            return db.execute(
                """UPDATE captures SET state='queued',error=NULL,attempts=0,available_at=0
                   WHERE id=? AND state='failed'""",
                (capture_id,),
            ).rowcount > 0

    def probe(self):
        with self.connection() as db:
            db.execute("SELECT id FROM captures LIMIT 1").fetchone()

    def items(self, filters, before=None):
        where, values = ["i.deleted=0"], []
        for key, clause in (
            ("kind", "i.kind=?"), ("resolved", "i.resolved=?"),
            ("start", "c.received_at>=?"), ("end", "c.received_at<?"),
        ):
            if key in filters:
                where.append(clause)
                values.append(filters[key])
        if "q" in filters:
            where.append("instr(lower(i.title || char(10) || i.details),lower(?))>0")
            values.append(filters["q"])
        if before is not None:
            where.append("(c.received_at,-i.id)<(?,-?)")
            values.extend(before)
        conditions = "WHERE " + " AND ".join(where)
        with self.connection() as db:
            return [dict(row) for row in db.execute(
                f"""{ITEM_SELECT} {conditions}
                    ORDER BY c.received_at DESC,i.id ASC LIMIT 51""", values
            )]

    def update(self, item_id, edits):
        now = time.time()
        with self.connection() as db:
            db.execute("BEGIN IMMEDIATE")
            if db.execute("SELECT 1 FROM items WHERE id=? AND deleted=0", (item_id,)).fetchone() is None:
                return None, None
            rev = self._bump_version(db)
            columns = dict(edits)
            columns["updated_at"] = now
            columns["revision"] = rev
            assignments = ",".join(f"{column}=?" for column in columns)
            db.execute(f"UPDATE items SET {assignments} WHERE id=?", (*columns.values(), item_id))
            return self._get_item(db, item_id), rev

    def delete(self, item_id):
        now = time.time()
        with self.connection() as db:
            db.execute("BEGIN IMMEDIATE")
            if db.execute("SELECT 1 FROM items WHERE id=? AND deleted=0", (item_id,)).fetchone() is None:
                return None
            rev = self._bump_version(db)
            db.execute(
                "UPDATE items SET deleted=1,updated_at=?,revision=? WHERE id=?",
                (now, rev, item_id),
            )
            return rev

    def save_session(self, token_hash, channel, expires_at):
        with self.connection() as db:
            db.execute("DELETE FROM sessions WHERE expires_at<=?", (int(time.time()),))
            db.execute("INSERT INTO sessions VALUES(?,?,?)", (token_hash, channel, expires_at))

    def has_session(self, token_hash, channel):
        with self.connection() as db:
            return db.execute(
                "SELECT 1 FROM sessions WHERE token_hash=? AND channel=? AND expires_at>?",
                (token_hash, channel, int(time.time())),
            ).fetchone() is not None

    def revoke_session(self, token_hash):
        with self.connection() as db:
            db.execute("DELETE FROM sessions WHERE token_hash=?", (token_hash,))
