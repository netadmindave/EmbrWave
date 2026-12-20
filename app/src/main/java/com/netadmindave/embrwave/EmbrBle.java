package com.netadmindave.embrwave;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Talks to a first-generation Embr Wave over Bluetooth LE.
 *
 * The GATT layout and value encodings come from the official "Embr Wave 1" Android app (v1.7.1):
 *  - Wristify service 00009001-...: live values (temps in milli-degC, int32 little-endian), battery,
 *    state, waveform, and BTN_CONTROL, which emulates presses of the two halves of the light bar.
 *  - Feature service 00009003-...: settings (LED brightness, warm/cool-only mode, extra heat) and the
 *    customization pair 7007/7008 used to set a session's duration and intensity.
 * Everything runs on the main thread; GATT operations go through a strict one-at-a-time queue.
 */
@SuppressLint("MissingPermission")
public class EmbrBle {

    public interface Listener { void onEvent(JSONObject ev); }

    private static String u(String s) { return "0000" + s + "-1112-EFDE-1523-725A2AAB0123"; }

    static final UUID SVC_WRISTIFY = UUID.fromString(u("9001"));
    static final UUID SVC_FEATURE  = UUID.fromString(u("9003"));
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    static final UUID SKIN_TEMP     = UUID.fromString(u("1001"));
    static final UUID HEAT_SINK     = UUID.fromString(u("1002"));
    static final UUID TARGET_TEMP   = UUID.fromString(u("1003"));
    static final UUID WAVEFORM      = UUID.fromString(u("1005"));
    static final UUID BATTERY       = UUID.fromString(u("1006"));
    static final UUID STATE         = UUID.fromString(u("1007"));
    static final UUID OFFSET_TEMP   = UUID.fromString(u("1008"));
    static final UUID BTN_CONTROL   = UUID.fromString(u("1009"));
    static final UUID OSCILLATION   = UUID.fromString(u("100B"));
    static final UUID TIMER         = UUID.fromString(u("1011"));
    static final UUID FIRMWARE      = UUID.fromString(u("1020"));
    static final UUID DEVICE_ID     = UUID.fromString(u("1022"));

    static final UUID DEVICE_MODE   = UUID.fromString(u("7001"));
    static final UUID LED           = UUID.fromString(u("7002"));
    static final UUID MAX_HEAT      = UUID.fromString(u("7003"));
    static final UUID DEF_WARM_WAVE = UUID.fromString(u("7004"));
    static final UUID DEF_COOL_WAVE = UUID.fromString(u("7005"));
    static final UUID CUST_SELECT   = UUID.fromString(u("7007"));
    static final UUID CUST_VALUE    = UUID.fromString(u("7008"));

    // BTN_CONTROL payloads, copied from the official app
    static final byte[] HOT_DOWN  = {0, 0, 1, (byte) 0x80};
    static final byte[] HOT_UP    = {0, 0, 17, (byte) 0x80};
    static final byte[] COLD_DOWN = {0, 0, 0, (byte) 0x80};
    static final byte[] COLD_UP   = {0, 0, 16, (byte) 0x80};
    static final byte[] DOUBLE_PRESS = {0, 0, 0, 32};   // the official app's "stop session"

    private static final int OP_READ = 1, OP_WRITE = 2, OP_NOTIFY = 3, OP_DELAY = 4;

    private static class Op {
        int type; UUID svc, chr; byte[] val; long delayMs;
        Op(int type, UUID svc, UUID chr, byte[] val) { this.type = type; this.svc = svc; this.chr = chr; this.val = val; }
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final ArrayDeque<Op> queue = new ArrayDeque<>();
    private Op current;
    private final Runnable opTimeout = () -> { log("timeout on " + name(current)); current = null; next(); };

    private BluetoothAdapter adapter;
    private BluetoothGatt gatt;
    private BluetoothDevice device;
    private boolean scanning, ready, wantConnected, bondReceiverOn;
    private int retry;
    public boolean verbose;
    private final java.util.HashMap<UUID, String> lastPolled = new java.util.HashMap<>();

