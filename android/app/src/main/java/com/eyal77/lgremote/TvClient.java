package com.eyal77.lgremote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.URI;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.ConnectionSpec;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/** LG webOS client, the Android counterpart of server.mjs. Call everything but "on" from one thread. */
final class TvClient {
    interface Store {
        String get(String key);
        void put(String key, String value); // null removes
    }

    private static final String DEFAULT_IP = "192.168.1.215";
    private static final String MAC = "60AB1408FA48";
    private static final Set<String> BUTTONS = new HashSet<>(Arrays.asList(
            "UP", "DOWN", "LEFT", "RIGHT", "ENTER", "BACK", "HOME", "EXIT", "MENU", "INFO",
            "VOLUMEUP", "VOLUMEDOWN", "MUTE", "CHANNELUP", "CHANNELDOWN", "PLAY", "PAUSE", "STOP", "REWIND",
            "FASTFORWARD", "0", "1", "2", "3", "4", "5", "6", "7", "8", "9"));
    private static final JSONArray PERMISSIONS = new JSONArray(Arrays.asList(
            "LAUNCH", "CONTROL_AUDIO", "CONTROL_POWER", "CONTROL_INPUT_TV", "CONTROL_INPUT_JOYSTICK",
            "CONTROL_INPUT_MEDIA_PLAYBACK", "CONTROL_MOUSE_AND_KEYBOARD", "READ_INSTALLED_APPS",
            "READ_INPUT_DEVICE_LIST"));

    private final Store store;
    private final int port;
    private final OkHttpClient http;
    private volatile String offeredPin;
    private volatile boolean pinMismatch;
    private Link main;
    private Link buttons;
    private int nextId;
    private long lastSeen;

