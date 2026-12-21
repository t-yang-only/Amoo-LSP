package android.content;

import java.util.HashMap;
import java.util.Map;

public class SharedPreferences {
    private final Map<String, String> m = new HashMap<String, String>();
    public String getString(String k, String def) {
        String v = m.get(k);
        return v == null ? def : v;
    }
    public Map<String, ?> getAll() { return m; }
}
