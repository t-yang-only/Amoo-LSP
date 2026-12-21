package android.os;

import java.util.HashMap;
import java.util.Map;

/** 离线装置用：AbilityGate 通过反射调用 get(String,String)，这里给出同形实现。 */
public class SystemProperties {

    private static final Map<String, String> V = new HashMap<String, String>();

    public static void set(String k, String v) {
        if (v == null) {
            V.remove(k);
        } else {
            V.put(k, v);
        }
    }

    public static void clear() { V.clear(); }

    public static String get(String key, String def) {
        String v = V.get(key);
        return v == null ? def : v;
    }

    public static String get(String key) { return get(key, ""); }
}