    TvClient(Store store, int port) {
        this.store = store;
        this.port = port;
        // The TV's certificate is self-signed, so trust the one seen when pairing and no other.
        X509TrustManager trust = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
                throw new CertificateException("not a server");
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
                String pin = fingerprint(chain[0]);
                String saved = store.get("pin");
                if (saved != null && !saved.equals(pin)) {
                    pinMismatch = true;
                    throw new CertificateException("certificate changed");
                }
                offeredPin = pin;
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        try {
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, new TrustManager[]{trust}, null);
            http = new OkHttpClient.Builder()
                    .connectTimeout(4, TimeUnit.SECONDS)
                    .connectionSpecs(Arrays.asList(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS))
                    .sslSocketFactory(ssl.getSocketFactory(), trust)
                    .hostnameVerifier((host, session) -> true) // the pin identifies the TV, not its name
                    .build();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    String address() {
        String ip = store.get("ip");
        return ip == null ? DEFAULT_IP : ip;
    }

    JSONObject run(String action, String value) throws Exception {
        switch (action) {
            case "button": button(value); break;
            case "on": wake(); break;
            case "off":
                connect();
                request("system/turnOff", null);
                drop();
                break;
            case "list": return list();
            case "launch":
                connect();
                request("system.launcher/launch", new JSONObject().put("id", value));
                break;
            case "input":
                connect();
                request("tv/switchInput", new JSONObject().put("inputId", value));
                break;
            case "address": setAddress(value); break;
            default: throw new IOException("Unknown action");
        }
        return new JSONObject();
    }

    void drop() {
        if (main != null) main.close();
        if (buttons != null) buttons.close();
        main = buttons = null;
    }

    /** Also forgets the pairing, so this is how to recover if the TV's certificate changes. */
    private void setAddress(String ip) throws IOException {
        String octet = "(25[0-5]|2[0-4]\\d|1?\\d?\\d)";
        if (ip == null || !ip.trim().matches(octet + "(\\." + octet + "){3}")) throw new IOException("Not a valid IP address");
        drop();
        store.put("ip", ip.trim());
        store.put("key", null);
        store.put("pin", null);
    }

    private void button(String name) throws Exception {
        if (!BUTTONS.contains(name)) throw new IOException("Unknown button");
        connect();
        // Button presses are never acknowledged, so probe an idle link before trusting it.
        if (System.currentTimeMillis() - lastSeen > 10000) {
            try {
                request("audio/getVolume", null);
            } catch (IOException e) {
                drop();
                connect();
            }
        }
        if (!buttons.socket.send("type:button\nname:" + name + "\n\n")) throw new IOException("Lost the connection to the TV");
    }

    private JSONObject list() throws Exception {
        connect();
        JSONArray apps = request("com.webos.applicationManager/listLaunchPoints", null).getJSONArray("launchPoints");
        JSONArray inputs = request("tv/getExternalInputList", null).getJSONArray("devices");
        return new JSONObject().put("apps", items(apps, "title")).put("inputs", items(inputs, "label"));
    }

    private static JSONArray items(JSONArray from, String title) throws JSONException {
        JSONArray out = new JSONArray();
        for (int i = 0; i < from.length(); i++) {
            JSONObject o = from.getJSONObject(i);
            out.put(new JSONObject().put("id", o.getString("id")).put("title", o.optString(title)));
        }
        return out;
    }

    private void connect() throws Exception {
        if (main != null && buttons != null && !main.closed && !buttons.closed) return;
        drop();
        String ip = address();
        try {
            main = open("https://" + ip + ":" + port + "/");
            String pin = offeredPin;
            String key = store.get("key");
            JSONObject payload = new JSONObject().put("pairingType", "PROMPT")
                    .put("manifest", new JSONObject().put("manifestVersion", 1).put("permissions", PERMISSIONS));
            if (key != null) payload.put("client-key", key);
            JSONObject reg = send("register", new JSONObject().put("payload", payload), 60);
            if (reg.has("client-key")) {
                store.put("key", reg.getString("client-key"));
                store.put("pin", pin);
            }
            URI path = new URI(request("com.webos.service.networkinput/getPointerInputSocket", null).getString("socketPath"));
            if (!"wss".equals(path.getScheme()) || !ip.equals(path.getHost())) throw new IOException("TV returned an unexpected address");
            buttons = open("https" + path.toString().substring(3));
        } catch (Exception e) {
            drop();
            throw e;
        }
    }

    private Link open(String url) throws Exception {
        pinMismatch = false;
        Link link = new Link();
        link.socket = http.newWebSocket(new Request.Builder().url(url).build(), link);
        try {
            link.opened.get(6, TimeUnit.SECONDS);
            return link;
        } catch (ExecutionException | TimeoutException e) {
            link.socket.cancel();
            throw new IOException(pinMismatch
                    ? "The TV's certificate changed. If you trust this network, set the TV address again to re-pair."
                    : "Cannot reach the TV at " + address() + ". Is it on, and is this device on the same Wi-Fi?");
        }
    }

    private JSONObject request(String uri, JSONObject payload) throws Exception {
        JSONObject fields = new JSONObject().put("uri", "ssap://" + uri);
        if (payload != null) fields.put("payload", payload);
        return send("request", fields, 5);
    }

    private JSONObject send(String type, JSONObject fields, int seconds) throws Exception {
        String id = String.valueOf(++nextId);
        CompletableFuture<JSONObject> answer = new CompletableFuture<>();
        Link link = main;
        link.pending.put(id, answer);
        if (link.closed) link.fail();
        link.socket.send(fields.put("id", id).put("type", type).toString());
        try {
            JSONObject msg = answer.get(seconds, TimeUnit.SECONDS);
            lastSeen = System.currentTimeMillis();
            JSONObject payload = msg.optJSONObject("payload");
            if (payload == null) payload = new JSONObject();
            if ("error".equals(msg.optString("type")) || !payload.optBoolean("returnValue", true)) {
                throw new IOException("TV: " + msg.optString("error", payload.optString("errorText", "request failed")));
            }
            return payload;
        } catch (TimeoutException e) {
            drop();
            throw new IOException(type.equals("register") ? "Pairing was not accepted on the TV" : "TV did not answer");
        } catch (ExecutionException e) {
            throw new IOException("TV closed the connection");
        } finally {
            link.pending.remove(id);
        }
    }

    private void wake() throws IOException {
        byte[] packet = new byte[102];
        Arrays.fill(packet, 0, 6, (byte) 0xff);
        for (int i = 6; i < packet.length; i++) {
            int at = (i % 6) * 2;
            packet[i] = (byte) Integer.parseInt(MAC.substring(at, at + 2), 16);
        }
        // ponytail: assumes a /24 network, like server.mjs
        InetAddress broadcast = InetAddress.getByName(address().replaceAll("\\d+$", "255"));
        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            s.send(new DatagramPacket(packet, packet.length, broadcast, 9));
        }
    }

    private static String fingerprint(X509Certificate cert) throws CertificateException {
        try {
            StringBuilder hex = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(cert.getEncoded())) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new CertificateException(e);
        }
    }

    private static final class Link extends WebSocketListener {
        final CompletableFuture<Void> opened = new CompletableFuture<>();
        final Map<String, CompletableFuture<JSONObject>> pending = new ConcurrentHashMap<>();
        volatile boolean closed;
        WebSocket socket;

        void close() {
            closed = true;
            if (!socket.close(1000, null)) socket.cancel();
        }

        void fail() {
            closed = true;
            IOException e = new IOException("closed");
            opened.completeExceptionally(e);
            for (CompletableFuture<JSONObject> p : pending.values()) p.completeExceptionally(e);
        }

        @Override public void onOpen(WebSocket ws, Response response) { opened.complete(null); }

        @Override public void onMessage(WebSocket ws, String text) {
            try {
                JSONObject msg = new JSONObject(text);
                // Pairing sends an interim "response" (prompt shown) before "registered".
                JSONObject payload = msg.optJSONObject("payload");
                if ("response".equals(msg.optString("type")) && payload != null && payload.has("pairingType")) return;
                CompletableFuture<JSONObject> p = pending.get(msg.optString("id"));
                if (p != null) p.complete(msg);
            } catch (JSONException ignored) {
                // Not a message we understand; the waiting request times out.
            }
        }

        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(1000, null); fail(); }
        @Override public void onClosed(WebSocket ws, int code, String reason) { fail(); }
        @Override public void onFailure(WebSocket ws, Throwable t, Response response) { fail(); }
    }
}