    public EmbrBle(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm == null ? null : bm.getAdapter();
    }

    // ---------------------------------------------------------------- public API

    public boolean bluetoothOn() { return adapter != null && adapter.isEnabled(); }

    /** Connect to the saved Wave, or an already-paired one, or scan for one in pairing mode. */
    public void start(String savedAddress) {
        if (!bluetoothOn()) { status("bt_off", "Bluetooth is off"); return; }
        wantConnected = true;
        if (gatt != null) return;
        BluetoothDevice d = null;
        if (savedAddress != null && !savedAddress.isEmpty()) {
            try { d = adapter.getRemoteDevice(savedAddress); } catch (Exception ignored) { }
        }
        if (d == null) {
            for (BluetoothDevice b : adapter.getBondedDevices()) {
                String n = b.getName();
                if (n != null && n.toLowerCase(Locale.US).contains("embr")) { d = b; log("found paired " + n + " " + b.getAddress()); break; }
            }
        }
        if (d != null) connect(d); else scan();
    }

    public void scan() {
        if (!bluetoothOn()) { status("bt_off", "Bluetooth is off"); return; }
        BluetoothLeScanner sc = adapter.getBluetoothLeScanner();
        if (sc == null) { status("error", "No BLE scanner"); return; }
        wantConnected = true;
        if (scanning) return;
        scanning = true;
        status("scanning", "Searching for your Wave…");
        ScanSettings st = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        sc.startScan(null, st, scanCb);
        h.postDelayed(scanTimeout, 30000);
    }

    public void stopScan() {
        h.removeCallbacks(scanTimeout);
        if (!scanning) return;
        scanning = false;
        try { BluetoothLeScanner sc = adapter.getBluetoothLeScanner(); if (sc != null) sc.stopScan(scanCb); } catch (Exception ignored) { }
    }

    public void disconnect() {
        wantConnected = false;
        stopScan();
        h.removeCallbacks(reconnect);
        closeGatt();
        status("idle", "Disconnected");
    }

    public void refresh() { if (ready) queueInitialReads(); }

    /** Press (down=true) or release one half of the light bar. */
    public void button(boolean warm, boolean down) {
        write(SVC_WRISTIFY, BTN_CONTROL, warm ? (down ? HOT_DOWN : HOT_UP) : (down ? COLD_DOWN : COLD_UP));
    }

    public void stopSession() { write(SVC_WRISTIFY, BTN_CONTROL, DOUBLE_PRESS); }

    /**
     * Set the duration (firmware code 0x80-0x87) and intensity of the warming (6) or cooling (7)
     * customizable waveform, as the official app's mode picker does.
     */
    public void setSession(boolean warm, int fwDuration, int intensity) {
        int wf = warm ? 6 : 7;
        write(SVC_FEATURE, CUST_SELECT, le2(wf, 1));
        write(SVC_FEATURE, CUST_VALUE, new byte[]{(byte) fwDuration, 0, 0, 0});
        write(SVC_FEATURE, CUST_SELECT, le2(wf, 2));
        write(SVC_FEATURE, CUST_VALUE, new byte[]{(byte) intensity, 0, 0, 0});
    }

    /** Short tap of one half of the light bar (250 ms, like the official app). */
    public void tap(boolean warm) {
        button(warm, true);
        delay(250);
        button(warm, false);
    }

    public void delay(long ms) { Op o = new Op(OP_DELAY, null, null, null); o.delayMs = ms; enqueue(o); }

    public void setLed(int v)      { write(SVC_FEATURE, LED, new byte[]{(byte) v}); read(SVC_FEATURE, LED); }
    public void setTempMode(int v) { write(SVC_FEATURE, DEVICE_MODE, new byte[]{(byte) v}); read(SVC_FEATURE, DEVICE_MODE); }
    public void setExtraHeat(boolean on) { write(SVC_FEATURE, MAX_HEAT, le(on ? 41750 : 40000)); read(SVC_FEATURE, MAX_HEAT); }

    // ---------------------------------------------------------------- connection

