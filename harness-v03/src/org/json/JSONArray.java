package org.json;

import java.util.ArrayList;
import java.util.List;

public class JSONArray {
    private final List<Object> list = new ArrayList<Object>();

    public JSONArray() { }

    public JSONArray(String json) throws JSONException {
        Object v = new JSONObject.JsonParser(json).parse();
        if (!(v instanceof JSONArray)) throw new JSONException("not a JSONArray");
        this.list.addAll(((JSONArray) v).list);
    }

    public JSONArray put(Object v) { list.add(v); return this; }
    public JSONArray put(int v) { list.add(Integer.valueOf(v)); return this; }
    public int length() { return list.size(); }
    public Object get(int i) throws JSONException { return list.get(i); }
    public Object opt(int i) { return (i >= 0 && i < list.size()) ? list.get(i) : null; }
    public Object remove(int i) { return (i >= 0 && i < list.size()) ? list.remove(i) : null; }
    public JSONObject optJSONObject(int i) { Object v = opt(i); return v instanceof JSONObject ? (JSONObject) v : null; }
    public JSONObject getJSONObject(int i) throws JSONException {
        JSONObject o = optJSONObject(i);
        if (o == null) throw new JSONException("not object at " + i);
        return o;
    }
    public int getInt(int i) throws JSONException {
        Object v = opt(i);
        if (v instanceof Number) return ((Number) v).intValue();
        throw new JSONException("not int at " + i);
    }
    public int optInt(int i, int def) {
        Object v = opt(i);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt(((String) v).trim()); } catch (Throwable ignore) { }
        }
        return def;
    }
    public String optString(int i) { return optString(i, ""); }
    public String optString(int i, String def) {
        Object v = opt(i);
        return v == null ? def : String.valueOf(v);
    }

    @Override public String toString() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(JSONObject.valToJson(list.get(i)));
        }
        return sb.append(']').toString();
    }
}
