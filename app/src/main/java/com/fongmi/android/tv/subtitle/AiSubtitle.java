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

/**
 * Translates a local subtitle file with an OpenAI-compatible chat-completions API.
 * The result is written to the subtitle cache as a new SRT file so it can be
 * loaded like any other external subtitle.
 */
public final class AiSubtitle {

    private static final String PREFS = "ai_subtitle";
    private static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    private static final String DEFAULT_MODEL = "gpt-4o-mini";
    private static final String DEFAULT_TARGET = "Simplified Chinese";
    private static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final int BATCH = 40;
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    private AiSubtitle() {
    }

    public static String baseUrl(Context c) {
        return prefs(c).getString("base_url", DEFAULT_BASE_URL).trim();
    }

    public static String apiKey(Context c) {
        return prefs(c).getString("api_key", "").trim();
    }

    public static String model(Context c) {
        return prefs(c).getString("model", DEFAULT_MODEL).trim();
    }

    public static String targetLang(Context c) {
        return prefs(c).getString("target_lang", DEFAULT_TARGET).trim();
    }

    public static void save(Context c, String baseUrl, String apiKey, String model, String targetLang) {
        prefs(c).edit()
                .putString("base_url", baseUrl == null ? "" : baseUrl.trim())
                .putString("api_key", apiKey == null ? "" : apiKey.trim())
                .putString("model", model == null ? "" : model.trim())
                .putString("target_lang", targetLang == null ? "" : targetLang.trim())
                .apply();
    }

