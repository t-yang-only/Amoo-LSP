package org.json;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal RFC-8259 JSONObject for offline JVM unit testing of real Android classes. */
public class JSONObject {
    public static final Object NULL = new Object() {
        @Override public String toString() { return "null"; }
        @Override public boolean equals(Object o) { return o == null || o == this; }
    };

    private final Map<String, Object> map = new LinkedHashMap<String, Object>();

    public JSONObject() { }

    public JSONObject(String json) throws JSONException {
        if (json == null) throw new JSONException("null json");
        Object v = new JsonParser(json).parse();
        if (!(v instanceof JSONObject)) throw new JSONException("not a JSONObject");
        this.map.putAll(((JSONObject) v).map);
    }

    public JSONObject(Map<?, ?> copyFrom) {
        if (copyFrom != null) {
            for (Map.Entry<?, ?> e : copyFrom.entrySet()) {
                if (e.getKey() != null) this.map.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
    }

    public JSONObject put(String k, Object v) throws JSONException {
        if (k == null) throw new JSONException("null key");
        if (v == null) map.remove(k);
        else map.put(k, v);
        return this;
    }

    public JSONObject put(String k, boolean v) throws JSONException { return put(k, Boolean.valueOf(v)); }
    public JSONObject put(String k, int v) throws JSONException { return put(k, Integer.valueOf(v)); }
    public JSONObject put(String k, long v) throws JSONException { return put(k, Long.valueOf(v)); }
    public JSONObject put(String k, double v) throws JSONException { return put(k, Double.valueOf(v)); }

    public Object remove(String k) { return map.remove(k); }
    public boolean has(String k) { return map.containsKey(k); }
    public boolean isNull(String k) { Object v = map.get(k); return v == null || v == NULL; }
    public int length() { return map.size(); }
    public Iterator<String> keys() { return map.keySet().iterator(); }
    public Object opt(String k) { return map.get(k); }

    public String optString(String k) { return optString(k, ""); }
    public String optString(String k, String def) {
        Object v = map.get(k);
        if (v == null || v == NULL) return def;
        return String.valueOf(v);
    }

    public boolean optBoolean(String k) { return optBoolean(k, false); }
    public boolean optBoolean(String k, boolean def) {
        Object v = map.get(k);
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof String) {
            if ("true".equalsIgnoreCase((String) v)) return true;
            if ("false".equalsIgnoreCase((String) v)) return false;
        }
        return def;
    }

    public int optInt(String k) { return optInt(k, 0); }
    public int optInt(String k, int def) {
        Object v = map.get(k);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) { try { return Integer.parseInt(((String) v).trim()); } catch (Throwable ignore) { } }
        return def;
    }

    public long optLong(String k) { return optLong(k, 0L); }
    public long optLong(String k, long def) {
        Object v = map.get(k);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) { try { return Long.parseLong(((String) v).trim()); } catch (Throwable ignore) { } }
        return def;
    }

    public double optDouble(String k, double def) {
        Object v = map.get(k);
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) { try { return Double.parseDouble(((String) v).trim()); } catch (Throwable ignore) { } }
        return def;
    }

    public JSONObject optJSONObject(String k) {
        Object v = map.get(k);
        return v instanceof JSONObject ? (JSONObject) v : null;
    }

    public JSONObject getJSONObject(String k) throws JSONException {
        JSONObject o = optJSONObject(k);
        if (o == null) throw new JSONException("not object: " + k);
        return o;
    }

    public JSONArray optJSONArray(String k) {
        Object v = map.get(k);
        return v instanceof JSONArray ? (JSONArray) v : null;
    }

    public JSONArray getJSONArray(String k) throws JSONException {
        JSONArray a = optJSONArray(k);
        if (a == null) throw new JSONException("not array: " + k);
        return a;
    }

    @Override public String toString() {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(quote(e.getKey())).append(':').append(valToJson(e.getValue()));
        }
        return sb.append('}').toString();
    }

    public String toString(int indent) throws JSONException {
        return toString();
    }

    static String quote(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') sb.append("\\\"");
            else if (c == '\\') sb.append("\\\\");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }

    static String valToJson(Object v) {
        if (v == null || v == NULL) return "null";
        if (v instanceof String) return quote((String) v);
        if (v instanceof Boolean || v instanceof Number || v instanceof JSONObject || v instanceof JSONArray) return String.valueOf(v);
        return quote(String.valueOf(v));
    }

    static final class JsonParser {
        final String s;
        int i;
        JsonParser(String s) { this.s = s; }
        void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        Object parse() throws JSONException {
            ws();
            if (i >= s.length()) throw new JSONException("eof");
            char c = s.charAt(i);
            if (c == '{') return parseObj();
            if (c == '[') return parseArr();
            if (c == '"') return parseStr();
            if (c == 't' && s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (c == 'f' && s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (c == 'n' && s.startsWith("null", i)) { i += 4; return NULL; }
            return parseNum();
        }
        JSONObject parseObj() throws JSONException {
            i++; // {
            JSONObject o = new JSONObject();
            ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return o; }
            while (i < s.length()) {
                ws();
                String k = parseStr();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') throw new JSONException("expected :");
                i++;
                o.put(k, parse());
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == '}') { i++; return o; }
                throw new JSONException("expected , or }");
            }
            throw new JSONException("unterminated object");
        }
        JSONArray parseArr() throws JSONException {
            i++; // [
            JSONArray a = new JSONArray();
            ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return a; }
            while (i < s.length()) {
                a.put(parse());
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == ']') { i++; return a; }
                throw new JSONException("expected , or ]");
            }
            throw new JSONException("unterminated array");
        }
        String parseStr() throws JSONException {
            if (i >= s.length() || s.charAt(i) != '"') throw new JSONException("expected \"");
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c == '\\' && i < s.length()) {
                    char e = s.charAt(i++);
                    if (e == '"' || e == '\\' || e == '/') sb.append(e);
                    else if (e == 'n') sb.append('\n');
                    else if (e == 'r') sb.append('\r');
                    else if (e == 't') sb.append('\t');
                    else if (e == 'b') sb.append('\b');
                    else if (e == 'f') sb.append('\f');
                    else if (e == 'u' && i + 4 <= s.length()) {
                        sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                    } else sb.append(e);
                } else sb.append(c);
            }
            throw new JSONException("unterminated string");
        }
        Number parseNum() throws JSONException {
            int st = i;
            if (i < s.length() && s.charAt(i) == '-') i++;
            while (i < s.length() && "0123456789.eE+-".indexOf(s.charAt(i)) >= 0) i++;
            String sub = s.substring(st, i);
            try {
                if (sub.indexOf('.') >= 0 || sub.indexOf('e') >= 0 || sub.indexOf('E') >= 0) return Double.valueOf(sub);
                long lv = Long.parseLong(sub);
                if (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE) return Integer.valueOf((int) lv);
                return Long.valueOf(lv);
            } catch (Throwable t) { throw new JSONException("bad number: " + sub); }
        }
    }
}
