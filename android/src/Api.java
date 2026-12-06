package net.thoughttodo.app;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

final class Api {
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

    static final class Failure extends IOException {
        final int status;

        Failure(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    static String origin(String input) {
        URI uri = URI.create(input.trim());
        String path = uri.getRawPath();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || (path != null && !path.isEmpty() && !"/".equals(path))
                || (uri.getPort() != -1 && (uri.getPort() < 1 || uri.getPort() > 65535))) {
            throw new IllegalArgumentException("请输入 HTTPS 网站地址，例如 https://todo.example.com");
        }
        return "https://" + uri.getRawAuthority().toLowerCase(Locale.ROOT);
    }

    static JSONObject get(String origin, String path, String token) throws Exception {
        return request(origin, path, token, null);
    }

    static JSONObject post(String origin, String path, String token, JSONObject body) throws Exception {
        return request(origin, path, token, body == null ? new JSONObject() : body);
    }

    static JSONObject request(String origin, String path, String token, JSONObject body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(origin + path).toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(20000);
        if (token != null) {
            connection.setRequestProperty("Authorization", "Bearer " + token);
        }
        connection.setRequestProperty("Accept", "application/json");
        try {
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setFixedLengthStreamingMode(bytes.length);
                connection.setDoOutput(true);
                try (java.io.OutputStream output = connection.getOutputStream()) {
                    output.write(bytes);
                }
            }
            int status = connection.getResponseCode();
            boolean success = status >= 200 && status < 300;
            try (InputStream input = success ? connection.getInputStream() : connection.getErrorStream()) {
                String content = read(input);
                if (!success) {
                    String message = "请求暂未成功，请稍后重试。";
                    try {
                        message = new JSONObject(content).optString("error", message);
                    } catch (org.json.JSONException ignored) {
                    }
                    throw new Failure(status, message);
                }
                return new JSONObject(content);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String read(InputStream input) throws IOException {
        if (input == null) return "";
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] bytes = new byte[8192];
        for (int n; (n = input.read(bytes)) != -1; ) {
            if (result.size() + n > MAX_RESPONSE_BYTES) throw new IOException("响应过大");
            result.write(bytes, 0, n);
        }
        return new String(result.toByteArray(), StandardCharsets.UTF_8);
    }
}
