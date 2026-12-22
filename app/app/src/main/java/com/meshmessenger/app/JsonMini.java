package com.meshmessenger.app;

import java.util.Locale;

// Tiny JSON read/write helpers for the offline locked-groups
// bundle and the on-phone locked store.  No network code here:
// locked groups connect over the Meshtastic mesh only.
public final class JsonMini {
    private JsonMini() {
    }

    public static String jsonEscape(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.toString();
    }

    // First string value for "key" in a JSON object/array text, or "".
    public static String jsonString(String json, String key) {
        if (json == null) {
            return "";
        }
        String needle = "\"" + key + "\"";
        int from = 0;
        while (true) {
            int at = json.indexOf(needle, from);
            if (at < 0) {
                return "";
            }
            int colon = json.indexOf(':', at + needle.length());
            if (colon < 0) {
                return "";
            }
            int i = colon + 1;
            while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
                i++;
            }
            if (i < json.length() && json.charAt(i) == '"') {
                return readJsonString(json, i);
            }
            from = at + needle.length();
        }
    }

    public static long jsonLong(String json, String key, long fallback) {
        if (json == null) {
            return fallback;
        }
        String needle = "\"" + key + "\"";
        int at = json.indexOf(needle);
        if (at < 0) {
            return fallback;
        }
        int colon = json.indexOf(':', at + needle.length());
        if (colon < 0) {
            return fallback;
        }
        int i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        int start = i;
        if (i < json.length() && json.charAt(i) == '-') {
            i++;
        }
        while (i < json.length() && Character.isDigit(json.charAt(i))) {
            i++;
        }
        if (i == start) {
            return fallback;
        }
        try {
            return Long.parseLong(json.substring(start, i));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static String readJsonString(String json, int quoteAt) {
        StringBuilder out = new StringBuilder();
        int i = quoteAt + 1;
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '"') {
                break;
            }
            if (c == '\\' && i + 1 < json.length()) {
                char e = json.charAt(i + 1);
                switch (e) {
                    case 'n': out.append('\n'); i += 2; break;
                    case 'r': out.append('\r'); i += 2; break;
                    case 't': out.append('\t'); i += 2; break;
                    case 'b': out.append('\b'); i += 2; break;
                    case 'f': out.append('\f'); i += 2; break;
                    case 'u':
                        if (i + 5 < json.length()) {
                            try {
                                out.append((char) Integer.parseInt(
                                        json.substring(i + 2, i + 6), 16));
                            } catch (NumberFormatException ex) {
                                out.append('?');
                            }
                            i += 6;
                        } else {
                            i = json.length();
                        }
                        break;
                    default: out.append(e); i += 2; break;
                }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }
}
