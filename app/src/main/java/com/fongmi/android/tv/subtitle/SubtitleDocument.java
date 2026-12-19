package com.fongmi.android.tv.subtitle;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure Java subtitle parser used by the AI translation pipeline. */
public final class SubtitleDocument {

    private static final Pattern TTML_CUE = Pattern.compile("<p\\b([^>]*)>(.*?)</p>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern TTML_TIME = Pattern.compile("(?:^|\\s)(begin|end|dur)\\s*=\\s*[\\\"]([^\\\"]+)[\\\"]", Pattern.CASE_INSENSITIVE);
    private static final Pattern ASS_DIALOGUE = Pattern.compile("^\\s*Dialogue\\s*:\\s*(.*)$", Pattern.CASE_INSENSITIVE);

    private final List<Cue> cues;

    private SubtitleDocument(List<Cue> cues) {
        this.cues = cues;
    }

    public static SubtitleDocument parse(String input) {
        String text = normalize(input);
        if (text.indexOf("[Events]") >= 0 || containsAssDialogue(text)) return parseAss(text);
        if (TTML_CUE.matcher(text).find()) {
         SubtitleDocument ttml = parseTtml(text);
         if (!ttml.cues.isEmpty()) return ttml;
        }
        return parseSrtOrVtt(text);
    }

    public List<Cue> getCues() {
        return cues;
    }

    public String toSrt() {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < cues.size(); i++) {
            Cue cue = cues.get(i);
            out.append(i + 1).append('\n')
                    .append(cue.start).append(" --> ").append(cue.end).append('\n')
                    .append(cue.text == null ? "" : cue.text.trim()).append("\n\n");
        }
        return out.toString();
    }

    private static SubtitleDocument parseSrtOrVtt(String text) {
        List<Cue> cues = new ArrayList<>();
        String[] lines = text.split("\\n", -1);
        for (int i = 0; i < lines.length;) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.equalsIgnoreCase("WEBVTT") || line.startsWith("NOTE") || line.startsWith("STYLE") || line.startsWith("REGION")) {
                i++;
                continue;
            }
            if (!line.contains("-->")) {
                if (i + 1 < lines.length && lines[i + 1].contains("-->")) i++;
                else {
                    i++;
                    continue;
                }
            }
            String[] time = parseTimeLine(lines[i].trim());
            if (time == null) {
                i++;
                continue;
            }
            i++;
            StringBuilder body = new StringBuilder();
            while (i < lines.length && !lines[i].trim().isEmpty()) {
             if (body.length() > 0 && (parseTimeLine(lines[i].trim()) != null
                     || (isCueIndex(lines[i]) && i + 1 < lines.length && lines[i + 1].contains("-->")))) break;
             if (body.length() > 0) body.append('\n');
             body.append(cleanText(lines[i]));
             i++;
            }
            if (body.length() > 0) cues.add(new Cue(time[0], time[1], body.toString()));
        }
        return new SubtitleDocument(cues);
    }

    private static boolean isCueIndex(String value) {
 String text = value == null ? "" : value.trim();
 if (text.isEmpty()) return false;
 for (int i = 0; i < text.length(); i++) if (!Character.isDigit(text.charAt(i))) return false;
 return true;
}

