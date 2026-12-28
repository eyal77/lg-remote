package com.eyal77.lgremote;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebView;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int BACKGROUND = 0xFF0E0F13; // matches index.html
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService waker = Executors.newSingleThreadExecutor();
    private WebView web;
    private TvClient tv;

    @SuppressLint("SetJavaScriptEnabled") // only ever loads the bundled page
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        SharedPreferences prefs = getSharedPreferences("tv", MODE_PRIVATE);
        tv = new TvClient(new TvClient.Store() {
            @Override public String get(String key) { return prefs.getString(key, null); }
            @Override public void put(String key, String value) { prefs.edit().putString(key, value).apply(); }
        }, 3001);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.setWebChromeClient(new WebChromeClient()); // enables prompt()
        web.setBackgroundColor(BACKGROUND);
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        web.addJavascriptInterface(this, "Native");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @JavascriptInterface
    public String address() { return tv.address(); }

    @JavascriptInterface
    public void call(int id, String action, String value) {
        // Waking must not queue behind a connection attempt to a TV that is off.
        (action.equals("on") ? waker : worker).execute(() -> {
            boolean ok = true;
            String json;
            try {
                json = tv.run(action, value).toString();
            } catch (Exception e) {
                ok = false;
                json = JSONObject.quote(e.getMessage() == null ? e.toString() : e.getMessage());
            }
            String js = "nativeReply(" + id + "," + ok + "," + json + ")";
            runOnUiThread(() -> { if (!isDestroyed()) web.evaluateJavascript(js, null); });
        });
    }

    @Override
    protected void onStop() {
        super.onStop();
        worker.execute(tv::drop); // reconnects on the next press
    }

    @Override
    protected void onDestroy() {
        worker.shutdown();
        waker.shutdown();
        web.destroy();
        super.onDestroy();
    }
}
