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
CREATE TABLE IF NOT EXISTS agy_state (
    id INTEGER PRIMARY KEY CHECK(id=1),
    conversation TEXT,
    next_automatic REAL NOT NULL DEFAULT 0,
    blocked_until REAL NOT NULL DEFAULT 0
);
INSERT OR IGNORE INTO agy_state(id) VALUES(1);
CREATE TABLE IF NOT EXISTS agy_runs (
    id INTEGER PRIMARY KEY,
    started_at REAL NOT NULL,
    tokens INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS agy_runs_started ON agy_runs(started_at);
CREATE TABLE IF NOT EXISTS transcript_notes (
    id INTEGER PRIMARY KEY,
    capture_id INTEGER NOT NULL REFERENCES captures(id),
    time_range TEXT NOT NULL,
    title TEXT NOT NULL,
    summary TEXT NOT NULL,
    key_points TEXT NOT NULL,
    created_at REAL NOT NULL,
    updated_at REAL NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK(deleted IN (0,1))
);
CREATE INDEX IF NOT EXISTS transcript_notes_order ON transcript_notes(deleted, created_at DESC, id DESC);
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
            if "priority" not in capture_columns:
                db.execute("ALTER TABLE captures ADD COLUMN priority INTEGER NOT NULL DEFAULT 0")
            if "processing_since" not in capture_columns:
                db.execute("ALTER TABLE captures ADD COLUMN processing_since REAL NOT NULL DEFAULT 0")
            if "mode" not in capture_columns:
                db.execute("ALTER TABLE captures ADD COLUMN mode TEXT NOT NULL DEFAULT 'todo'")
            if "time_range" not in capture_columns:
                db.execute("ALTER TABLE captures ADD COLUMN time_range TEXT NOT NULL DEFAULT ''")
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
                "UPDATE captures SET state='queued',attempts=max(attempts-1,0),processing_since=0 WHERE state='processing'"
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

    def capture(self, request_id, text, mode="todo", time_range=""):
        with self.connection() as db:
            db.execute(
                """INSERT INTO captures(request_id,text,received_at,state,mode,time_range) VALUES(?,?,?,'queued',?,?)
                   ON CONFLICT(request_id) DO NOTHING""",
                (request_id, text, time.time(), mode, time_range),
            )
            return dict(db.execute("SELECT * FROM captures WHERE request_id=?", (request_id,)).fetchone())

    def capture_status(self, capture_id):
        with self.connection() as db:
            row = db.execute(
                """SELECT c.id,c.state,c.error,c.mode,
                          (SELECT count(*) FROM items i WHERE i.capture_id=c.id AND i.deleted=0) AS created_count,
                          (SELECT count(*) FROM item_mentions m
                           JOIN items i ON i.id=m.item_id
                           WHERE m.capture_id=c.id AND i.deleted=0) AS reused_count,
                          (SELECT count(*) FROM transcript_notes n WHERE n.capture_id=c.id AND n.deleted=0) AS note_count
                   FROM captures c WHERE c.id=?""", (capture_id,)
            ).fetchone()
            if row is None:
                return None
            result = dict(row)
            result["count"] = result["created_count"] + result["reused_count"] + result["note_count"]
            return result

    def outstanding(self):
        with self.connection() as db:
            db.execute("BEGIN")
            captures = [dict(row) for row in db.execute(
                """SELECT id,text,received_at,state,error FROM captures
                   WHERE mode='todo' AND state!='done' ORDER BY received_at DESC,id DESC"""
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
                   WHERE mode='todo' AND state!='done' ORDER BY received_at DESC,id DESC"""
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
                   RETURNING id,text,received_at,attempts,mode,time_range""",
                (time.time(),),
            ).fetchone()
            return dict(row) if row else None

    def prioritize(self, capture_id):
        with self.connection() as db:
            return db.execute(
                "UPDATE captures SET priority=1 WHERE id=? AND state='queued'", (capture_id,)
            ).rowcount > 0

    def claim_stale_queued(self, now, min_age):
        with self.connection() as db:
            row = db.execute(
                """UPDATE captures SET state='processing',attempts=attempts+1,error=NULL,processing_since=?
                   WHERE id=(SELECT id FROM captures
                             WHERE state='queued' AND available_at<=? AND received_at<=?
                             ORDER BY id LIMIT 1)
                   RETURNING id,text,received_at,attempts,mode,time_range""",
                (now, now, now - min_age),
            ).fetchone()
            return dict(row) if row else None

    def claim_by_id(self, capture_id, now=None):
        now = time.time() if now is None else now
        with self.connection() as db:
            row = db.execute(
                """UPDATE captures SET state='processing',attempts=attempts+1,error=NULL,processing_since=?
                   WHERE id=? AND state IN ('queued','processing')
                   RETURNING id,text,received_at,attempts,mode,time_range""",
                (now, capture_id),
            ).fetchone()
            return dict(row) if row else None

    def recover_stale_processing(self, now=None, stale_after=300):
        now = time.time() if now is None else now
        cutoff = now - stale_after
        with self.connection() as db:
            return db.execute(
                """UPDATE captures
                   SET state='queued',attempts=max(attempts-1,0),processing_since=0
                   WHERE state='processing' AND processing_since>0 AND processing_since<=?""",
                (cutoff,),
            ).rowcount

    def claim_batch(self, now, day_start, interval, max_calls, max_tokens, stale_after=300):
        with self.connection() as db:
            db.execute("BEGIN IMMEDIATE")
            if stale_after > 0:
                db.execute(
                    """UPDATE captures
                       SET state='queued',attempts=max(attempts-1,0),processing_since=0
                       WHERE state='processing' AND processing_since>0 AND processing_since<=?""",
                    (now - stale_after,),
                )
            state = db.execute("SELECT * FROM agy_state WHERE id=1").fetchone()
            if now < state["blocked_until"]:
                return None
            calls, tokens = db.execute(
                "SELECT count(*),coalesce(sum(tokens),0) FROM agy_runs WHERE started_at>=?",
                (day_start,),
            ).fetchone()
            if calls >= max_calls or tokens >= max_tokens:
                return None
            rows = [dict(row) for row in db.execute(
                """SELECT id,text,received_at,priority,mode,time_range FROM captures
                   WHERE state='queued' AND available_at<=?
                   ORDER BY priority DESC,id LIMIT 8""", (now,)
            )]
            automatic = now >= state["next_automatic"]
            if not rows or not (automatic or rows[0]["priority"]):
                return None
            target_mode = rows[0]["mode"]
            if target_mode == "note":
                claims = [rows[0]]
            else:
                # Bound the input, even if all eight records are at the capture length limit.
                claims, length = [], 0
                for row in rows:
                    if row["mode"] != target_mode:
                        continue
                    length += len(row["text"])
                    if length > 10000 and claims:
                        break
                    claims.append(row)
                claims.sort(key=lambda row: row["id"])
            db.executemany(
                "UPDATE captures SET state='processing',attempts=attempts+1,error=NULL,processing_since=? WHERE id=?",
                [(now, row["id"]) for row in claims],
            )
            if automatic:
                db.execute("UPDATE agy_state SET next_automatic=? WHERE id=1", (now + interval,))
            run = db.execute("INSERT INTO agy_runs(started_at) VALUES(?)", (now,)).lastrowid
            return claims, state["conversation"], run

    def record_agy_usage(self, run, tokens, conversation=None):
        with self.connection() as db:
            db.execute("UPDATE agy_runs SET tokens=? WHERE id=?", (tokens, run))
            if conversation:
                db.execute("UPDATE agy_state SET conversation=? WHERE id=1", (conversation,))

    def defer_batch(self, claims, until, message):
        with self.connection() as db:
            db.execute("UPDATE agy_state SET blocked_until=max(blocked_until,?) WHERE id=1", (until,))
            db.executemany(
                """UPDATE captures SET state='queued',available_at=?,priority=0,processing_since=0,error=?
                   WHERE id=? AND state='processing'""",
                [(until, message, row["id"] if isinstance(row, dict) else row) for row in claims],
            )

    def context(self, text, related_limit=12, recent_limit=4):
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
        selected = {row["id"]: row for score, row in ranked[:related_limit] if score > 0}
        for row in ordered[:recent_limit]:
            selected.setdefault(row["id"], row)
        return list(selected.values())

    def complete(self, capture_id, items, candidates=()):
        self.complete_batch([(capture_id, items)], candidates)

    def complete_batch(self, results, candidates=()):
        suggested = {row["id"]: row for row in candidates}
        now = time.time()
        batch_items = {}
        with self.connection() as db:
            db.execute("BEGIN IMMEDIATE")
            for capture_id, items in results:
                self._complete_capture(db, capture_id, items, suggested, batch_items, now)

    def _complete_capture(self, db, capture_id, items, suggested, batch_items, now):
        state = db.execute("SELECT state FROM captures WHERE id=?", (capture_id,)).fetchone()
        if state is None or state["state"] != "processing":
            return
        for index, item in enumerate(items):
            values = item["kind"], item["title"], item["details"]
            existing_id = item.get("existing_id")
            batch_ref = item.get("batch_ref")
            if batch_ref:
                existing_id = batch_items[batch_ref]
            elif existing_id is not None:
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
                    batch_items[f"{capture_id}:{index}"] = db.execute(
                        """INSERT INTO items(capture_id,kind,title,details,updated_at,revision,deleted)
                           VALUES(?,?,?,?,?,?,0)""",
                        (capture_id, *values, now, rev),
                    ).lastrowid
                    continue
                existing_id = row["id"]
            batch_items[f"{capture_id}:{index}"] = existing_id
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
        db.execute("UPDATE captures SET state='done',error=NULL,priority=0,processing_since=0 WHERE id=?", (capture_id,))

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
            db.execute("UPDATE captures SET state='failed',error=?,processing_since=0 WHERE id=?", (error, capture_id))

    def schedule_retry(self, capture_id, delay, message="整理服务暂时繁忙，等待自动重试。"):
        with self.connection() as db:
            db.execute(
                "UPDATE captures SET state='queued',error=?,available_at=? WHERE id=?",
                (message, time.time() + delay, capture_id),
            )

    def retry(self, capture_id, *, priority=False):
        with self.connection() as db:
            return db.execute(
                """UPDATE captures SET state='queued',error=NULL,attempts=0,available_at=0,priority=?
                   WHERE id=? AND state='failed'""",
                (int(priority), capture_id),
            ).rowcount > 0

    def delete_capture(self, capture_id):
        with self.connection() as db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute("SELECT state FROM captures WHERE id=?", (capture_id,)).fetchone()
            if not row or row["state"] != "failed":
                return False
            if (db.execute("SELECT 1 FROM items WHERE capture_id=?", (capture_id,)).fetchone()
                    or db.execute("SELECT 1 FROM item_mentions WHERE capture_id=?", (capture_id,)).fetchone()
                    or db.execute("SELECT 1 FROM transcript_notes WHERE capture_id=?", (capture_id,)).fetchone()):
                return False
            return db.execute("DELETE FROM captures WHERE id=? AND state='failed'", (capture_id,)).rowcount > 0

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

    def complete_note(self, capture_id, note):
        now = time.time()
        key_points_json = __import__("json").dumps(note["key_points"], ensure_ascii=False)
        with self.connection() as db:
            db.execute("BEGIN IMMEDIATE")
            state = db.execute("SELECT state,received_at FROM captures WHERE id=?", (capture_id,)).fetchone()
            if state is None or state["state"] != "processing":
                return None
            cur = db.execute(
                """INSERT INTO transcript_notes(capture_id,time_range,title,summary,key_points,created_at,updated_at,deleted)
                   VALUES(?,?,?,?,?,?,?,0)""",
                (capture_id, note["time_range"], note["title"], note["summary"], key_points_json,
                 state["received_at"], now),
            )
            db.execute("UPDATE captures SET state='done',error=NULL,priority=0,processing_since=0 WHERE id=?", (capture_id,))
            return cur.lastrowid

    def list_notes(self, limit=100):
        import json
        with self.connection() as db:
            db.execute("BEGIN")
            notes = []
            for row in db.execute(
                """SELECT id,capture_id,time_range,title,summary,key_points,created_at,updated_at
                   FROM transcript_notes WHERE deleted=0
                   ORDER BY created_at DESC,id DESC LIMIT ?""",
                (limit,),
            ):
                item = dict(row)
                try:
                    item["key_points"] = json.loads(item["key_points"])
                except ValueError:
                    item["key_points"] = []
                notes.append(item)
            pending = [dict(row) for row in db.execute(
                """SELECT id,text,received_at,state,error,time_range FROM captures
                   WHERE mode='note' AND state!='done' ORDER BY received_at DESC,id DESC"""
            )]
            return {"notes": notes, "pending_notes": pending}

    def delete_note(self, note_id):
        with self.connection() as db:
            return db.execute(
                "UPDATE transcript_notes SET deleted=1,updated_at=? WHERE id=? AND deleted=0",
                (time.time(), note_id),
            ).rowcount > 0

    def note_source(self, note_id):
        with self.connection() as db:
            row = db.execute(
                """SELECT c.id,c.text,c.received_at,n.time_range,n.title
                   FROM transcript_notes n JOIN captures c ON c.id=n.capture_id
                   WHERE n.id=? AND n.deleted=0""",
                (note_id,),
            ).fetchone()
            return dict(row) if row else None
