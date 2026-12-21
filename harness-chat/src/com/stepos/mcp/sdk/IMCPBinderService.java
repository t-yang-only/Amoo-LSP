package com.stepos.mcp.sdk;

import java.util.ArrayList;
import java.util.List;

/** harness 替身：IMCPBinderService（register/request/unregister 三个方法，记录调用）。 */
public class IMCPBinderService {

    public final List<String> registered = new ArrayList<String>();
    public final List<String> requests = new ArrayList<String>();
    public final List<String> unregistered = new ArrayList<String>();
    public Object lastCallback;

    public void register(String sessionId, IMCPBinderCallback cb) {
        registered.add(sessionId);
        lastCallback = cb;
    }

    public void request(String sessionId, String payload) {
        requests.add(sessionId + "|" + payload);
    }

    public void unregister(String sessionId) {
        unregistered.add(sessionId);
    }
}
