package net.thoughttodo.app;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Scans a user-authorized SAF directory tree (such as MIUI/sound_recorder containing
 * call_rec and app_rec) for newly completed dual-party call recordings.
 */
final class CallRecordingScanner {
    static final String PREF_TREE_URI = "call_rec_tree_uri";
    static final String PREF_WATCH_SINCE = "call_rec_watch_since";
    private static final String PREF_IMPORTED = "call_rec_imported_ids";

    static final class AudioEntry {
        final String docId;
        final Uri uri;
        final String name;
        final String sourceLabel;
        final long lastModified;
        final long sizeBytes;

        AudioEntry(String docId, Uri uri, String name, String sourceLabel, long lastModified, long sizeBytes) {
            this.docId = docId;
            this.uri = uri;
            this.name = name;
            this.sourceLabel = sourceLabel;
            this.lastModified = lastModified;
            this.sizeBytes = sizeBytes;
        }
    }

    private CallRecordingScanner() {}

    static boolean hasAuthorizedFolder(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("thought_todo", Context.MODE_PRIVATE);
        String raw = prefs.getString(PREF_TREE_URI, "");
        if (raw == null || raw.isEmpty()) return false;
        try {
            Uri treeUri = Uri.parse(raw);
            String treeDocId = DocumentsContract.getTreeDocumentId(treeUri);
            return treeDocId != null && !treeDocId.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    static void saveAuthorizedFolder(Context context, Uri treeUri) {
        SharedPreferences prefs = context.getSharedPreferences("thought_todo", Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        // Set watch watermark slightly in the past (2 minutes) so a just-finished test call is caught,
        // without importing hundreds of historical recordings unexpectedly.
        long existingSince = prefs.getLong(PREF_WATCH_SINCE, 0L);
        SharedPreferences.Editor ed = prefs.edit().putString(PREF_TREE_URI, treeUri.toString());
        if (existingSince <= 0L) {
            ed.putLong(PREF_WATCH_SINCE, now - 120_000L);
        }
        ed.apply();
    }

    static List<AudioEntry> findNewRecordings(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("thought_todo", Context.MODE_PRIVATE);
        String raw = prefs.getString(PREF_TREE_URI, "");
        if (raw == null || raw.isEmpty()) return Collections.emptyList();

        Uri treeUri;
        String rootDocId;
        try {
            treeUri = Uri.parse(raw);
            rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        } catch (Exception e) {
            return Collections.emptyList();
        }

        long watchSince = prefs.getLong(PREF_WATCH_SINCE, System.currentTimeMillis());
        Set<String> imported = new HashSet<>(prefs.getStringSet(PREF_IMPORTED, Collections.emptySet()));
        long now = System.currentTimeMillis();

        List<AudioEntry> found = new ArrayList<>();
        scanDirectory(context.getContentResolver(), treeUri, rootDocId, "通话录音",
                watchSince, now, imported, false, 0, found);

        Collections.sort(found, Comparator.comparingLong(a -> a.lastModified));
        return found;
    }

    /** Lists all recent recordings in the authorized folder (newest first) for 1-tap quick import. */
    static List<AudioEntry> listRecentRecordings(Context context, int limit) {
        SharedPreferences prefs = context.getSharedPreferences("thought_todo", Context.MODE_PRIVATE);
        String raw = prefs.getString(PREF_TREE_URI, "");
        if (raw == null || raw.isEmpty()) return Collections.emptyList();

        Uri treeUri;
        String rootDocId;
        try {
            treeUri = Uri.parse(raw);
            rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        } catch (Exception e) {
            return Collections.emptyList();
        }

        List<AudioEntry> found = new ArrayList<>();
        scanDirectory(context.getContentResolver(), treeUri, rootDocId, "系统录音",
                0L, System.currentTimeMillis(), Collections.emptySet(), true, 0, found);
        Collections.sort(found, (a, b) -> Long.compare(b.lastModified, a.lastModified));
        if (limit > 0 && found.size() > limit) {
            return new ArrayList<>(found.subList(0, limit));
        }
        return found;
    }

    static void markImported(Context context, String docId, long lastModified) {
        SharedPreferences prefs = context.getSharedPreferences("thought_todo", Context.MODE_PRIVATE);
        Set<String> existing = new HashSet<>(prefs.getStringSet(PREF_IMPORTED, Collections.emptySet()));
        existing.add(docId);
        // Bound stored set size so preferences stay tiny forever
        if (existing.size() > 400) {
            List<String> list = new ArrayList<>(existing);
            existing = new HashSet<>(list.subList(list.size() - 250, list.size()));
        }
        SharedPreferences.Editor ed = prefs.edit().putStringSet(PREF_IMPORTED, existing);
        long prevSince = prefs.getLong(PREF_WATCH_SINCE, 0L);
        if (lastModified > prevSince + 86_400_000L * 7L) {
            ed.putLong(PREF_WATCH_SINCE, lastModified - 86_400_000L);
        }
        ed.apply();
    }

    private static void scanDirectory(ContentResolver resolver, Uri treeUri, String parentDocId,
                                      String folderLabel, long watchSince, long now,
                                      Set<String> imported, boolean includeAll, int depth, List<AudioEntry> out) {
        if (depth > 2) return;
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        String[] projection = new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_SIZE,
        };
        try (Cursor c = resolver.query(childrenUri, projection, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String docId = c.getString(0);
                String name = c.isNull(1) ? "" : c.getString(1);
                String mime = c.isNull(2) ? "" : c.getString(2);
                long lastMod = c.isNull(3) ? 0L : c.getLong(3);
                long size = c.isNull(4) ? 0L : c.getLong(4);
                if (docId == null || name.startsWith(".")) continue;

                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    String lower = name.toLowerCase(Locale.ROOT);
                    // Only descend into relevant call/app recorder subdirectories
                    if (includeAll || lower.contains("call") || lower.contains("app") || lower.contains("rec") || lower.contains("voice")) {
                        String subLabel = lower.contains("app") ? "应用语音通话双端录音"
                                : lower.contains("call") ? "电话双端录音" : "系统录音";
                        scanDirectory(resolver, treeUri, docId, subLabel, watchSince, now, imported, includeAll, depth + 1, out);
                    }
                    continue;
                }

                if (!isAudioFile(name, mime)) continue;
                if (size < 2048L) continue;
                if (!includeAll) {
                    if (lastMod < watchSince) continue;
                    // Wait at least 2 seconds after last write so system recorder finished flushing
                    if (now - lastMod < 2000L) continue;
                    if (imported.contains(docId)) continue;
                }

                Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                out.add(new AudioEntry(docId, docUri, name, labelFromName(name, folderLabel), lastMod, size));
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean isAudioFile(String name, String mime) {
        if (mime != null && mime.startsWith("audio/")) return true;
        String low = name.toLowerCase(Locale.ROOT);
        return low.endsWith(".mp3") || low.endsWith(".m4a") || low.endsWith(".aac")
                || low.endsWith(".amr") || low.endsWith(".awb") || low.endsWith(".ogg")
                || low.endsWith(".opus") || low.endsWith(".wav") || low.endsWith(".flac")
                || low.endsWith(".3gp");
    }

    private static String labelFromName(String filename, String fallback) {
        String low = filename.toLowerCase(Locale.ROOT);
        if (low.contains("微信") || low.contains("wechat") || low.contains("mm")) {
            return "微信通话双端录音";
        }
        if (low.contains("qq")) {
            return "QQ 通话双端录音";
        }
        return fallback;
    }
}
