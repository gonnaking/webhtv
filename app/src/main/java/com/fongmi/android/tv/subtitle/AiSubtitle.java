package com.fongmi.android.tv.subtitle;

import android.content.Context;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.github.catvod.utils.Path;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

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

/** Translates local SRT/VTT/ASS/SSA/TTML subtitle files through an OpenAI-compatible API. */
public final class AiSubtitle {

    private static final String PREFS = "ai_subtitle";
    private static final String DEFAULT_BASE_URL = "https://magpie.kingwangziyong.eu.org/v1";
    private static final String DEFAULT_MODEL = "group/smart-split";
    private static final String MAGPIE_BASE_URL = "https://magpie.kingwangziyong.eu.org/v1";
    private static final String MAGPIE_MODEL = "group/smart-split";
    private static final String DEFAULT_TARGET = "Simplified Chinese";
    private static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_BATCH_CUES = 12;
    private static final int MAX_BATCH_CHARS = 6000;
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    private AiSubtitle() {
    }

    public static String baseUrl(Context context) {
        return prefs(context).getString("base_url", DEFAULT_BASE_URL).trim();
    }

    public static String apiKey(Context context) {
        return prefs(context).getString("api_key", "").trim();
    }

    public static String magpieBaseUrl() {
        return MAGPIE_BASE_URL;
    }

