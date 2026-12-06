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
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;

final class VoiceFiles {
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