    private static android.content.SharedPreferences prefs(Context c) {
        Context ctx = c == null ? App.get() : c;
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static void translate(Context c, File source, Callback<File> callback) {
        final Context app = (c == null ? App.get() : c).getApplicationContext();
        EXECUTOR.execute(() -> {
            File partial = null;
            try {
                String key = apiKey(app);
                if (TextUtils.isEmpty(key)) throw new IllegalStateException("请先在 AI 字幕设置中填写 API Key");
                String base = baseUrl(app);
                if (TextUtils.isEmpty(base)) base = DEFAULT_BASE_URL;
                String model = model(app);
                if (TextUtils.isEmpty(model)) model = DEFAULT_MODEL;
                String target = targetLang(app);
                if (TextUtils.isEmpty(target)) target = DEFAULT_TARGET;
                if (source == null || !source.exists()) throw new IllegalArgumentException("字幕文件不存在");
                if (source.length() > MAX_FILE_BYTES) throw new IllegalStateException("字幕文件超过 8 MB");

                String text = readAll(source);
                List<Cue> cues = parse(text);
                if (cues.isEmpty()) throw new IllegalStateException("字幕文件中没有可翻译的文本");

                for (int from = 0; from < cues.size(); from += BATCH) {
                    int to = Math.min(cues.size(), from + BATCH);
                    List<String> src = new ArrayList<>();
                    for (int i = from; i < to; i++) src.add(cues.get(i).text);
                    List<String> dst = request(base, key, model, target, src);
                    for (int i = from; i < to; i++) {
                        String t = dst.get(i - from);
                        cues.get(i).text = TextUtils.isEmpty(t) ? cues.get(i).text : t;
                    }
                }

                File dir = new File(Path.cache(), "subtitles");
                if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("无法创建字幕缓存目录");
                String name = safeName(source.getName()) + "-" + sha256(source.getAbsolutePath() + key + target).substring(0, 12) + ".srt";
                File out = new File(dir, name);
                partial = new File(dir, name + ".part");
                writeAll(partial, toSrt(cues));
                if (out.exists() && !out.delete()) throw new IllegalStateException("无法覆盖已缓存的字幕");
                if (!partial.renameTo(out)) throw new IllegalStateException("无法保存翻译后的字幕");
                partial = null;
                callback.complete(out, null);
            } catch (Exception e) {
                if (partial != null) partial.delete();
                callback.complete(null, e);
            }
        });
    }

    private static List<String> request(String base, String key, String model, String target, List<String> src) throws Exception {
        String url = base.endsWith("/") ? base + "chat/completions" : base + "/chat/completions";
        JsonArray input = new JsonArray();
        for (String s : src) input.add(s == null ? "" : s);
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("temperature", 0.2);
        JsonArray messages = new JsonArray();
        JsonObject sys = new JsonObject();
        sys.addProperty("role", "system");
        sys.addProperty("content", "You are a subtitle translator. Translate each line into " + target + ". Return ONLY a JSON array of translated strings, with exactly the same number of items and in the same order as the input. No numbering, no notes, no markdown.");
        messages.add(sys);
        JsonObject usr = new JsonObject();
        usr.addProperty("role", "user");
        usr.addProperty("content", input.toString());
        messages.add(usr);
        body.add("messages", messages);
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);

        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + key);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            int status = conn.getResponseCode();
            String resp = readLimited(status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (status < 200 || status >= 300) throw new IllegalStateException("翻译接口错误 (HTTP " + status + "): " + clip(resp, 160));
            JsonObject root = JsonParser.parseString(resp).getAsJsonObject();
            JsonArray choices = root.getAsJsonArray("choices");
            if (choices == null || choices.size() == 0) throw new IllegalStateException("翻译接口未返回内容");
            JsonElement msg = choices.get(0).getAsJsonObject().get("message");
            if (msg == null || !msg.isJsonObject()) throw new IllegalStateException("翻译接口返回格式异常");
            JsonElement contentEl = msg.getAsJsonObject().get("content");
            if (contentEl == null || contentEl.isJsonNull()) throw new IllegalStateException("翻译接口返回内容为空");
            return parseArray(contentEl.getAsString(), src.size());
        } finally {
            conn.disconnect();
        }
    }

    private static List<String> parseArray(String content, int expected) {
        List<String> out = new ArrayList<>();
        String s = content == null ? "" : content.trim();
        int start = s.indexOf('[');
        int end = s.lastIndexOf(']');
        if (start >= 0 && end > start) {
            String json = s.substring(start, end + 1);
            try {
                JsonArray arr = JsonParser.parseString(json).getAsJsonArray();
                for (JsonElement e : arr) out.add(e.isJsonPrimitive() ? e.getAsString() : "");
            } catch (Exception ignored) {
                out.clear();
            }
        }
        if (out.isEmpty()) {
            for (String line : s.split("\n")) {
                String t = line.trim().replaceFirst("^\\d+[.)、]\\s*", "").trim();
                if (!t.isEmpty()) out.add(t);
            }
        }
        List<String> result = new ArrayList<>();
        for (int i = 0; i < expected; i++) result.add(i < out.size() ? out.get(i) : "");
        return result;
    }

    private static List<Cue> parse(String text) {
        List<Cue> cues = new ArrayList<>();
        String normalized = text.replace("\r\n", "\n").replace("\r", "\n").replace("\uFEFF", "");
        String[] lines = normalized.split("\n");
        int i = 0;
        int index = 1;
        while (i < lines.length) {
            String line = lines[i].trim();
            String upper = line.toUpperCase(Locale.ROOT);
            if (line.isEmpty() || upper.startsWith("WEBVTT") || upper.startsWith("NOTE") || upper.startsWith("STYLE") || upper.startsWith("REGION")) {
                i++;
                continue;
            }
            if (isDigits(line) && i + 1 < lines.length && lines[i + 1].contains("-->")) {
                i++;
                line = lines[i].trim();
            }
            if (!line.contains("-->")) {
                i++;
                continue;
            }
            String time = toSrtTime(line);
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < lines.length && !lines[i].trim().isEmpty()) {
                String t = lines[i].trim();
                if (sb.length() > 0) sb.append(' ');
                sb.append(t);
                i++;
            }
            if (sb.length() > 0) cues.add(new Cue(index++, time, sb.toString()));
        }
        return cues;
    }

    private static String toSrtTime(String line) {
        int arrow = line.indexOf("-->");
        if (arrow < 0) return line;
        String start = line.substring(0, arrow).trim();
        String end = line.substring(arrow + 3).trim();
        int sp = end.indexOf(' ');
        if (sp > 0) end = end.substring(0, sp).trim();
        return start.replace('.', ',') + " --> " + end.replace('.', ',');
    }

    private static String toSrt(List<Cue> cues) {
        StringBuilder sb = new StringBuilder();
        for (Cue cue : cues) {
            sb.append(cue.index).append('\n')
                    .append(cue.time).append('\n')
                    .append(cue.text == null ? "" : cue.text).append("\n\n");
        }
        return sb.toString();
    }

    private static boolean isDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) if (!Character.isDigit(s.charAt(i))) return false;
        return true;
    }

    private static String readAll(File f) throws Exception {
        try (InputStream in = new FileInputStream(f); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }

    private static String readLimited(InputStream in) throws Exception {
        if (in == null) return "";
        try (InputStream i = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = i.read(buf)) != -1) {
                total += n;
                if (total > MAX_RESPONSE_BYTES) throw new IllegalStateException("翻译接口响应过大");
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        }
    }

    private static void writeAll(File f, String s) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        s = s.trim();
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static String safeName(String v) {
        String n = v == null ? "subtitle" : v.replaceAll("[^A-Za-z0-9._-]", "_");
        return n.length() > 64 ? n.substring(0, 64) : (n.isEmpty() ? "subtitle" : n);
    }

    private static String sha256(String v) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(v.getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder();
        for (byte b : hash) out.append(String.format(Locale.ROOT, "%02x", b));
        return out.toString();
    }

    private static final class Cue {
        final int index;
        final String time;
        String text;

        Cue(int index, String time, String text) {
            this.index = index;
            this.time = time;
            this.text = text;
        }
    }

    public interface Callback<T> {
        void complete(T result, Exception error);
    }
}