private static SubtitleDocument parseAss(String text) {
        List<Cue> cues = new ArrayList<>();
        String[] lines = text.split("\\n", -1);
        int textColumn = -1;
        int startColumn = 1;
        int endColumn = 2;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.regionMatches(true, 0, "Format:", 0, 7)) {
                String[] columns = line.substring(7).split(",");
                for (int i = 0; i < columns.length; i++) {
                    String name = columns[i].trim().toLowerCase(Locale.ROOT);
                    if (name.equals("start")) startColumn = i;
                    else if (name.equals("end")) endColumn = i;
                    else if (name.equals("text")) textColumn = i;
                }
                continue;
            }
            Matcher matcher = ASS_DIALOGUE.matcher(raw);
            if (!matcher.matches()) continue;
            String[] fields = matcher.group(1).split(",", -1);
            if (fields.length < 3) continue;
            int actualTextColumn = textColumn >= 0 ? textColumn : fields.length - 1;
            if (startColumn >= fields.length || endColumn >= fields.length || actualTextColumn >= fields.length) continue;
            String start = assTime(fields[startColumn]);
            String end = assTime(fields[endColumn]);
            String body = fields[actualTextColumn];
            // If a non-standard ASS format has extra columns after Text, retain them in the text.
            for (int i = actualTextColumn + 1; i < fields.length; i++) body += "," + fields[i];
            body = cleanText(body.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " "));
            if (!body.trim().isEmpty()) cues.add(new Cue(start, end, body));
        }
        return new SubtitleDocument(cues);
    }

    private static SubtitleDocument parseTtml(String text) {
        List<Cue> cues = new ArrayList<>();
        Matcher matcher = TTML_CUE.matcher(text);
        while (matcher.find()) {
            String attrs = matcher.group(1);
            String start = attribute(attrs, "begin");
            String end = attribute(attrs, "end");
            if (end == null) {
                String dur = attribute(attrs, "dur");
                if (dur != null && start != null) end = addTime(start, dur);
            }
            if (start == null || end == null) continue;
            String body = cleanText(matcher.group(2).replaceAll("<br\\s*/?>", "\n"));
            if (!body.trim().isEmpty()) cues.add(new Cue(toSrtTime(start), toSrtTime(end), body));
        }
        return new SubtitleDocument(cues);
    }

    private static String[] parseTimeLine(String line) {
        int arrow = line.indexOf("-->");
        if (arrow < 0) return null;
        String start = line.substring(0, arrow).trim();
        String end = line.substring(arrow + 3).trim();
        int space = end.indexOf(' ');
        if (space > 0) end = end.substring(0, space);
        return new String[]{toSrtTime(start), toSrtTime(end)};
    }

    private static String toSrtTime(String value) {
        String s = value == null ? "" : value.trim();
        if (s.endsWith("s") && s.indexOf(':') < 0) {
            try {
                long millis = Math.round(Double.parseDouble(s.substring(0, s.length() - 1)) * 1000);
                return millisToTime(millis);
            } catch (NumberFormatException ignored) {
                return s;
            }
        }
        if (s.matches("\\d{1,2}:\\d{2}\\.\\d{1,3}")) s = "00:" + s;
        if (s.matches("\\d{1,2}:\\d{2}:\\d{2}\\.\\d{1,3}")) {
            int dot = s.lastIndexOf('.');
            String fraction = (s.substring(dot + 1) + "000").substring(0, 3);
            s = s.substring(0, dot) + "," + fraction;
        }
        if (s.matches("\\d{1,2}:\\d{2}:\\d{2},\\d{1,3}")) {
            int first = s.indexOf(':');
            if (first == 1) s = "0" + s;
            int comma = s.lastIndexOf(',');
            String fraction = (s.substring(comma + 1) + "000").substring(0, 3);
            s = s.substring(0, comma + 1) + fraction;
        }
        return s;
    }

    private static String assTime(String value) {
        String s = value == null ? "" : value.trim();
        String[] p = s.split(":");
        if (p.length != 3) return toSrtTime(value);
        String[] sec = p[2].split("\\.");
        String millis = (sec.length > 1 ? sec[1] + "0" : "000");
        try {
            return String.format(Locale.ROOT, "%02d:%02d:%02d,%03d", Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(sec[0]), Integer.parseInt(millis.substring(0, 3)));
        } catch (NumberFormatException e) {
            return toSrtTime(value);
        }
    }

    private static String addTime(String start, String duration) {
        try {
            long a = parseMillis(start);
            long b = parseMillis(duration);
            return millisToTime(a + b);
        } catch (Exception e) {
            return toSrtTime(start);
        }
    }

    private static long parseMillis(String value) {
        String s = value.trim();
        if (s.endsWith("s") && s.indexOf(':') < 0) return Math.round(Double.parseDouble(s.substring(0, s.length() - 1)) * 1000);
        String[] p = s.replace(',', '.').split(":");
        if (p.length == 3) return (Long.parseLong(p[0]) * 3600 + Long.parseLong(p[1]) * 60) * 1000 + Math.round(Double.parseDouble(p[2]) * 1000);
if (p.length == 2) return Long.parseLong(p[0]) * 60 * 1000 + Math.round(Double.parseDouble(p[1]) * 1000);
        return Math.round(Double.parseDouble(s) * 1000);
    }

    private static String millisToTime(long millis) {
        long hours = millis / 3600000;
        millis %= 3600000;
        long minutes = millis / 60000;
        millis %= 60000;
        long seconds = millis / 1000;
        return String.format(Locale.ROOT, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis % 1000);
    }

    private static String attribute(String attrs, String name) {
        Matcher m = Pattern.compile("(?:^|\\s)" + name + "\\s*=\\s*(['\\\"])(.*?)\\1", Pattern.CASE_INSENSITIVE).matcher(attrs);
        return m.find() ? m.group(2) : null;
    }

    private static String cleanText(String text) {
        if (text == null) return "";
        return text.replaceAll("\\{[^}]*}", "")
                .replaceAll("<[^>]+>", "")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .trim();
    }

    private static boolean containsAssDialogue(String text) {
        for (String line : text.split("\\n")) if (ASS_DIALOGUE.matcher(line).matches()) return true;
        return false;
    }

    private static String normalize(String input) {
        return (input == null ? "" : input).replace("\r\n", "\n").replace("\r", "\n").replace("\uFEFF", "");
    }

    public static final class Cue {
        private final String start;
        private final String end;
        private String text;

        private Cue(String start, String end, String text) {
            this.start = start;
            this.end = end;
            this.text = text;
        }

        public String getText() {
            return text;
        }

        public void setText(String text) {
            this.text = text;
        }
    }
}
