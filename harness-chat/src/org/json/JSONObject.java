package org.json;

import java.util.HashMap;
import java.util.Map;

/** harness stub：只实现 Store.bool/str 与驱动用到的四个方法。 */
public class JSONObject {

    private final Map<String, String> m = new HashMap<String, String>();

    public JSONObject() { }

    public JSONObject put(String k, String v) {
        if (k != null) m.put(k, v == null ? "" : v);
        return this;
    }

    public String optString(String k, String def) {
        String v = m.get(k);
        return v == null ? def : v;
    }

    public String optString(String k) {
        return optString(k, "");
    }

    public boolean optBoolean(String k, boolean def) {
        String v = m.get(k);
        if (v == null) return def;
        return "true".equalsIgnoreCase(v) || "1".equals(v);
    }
}
