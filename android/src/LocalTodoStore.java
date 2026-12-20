package net.thoughttodo.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

final class LocalTodoStore extends SQLiteOpenHelper {
    private static final String DB_NAME = "thought_todo_local.db";
    private static final int DB_VERSION = 3;
    private static volatile LocalTodoStore instance;

    static LocalTodoStore getInstance(Context context) {
        LocalTodoStore local = instance;
        if (local == null) {
            synchronized (LocalTodoStore.class) {
                local = instance;
                if (local == null) {
                    local = new LocalTodoStore(context.getApplicationContext());
                    instance = local;
                }
            }
        }
        return local;
    }

    static final class AmbientSession {
        final long id;
        final String dayKey;
        final String title;
        final String source;
        final long startedAt;
        final long updatedAt;
        final String content;
        final boolean organized;
        final long organizedAt;

        AmbientSession(long id, String dayKey, String title, String source,
                       long startedAt, long updatedAt, String content,
                       boolean organized, long organizedAt) {
            this.id = id;
            this.dayKey = dayKey;
            this.title = title;
            this.source = source;
            this.startedAt = startedAt;
            this.updatedAt = updatedAt;
            this.content = content;
            this.organized = organized;
            this.organizedAt = organizedAt;
        }
    }

    static final class TranscriptNote {
        final long id;
        final long captureId;
        final String timeRange;
        final String title;
        final String summary;
        final List<String> keyPoints;
        final double createdAt;

        TranscriptNote(long id, long captureId, String timeRange, String title,
                       String summary, List<String> keyPoints, double createdAt) {
            this.id = id;
            this.captureId = captureId;
            this.timeRange = timeRange;
            this.title = title;
            this.summary = summary;
            this.keyPoints = keyPoints;
            this.createdAt = createdAt;
        }
    }

    static final class TodoItem {
        final long id;
        final String kind;
        final String title;
        final String details;
        final boolean resolved;
        final double receivedAt;
        final double updatedAt;
        final long revision;
        final int sourceCount;

        TodoItem(long id, String kind, String title, String details, boolean resolved,
                 double receivedAt, double updatedAt, long revision, int sourceCount) {
            this.id = id;
            this.kind = kind;
            this.title = title;
            this.details = details;
            this.resolved = resolved;
            this.receivedAt = receivedAt;
            this.updatedAt = updatedAt;
            this.revision = revision;
            this.sourceCount = sourceCount;
        }
    }

    static final class PendingCapture {
        final long id;
        final String text;
        final double receivedAt;
        final String state;
        final String error;

        PendingCapture(long id, String text, double receivedAt, String state, String error) {
            this.id = id;
            this.text = text;
            this.receivedAt = receivedAt;
            this.state = state;
            this.error = error;
        }
    }

    static final class Counts {
        final int total;
        final int open;
        final int resolved;

        Counts(int total, int open, int resolved) {
            this.total = total;
            this.open = open;
            this.resolved = resolved;
        }
    }

    LocalTodoStore(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        db.execSQL("CREATE TABLE items ("
                + "id INTEGER PRIMARY KEY,"
                + "kind TEXT NOT NULL,"
                + "title TEXT NOT NULL,"
                + "details TEXT NOT NULL,"
                + "resolved INTEGER NOT NULL DEFAULT 0,"
                + "received_at REAL NOT NULL,"
                + "updated_at REAL NOT NULL,"
                + "revision INTEGER NOT NULL DEFAULT 0,"
                + "source_count INTEGER NOT NULL DEFAULT 1"
                + ")");
        db.execSQL("CREATE INDEX idx_items_order ON items(resolved, received_at DESC, id ASC)");
        db.execSQL("CREATE TABLE pending_captures ("
                + "id INTEGER PRIMARY KEY,"
                + "text TEXT NOT NULL,"
                + "received_at REAL NOT NULL,"
                + "state TEXT NOT NULL,"
                + "error TEXT NOT NULL"
                + ")");
        createNotesTables(db);
        createAmbientSessionsTable(db);
    }

