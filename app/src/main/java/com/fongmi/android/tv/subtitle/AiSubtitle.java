package com.fongmi.android.tv.subtitle;

import android.content.Context;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.github.catvod.utils.Path;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Translates a local SRT/VTT/ASS/SSA/TTML subtitle with an OpenAI-compatible API. */
public final class AiSubtitle {

    private static final String PREFS = "ai_subtitle";
    private static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    private static final String DEFAULT_MODEL = "gpt-4o-mini";
    private static final String DEFAULT_TARGET = "Simplified Chinese";
    private static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final int BATCH_SIZE = 20;
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    private AiSubtitle() {
    }

    public static String baseUrl(Context context) {
        return prefs(context).getString("base_url", DEFAULT_BASE_URL).trim();
    }

    public static String apiKey(Context context) {
        return prefs(context).getString("api_key", "").trim();
    }

    public static String model(Context context) {
        return prefs(context).getString("model", DEFAULT_MODEL).trim();
    }

    public static String targetLang(Context context) {
        return prefs(context).getString("target_lang", DEFAULT_TARGET).trim();
    }

    public static void save(Context context, String baseUrl, String apiKey, String model, String targetLang) {
        prefs(context).edit()
                .putString("base_url", baseUrl == null ? "" : baseUrl.trim())
                .putString("api_key", apiKey == null ? "" : apiKey.trim())
                .putString("model", model == null ? "" : model.trim())
                .putString("target_lang", targetLang == null ? "" : targetLang.trim())
                .apply();
    }

    private static android.content.SharedPreferences prefs(Context context) {
        Context app = context == null ? App.get() : context;
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static void translate(Context context, File source, Callback<File> callback) {
        final Context app = (context == null ? App.get() : context).getApplicationContext();
        EXECUTOR.execute(() -> {
            File partial = null;
            try {
                if (source == null || !source.isFile() || !source.canRead()) {
                    throw new IllegalArgumentException("字幕文件不存在或无法读取");
                }
                if (source.length() == 0) throw new IllegalArgumentException("字幕文件为空");
                if (source.length() > MAX_FILE_BYTES) throw new IllegalStateException("字幕文件超过 8 MB");

                String base = baseUrl(app);
                if (TextUtils.isEmpty(base)) base = DEFAULT_BASE_URL;
                String model = model(app);
                if (TextUtils.isEmpty(model)) model = DEFAULT_MODEL;
                String target = targetLang(app);
                if (TextUtils.isEmpty(target)) target = DEFAULT_TARGET;

                SubtitleDocument document = SubtitleDocument.parse(readAll(source));
                if (document.getCues().isEmpty()) {
                    throw new IllegalStateException("无法识别字幕格式，支持 SRT、VTT、ASS、SSA 和 TTML");
                }

                String key = apiKey(app);
                for (int from = 0; from < document.getCues().size(); from += BATCH_SIZE) {
                    int to = Math.min(document.getCues().size(), from + BATCH_SIZE);
                    List<String> input = new ArrayList<>();
                    for (int i = from; i < to; i++) input.add(document.getCues().get(i).getText());
                    List<String> translated = request(base, key, model, target, input);
                    if (translated.size() != input.size()) {
                        throw new IllegalStateException("翻译接口返回字幕数量不一致");
                    }
                    for (int i = from; i < to; i++) {
                        String value = translated.get(i - from);
                        if (TextUtils.isEmpty(value)) throw new IllegalStateException("翻译接口返回了空字幕");
                        document.getCues().get(i).setText(value.trim());
                    }
                }

                File directory = new File(Path.cache(), "subtitles");
                if (!directory.exists() && !directory.mkdirs()) throw new IllegalStateException("无法创建字幕缓存目录");
                String identity = source.getAbsolutePath() + ':' + source.length() + ':' + source.lastModified() + ':' + base + ':' + model + ':' + target;
                String outputName = safeName(source.getName()) + "-ai-" + sha256(identity).substring(0, 12) + ".srt";
                File output = new File(directory, outputName);
                partial = new File(directory, outputName + ".part");
                writeAll(partial, document.toSrt());
                if (output.exists() && !output.delete()) throw new IllegalStateException("无法覆盖已缓存字幕");
                if (!partial.renameTo(output)) throw new IllegalStateException("无法保存翻译后的字幕");
                partial = null;
                callback.complete(output, null);
            } catch (Exception error) {
                if (partial != null) partial.delete();
                callback.complete(null, error);
            }
        });
    }

    private static List<String> request(String base, String key, String model, String target, List<String> source) throws Exception {
        JsonArray input = new JsonArray();
        for (String value : source) input.add(value == null ? "" : value);

        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("temperature", 0.1);
        JsonArray messages = new JsonArray();
        JsonObject system = new JsonObject();
        system.addProperty("role", "system");
        system.addProperty("content", "You translate subtitles accurately into " + target + ". Keep names, numbers, punctuation and line breaks natural. Return ONLY a JSON array of strings with exactly " + source.size() + " items, in the same order. Do not add markdown or commentary.");
        messages.add(system);
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", input.toString());
        messages.add(user);
        body.add("messages", messages);

        HttpURLConnection connection = (HttpURLConnection) new URL(endpoint(base)).openConnection();
        try {
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(90000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (!TextUtils.isEmpty(key)) connection.setRequestProperty("Authorization", "Bearer " + key);
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(payload);
            }
            int status = connection.getResponseCode();
            String response = readLimited(status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream());
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("翻译接口错误 (HTTP " + status + "): " + errorMessage(response));
            }
            JsonObject root = JsonParser.parseString(response).getAsJsonObject();
            JsonArray choices = root.getAsJsonArray("choices");
            if (choices == null || choices.size() == 0) throw new IllegalStateException("翻译接口未返回 choices");
            JsonObject message = choices.get(0).getAsJsonObject().getAsJsonObject("message");
            if (message == null || !message.has("content")) throw new IllegalStateException("翻译接口返回格式异常");
            return parseTranslations(message.get("content"), source.size());
        } finally {
            connection.disconnect();
        }
    }

