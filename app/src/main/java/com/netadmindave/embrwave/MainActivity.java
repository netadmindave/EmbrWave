package com.netadmindave.embrwave;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Thin WebView shell; all Wave talk lives in {@link EmbrBle}, the UI in assets/index.html. */
public class MainActivity extends Activity {

    private WebView web;
    private EmbrBle ble;
    private SharedPreferences prefs;
    private boolean pageReady;
    private final List<String> pending = new ArrayList<>();

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("embr", MODE_PRIVATE);
        ble = new EmbrBle(this, this::send);

        web = new WebView(this);
        web.setBackgroundColor(0xFF0F1117);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) {
                pageReady = true;
                for (String js : pending) web.evaluateJavascript(js, null);
                pending.clear();
            }
        });
        web.addJavascriptInterface(new Bridge(), "Embr");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    private void send(JSONObject ev) {
        if ("saved".equals(ev.optString("k"))) prefs.edit().putString("addr", ev.optString("v")).apply();
        String js = "window.onEmbr && onEmbr(" + ev + ")";
        runOnUiThread(() -> { if (pageReady) web.evaluateJavascript(js, null); else pending.add(js); });
    }

    private boolean hasPerms() {
        for (String p : neededPerms()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    private String[] neededPerms() {
        if (Build.VERSION.SDK_INT >= 31)
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private void begin() {
        if (!hasPerms()) { requestPermissions(neededPerms(), 1); return; }
        if (!ble.bluetoothOn()) {
            try { startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2); } catch (Exception ignored) { }
            return;
        }
        ble.start(prefs.getString("addr", null));
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        if (hasPerms()) begin();
        else runOnUiThread(() -> web.evaluateJavascript(
                "onEmbr({k:'status',v:'no_perm',text:'Bluetooth permission is needed to talk to the Wave.'})", null));
    }

    @Override protected void onActivityResult(int code, int res, Intent data) {
        if (code == 2 && ble.bluetoothOn()) ble.start(prefs.getString("addr", null));
    }

    @Override protected void onDestroy() {
        ble.disconnect();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        web.evaluateJavascript("window.onBack ? onBack() : false", v -> { if (!"true".equals(v)) MainActivity.super.onBackPressed(); });
    }

    /** Methods callable from JavaScript as Embr.xxx(). */
    private class Bridge {
        private void ui(Runnable r) { runOnUiThread(r); }
        @JavascriptInterface public void start() { ui(MainActivity.this::begin); }
        @JavascriptInterface public void pairNew() {
            ui(() -> { prefs.edit().remove("addr").apply(); ble.disconnect();
                if (hasPerms()) ble.scan(); else begin(); });
        }
        @JavascriptInterface public void disconnect() { ui(ble::disconnect); }
        @JavascriptInterface public void forget() { ui(() -> { prefs.edit().remove("addr").apply(); ble.disconnect(); }); }
        @JavascriptInterface public void refresh() { ui(ble::refresh); }
        @JavascriptInterface public void button(boolean warm, boolean down) { ui(() -> ble.button(warm, down)); }
        @JavascriptInterface public void tap(boolean warm) { ui(() -> ble.tap(warm)); }
        @JavascriptInterface public void stopSession() { ui(ble::stopSession); }
        @JavascriptInterface public void startSession(boolean warm, int fwDuration, int intensity, boolean stopFirst) {
            ui(() -> {
                if (stopFirst) { ble.stopSession(); ble.delay(900); }
                ble.setSession(warm, fwDuration, intensity);
                ble.delay(300);
                ble.tap(warm);
            });
        }
        @JavascriptInterface public void setLed(int v) { ui(() -> ble.setLed(v)); }
        @JavascriptInterface public void setTempMode(int v) { ui(() -> ble.setTempMode(v)); }
        @JavascriptInterface public void setExtraHeat(boolean on) { ui(() -> ble.setExtraHeat(on)); }
        @JavascriptInterface public void copy(String text) {
            ui(() -> { android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Embr Wave log", text));
                android.widget.Toast.makeText(MainActivity.this, "Log copied", android.widget.Toast.LENGTH_SHORT).show(); });
        }
        @JavascriptInterface public void keepScreenOn(boolean on) {
            ui(() -> { if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                       else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); });
        }
    }
}