    private static void createAmbientSessionsTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS ambient_sessions ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "day_key TEXT NOT NULL,"
                + "title TEXT NOT NULL,"
                + "source TEXT NOT NULL,"
                + "started_at INTEGER NOT NULL,"
                + "updated_at INTEGER NOT NULL,"
                + "content TEXT NOT NULL,"
                + "organized INTEGER NOT NULL DEFAULT 0,"
                + "organized_at INTEGER NOT NULL DEFAULT 0"
                + ")");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ambient_sessions_day "
                + "ON ambient_sessions(day_key, organized ASC, updated_at DESC, id DESC)");
    }

    private static void createNotesTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS transcript_notes ("
                + "id INTEGER PRIMARY KEY,"
                + "capture_id INTEGER NOT NULL,"
                + "time_range TEXT NOT NULL,"
                + "title TEXT NOT NULL,"
                + "summary TEXT NOT NULL,"
                + "key_points TEXT NOT NULL,"
                + "created_at REAL NOT NULL"
                + ")");
        db.execSQL("CREATE TABLE IF NOT EXISTS pending_notes ("
                + "id INTEGER PRIMARY KEY,"
                + "text TEXT NOT NULL,"
                + "received_at REAL NOT NULL,"
                + "state TEXT NOT NULL,"
                + "error TEXT NOT NULL"
                + ")");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            createNotesTables(db);
        }
        if (oldVersion < 3) {
            createAmbientSessionsTable(db);
        }
    }

    synchronized long getSyncVersion() {
        return getLongMeta(getReadableDatabase(), "sync_version", 0L);
    }

    synchronized long getLastSyncedAt() {
        return getLongMeta(getReadableDatabase(), "last_synced_at", 0L);
    }

    synchronized void clearAll() {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("items", null, null);
            db.delete("pending_captures", null, null);
            db.delete("meta", null, null);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    synchronized void applySync(JSONObject payload) throws Exception {
        long serverVersion = payload.optLong("sync_version", 0L);
        boolean full = payload.optBoolean("full", false);
        JSONArray items = payload.optJSONArray("items");
        JSONArray pending = payload.optJSONArray("pending_captures");

        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (full) {
                db.delete("items", null, null);
            }
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject row = items.getJSONObject(i);
                    long id = row.getLong("id");
                    if (row.optInt("deleted", 0) != 0) {
                        db.delete("items", "id=?", new String[]{String.valueOf(id)});
                    } else {
                        db.insertWithOnConflict("items", null, toItemValues(row), SQLiteDatabase.CONFLICT_REPLACE);
                    }
                }
            }
            db.delete("pending_captures", null, null);
            if (pending != null) {
                for (int i = 0; i < pending.length(); i++) {
                    JSONObject cap = pending.getJSONObject(i);
                    ContentValues values = new ContentValues();
                    values.put("id", cap.getLong("id"));
                    values.put("text", cap.optString("text", ""));
                    values.put("received_at", cap.optDouble("received_at", 0.0));
                    values.put("state", cap.optString("state", "queued"));
                    values.put("error", cap.isNull("error") ? "" : cap.optString("error", ""));
                    db.insertWithOnConflict("pending_captures", null, values, SQLiteDatabase.CONFLICT_REPLACE);
                }
            }
            setMeta(db, "sync_version", String.valueOf(serverVersion));
            setMeta(db, "last_synced_at", String.valueOf(System.currentTimeMillis()));
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    synchronized void upsertItem(JSONObject item, long serverVersion) throws Exception {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.insertWithOnConflict("items", null, toItemValues(item), SQLiteDatabase.CONFLICT_REPLACE);
            long current = getLongMeta(db, "sync_version", 0L);
            if (serverVersion == current + 1) {
                setMeta(db, "sync_version", String.valueOf(serverVersion));
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    synchronized void deleteItem(long itemId, long serverVersion) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("items", "id=?", new String[]{String.valueOf(itemId)});
            long current = getLongMeta(db, "sync_version", 0L);
            if (serverVersion == current + 1) {
                setMeta(db, "sync_version", String.valueOf(serverVersion));
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    synchronized Counts counts() {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery(
                "SELECT count(*), coalesce(sum(CASE WHEN resolved=0 THEN 1 ELSE 0 END),0) FROM items", null)) {
            if (c.moveToFirst()) {
                int total = c.getInt(0);
                int open = c.getInt(1);
                return new Counts(total, open, total - open);
            }
        }
        return new Counts(0, 0, 0);
    }

    synchronized List<TodoItem> queryItems(String kindFilter, int resolvedFilter, String queryText) {
        List<String> where = new ArrayList<>();
        List<String> args = new ArrayList<>();
        if (kindFilter != null && !kindFilter.isEmpty()) {
            where.add("kind=?");
            args.add(kindFilter);
        }
        if (resolvedFilter == 0 || resolvedFilter == 1) {
            where.add("resolved=?");
            args.add(String.valueOf(resolvedFilter));
        }
        if (queryText != null && !queryText.trim().isEmpty()) {
            where.add("instr(lower(title || char(10) || details), lower(?)) > 0");
            args.add(queryText.trim());
        }
        String selection = where.isEmpty() ? null : joinAnd(where);
        String[] selectionArgs = args.isEmpty() ? null : args.toArray(new String[0]);

        List<TodoItem> result = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(
                "items",
                new String[]{"id", "kind", "title", "details", "resolved", "received_at", "updated_at", "revision", "source_count"},
                selection, selectionArgs, null, null,
                "resolved ASC, received_at DESC, id ASC"
        )) {
            while (c.moveToNext()) {
                result.add(new TodoItem(
                        c.getLong(0),
                        c.getString(1),
                        c.getString(2),
                        c.getString(3),
                        c.getInt(4) != 0,
                        c.getDouble(5),
                        c.getDouble(6),
                        c.getLong(7),
                        c.getInt(8)
                ));
            }
        }
        return result;
    }

    synchronized List<PendingCapture> listPendingCaptures() {
        List<PendingCapture> result = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(
                "pending_captures",
                new String[]{"id", "text", "received_at", "state", "error"},
                null, null, null, null,
                "received_at DESC, id DESC"
        )) {
            while (c.moveToNext()) {
                result.add(new PendingCapture(
                        c.getLong(0),
                        c.getString(1),
                        c.getDouble(2),
                        c.getString(3),
                        c.getString(4)
                ));
            }
        }
        return result;
    }

    synchronized void applyNotes(JSONObject payload) throws Exception {
        JSONArray notes = payload.optJSONArray("notes");
        JSONArray pending = payload.optJSONArray("pending_notes");
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("transcript_notes", null, null);
            if (notes != null) {
                for (int i = 0; i < notes.length(); i++) {
                    JSONObject row = notes.getJSONObject(i);
                    ContentValues values = new ContentValues();
                    values.put("id", row.getLong("id"));
                    values.put("capture_id", row.optLong("capture_id", 0L));
                    values.put("time_range", row.optString("time_range", ""));
                    values.put("title", row.optString("title", ""));
                    values.put("summary", row.optString("summary", ""));
                    JSONArray kp = row.optJSONArray("key_points");
                    values.put("key_points", kp != null ? kp.toString() : "[]");
                    values.put("created_at", row.optDouble("created_at", 0.0));
                    db.insertWithOnConflict("transcript_notes", null, values, SQLiteDatabase.CONFLICT_REPLACE);
                }
            }
            db.delete("pending_notes", null, null);
            if (pending != null) {
                for (int i = 0; i < pending.length(); i++) {
                    JSONObject cap = pending.getJSONObject(i);
                    ContentValues values = new ContentValues();
                    values.put("id", cap.getLong("id"));
                    values.put("text", cap.optString("text", ""));
                    values.put("received_at", cap.optDouble("received_at", 0.0));
                    values.put("state", cap.optString("state", "queued"));
                    values.put("error", cap.isNull("error") ? "" : cap.optString("error", ""));
                    db.insertWithOnConflict("pending_notes", null, values, SQLiteDatabase.CONFLICT_REPLACE);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    synchronized void deleteNote(long noteId) {
        getWritableDatabase().delete("transcript_notes", "id=?", new String[]{String.valueOf(noteId)});
    }

    synchronized void deletePendingNote(long captureId) {
        getWritableDatabase().delete("pending_notes", "id=?", new String[]{String.valueOf(captureId)});
    }

    synchronized void deletePendingCapture(long captureId) {
        getWritableDatabase().delete("pending_captures", "id=?", new String[]{String.valueOf(captureId)});
    }

    synchronized List<TranscriptNote> listNotes() {
        List<TranscriptNote> result = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(
                "transcript_notes",
                new String[]{"id", "capture_id", "time_range", "title", "summary", "key_points", "created_at"},
                null, null, null, null,
                "created_at DESC, id DESC"
        )) {
            while (c.moveToNext()) {
                List<String> points = new ArrayList<>();
                try {
                    JSONArray arr = new JSONArray(c.getString(5));
                    for (int i = 0; i < arr.length(); i++) {
                        String p = arr.optString(i, "").trim();
                        if (!p.isEmpty()) points.add(p);
                    }
                } catch (Exception ignored) {
                }
                result.add(new TranscriptNote(
                        c.getLong(0), c.getLong(1), c.getString(2),
                        c.getString(3), c.getString(4), points, c.getDouble(6)
                ));
            }
        }
        return result;
    }

    synchronized List<PendingCapture> listPendingNotes() {
        List<PendingCapture> result = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(
                "pending_notes",
                new String[]{"id", "text", "received_at", "state", "error"},
                null, null, null, null,
                "received_at DESC, id DESC"
        )) {
            while (c.moveToNext()) {
                result.add(new PendingCapture(
                        c.getLong(0), c.getString(1), c.getDouble(2), c.getString(3), c.getString(4)
                ));
            }
        }
        return result;
    }

    synchronized long createAmbientSession(String dayKey, String title, String source,
                                           long startedAtMs, String initialContent, boolean organized) {
        SQLiteDatabase db = getWritableDatabase();
        long now = startedAtMs > 0 ? startedAtMs : System.currentTimeMillis();
        ContentValues v = new ContentValues();
        v.put("day_key", dayKey);
        v.put("title", title == null ? "常驻听写" : title);
        v.put("source", source == null ? "ambient" : source);
        v.put("started_at", now);
        v.put("updated_at", System.currentTimeMillis());
        v.put("content", initialContent == null ? "" : initialContent.trim());
        v.put("organized", organized ? 1 : 0);
        v.put("organized_at", organized ? System.currentTimeMillis() : 0L);
        return db.insert("ambient_sessions", null, v);
    }

    synchronized boolean appendLineToAmbientSession(long sessionId, String line, long nowMs) {
        if (sessionId <= 0 || line == null || line.trim().isEmpty()) return false;
        SQLiteDatabase db = getWritableDatabase();
        String existing = null;
        int organized = 1;
        try (Cursor c = db.query(
                "ambient_sessions",
                new String[]{"content", "organized"},
                "id=?", new String[]{String.valueOf(sessionId)}, null, null, null
        )) {
            if (c.moveToFirst()) {
                existing = c.getString(0);
                organized = c.getInt(1);
            }
        }
        if (existing == null || organized != 0) return false;
        String cleanLine = line.trim();
        String updated = existing.isEmpty() ? cleanLine : (existing + "\n" + cleanLine);
        ContentValues v = new ContentValues();
        v.put("content", updated);
        v.put("updated_at", nowMs > 0 ? nowMs : System.currentTimeMillis());
        return db.update("ambient_sessions", v, "id=? AND organized=0",
                new String[]{String.valueOf(sessionId)}) > 0;
    }

    synchronized boolean updateAmbientSessionContent(long sessionId, String newContent) {
        if (sessionId <= 0) return false;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues v = new ContentValues();
        v.put("content", newContent == null ? "" : newContent.trim());
        v.put("updated_at", System.currentTimeMillis());
        return db.update("ambient_sessions", v, "id=? AND organized=0",
                new String[]{String.valueOf(sessionId)}) > 0;
    }

    synchronized void markAmbientSessionOrganized(long sessionId) {
        if (sessionId <= 0) return;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues v = new ContentValues();
        v.put("organized", 1);
        v.put("organized_at", System.currentTimeMillis());
        db.update("ambient_sessions", v, "id=?", new String[]{String.valueOf(sessionId)});
    }

    synchronized boolean deleteAmbientSession(long sessionId) {
        if (sessionId <= 0) return false;
        SQLiteDatabase db = getWritableDatabase();
        return db.delete("ambient_sessions", "id=?",
                new String[]{String.valueOf(sessionId)}) > 0;
    }

    synchronized AmbientSession getAmbientSession(long sessionId) {
        if (sessionId <= 0) return null;
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(
                "ambient_sessions",
                new String[]{"id", "day_key", "title", "source", "started_at", "updated_at", "content", "organized", "organized_at"},
                "id=?", new String[]{String.valueOf(sessionId)}, null, null, null
        )) {
            if (c.moveToFirst()) return readSessionRow(c);
        }
        return null;
    }

    synchronized List<AmbientSession> listAmbientSessions(String dayKey) {
        List<AmbientSession> result = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        boolean allDays = dayKey == null || dayKey.isEmpty() || "ALL".equals(dayKey);
        try (Cursor c = db.query(
                "ambient_sessions",
                new String[]{"id", "day_key", "title", "source", "started_at", "updated_at", "content", "organized", "organized_at"},
                allDays ? null : "day_key=?",
                allDays ? null : new String[]{dayKey},
                null, null,
                "organized ASC, updated_at DESC, id DESC"
        )) {
            while (c.moveToNext()) {
                result.add(readSessionRow(c));
            }
        }
        return result;
    }

    synchronized List<String> listAmbientDays() {
        List<String> days = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery(
                "SELECT DISTINCT day_key FROM ambient_sessions ORDER BY day_key DESC", null
        )) {
            while (c.moveToNext()) {
                String d = c.getString(0);
                if (d != null && !d.isEmpty()) days.add(d);
            }
        }
        return days;
    }

    synchronized void importLegacyDayIfNeeded(Context context, String dayKey) {
        if (dayKey == null || dayKey.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        String flagKey = "legacy_imported_" + dayKey;
        if (getLongMeta(db, flagKey, 0L) != 0L) return;
        java.io.File legacyFile = VoiceFiles.ambientFile(context, dayKey);
        if (legacyFile != null && legacyFile.isFile() && legacyFile.length() > 0) {
            try {
                String text = VoiceFiles.readAllUtf8(legacyFile, Integer.MAX_VALUE).trim();
                if (!text.isEmpty()) {
                    createAmbientSession(dayKey, "历史听写记录", "legacy",
                            legacyFile.lastModified(), text, false);
                }
            } catch (Exception ignored) {
            }
        }
        setMeta(db, flagKey, "1");
    }

    private static AmbientSession readSessionRow(Cursor c) {
        return new AmbientSession(
                c.getLong(0), c.getString(1), c.getString(2), c.getString(3),
                c.getLong(4), c.getLong(5), c.getString(6),
                c.getInt(7) != 0, c.getLong(8)
        );
    }

    private static ContentValues toItemValues(JSONObject row) throws Exception {
        ContentValues values = new ContentValues();
        values.put("id", row.getLong("id"));
        values.put("kind", row.optString("kind", "idea"));
        values.put("title", row.optString("title", ""));
        values.put("details", row.optString("details", ""));
        values.put("resolved", row.optInt("resolved", 0) != 0 ? 1 : 0);
        values.put("received_at", row.optDouble("received_at", 0.0));
        values.put("updated_at", row.optDouble("updated_at", row.optDouble("received_at", 0.0)));
        values.put("revision", row.optLong("revision", 0L));
        values.put("source_count", Math.max(1, row.optInt("source_count", 1)));
        return values;
    }

    private static long getLongMeta(SQLiteDatabase db, String key, long fallback) {
        try (Cursor c = db.query("meta", new String[]{"value"}, "key=?", new String[]{key}, null, null, null)) {
            if (c.moveToFirst()) {
                try {
                    return Long.parseLong(c.getString(0));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return fallback;
    }

    private static void setMeta(SQLiteDatabase db, String key, String value) {
        ContentValues values = new ContentValues();
        values.put("key", key);
        values.put("value", value);
        db.insertWithOnConflict("meta", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    private static String joinAnd(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(" AND ");
            sb.append(parts.get(i));
        }
        return sb.toString();
    }
}