    static List<String> parseTranslations(JsonElement content, int expected) {
        String value;
        if (content != null && content.isJsonArray()) {
            StringBuilder joined = new StringBuilder();
            for (JsonElement item : content.getAsJsonArray()) {
                if (item.isJsonPrimitive()) joined.append(item.getAsString());
                else if (item.isJsonObject() && item.getAsJsonObject().has("text")) joined.append(item.getAsJsonObject().get("text").getAsString());
            }
            value = joined.toString();
        } else {
            value = content == null || content.isJsonNull() ? "" : content.getAsString();
        }
        String trimmed = value.trim();
        int start = trimmed.indexOf('[');
        int end = trimmed.lastIndexOf(']');
        if (start >= 0 && end > start) {
            try {
                JsonArray array = JsonParser.parseString(trimmed.substring(start, end + 1)).getAsJsonArray();
                List<String> result = new ArrayList<>();
                for (JsonElement element : array) result.add(element.isJsonPrimitive() ? element.getAsString() : "");
                if (result.size() == expected) return result;
            } catch (Exception ignored) {
                // Fall through to the line-based fallback for providers that wrap JSON in prose.
            }
        }
        List<String> lines = new ArrayList<>();
        for (String line : trimmed.replace("```json", "").replace("```", "").split("\\n")) {
            String item = line.trim().replaceFirst("^\\s*\\d+[.)、:]\\s*", "");
            if (!item.isEmpty()) lines.add(item);
        }
        if (lines.size() != expected) throw new IllegalStateException("翻译接口返回格式异常，期望 " + expected + " 条，实际 " + lines.size() + " 条");
        return lines;
    }

    private static String endpoint(String base) {
        String value = base.trim();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        if (value.endsWith("/chat/completions")) return value;
        return value + "/chat/completions";
    }

    private static String errorMessage(String response) {
        try {
            JsonObject root = JsonParser.parseString(response).getAsJsonObject();
            JsonObject error = root.getAsJsonObject("error");
            if (error != null && error.has("message")) return clip(error.get("message").getAsString(), 240);
        } catch (Exception ignored) {
            // Use the raw response below.
        }
        return clip(response, 240);
    }

    private static String readAll(File file) throws Exception {
        try (InputStream input = new FileInputStream(file); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return output.toString("UTF-8");
        }
    }

    private static String readLimited(InputStream input) throws Exception {
        if (input == null) return "";
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            int total = 0;
            while ((count = stream.read(buffer)) != -1) {
                total += count;
                if (total > MAX_RESPONSE_BYTES) throw new IllegalStateException("翻译接口响应过大");
                output.write(buffer, 0, count);
            }
            return output.toString("UTF-8");
        }
    }

    private static void writeAll(File file, String value) throws Exception {
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(value.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String safeName(String value) {
        String name = value == null ? "subtitle" : value.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.length() > 64) name = name.substring(0, 64);
        return name.isEmpty() ? "subtitle" : name;
    }

    private static String clip(String value, int max) {
        if (value == null) return "";
        value = value.trim();
        return value.length() > max ? value.substring(0, max) : value;
    }

    private static String sha256(String value) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder output = new StringBuilder();
        for (byte item : hash) output.append(String.format(Locale.ROOT, "%02x", item));
        return output.toString();
    }

    public interface Callback<T> {
        void complete(T result, Exception error);
    }
}
