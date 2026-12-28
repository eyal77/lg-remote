package com.eyal77.lgremote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;

public class TvClientTest {
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private final Map<String, String> saved = new HashMap<>(Map.of("ip", "127.0.0.1"));
    private volatile String socketHost = "127.0.0.1";

    private MockWebServer fakeTv(int port) throws Exception {
        MockWebServer server = new MockWebServer();
        server.useHttps(new HandshakeCertificates.Builder()
                .heldCertificate(new HeldCertificate.Builder().commonName("tv").build()).build().sslSocketFactory(), false);
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest r) {
                return new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
                    @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(1000, null); }
                    @Override public void onMessage(WebSocket ws, String text) {
                        seen.add(text);
                        try { answer(ws, text); } catch (JSONException e) { throw new AssertionError(e); }
                    }
                    private void answer(WebSocket ws, String text) throws JSONException {
                        if (!text.startsWith("{")) return;
                        JSONObject m = new JSONObject(text);
                        JSONObject reply = new JSONObject().put("id", m.get("id")).put("type", "response");
                        if (m.getString("type").equals("register")) {
                            ws.send(reply.put("payload", new JSONObject().put("pairingType", "PROMPT")).toString());
                            ws.send(reply.put("type", "registered").put("payload", new JSONObject().put("client-key", "KEY1")).toString());
                            return;
                        }
                        JSONObject p = new JSONObject().put("returnValue", true);
                        if (m.getString("uri").endsWith("getPointerInputSocket")) p.put("socketPath", "wss://" + socketHost + ":" + server.getPort() + "/buttons");
                        if (m.getString("uri").endsWith("listLaunchPoints")) p.put("launchPoints", List.of(Map.of("id", "netflix", "title", "Netflix")));
                        if (m.getString("uri").endsWith("getExternalInputList")) p.put("devices", List.of(Map.of("id", "HDMI_1", "label", "HDMI 1")));
                        ws.send(reply.put("payload", p).toString());
                    }
                });
            }
        });
        server.start(InetAddress.getByName("127.0.0.1"), port);
        return server;
    }

    private void until(String text) throws Exception {
        for (int i = 0; i < 100 && seen.stream().noneMatch(s -> s.contains(text)); i++) Thread.sleep(20);
        assertTrue("never saw " + text, seen.stream().anyMatch(s -> s.contains(text)));
    }

    private String error(TvClient tv, String action, String value) {
        return assertThrows(Exception.class, () -> tv.run(action, value)).getMessage();
    }

    @Test
    public void controlsTheTvAndPinsItsCertificate() throws Exception {
        MockWebServer server = fakeTv(0);
        int port = server.getPort();
        TvClient tv = new TvClient(new TvClient.Store() {
            @Override public String get(String key) { return saved.get(key); }
            @Override public void put(String key, String value) { if (value == null) saved.remove(key); else saved.put(key, value); }
        }, port);

        tv.run("button", "UP");
        until("name:UP\n\n");
        assertEquals("KEY1", saved.get("key"));
        assertEquals(64, saved.get("pin").length());

        JSONObject list = tv.run("list", null);
        assertEquals("Netflix", list.getJSONArray("apps").getJSONObject(0).getString("title"));
        assertEquals("HDMI 1", list.getJSONArray("inputs").getJSONObject(0).getString("title"));

        assertEquals("Unknown button", error(tv, "button", "UP\n\ntype:click"));
        assertEquals("Not a valid IP address", error(tv, "address", "evil.example"));

        // Reconnects after power off, reusing the key.
        tv.run("off", null);
        seen.clear();
        tv.run("button", "HOME");
        until("\"client-key\":\"KEY1\"");

        // Refuses a button socket on another host.
        tv.drop();
        socketHost = "localhost";
        assertEquals("TV returned an unexpected address", error(tv, "button", "HOME"));
        socketHost = "127.0.0.1";

        // An impostor with another certificate never receives the key.
        tv.drop();
        server.shutdown();
        seen.clear();
        MockWebServer impostor = fakeTv(port);
        assertTrue(error(tv, "button", "HOME").contains("certificate changed"));
        assertTrue(seen.isEmpty());

        // Setting the address again pairs from scratch.
        tv.run("address", "127.0.0.1");
        tv.run("button", "HOME");
        until("name:HOME");
        assertTrue(seen.stream().noneMatch(s -> s.contains("\"client-key\"")));
        tv.drop();
        impostor.shutdown();
    }
}
