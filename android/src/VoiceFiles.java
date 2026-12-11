package net.thoughttodo.app;

import android.content.Context;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

final class VoiceFiles {
    private static final TimeZone BEIJING = TimeZone.getTimeZone("Asia/Shanghai");
    private static final Object AMBIENT_LOCK = new Object();

    static BufferedWriter newTranscript(Context context) throws IOException {
        File directory = new File(root(context), System.currentTimeMillis() + "-" + UUID.randomUUID());
        if (!directory.mkdirs()) throw new IOException("无法创建文字转写目录");
        return new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(new File(directory, "transcript.txt")), StandardCharsets.UTF_8));
    }

    static File latestTranscript(Context context) {
        File[] directories = root(context).listFiles(File::isDirectory);
        if (directories == null) return null;
        Arrays.sort(directories, Comparator.comparing(File::getName).reversed());
        for (File directory : directories) {
            File text = new File(directory, "transcript.txt");
            if (text.isFile()) return text;
        }
        return null;
    }

    private static File root(Context context) {
        return new File(context.getFilesDir(), "voice");
    }

    private static File ambientRoot(Context context) {
        return new File(context.getFilesDir(), "ambient");
    }

    static String todayDateKey() {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        fmt.setTimeZone(BEIJING);
        return fmt.format(new Date());
    }

    static String nowTimeTag() {
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);
        fmt.setTimeZone(BEIJING);
        return fmt.format(new Date());
    }

    static String nowHmTag() {
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.ROOT);
        fmt.setTimeZone(BEIJING);
        return fmt.format(new Date());
    }

    static String dayKeyFor(long wallTimeMs) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        fmt.setTimeZone(BEIJING);
        return fmt.format(new Date(wallTimeMs > 0 ? wallTimeMs : System.currentTimeMillis()));
    }

    static File ambientFile(Context context, String dayKey) {
        return new File(ambientRoot(context), dayKey + ".txt");
    }

    static File appendAmbientLine(Context context, String text) throws IOException {
        return appendAmbientLineAt(context, System.currentTimeMillis(), text);
    }

    static File appendAmbientLineAt(Context context, long wallTimeMs, String text) throws IOException {
        synchronized (AMBIENT_LOCK) {
            File dir = ambientRoot(context);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建持续听写目录");
            Date stamp = new Date(wallTimeMs > 0 ? wallTimeMs : System.currentTimeMillis());
            SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
            dayFmt.setTimeZone(BEIJING);
            SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);
            timeFmt.setTimeZone(BEIJING);
            File file = new File(dir, dayFmt.format(stamp) + ".txt");
            String line = "[" + timeFmt.format(stamp) + "] " + text.trim() + "\n";
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            return file;
        }
    }

    static List<File> listAmbientFiles(Context context) {
        File[] files = ambientRoot(context).listFiles(
                f -> f.isFile() && f.getName().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}\\.txt"));
        List<File> list = new ArrayList<>();
        if (files == null) return list;
        Arrays.sort(files, Comparator.comparing(File::getName).reversed());
        list.addAll(Arrays.asList(files));
        return list;
    }

    static String readTailUtf8(File file, int maxBytes) throws IOException {
        if (file == null || !file.isFile()) return "";
        long len = file.length();
        if (len <= 0) return "";
        long start = Math.max(0, len - maxBytes);
        byte[] buf = new byte[(int) (len - start)];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(start);
            raf.readFully(buf);
        }
        int offset = 0;
        if (start > 0) {
            // Skip past partial UTF-8 lead/continuation bytes to the next newline for clean lines.
            while (offset < buf.length && buf[offset] != '\n') offset++;
            if (offset < buf.length) offset++;
        }
        return new String(buf, offset, buf.length - offset, StandardCharsets.UTF_8);
    }

    static String readAllUtf8(File file, int maxBytes) throws IOException {
        if (file == null || !file.isFile()) return "";
        long len = file.length();
        if (len <= 0) return "";
        if (len <= maxBytes) {
            byte[] buf = new byte[(int) len];
            try (FileInputStream in = new FileInputStream(file)) {
                int read = 0;
                while (read < buf.length) {
                    int n = in.read(buf, read, buf.length - read);
                    if (n < 0) break;
                    read += n;
                }
                return new String(buf, 0, read, StandardCharsets.UTF_8);
            }
        }
        return readTailUtf8(file, maxBytes);
    }

    static String readFromByteOffset(File file, long startOffset, int maxChars) throws IOException {
        if (file == null || !file.isFile()) return "";
        long len = file.length();
        if (len <= startOffset) return "";
        long safeStart = Math.max(0, Math.min(startOffset, len));
        long maxBytes = Math.min(len - safeStart, (long) maxChars * 4L);
        byte[] buf = new byte[(int) maxBytes];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(safeStart);
            raf.readFully(buf);
        }
        String text = new String(buf, StandardCharsets.UTF_8).trim();
        if (text.length() > maxChars) {
            text = text.substring(text.length() - maxChars);
        }
        return text;
    }

    static BufferedReader read(File text) throws IOException {
        return new BufferedReader(new InputStreamReader(new FileInputStream(text), StandardCharsets.UTF_8));
    }

    static String page(BufferedReader reader, int limit) throws IOException {
        StringBuilder text = new StringBuilder(limit);
        for (int i = 0; i < limit; i++) {
            int ch = reader.read();
            if (ch < 0) break;
            text.append((char) ch);
        }
        if (text.length() > 0 && Character.isHighSurrogate(text.charAt(text.length() - 1))) {
            int low = reader.read();
            if (low >= 0) text.append((char) low);
        }
        return text.toString();
    }
}
