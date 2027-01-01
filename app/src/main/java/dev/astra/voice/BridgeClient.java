package dev.astra.voice;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;

/** All transport policy is centralized here, including redirect and cleartext handling. */
final class BridgeClient {
    static final class ApiException extends IOException {
        final int status;
        ApiException(int status, String message) { super(message); this.status = status; }
    }

    static final class Call {
        private volatile HttpURLConnection connection;
        private volatile boolean cancelled;
        synchronized void attach(HttpURLConnection value) throws IOException {
            if (cancelled) { value.disconnect(); throw new IOException("Запрос отменён"); }
            connection = value;
        }
        synchronized void cancel() {
            cancelled = true;
            if (connection != null) connection.disconnect();
        }
    }

    private final String baseUrl;
    private final String token;

    BridgeClient(AppSettings settings) throws IOException {
        this(settings.url(), settings.token(), settings.allowHttp());
    }

    BridgeClient(String baseUrl, String token, boolean allowHttp) throws IOException {
        this.baseUrl = validateUrl(baseUrl, allowHttp);
        this.token = token;
    }

    static String validateUrl(String raw, boolean allowHttp) throws IOException {
        try {
            URI uri = new URI(raw.trim());
            String scheme = uri.getScheme();
            boolean secure = "https".equalsIgnoreCase(scheme);
            if (!secure && !(allowHttp && "http".equalsIgnoreCase(scheme))) {
                throw new IOException("Нужен адрес HTTPS. HTTP разрешается только в режиме разработки.");
            }
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || (uri.getPort() != -1 &&
                    (uri.getPort() < 1 || uri.getPort() > 65535))) {
                throw new IOException("Проверьте адрес сервера: например https://voice.example.org");
            }
            if (uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath())) {
                throw new IOException("Укажите адрес моста без пути, например https://voice.example.org");
            }
            return new URI(scheme.toLowerCase(java.util.Locale.ROOT), null,
                    uri.getHost(), uri.getPort(), null, null, null).toASCIIString();
        } catch (URISyntaxException | IllegalArgumentException exception) {
            throw new IOException("Некорректный адрес сервера");
        }
    }

    JSONObject post(String path, JSONObject body, boolean authenticated, boolean longRequest,
                    Call call) throws IOException {
        if (authenticated && token.isEmpty()) throw new IOException("Сначала свяжите приложение с игроком");
        HttpURLConnection connection = (HttpURLConnection) URI.create(baseUrl + path).toURL().openConnection();
        if (call != null) call.attach(connection);
        try {
            connection.setInstanceFollowRedirects(false); // A redirect must never receive a bearer token.
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(longRequest ? 200000 : 10000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("Accept", "application/json");
            if (authenticated) connection.setRequestProperty("Authorization", "Bearer " + token);
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(payload.length);
            try (OutputStream output = connection.getOutputStream()) { output.write(payload); }
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream();
            String response;
            try (InputStream input = stream) { response = readBounded(input); }
            JSONObject result;
            try { result = new JSONObject(response); }
            catch (JSONException exception) {
                throw new ApiException(status, "Сервер вернул некорректный ответ. Проверьте адрес моста.");
            }
            if (status < 200 || status >= 300) {
                String message = result.optString("message", "Не удалось выполнить запрос (" + status + ")");
                if (status >= 300 && status < 400) message = "Перенаправление запрещено. Укажите конечный HTTPS-адрес моста.";
                throw new ApiException(status, message.length() > 220 ? message.substring(0, 220) : message);
            }
            return result;
        } finally {
            connection.disconnect();
        }
    }

    private static String readBounded(InputStream input) throws IOException {
        if (input == null) return "{}";
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int count;
        while ((count = input.read(chunk)) != -1) {
            if (output.size() + count > 131072) throw new IOException("Слишком большой ответ сервера");
            output.write(chunk, 0, count);
        }
        return output.toString(StandardCharsets.UTF_8.name());
    }
}