    public static String magpieModel() {
        return MAGPIE_MODEL;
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
        Context app = context == null ? App.get() : context.getApplicationContext();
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
                String sourceText = readAll(source);

                SubtitleDocument document = SubtitleDocument.parse(sourceText);
                if (document.getCues().isEmpty()) {
                    throw new IllegalStateException("无法识别字幕格式，支持 SRT、VTT、ASS、SSA 和 TTML");
                }

                String identity = sha256(sourceText + "\n" + endpoint(base) + "\n" + model + "\n" + target);
                File directory = new File(Path.cache(), "subtitles");
                if (!directory.exists() && !directory.mkdirs()) throw new IllegalStateException("无法创建字幕缓存目录");
                String outputName = safeName(source.getName() + "-ai-" + identity.substring(0, 12) + ".srt");
                File output = new File(directory, outputName);
                if (output.isFile() && output.length() > 0) {
                    callback.complete(output, null);
                    return;
                }

                for (int from = 0; from < document.getCues().size();) {
                    int to = nextBatch(document, from);
                    List<String> input = new ArrayList<>();
                    for (int i = from; i < to; i++) input.add(document.getCues().get(i).getText());
                    List<String> translated = request(base, apiKey(app), model, target, input);
                    if (translated.size() != input.size()) throw new IllegalStateException("翻译接口返回字幕数量不一致");
                    for (int i = 0; i < input.size(); i++) {
                        String value = translated.get(i);
                        if (TextUtils.isEmpty(value)) throw new IllegalStateException("翻译接口返回了空字幕（第 " + (from + i + 1) + " 条）");
                        document.getCues().get(from + i).setText(value.trim());
                    }
                    from = to;
                }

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

    private static int nextBatch(SubtitleDocument document, int from) {
        int to = from;
        int chars = 0;
        while (to < document.getCues().size() && to - from < MAX_BATCH_CUES) {
            String text = document.getCues().get(to).getText();
            int size = text == null ? 0 : text.length();
            if (to > from && chars + size > MAX_BATCH_CHARS) break;
            chars += size;
            to++;
        }
        return Math.max(from + 1, to);
    }

    private static List<String> request(String base, String key, String model, String target, List<String> source) throws Exception {
        JsonObject input = new JsonObject();
        for (int i = 0; i < source.size(); i++) input.addProperty(String.valueOf(i), source.get(i) == null ? "" : source.get(i));

        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("temperature", 0.1);
        body.addProperty("stream", true);
        JsonArray messages = new JsonArray();
        JsonObject system = new JsonObject();
        system.addProperty("role", "system");
        system.addProperty("content", "You are a professional subtitle translator. Translate every value into " + target + ". "
                + "Use the surrounding entries as context. Keep the meaning, tone, names, numbers and punctuation accurate. "
                + "Preserve each value's newline count and do not merge or split entries. "
                + "Return ONLY one JSON object whose numeric keys are exactly the input keys (0 to " + (source.size() - 1)
                + ") and whose string values are the translations. Do not add markdown, explanations, or missing keys.");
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
            connection.setRequestProperty("Accept", "text/event-stream");
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("User-Agent", "WebHTV AI Subtitle");
            if (!TextUtils.isEmpty(key)) connection.setRequestProperty("Authorization", "Bearer " + key);
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(payload);
            }
            int status = connection.getResponseCode();
            String response = readLimited(status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream());
            if (status < 200 || status >= 300) throw new IllegalStateException("翻译接口错误 (HTTP " + status + "): " + errorMessage(response));
            JsonObject root = JsonParser.parseString(readStreamContent(response)).getAsJsonObject();
            JsonArray choices = root.getAsJsonArray("choices");
            if (choices == null || choices.size() == 0) throw new IllegalStateException("翻译接口未返回 choices");
            JsonObject choice = choices.get(0).getAsJsonObject();
            JsonElement message = choice.get("message");
            JsonElement content = message != null && message.isJsonObject() ? message.getAsJsonObject().get("content") : null;
            if (content == null || content.isJsonNull()) content = choice.get("text");
            if (content == null || content.isJsonNull()) throw new IllegalStateException("翻译接口返回内容为空");
            return parseTranslations(content, source.size());
        } finally {
            connection.disconnect();
        }
    }

    private static String readStreamContent(String response) {
        if (response == null || response.trim().isEmpty()) return response;
        if (!response.contains("data:")) return response;
        StringBuilder content = new StringBuilder();
        for (String line : response.split("\\r?\\n")) {
            line = line.trim();
            if (!line.startsWith("data:")) continue;
            String data = line.substring(5).trim();
            if ("[DONE]".equals(data)) break;
            try {
                JsonObject event = JsonParser.parseString(data).getAsJsonObject();
                JsonElement error = event.get("error");
                if (error != null && error.isJsonObject() && error.getAsJsonObject().has("message")) {
                    throw new IllegalStateException(error.getAsJsonObject().get("message").getAsString());
                }
                JsonArray choices = event.getAsJsonArray("choices");
                if (choices == null || choices.size() == 0) continue;
                JsonObject choice = choices.get(0).getAsJsonObject();
                JsonElement delta = choice.get("delta");
                JsonElement part = delta != null && delta.isJsonObject() ? delta.getAsJsonObject().get("content") : null;
                if (part == null || part.isJsonNull()) {
                    JsonElement message = choice.get("message");
                    part = message != null && message.isJsonObject() ? message.getAsJsonObject().get("content") : null;
                }
                if (part != null && !part.isJsonNull()) content.append(part.getAsString());
            } catch (IllegalStateException error) {
                throw error;
            } catch (Exception ignored) {
                // Ignore keep-alive or provider-specific SSE events.
            }
        }
        if (content.length() == 0) throw new IllegalStateException("翻译接口未返回内容");
        JsonObject result = new JsonObject();
        JsonArray choices = new JsonArray();
        JsonObject choice = new JsonObject();
        JsonObject message = new JsonObject();
        message.addProperty("content", content.toString());
        choice.add("message", message);
        choices.add(choice);
        result.add("choices", choices);
        return result.toString();
    }

    static List<String> parseTranslations(JsonElement content, int expected) {
     if (content == null || content.isJsonNull() || expected <= 0) throw new IllegalStateException("翻译接口返回内容为空");
     // OpenAI-compatible multimodal responses may split one textual content value into parts.
     if (content.isJsonArray()) {
      StringBuilder joined = new StringBuilder();
      boolean parts = true;
      for (JsonElement item : content.getAsJsonArray()) {
       if (!item.isJsonObject() || !item.getAsJsonObject().has("type") || !item.getAsJsonObject().has("text")) {
        parts = false;
        break;
       }
       joined.append(item.getAsJsonObject().get("text").getAsString());
      }
      if (parts) content = new JsonPrimitive(joined.toString());
     }
     JsonElement parsed = content;
     String raw = content.isJsonPrimitive() ? content.getAsString().trim() : content.toString();
        if (content.isJsonPrimitive()) parsed = parseJsonFragment(raw);
        List<String> result = translationsFromJson(parsed, expected);
        if (result != null) return result;

        String plain = raw.replace("```json", "").replace("```", "").trim();
        if (expected == 1 && !plain.isEmpty()) {
            List<String> one = new ArrayList<>();
            one.add(plain);
            return one;
        }
        List<String> lines = new ArrayList<>();
        for (String line : plain.split("\\n", -1)) {
            String item = line.trim().replaceFirst("^\\s*\\d+[.)、:]\\s*", "");
            if (!item.isEmpty()) lines.add(item);
        }
        if (lines.size() == expected) return lines;
        throw new IllegalStateException("翻译接口返回格式异常，期望 " + expected + " 条，实际 " + lines.size() + " 条");
    }

    private static JsonElement parseJsonFragment(String raw) {
        try {
            return JsonParser.parseString(raw);
        } catch (Exception ignored) {
            int objectStart = raw.indexOf('{');
            int objectEnd = raw.lastIndexOf('}');
            if (objectStart >= 0 && objectEnd > objectStart) {
                try {
                    return JsonParser.parseString(raw.substring(objectStart, objectEnd + 1));
                } catch (Exception ignoredObject) {
                    // Try an array below.
                }
            }
            int arrayStart = raw.indexOf('[');
            int arrayEnd = raw.lastIndexOf(']');
            if (arrayStart >= 0 && arrayEnd > arrayStart) {
                try {
                    return JsonParser.parseString(raw.substring(arrayStart, arrayEnd + 1));
                } catch (Exception ignoredArray) {
                    // Caller will report a format error with the expected count.
                }
            }
            return null;
        }
    }

    private static List<String> translationsFromJson(JsonElement element, int expected) {
        if (element == null || element.isJsonNull()) return null;
        if (element.isJsonObject()) {
            JsonObject object = element.getAsJsonObject();
            for (String wrapper : new String[]{"translations", "items", "results"}) {
                List<String> values = translationsFromJson(object.get(wrapper), expected);
                if (values != null) return values;
            }
            for (int base : new int[]{0, 1}) {
                List<String> values = new ArrayList<>();
                boolean complete = true;
                for (int i = 0; i < expected; i++) {
                    JsonElement value = object.get(String.valueOf(i + base));
                    if (value == null || value.isJsonNull()) {
                        complete = false;
                        break;
                    }
                    values.add(value.isJsonObject() && value.getAsJsonObject().has("text")
                            ? value.getAsJsonObject().get("text").getAsString() : value.getAsString());
                }
                if (complete) return values;
            }
            return null;
        }
        if (!element.isJsonArray()) return null;
        List<String> values = new ArrayList<>();
        for (JsonElement item : element.getAsJsonArray()) {
            if (item == null || item.isJsonNull()) return null;
            if (item.isJsonObject() && item.getAsJsonObject().has("text")) values.add(item.getAsJsonObject().get("text").getAsString());
            else if (item.isJsonPrimitive()) values.add(item.getAsString());
            else return null;
        }
        return values.size() == expected ? values : null;
    }

    private static String endpoint(String base) {
        String value = base == null ? "" : base.trim();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        return value.endsWith("/chat/completions") ? value : value + "/chat/completions";
    }

    private static String errorMessage(String response) {
        try {
            JsonObject root = JsonParser.parseString(response).getAsJsonObject();
            JsonObject error = root.getAsJsonObject("error");
            if (error != null && error.has("message")) return clip(error.get("message").getAsString(), 240);
        } catch (Exception ignored) {
            // Use the bounded raw response below.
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
            int total = 0;
            int count;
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
        if (name.length() > 96) name = name.substring(0, 96);
        return name.isEmpty() ? "subtitle" : name;
    }

    private static String clip(String value, int max) {
        if (value == null) return "";
        value = value.trim();
        return value.length() > max ? value.substring(0, max) + "…" : value;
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
