package org.colgram.core;

import android.net.VpnService;
import org.json.JSONArray;
import org.json.JSONObject;

/** A protected local underlay for TCP VPN protocols. Never sends a VPN connection into its TUN. */
public final class ColgramLocalBaseUplink implements AutoCloseable {
    static final int UPLINK_CLIENT_CAP = 256;
    static final int UPLINK_ACCEPT_BACKLOG = 128;

    private final ColgramDpiBypass.CallListener listener;
    private final int clientCap;

    public ColgramLocalBaseUplink(VpnService owner) throws Exception {
        this.clientCap = Math.max(UPLINK_CLIENT_CAP, ColgramDpiBypass.systemWideClientCapForTest());
        this.listener = new ColgramDpiBypass.CallListener(this.clientCap, UPLINK_ACCEPT_BACKLOG);
        this.listener.attach(owner);
    }

    int clientCapForTest() {
        return clientCap;
    }

    ColgramDpiBypass.CallListener listenerForTest() {
        return listener;
    }

    public String route(String config) throws Exception {
        JSONObject root = new JSONObject(config);
        JSONArray outbounds = root.getJSONArray("outbounds");
        JSONObject local = new JSONObject(listener.config()).getJSONArray("outbounds").getJSONObject(0);
        local.put("tag", "colgram-local-base");
        boolean changed = false;
        for (int i = 0; i < outbounds.length(); i++) {
            JSONObject out = outbounds.getJSONObject(i);
            String type = out.optString("type");
            // QUIC transports keep their protected UDP socket; never redirect UDP into a TCP front.
            if ((type.equals("vless") || type.equals("vmess") || type.equals("trojan")
                    || type.equals("shadowsocks") || type.equals("socks") || type.equals("http"))
                    && !out.has("detour")) {
                out.put("detour", "colgram-local-base");
                changed = true;
            }
        }
        if (changed) outbounds.put(local);
        return root.toString();
    }

    @Override public void close() { listener.close(); }
}
