package com.exai.utils;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public final class HttpJsonClient {
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final int METADATA_TIMEOUT_MS = 5_000;
    private static final int MAX_METADATA_BYTES = 4 * 1024 * 1024;

    private HttpJsonClient() {}

    public interface StreamHandler {
        void onData(JsonObject data) throws IOException;
        void onDone() throws IOException;
    }

    public interface ResponseObserver { void onResponse(JsonObject data); }

    public static final class HttpStatusException extends IOException {
        private final int status;

        private HttpStatusException(int status) {
            super("HTTP " + status);
            this.status = status;
        }

        public int getStatus() {
            return status;
        }
    }

    public static JsonObject getJson(String url, String bearerToken) throws IOException {
        URL endpoint = new URL(url);
        if (!("http".equals(endpoint.getProtocol()) || "https".equals(endpoint.getProtocol()))) {
            throw new IOException("Expected an HTTP or HTTPS endpoint");
        }
        HttpURLConnection conn = (HttpURLConnection) endpoint.openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(METADATA_TIMEOUT_MS);
            conn.setReadTimeout(METADATA_TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new HttpStatusException(status);
            }
            try (InputStream stream = conn.getInputStream()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int bytes;
                while ((bytes = stream.read(buffer)) != -1) {
                    if (body.size() + bytes > MAX_METADATA_BYTES) {
                        throw new IOException("Model catalog is too large");
                    }
                    body.write(buffer, 0, bytes);
                }
                JsonElement parsed = JsonParser.parseString(body.toString(StandardCharsets.UTF_8.name()));
                if (!parsed.isJsonObject()) {
                    throw new IOException("Expected a JSON object");
                }
                return parsed.getAsJsonObject();
            }
        } catch (JsonParseException e) {
            throw new IOException("Invalid JSON response", e);
        } finally {
            conn.disconnect();
        }
    }

    public static JsonObject postJson(String url, String bearerToken, JsonObject body) throws IOException {
        HttpURLConnection conn = openPost(url, bearerToken, "application/json");
        writePayload(conn, body);

        int status = conn.getResponseCode();
        String resp = readResponse(conn, status);
        if (status < 200 || status >= 300) {
            throw new IOException("HTTP " + status + ": " + resp);
        }
        if (resp.isEmpty()) {
            return null;
        }
        return JsonParser.parseString(resp).getAsJsonObject();
    }

    public static JsonObject postBoundedJson(String url, String bearerToken, JsonObject body,
                                             long deadlineNanos) throws IOException {
        HttpURLConnection conn = openPost(url, bearerToken, "application/json");
        try {
            conn.setInstanceFollowRedirects(false);
            int timeout = remainingMillis(deadlineNanos);
            conn.setConnectTimeout(timeout);
            conn.setReadTimeout(timeout);
            writePayload(conn, body);
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) throw new IOException("Model HTTP status " + status);
            try (InputStream input = conn.getInputStream();
                 java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                byte[] bytes = new byte[4096];
                int count;
                while ((count = input.read(bytes)) != -1) {
                    remainingMillis(deadlineNanos);
                    if (output.size() + count > 128 * 1024) throw new IOException("Model response too large");
                    output.write(bytes, 0, count);
                }
                remainingMillis(deadlineNanos);
                return JsonParser.parseString(output.toString("UTF-8")).getAsJsonObject();
            }
        } finally {
            conn.disconnect();
        }
    }

    private static int remainingMillis(long deadlineNanos) throws IOException {
        long nanos = deadlineNanos - System.nanoTime();
        if (nanos <= 0 || Thread.currentThread().isInterrupted()) throw new IOException("Model request timed out");
        return (int) Math.max(1, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(nanos));
    }

    public static void postJsonStream(String url, String bearerToken, JsonObject body, StreamHandler handler) throws IOException {
        postJsonStream(url, bearerToken, body, handler, null);
    }

    public static void postJsonStream(String url, String bearerToken, JsonObject body, StreamHandler handler,
                                      ResponseObserver observer) throws IOException {
        HttpURLConnection conn = openPost(url, bearerToken, "text/event-stream");
        writePayload(conn, body);

        int status = conn.getResponseCode();
        if (status < 200 || status >= 300) {
            throw new IOException("HTTP " + status + ": " + readResponse(conn, status));
        }
        InputStream stream = conn.getInputStream();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith(":")) {
                    continue;
                }
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.isEmpty()) {
                    continue;
                }
                if ("[DONE]".equals(data)) {
                    if (handler != null) {
                        handler.onDone();
                    }
                    return;
                }
                JsonObject event = JsonParser.parseString(data).getAsJsonObject();
                if (observer != null) observer.onResponse(event);
                if (handler != null) {
                    handler.onData(event);
                }
            }
        }
        throw new IOException("模型流式响应在结束标记前断开");
    }

    private static HttpURLConnection openPost(String url, String bearerToken, String accept) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Accept", accept);
        if (bearerToken != null && !bearerToken.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
        }
        conn.setDoOutput(true);
        return conn;
    }

    private static void writePayload(HttpURLConnection conn, JsonObject body) throws IOException {
        byte[] payload = (body == null ? "{}" : body.toString()).getBytes(StandardCharsets.UTF_8);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload);
        }
    }

    private static String readResponse(HttpURLConnection conn, int status) throws IOException {
        InputStream stream = (status >= 200 && status < 300) ? conn.getInputStream() : conn.getErrorStream();
        if (stream == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
        }
        return sb.toString();
    }
}