    private void connect(BluetoothDevice d) {
        stopScan();
        device = d;
        status("connecting", "Connecting…");
        emit("device", d.getAddress());
        if (Build.VERSION.SDK_INT >= 23) gatt = d.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE);
        else gatt = d.connectGatt(ctx, false, gattCb);
    }

    private void closeGatt() {
        h.removeCallbacks(opTimeout);
        h.removeCallbacks(poll);
        queue.clear(); current = null; ready = false;
        if (gatt != null) { try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) { } gatt = null; }
    }

    private int pollCount;
    /** Skin temp (and target) aren't notified by the Wave, so poll them while connected. */
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!ready) return;
            if (queue.size() < 4) {
                read(SVC_WRISTIFY, SKIN_TEMP); read(SVC_WRISTIFY, TARGET_TEMP);
                if (pollCount++ % 8 == 0) read(SVC_WRISTIFY, BATTERY);   // ~every 30 s
            }
            h.postDelayed(this, 4000);
        }
    };

    private final Runnable reconnect = () -> { if (wantConnected && gatt == null && device != null) connect(device); };

    private final Runnable scanTimeout = () -> {
        if (scanning) { stopScan(); status("not_found", "No Wave found. Put it in pairing mode and try again."); }
    };

    private final ScanCallback scanCb = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) {
            if (!scanning) return;
            ScanRecord rec = r.getScanRecord();
            boolean match = false;
            if (rec != null) {
                List<ParcelUuid> ids = rec.getServiceUuids();
                if (ids != null) for (ParcelUuid p : ids) if (SVC_WRISTIFY.equals(p.getUuid())) match = true;
            }
            String n = r.getDevice().getName();
            if (n == null && rec != null) n = rec.getDeviceName();
            if (n != null && n.toLowerCase(Locale.US).contains("embr")) match = true;
            if (match) { log("scan hit " + n + " " + r.getDevice().getAddress()); connect(r.getDevice()); }
        }
        @Override public void onScanFailed(int code) { scanning = false; status("error", "Scan failed (" + code + ")"); }
    };

    private final BroadcastReceiver bondReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (d == null || device == null || !d.getAddress().equals(device.getAddress())) return;
            int s = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
            log("bond state " + s);
            if (s == BluetoothDevice.BOND_BONDED && gatt != null) {
                unregisterBond();
                h.postDelayed(() -> { if (gatt != null) gatt.discoverServices(); }, 500);
            } else if (s == BluetoothDevice.BOND_NONE) {
                unregisterBond();
                status("error", "Pairing failed. Hold the middle of the light bar 4–5 s (Wave off) and retry.");
                closeGatt();
            }
        }
    };

    private void registerBond() {
        if (bondReceiverOn) return;
        IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(bondReceiver, f, Context.RECEIVER_EXPORTED);
        else ctx.registerReceiver(bondReceiver, f);
        bondReceiverOn = true;
    }

    private void unregisterBond() {
        if (!bondReceiverOn) return;
        try { ctx.unregisterReceiver(bondReceiver); } catch (Exception ignored) { }
        bondReceiverOn = false;
    }

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int st, int newState) {
            h.post(() -> {
                if (g != gatt) return;
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    retry = 0;
                    log("connected, bond=" + g.getDevice().getBondState());
                    int bond = g.getDevice().getBondState();
                    if (bond == BluetoothDevice.BOND_BONDED) {
                        h.postDelayed(() -> { if (gatt != null) gatt.discoverServices(); }, 400);
                    } else {
                        status("pairing", "Pairing…");
                        registerBond();
                        if (bond == BluetoothDevice.BOND_NONE && !g.getDevice().createBond()) {
                            unregisterBond();
                            h.postDelayed(() -> { if (gatt != null) gatt.discoverServices(); }, 400);
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("disconnected status=" + st);
                    closeGatt();
                    emit("connected", false);
                    if (wantConnected) {
                        status("reconnecting", "Lost connection, retrying…");
                        h.postDelayed(reconnect, Math.min(15000, 3000 + 2000L * retry++));
                    }
                }
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int st) {
            h.post(() -> {
                if (g != gatt) return;
                if (g.getService(SVC_WRISTIFY) == null) {
                    status("error", "That device isn't a Wave 1 (no Wave service).");
                    log("services: " + g.getServices().size());
                    disconnect();
                    return;
                }
                ready = true;
                emit("saved", g.getDevice().getAddress());
                status("connected", "Connected");
                emit("connected", true);
                queueInitialReads();
                h.removeCallbacks(poll);
                h.postDelayed(poll, 4000);
                for (UUID c : new UUID[]{HEAT_SINK, BATTERY, WAVEFORM, STATE, OFFSET_TEMP, SKIN_TEMP, TIMER, TARGET_TEMP})
                    enqueue(new Op(OP_NOTIFY, SVC_WRISTIFY, c, null));
            });
        }

        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int st) {
            final byte[] v = c.getValue();
            h.post(() -> { if (st == 0) parse(c.getUuid(), v); else log("read fail " + name(c.getUuid()) + " st=" + st); done(); });
        }

        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v, int st) {
            h.post(() -> { if (st == 0) parse(c.getUuid(), v); else log("read fail " + name(c.getUuid()) + " st=" + st); done(); });
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int st) {
            h.post(() -> { if (st != 0) log("write fail " + name(c.getUuid()) + " st=" + st); done(); });
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int st) {
            h.post(() -> { if (st != 0) log("notify fail " + name(d.getCharacteristic().getUuid()) + " st=" + st); done(); });
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            final byte[] v = c.getValue();
            h.post(() -> parse(c.getUuid(), v));
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v) {
            h.post(() -> parse(c.getUuid(), v));
        }
    };

    private void queueInitialReads() {
        for (UUID c : new UUID[]{FIRMWARE, DEVICE_ID, STATE, WAVEFORM, BATTERY, SKIN_TEMP, OFFSET_TEMP, TARGET_TEMP, HEAT_SINK, TIMER})
            read(SVC_WRISTIFY, c);
        for (UUID c : new UUID[]{DEVICE_MODE, LED, MAX_HEAT, DEF_WARM_WAVE, DEF_COOL_WAVE})
            read(SVC_FEATURE, c);
    }

    // ---------------------------------------------------------------- queue

    private void read(UUID s, UUID c) { enqueue(new Op(OP_READ, s, c, null)); }
    private void write(UUID s, UUID c, byte[] v) { enqueue(new Op(OP_WRITE, s, c, v)); }

    private void enqueue(Op o) {
        if (!ready) { if (o.type == OP_WRITE) log("not connected - dropped " + name(o.chr)); return; }
        queue.add(o);
        if (current == null) next();
    }

    private void done() { h.removeCallbacks(opTimeout); current = null; next(); }

    private void next() {
        while (current == null && !queue.isEmpty()) {
            Op o = queue.poll();
            if (gatt == null) { queue.clear(); return; }
            if (o.type == OP_DELAY) { current = o; h.postDelayed(this::done, o.delayMs); return; }
            BluetoothGattService s = gatt.getService(o.svc);
            BluetoothGattCharacteristic c = s == null ? null : s.getCharacteristic(o.chr);
            if (c == null) continue;          // this firmware doesn't have it
            boolean ok = false;
            int p = c.getProperties();
            if (o.type == OP_READ) {
                if ((p & BluetoothGattCharacteristic.PROPERTY_READ) == 0) continue;
                ok = gatt.readCharacteristic(c);
            } else if (o.type == OP_WRITE) {
                c.setWriteType((p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                        ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                c.setValue(o.val);
                ok = gatt.writeCharacteristic(c);
                log("→ " + name(o.chr) + " " + hex(o.val));
                if (ok && c.getWriteType() == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) {
                    // no callback comes for write-without-response
                    current = o; h.postDelayed(this::done, 30); return;
                }
            } else if (o.type == OP_NOTIFY) {
                if ((p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) == 0) continue;
                BluetoothGattDescriptor d = c.getDescriptor(CCCD);
                gatt.setCharacteristicNotification(c, true);
                if (d == null) continue;
                d.setValue((p & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                        ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE);
                ok = gatt.writeDescriptor(d);
            }
            if (ok) { current = o; h.postDelayed(opTimeout, 4000); return; }
            log("op refused " + name(o.chr));
        }
    }

    // ---------------------------------------------------------------- parsing

    private void parse(UUID c, byte[] v) {
        if (v == null || v.length == 0) return;
        String k = null; Object val = null;
        if (c.equals(SKIN_TEMP))        { k = "skin"; val = i32(v); }
        else if (c.equals(HEAT_SINK))   { k = "heatsink"; val = i32(v); }
        else if (c.equals(TARGET_TEMP)) { k = "target"; val = i32(v); }
        else if (c.equals(OFFSET_TEMP)) { k = "offset"; val = i32(v); }
        else if (c.equals(BATTERY))     { k = "battery"; val = (int) v[0]; }
        else if (c.equals(STATE))       { k = "state"; val = v[0] & 0xff; }
        else if (c.equals(WAVEFORM))    { k = "waveform"; val = v[0] & 0xff; }
        else if (c.equals(TIMER))       { k = "timer"; val = u16(v); }
        else if (c.equals(FIRMWARE))    { k = "firmware"; val = u32(v); }
        else if (c.equals(DEVICE_ID))   { k = "deviceId"; val = macRev(v); }
        else if (c.equals(DEVICE_MODE)) { k = "tempMode"; val = v[0] & 0xff; }
        else if (c.equals(LED))         { k = "led"; val = v[0] & 0xff; }
        else if (c.equals(MAX_HEAT))    { k = "maxHeat"; val = i32(v); }
        else if (c.equals(DEF_WARM_WAVE)) { k = "defWarm"; val = v[0] & 0xff; }
        else if (c.equals(DEF_COOL_WAVE)) { k = "defCool"; val = v[0] & 0xff; }
        // polled values: log only when they change, so the log stays readable
        boolean polled = c.equals(SKIN_TEMP) || c.equals(TARGET_TEMP) || c.equals(BATTERY);
        String hx = hex(v);
        if (!polled || verbose || !hx.equals(lastPolled.get(c))) log("← " + name(c) + " " + hx);
        if (polled) lastPolled.put(c, hx);
        if (k != null) emit(k, val);
    }

    private static int i32(byte[] v) {
        byte[] b = new byte[4]; System.arraycopy(v, 0, b, 0, Math.min(4, v.length));
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }
    private static long u32(byte[] v) { return i32(v) & 0xffffffffL; }
    private static int u16(byte[] v) { return (v[0] & 0xff) | (v.length > 1 ? (v[1] & 0xff) << 8 : 0); }
    private static byte[] le(int x) { return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(x).array(); }
    private static byte[] le2(int a, int b) { return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(a).putInt(b).array(); }

    private static String macRev(byte[] v) {
        StringBuilder sb = new StringBuilder();
        for (int i = v.length - 1; i >= 0; i--) { sb.append(String.format("%02X", v[i] & 0xff)); if (i > 0) sb.append(':'); }
        return sb.toString();
    }

    static String hex(byte[] v) {
        if (v == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte b : v) sb.append(String.format("%02X ", b & 0xff));
        return sb.toString().trim();
    }

    private static String name(Op o) { return o == null ? "?" : o.type == OP_DELAY ? "delay" : name(o.chr); }
    private static String name(UUID c) { return c == null ? "?" : c.toString().substring(4, 8).toUpperCase(Locale.US); }

    // ---------------------------------------------------------------- events

    private void emit(String k, Object v) {
        try { JSONObject o = new JSONObject(); o.put("k", k); o.put("v", v); listener.onEvent(o); } catch (Exception ignored) { }
    }
    private void status(String code, String text) {
        try { JSONObject o = new JSONObject(); o.put("k", "status"); o.put("v", code); o.put("text", text); listener.onEvent(o); } catch (Exception ignored) { }
    }
    private void log(String s) { emit("log", s); }
}
