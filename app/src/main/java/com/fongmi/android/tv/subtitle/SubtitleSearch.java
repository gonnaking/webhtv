package com.fongmi.android.tv.subtitle;

import android.content.Context;
import android.net.Uri;

import com.github.catvod.utils.Path;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** OpenSubtitles.com search and cache download client. */
public final class SubtitleSearch {
    private static final String API = "https://api.opensubtitles.com/api/v1";
    private static final String PREFS = "subtitle_search";
    private static final int MAX_JSON_BYTES = 2 * 1024 * 1024;
    private static final int MAX_SUBTITLE_BYTES = 10 * 1024 * 1024;
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    private SubtitleSearch() {
    }

    public static String apiKey(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("api_key", "").trim();
    }

    public static void setApiKey(Context context, String apiKey) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("api_key", apiKey == null ? "" : apiKey.trim()).apply();
    }

    public static void search(Context context, String title, String language, Callback<List<Result>> callback) {
        String key = apiKey(context);
        EXECUTOR.execute(() -> {
            HttpURLConnection connection = null;
            try {
                if (title == null || title.trim().isEmpty()) throw new IllegalArgumentException("Enter a title to search");
                if (key.isEmpty()) throw new IllegalStateException("OpenSubtitles API key is required. Add it in Subtitle search settings.");
                String query = API + "/subtitles?query=" + Uri.encode(title.trim());
                if (language != null && !language.trim().isEmpty()) query += "&languages=" + Uri.encode(language.trim());
                connection = open(new URL(query), key);
                connection.setRequestMethod("GET");
                int status = connection.getResponseCode();
                if (status < 200 || status >= 300) throw apiError(status);
                callback.complete(parse(readLimited(connection.getInputStream(), MAX_JSON_BYTES)), null);
            } catch (Exception error) {
                callback.complete(null, error);
            } finally {
                if (connection != null) connection.disconnect();
            }
        });
    }

    public static void download(Result result, Callback<File> callback) {
        Context context = com.fongmi.android.tv.App.get();
        String key = apiKey(context);
        EXECUTOR.execute(() -> {
            File partial = null;
            HttpURLConnection api = null;
            HttpURLConnection file = null;
            try {
                if (key.isEmpty()) throw new IllegalStateException("OpenSubtitles API key is required");
                if (result == null || result.fileId <= 0) throw new IllegalArgumentException("Invalid subtitle result");
                api = open(new URL(API + "/download"), key);
                api.setRequestMethod("POST");
                api.setDoOutput(true);
                api.setRequestProperty("Content-Type", "application/json");
                byte[] payload = ("{\"file_id\":" + result.fileId + "}").getBytes(StandardCharsets.UTF_8);
                try (java.io.OutputStream output = api.getOutputStream()) { output.write(payload); }
                int status = api.getResponseCode();
                if (status < 200 || status >= 300) throw apiError(status);
                JsonObject response = JsonParser.parseString(readLimited(api.getInputStream(), MAX_JSON_BYTES)).getAsJsonObject();
                String link = string(response, "link", "");
                if (!isHttps(link)) throw new IllegalStateException("Subtitle provider returned an invalid download URL");
                String fileName = string(response, "file_name", result.fileName);
                file = (HttpURLConnection) new URL(link).openConnection();
                file.setConnectTimeout(10000);
                file.setReadTimeout(20000);
                file.setInstanceFollowRedirects(true);
                status = file.getResponseCode();
                if (status < 200 || status >= 300) throw new IllegalStateException("Subtitle download failed (HTTP " + status + ")");
                File directory = new File(Path.cache(), "subtitles");
                if (!directory.exists() && !directory.mkdirs()) throw new IllegalStateException("Cannot create subtitle cache");
                String extension = extension(fileName);
                String base = safeName(result.title) + "-" + sha256(result.fileId + ":" + result.fileName).substring(0, 12);
                File target = new File(directory, base + extension);
                partial = new File(directory, base + extension + ".part");
                try (InputStream input = file.getInputStream(); FileOutputStream output = new FileOutputStream(partial)) {
                    byte[] buffer = new byte[8192];
                    int total = 0;
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        total += count;
                        if (total > MAX_SUBTITLE_BYTES) throw new IllegalStateException("Subtitle exceeds 10 MB");
                        output.write(buffer, 0, count);
                    }
                }
                validateSubtitle(partial, extension);
                if (target.exists() && !target.delete()) throw new IllegalStateException("Cannot replace cached subtitle");
                if (!partial.renameTo(target)) throw new IllegalStateException("Cannot save subtitle to cache");
                partial = null;
                callback.complete(target, null);
            } catch (Exception error) {
                if (partial != null) partial.delete();
                callback.complete(null, error);
            } finally {
                if (api != null) api.disconnect();
                if (file != null) file.disconnect();
            }
        });
    }

    static List<Result> parse(String body) {
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        JsonArray rows = root.getAsJsonArray("data");
        List<Result> results = new ArrayList<>();
        if (rows == null) return results;
        for (JsonElement element : rows) {
            if (!element.isJsonObject()) continue;
            JsonObject attributes = element.getAsJsonObject().getAsJsonObject("attributes");
            if (attributes == null) continue;
            JsonArray files = attributes.getAsJsonArray("files");
            if (files == null) continue;
            String language = string(attributes, "language", "");
            String release = string(attributes, "release", "");
            int downloads = integer(attributes, "download_count");
            for (JsonElement file : files) {
                if (!file.isJsonObject()) continue;
                JsonObject item = file.getAsJsonObject();
                int fileId = integer(item, "file_id");
                String fileName = string(item, "file_name", "subtitle.srt");
                if (fileId > 0 && supported(fileName)) results.add(new Result(fileId, release, language, downloads, fileName));
            }
        }
        return results;
    }

    private static HttpURLConnection open(URL url, String key) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Api-Key", key);
        connection.setRequestProperty("User-Agent", "WebHTV v1.0");
        return connection;
    }

    private static Exception apiError(int status) {
        if (status == 401) return new IllegalStateException("OpenSubtitles rejected the API key (HTTP 401)");
        if (status == 429) return new IllegalStateException("OpenSubtitles rate limit reached (HTTP 429); try again later");
        return new IllegalStateException("OpenSubtitles request failed (HTTP " + status + ")");
    }

    private static String readLimited(InputStream input, int limit) throws Exception {
        try (InputStream in = input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int count;
            while ((count = in.read(buffer)) != -1) {
                total += count;
                if (total > limit) throw new IllegalStateException("Subtitle provider response is too large");
                out.write(buffer, 0, count);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static void validateSubtitle(File file, String extension) throws Exception {
        byte[] bytes = new byte[(int) Math.min(file.length(), 4096)];
        try (InputStream input = new java.io.FileInputStream(file)) {
            int read = input.read(bytes);
            if (read <= 0) throw new IllegalStateException("Downloaded subtitle is empty");
            String text = new String(bytes, 0, read, StandardCharsets.UTF_8).replace("\uFEFF", "").trim();
            String upper = text.toUpperCase(Locale.ROOT);
            if (upper.startsWith("<!DOCTYPE HTML") || upper.startsWith("<HTML")) throw new IllegalStateException("Provider returned an HTML page instead of a subtitle");
            if (extension.equals(".vtt") && !upper.startsWith("WEBVTT")) throw new IllegalStateException("Downloaded WebVTT subtitle is invalid");
            if ((extension.equals(".ass") || extension.equals(".ssa")) && !upper.contains("[SCRIPT INFO]")) throw new IllegalStateException("Downloaded ASS/SSA subtitle is invalid");
        }
    }

    private static boolean supported(String name) {
        String ext = extension(name);
        return ext.equals(".srt") || ext.equals(".vtt") || ext.equals(".ass") || ext.equals(".ssa");
    }

    private static String extension(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        for (String ext : new String[]{".srt", ".vtt", ".ass", ".ssa"}) if (lower.endsWith(ext)) return ext;
        return ".srt";
    }

    private static String safeName(String value) {
        String name = value == null ? "subtitle" : value.replaceAll("[^A-Za-z0-9._-]", "_");
        return name.length() > 64 ? name.substring(0, 64) : (name.isEmpty() ? "subtitle" : name);
    }

    private static String sha256(String value) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder();
        for (byte b : hash) out.append(String.format(Locale.ROOT, "%02x", b));
        return out.toString();
    }

    private static String string(JsonObject object, String name, String fallback) {
        JsonElement value = object.get(name);
        return value == null || value.isJsonNull() ? fallback : value.getAsString();
    }

    private static int integer(JsonObject object, String name) {
        try { return object.get(name).getAsInt(); } catch (Exception ignored) { return 0; }
    }

    private static boolean isHttps(String value) {
        try { return "https".equalsIgnoreCase(new URL(value).getProtocol()); } catch (Exception ignored) { return false; }
    }

    public static final class Result {
        public final int fileId;
        public final String title;
        public final String language;
        public final int downloadCount;
        public final String fileName;

        Result(int fileId, String title, String language, int downloadCount, String fileName) {
            this.fileId = fileId;
            this.title = title;
            this.language = language;
            this.downloadCount = downloadCount;
            this.fileName = fileName;
        }

        @Override public String toString() {
            return (language.isEmpty() ? "Unknown" : language) + " · " + (title.isEmpty() ? fileName : title) + " · " + downloadCount + " downloads";
        }
    }

    public interface Callback<T> { void complete(T result, Exception error); }
}
