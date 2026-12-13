package fr.freestudio.apphikepont;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertisingSet;
import android.bluetooth.le.AdvertisingSetCallback;
import android.bluetooth.le.AdvertisingSetParameters;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Test bench for the watch: the phone shows itself as a simple, standard Bluetooth device built from the settings
 * (heart rate 0x180D, FTMS treadmill 0x1826, foot pod 0x1814, battery 0x180F, device information 0x180A).
 * For each service: declared (in the GATT database) and/or announced (in the advertisement), and which fields are sent, how often.
 * Values come from the belt and treadmill App Hike connects through the bridge: decoded here, then written again in the
 * standard formats. What the watch writes is answered but not passed on (data only).
 */
@SuppressWarnings("MissingPermission")
public class Emu {
    interface Host { void log(String s); void changed(); boolean isCentral(String address); }

    static UUID u16(int v) { return UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", v)); }
    static final UUID CCCD = u16(0x2902),
            HRS = u16(0x180D), HRM = u16(0x2A37), BSL = u16(0x2A38), HCP = u16(0x2A39),
            BAS = u16(0x180F), BAT = u16(0x2A19),
            DIS = u16(0x180A), MAN = u16(0x2A29), MOD = u16(0x2A24),
            FTM = u16(0x1826), FEA = u16(0x2ACC), TD = u16(0x2ACD), SPR = u16(0x2AD4), INR = u16(0x2AD5), FCP = u16(0x2AD9), FST = u16(0x2ADA),
            RSC = u16(0x1814), RSM = u16(0x2A53), RSF = u16(0x2A54), SCP = u16(0x2A55);

    static String short16(UUID u) {
        String s = u.toString();
        return s.endsWith("-0000-1000-8000-00805f9b34fb") && s.startsWith("0000") ? "0x" + s.substring(4, 8).toUpperCase() : s;
    }
    static String name16(UUID u) {
        String s = short16(u);
        switch (s) {
            case "0x2A37": return "mesure cardio 0x2A37";
            case "0x2A38": return "position 0x2A38";
            case "0x2A39": return "contrôle cardio 0x2A39";
            case "0x2A19": return "batterie 0x2A19";
            case "0x2A29": return "fabricant 0x2A29";
            case "0x2A24": return "modèle 0x2A24";
            case "0x2ACC": return "fonctions FTMS 0x2ACC";
            case "0x2ACD": return "données tapis 0x2ACD";
            case "0x2AD4": return "plage vitesse 0x2AD4";
            case "0x2AD5": return "plage inclinaison 0x2AD5";
            case "0x2AD9": return "contrôle FTMS 0x2AD9";
            case "0x2ADA": return "état FTMS 0x2ADA";
            case "0x2A53": return "mesure foulée 0x2A53";
            case "0x2A54": return "fonctions foulée 0x2A54";
            case "0x2A55": return "contrôle foulée 0x2A55";
            default: return s;
        }
    }

    /** Default settings: a plain heart-rate belt. */
    static final String DEF = "{\"preset\":\"Ceinture cardio\",\"name\":\"App Hike Connexion\",\"nameIn\":\"r\",\"sep\":false,"
            + "\"hr\":{\"s\":true,\"a\":true,\"f16\":false,\"contact\":true,\"rr\":false,\"ee\":false,\"loc\":1,\"per\":1000},"
            + "\"ft\":{\"s\":false,\"a\":false,\"d\":false,\"dist\":true,\"inc\":true,\"dp\":false,\"dpu\":10,\"hr\":false,\"te\":false,\"cp\":false,\"per\":1000},"
            + "\"rs\":{\"s\":false,\"a\":false,\"cad\":160,\"dist\":true,\"ws\":false,\"per\":1000},"
            + "\"ba\":{\"s\":true,\"a\":false},\"di\":{\"s\":false}}";

    final Context ctx;
    final Host host;
    final Ble ble;
    final Handler h = new Handler(Looper.getMainLooper());
    final SharedPreferences p;
    BluetoothManager bm;
    BluetoothGattServer server;
    BluetoothLeAdvertiser adv;
    boolean on, building;
    String error = "", oldName;
    long sent, sentFail;
    JSONObject cfg;

    final Map<String, BluetoothDevice> clients = new HashMap<>();
    final Map<String, Set<UUID>> subs = new HashMap<>();
    final Set<String> seenReads = new HashSet<>();
    final ArrayDeque<BluetoothGattService> toAdd = new ArrayDeque<>();
    final List<AdvertisingSetCallback> advs = new ArrayList<>();
    final Map<Integer, String> advState = new HashMap<>();
    final List<String> advDesc = new ArrayList<>();
    final Map<UUID, BluetoothGattCharacteristic> chars = new HashMap<>();

    // ------------------------------------------------------------ values (from the real devices)
    int hr = -1, batt = -1;
    boolean contact;
    final List<Integer> rr = new ArrayList<>();
    int ee = -1;
    long hrT, tmT, tick0;
    double sp = -1, inc = 0, dist = 0, dplus = 0, elapsed = 0;
    double srcDist = -1, srcDp = -1, srcEl = -1;
    String hrSrc = "", tmSrc = "";

    Emu(Context c, Host hs, Ble b) {
        ctx = c; host = hs; ble = b;
        p = c.getSharedPreferences("emu", Context.MODE_PRIVATE);
        cfg = load();
    }

    JSONObject load() {
        try {
            JSONObject d = new JSONObject(DEF), s = new JSONObject(p.getString("cfg", DEF));
            for (java.util.Iterator<String> it = d.keys(); it.hasNext(); ) {
                String k = it.next();
                if (!s.has(k)) s.put(k, d.get(k));
                else if (d.get(k) instanceof JSONObject && s.opt(k) instanceof JSONObject) {
                    JSONObject a = d.getJSONObject(k), b = s.getJSONObject(k);
                    for (java.util.Iterator<String> i2 = a.keys(); i2.hasNext(); ) { String k2 = i2.next(); if (!b.has(k2)) b.put(k2, a.get(k2)); }
                }
            }
            return s;
        } catch (Exception e) { try { return new JSONObject(DEF); } catch (Exception x) { return new JSONObject(); } }
    }

    JSONObject o(String k) { JSONObject x = cfg.optJSONObject(k); return x != null ? x : new JSONObject(); }
    boolean decl(String k) { return o(k).optBoolean("s"); }

    void setCfg(String json) {
        try {
            JSONObject n = new JSONObject(json);
            p.edit().putString("cfg", n.toString()).apply();
            cfg = load();
            host.log("diffusion : réglages enregistrés (" + cfg.optString("preset", "Personnalisé") + ")");
            if (on) rebuild(); else host.changed();
        } catch (Exception e) { host.log("✗ diffusion : réglages illisibles (" + e.getMessage() + ")"); }
    }

    // ------------------------------------------------------------ sources
    /** A device connected through the bridge: its heart-rate / treadmill notifications are kept on for the diffusion. */
    void ready(String id, BluetoothGatt g) { if (on) attach(id, g); }

    void attach(String id, BluetoothGatt g) {
        if (g == null) return;
        Set<UUID> pn = ble.pinned.get(id);
        if (pn == null) { pn = new HashSet<>(); ble.pinned.put(id, pn); }
        if (g.getService(HRS) != null) {
            pn.add(HRM); ble.internal(id, "notify", HRS, HRM, true, null);
            hrSrc = ble.nameOf(id);
            host.log("diffusion : source cardio " + hrSrc);
        }
        if (g.getService(FTM) != null) {
            pn.add(TD); ble.internal(id, "notify", FTM, TD, true, null);
            tmSrc = ble.nameOf(id);
            host.log("diffusion : source tapis " + tmSrc);
        }
        if (g.getService(BAS) != null && g.getService(HRS) != null) readBatt(id);
    }

    void readBatt(String id) {
        ble.internal(id, "read", BAS, BAT, false, v -> { if (v != null && v.length > 0) { batt = v[0] & 0xFF; host.changed(); } });
    }

    void gone(String id) {
        String n = ble.nameOf(id);
        if (n.equals(hrSrc)) { hrSrc = ""; hr = -1; }
        if (n.equals(tmSrc)) { tmSrc = ""; sp = -1; }
        if (on) host.changed();
    }

    static int u8(byte[] v, int i) { return v[i] & 0xFF; }
    static int u16(byte[] v, int i) { return (v[i] & 0xFF) | (v[i + 1] & 0xFF) << 8; }
    static int s16(byte[] v, int i) { return (short) u16(v, i); }

    /** Notification from a real device: decoded into the current values. */
    void value(String id, UUID s, UUID c, byte[] v) {
        if (v == null || v.length < 2) return;
        try {
            if (HRM.equals(c)) {
                int f = u8(v, 0), i = 1;
                if ((f & 1) != 0) { hr = u16(v, i); i += 2; } else { hr = u8(v, i); i += 1; }
                contact = (f & 6) != 4;
                if ((f & 8) != 0 && v.length >= i + 2) { ee = u16(v, i); i += 2; }
                if ((f & 16) != 0) for (; i + 1 < v.length; i += 2) { rr.add(u16(v, i)); if (rr.size() > 8) rr.remove(0); }
                hrT = System.currentTimeMillis();
                if (on && o("hr").optInt("per") == 0) sendHr();
            } else if (TD.equals(c)) {
                int f = u16(v, 0), i = 2;
                if ((f & 1) == 0) { sp = u16(v, i) / 100.0; i += 2; }
                if ((f & 2) != 0) i += 2;
                if ((f & 4) != 0) { srcDist = u8(v, i) | u8(v, i + 1) << 8 | u8(v, i + 2) << 16; i += 3; }
                if ((f & 8) != 0) { inc = s16(v, i) / 10.0; i += 4; }
                if ((f & 16) != 0) i += 4;
                if ((f & 32) != 0) i += 1;
                if ((f & 64) != 0) i += 1;
                if ((f & 128) != 0) i += 5;
                if ((f & 256) != 0) { int th = u8(v, i); i += 1; if (th > 0 && hrSrc.isEmpty()) { hr = th; hrT = System.currentTimeMillis(); } }
                if ((f & 512) != 0) i += 1;
                if ((f & 1024) != 0 && v.length >= i + 2) { srcEl = u16(v, i); i += 2; }
                tmT = System.currentTimeMillis();
            } else if (BAT.equals(c)) batt = u8(v, 0);
        } catch (Exception ignored) { }
    }

    /** Integration every 250 ms (distance, D+, time) for what the treadmill does not give. */
    final Runnable integ = new Runnable() {
        long last;
        @Override public void run() {
            long now = System.currentTimeMillis();
            if (last > 0 && sp > 0 && now - tmT < 5000) {
                double dt = (now - last) / 1000.0, m = sp / 3.6 * dt;
                dist += m;
                if (inc > 0) dplus += m * inc / Math.sqrt(10000 + inc * inc);
                elapsed += dt;
            }
            last = now;
            if (on) h.postDelayed(this, 250);
        }
    };

    double distM() { return srcDist >= 0 ? srcDist : dist; }
    double elS() { return srcEl >= 0 ? srcEl : elapsed; }

    // ------------------------------------------------------------ frames written by the emulated device
    byte[] hrFrame() {
        JSONObject c = o("hr");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int v = Math.max(0, hr), f = 0;
        boolean f16 = c.optBoolean("f16") || v > 255;
        if (f16) f |= 1;
        if (c.optBoolean("contact")) f |= hr > 0 && contact ? 6 : 4;
        boolean e = c.optBoolean("ee") && ee >= 0, r = c.optBoolean("rr") && !rr.isEmpty();
        if (e) f |= 8;
        if (r) f |= 16;
        b.write(f);
        b.write(v & 0xFF); if (f16) b.write(v >> 8);
        if (e) { b.write(ee & 0xFF); b.write(ee >> 8); }
        if (r) { for (int x : rr) { b.write(x & 0xFF); b.write(x >> 8); } rr.clear(); }
        return b.toByteArray();
    }

    byte[] ftFeatures() {
        JSONObject c = o("ft");
        long fe = 0, ts = 0;
        if (c.optBoolean("dist")) fe |= 1 << 2;
        if (c.optBoolean("inc")) fe |= 1 << 3;
        if (c.optBoolean("dp")) fe |= 1 << 4;
        if (c.optBoolean("hr")) fe |= 1 << 10;
        if (c.optBoolean("te")) fe |= 1 << 12;
        if (c.optBoolean("cp")) { ts |= 1; if (c.optBoolean("inc")) ts |= 2; }
        return new byte[]{(byte) fe, (byte) (fe >> 8), (byte) (fe >> 16), (byte) (fe >> 24), (byte) ts, (byte) (ts >> 8), (byte) (ts >> 16), (byte) (ts >> 24)};
    }

    byte[] tdFrame() {
        JSONObject c = o("ft");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int f = 0;
        if (c.optBoolean("dist")) f |= 4;
        if (c.optBoolean("inc")) f |= 8;
        if (c.optBoolean("dp")) f |= 16;
        if (c.optBoolean("hr")) f |= 256;
        if (c.optBoolean("te")) f |= 1024;
        b.write(f & 0xFF); b.write(f >> 8);
        int s = (int) Math.round(Math.max(0, sp) * 100);
        b.write(s & 0xFF); b.write(s >> 8);
        if ((f & 4) != 0) { int d = (int) Math.round(distM()); b.write(d & 0xFF); b.write(d >> 8); b.write(d >> 16); }
        if ((f & 8) != 0) {
            int i = (int) Math.round(inc * 10), r = (int) Math.round(Math.toDegrees(Math.atan(inc / 100)) * 10);
            b.write(i & 0xFF); b.write(i >> 8); b.write(r & 0xFF); b.write(r >> 8);
        }
        if ((f & 16) != 0) { int g = (int) Math.round(dplus * c.optInt("dpu", 10)); g = Math.min(g, 65535); b.write(g & 0xFF); b.write(g >> 8); b.write(0); b.write(0); }
        if ((f & 256) != 0) b.write(Math.max(0, Math.min(255, hr)));
        if ((f & 1024) != 0) { int t = (int) Math.min(65535, Math.round(elS())); b.write(t & 0xFF); b.write(t >> 8); }
        return b.toByteArray();
    }

    byte[] rsFeatures() {
        JSONObject c = o("rs");
        int f = 0;
        if (c.optBoolean("dist")) f |= 2;
        if (c.optBoolean("ws")) f |= 4;
        return new byte[]{(byte) f, 0};
    }

    byte[] rsFrame() {
        JSONObject c = o("rs");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        double kmh = Math.max(0, sp);
        int f = 0;
        boolean d = c.optBoolean("dist");
        if (d) f |= 2;
        if (c.optBoolean("ws") && kmh >= 7) f |= 4;
        b.write(f);
        int s = (int) Math.round(kmh / 3.6 * 256);
        b.write(s & 0xFF); b.write(s >> 8);
        b.write(kmh > 0.3 ? Math.max(0, Math.min(255, c.optInt("cad", 160))) : 0);
        if (d) { long m = Math.round(distM() * 10); b.write((int) (m & 0xFF)); b.write((int) (m >> 8 & 0xFF)); b.write((int) (m >> 16 & 0xFF)); b.write((int) (m >> 24 & 0xFF)); }
        return b.toByteArray();
    }

    // ------------------------------------------------------------ sending
    void notifyAll(UUID cu, byte[] v) {
        BluetoothGattCharacteristic ch = chars.get(cu);
        if (ch == null || server == null) return;
        boolean ind = (ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0;
        for (Map.Entry<String, BluetoothDevice> cl : clients.entrySet()) {
            Set<UUID> sb = subs.get(cl.getKey());
            if (sb == null || !sb.contains(cu)) continue;
            boolean ok;
            try {
                if (Build.VERSION.SDK_INT >= 33) ok = server.notifyCharacteristicChanged(cl.getValue(), ch, ind, v) == 0;
                else { ch.setValue(v); ok = server.notifyCharacteristicChanged(cl.getValue(), ch, ind); }
            } catch (Exception x) { ok = false; }
            if (ok) { if (++sent == 1) host.log("diffusion : premières données envoyées à " + label(cl.getValue()) + " (" + name16(cu) + " = " + Ble.hex(v) + ")"); }
            else if (++sentFail % 20 == 1) host.log("✗ diffusion : envoi refusé par Android (" + sentFail + " fois)");
        }
    }

    void sendHr() { if (decl("hr") && hr > 0 && System.currentTimeMillis() - hrT < 5000) notifyAll(HRM, hrFrame()); }

    final Runnable hrLoop = new Runnable() { @Override public void run() { sendHr(); int pr = o("hr").optInt("per"); if (on && pr > 0) h.postDelayed(this, pr); } };
    final Runnable ftLoop = new Runnable() { @Override public void run() { if (decl("ft") && sp >= 0) notifyAll(TD, tdFrame()); if (on) h.postDelayed(this, Math.max(250, o("ft").optInt("per", 1000))); } };
    final Runnable rsLoop = new Runnable() { @Override public void run() { if (decl("rs") && sp >= 0) notifyAll(RSM, rsFrame()); if (on) h.postDelayed(this, Math.max(250, o("rs").optInt("per", 1000))); } };
    final Runnable baLoop = new Runnable() { @Override public void run() {
        if (decl("ba")) notifyAll(BAT, new byte[]{(byte) (batt >= 0 ? batt : 100)});
        for (Ble.Conn c : new ArrayList<>(ble.conns.values())) if (c.connected && c.g != null && c.g.getService(BAS) != null && c.g.getService(HRS) != null) readBatt(c.id);
        if (on) h.postDelayed(this, 60000);
    } };

    // ------------------------------------------------------------ start / stop
    void start() {
        if (on) return;
        on = true;
        host.log("diffusion : activée");
        for (Ble.Conn c : new ArrayList<>(ble.conns.values())) if (c.connected) attach(c.id, c.g);
        h.post(integ);
        rebuild();
    }

    void stop() {
        if (!on) return;
        teardown();
        on = false; error = "";
        h.removeCallbacks(integ); h.removeCallbacks(hrLoop); h.removeCallbacks(ftLoop); h.removeCallbacks(rsLoop); h.removeCallbacks(baLoop);
        ble.pinned.clear();
        host.log("diffusion : arrêtée");
        host.changed();
    }

    void teardown() {
        building = false;
        h.removeCallbacks(hrLoop); h.removeCallbacks(ftLoop); h.removeCallbacks(rsLoop); h.removeCallbacks(baLoop);
        if (adv != null) for (AdvertisingSetCallback cb : advs) { try { adv.stopAdvertisingSet(cb); } catch (Exception ignored) { } }
        advs.clear(); advState.clear(); advDesc.clear();
        if (server != null) {
            for (BluetoothDevice d : clients.values()) { try { server.cancelConnection(d); } catch (Exception ignored) { } }
            try { server.close(); } catch (Exception ignored) { }
        }
        server = null; clients.clear(); subs.clear(); chars.clear(); toAdd.clear(); seenReads.clear();
        restoreName();
    }

    void restoreName() {
        if (oldName == null || bm == null) return;
        try { bm.getAdapter().setName(oldName); host.log("diffusion : nom Bluetooth du téléphone rétabli « " + oldName + " »"); } catch (Exception ignored) { }
        oldName = null;
    }

    BluetoothGattCharacteristic ch(BluetoothGattService s, UUID u, int props, int perm) {
        BluetoothGattCharacteristic c = new BluetoothGattCharacteristic(u, props, perm);
        if ((props & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0)
            c.addDescriptor(new BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
        s.addCharacteristic(c);
        chars.put(u, c);
        return c;
    }

    static final int R = BluetoothGattCharacteristic.PROPERTY_READ, N = BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            W = BluetoothGattCharacteristic.PROPERTY_WRITE, I = BluetoothGattCharacteristic.PROPERTY_INDICATE,
            PR = BluetoothGattCharacteristic.PERMISSION_READ, PW = BluetoothGattCharacteristic.PERMISSION_WRITE;

    /** Builds the GATT database from the settings (declared services), then advertises. */
    void rebuild() {
        teardown();
        error = "";
        bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter a = bm == null ? null : bm.getAdapter();
        if (a == null || !a.isEnabled()) { error = "Bluetooth désactivé"; host.changed(); return; }
        if (!a.isMultipleAdvertisementSupported() || a.getBluetoothLeAdvertiser() == null) { error = "ce téléphone ne sait pas émettre"; host.log("✗ diffusion : " + error); host.changed(); return; }
        server = bm.openGattServer(ctx, cb);
        if (server == null) { error = "serveur Bluetooth impossible à ouvrir"; host.log("✗ diffusion : " + error); host.changed(); return; }
        List<String> desc = new ArrayList<>();
        if (decl("hr")) {
            BluetoothGattService s = new BluetoothGattService(HRS, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            ch(s, HRM, N, 0);
            if (o("hr").optInt("loc") > 0) ch(s, BSL, R, PR);
            if (o("hr").optBoolean("ee")) ch(s, HCP, W, PW);
            toAdd.add(s); desc.add("cardio");
        }
        if (decl("ft")) {
            BluetoothGattService s = new BluetoothGattService(FTM, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            ch(s, FEA, R, PR);
            ch(s, TD, N, 0);
            if (o("ft").optBoolean("cp")) { ch(s, SPR, R, PR); ch(s, FCP, W | I, PW); ch(s, FST, N, 0); }
            if (o("ft").optBoolean("inc")) ch(s, INR, R, PR);
            toAdd.add(s); desc.add("tapis FTMS");
        }
        if (decl("rs")) {
            BluetoothGattService s = new BluetoothGattService(RSC, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            ch(s, RSM, N, 0);
            ch(s, RSF, R, PR);
            if (o("rs").optBoolean("dist")) ch(s, SCP, W | I, PW);
            toAdd.add(s); desc.add("foulée");
        }
        if (decl("ba")) { BluetoothGattService s = new BluetoothGattService(BAS, BluetoothGattService.SERVICE_TYPE_PRIMARY); ch(s, BAT, R | N, PR); toAdd.add(s); desc.add("batterie"); }
        if (decl("di")) { BluetoothGattService s = new BluetoothGattService(DIS, BluetoothGattService.SERVICE_TYPE_PRIMARY); ch(s, MAN, R, PR); ch(s, MOD, R, PR); toAdd.add(s); desc.add("infos"); }
        if (toAdd.isEmpty()) { error = "aucun service déclaré"; host.changed(); return; }
        building = true;
        host.log("diffusion : services déclarés : " + String.join(", ", desc));
        server.addService(toAdd.poll());
        host.changed();
    }

    /** Readable values of the emulated device. */
    byte[] readValue(UUID u) {
        if (BSL.equals(u)) return new byte[]{(byte) o("hr").optInt("loc", 1)};
        if (BAT.equals(u)) return new byte[]{(byte) (batt >= 0 ? batt : 100)};
        if (MAN.equals(u)) return "Free Studio".getBytes(StandardCharsets.UTF_8);
        if (MOD.equals(u)) return "App Hike Connexion".getBytes(StandardCharsets.UTF_8);
        if (FEA.equals(u)) return ftFeatures();
        if (SPR.equals(u)) return new byte[]{100, 0, (byte) 0xD0, 0x07, 10, 0};           // 1 to 20 km/h, step 0.1
        if (INR.equals(u)) return new byte[]{0, 0, (byte) 0x96, 0, 5, 0};                  // 0 to 15 %, step 0.5
        if (RSF.equals(u)) return rsFeatures();
        if (TD.equals(u)) return tdFrame();
        if (RSM.equals(u)) return rsFrame();
        if (HRM.equals(u)) return hrFrame();
        return new byte[0];
    }

    /** All services added: advertisements (one, or one per announced service), then the sending loops. */
    void advertiseAll() {
        building = false;
        BluetoothAdapter a = bm.getAdapter();
        adv = a.getBluetoothLeAdvertiser();
        if (adv == null) { error = "émetteur indisponible"; host.changed(); return; }
        String nm = cfg.optString("name", "App Hike Connexion").trim();
        if (!nm.isEmpty() && !nm.equals(a.getName())) {
            String was = a.getName();
            boolean ok = false;
            try { ok = a.setName(nm); } catch (Exception ignored) { }
            if (ok) { if (oldName == null) oldName = was; host.log("diffusion : nom Bluetooth du téléphone « " + nm + " » (rétabli à l'arrêt)"); }
            else host.log("✗ diffusion : nom « " + nm + " » refusé par Android, nom du téléphone utilisé");
        }
        List<UUID[]> groups = new ArrayList<>();
        List<UUID> ann = new ArrayList<>();
        if (decl("hr") && o("hr").optBoolean("a")) ann.add(HRS);
        if (decl("ft") && o("ft").optBoolean("a")) ann.add(FTM);
        if (decl("rs") && o("rs").optBoolean("a")) ann.add(RSC);
        if (decl("ba") && o("ba").optBoolean("a")) ann.add(BAS);
        if (cfg.optBoolean("sep") && ann.size() > 1) for (UUID u : ann) groups.add(new UUID[]{u});
        else groups.add(ann.toArray(new UUID[0]));
        boolean ftData = decl("ft") && o("ft").optBoolean("d");
        boolean namePrim = "p".equals(cfg.optString("nameIn"));
        for (int gi = 0; gi < groups.size(); gi++) {
            UUID[] g = groups.get(gi);
            AdvertiseData.Builder d = new AdvertiseData.Builder().setIncludeDeviceName(namePrim);
            List<String> shown = new ArrayList<>();
            boolean hasFt = false;
            for (UUID u : g) { d.addServiceUuid(new ParcelUuid(u)); shown.add(short16(u)); if (u.equals(FTM)) hasFt = true; }
            if (ftData && (hasFt || groups.size() == 1)) { d.addServiceData(new ParcelUuid(FTM), new byte[]{1, 1, 0}); shown.add("données FTMS 01 01 00"); }
            AdvertiseData resp = new AdvertiseData.Builder().setIncludeDeviceName(!namePrim).build();
            AdvertisingSetParameters par = new AdvertisingSetParameters.Builder().setLegacyMode(true).setConnectable(true).setScannable(true)
                    .setInterval(AdvertisingSetParameters.INTERVAL_LOW).setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH).build();
            final int k = gi;
            final String ds = (shown.isEmpty() ? "nom seul" : String.join(", ", shown)) + (namePrim ? " + nom" : " · nom dans la réponse au scan");
            advDesc.add(ds);
            AdvertisingSetCallback acb = new AdvertisingSetCallback() {
                @Override public void onAdvertisingSetStarted(AdvertisingSet set, int tx, int status) {
                    h.post(() -> {
                        if (status == ADVERTISE_SUCCESS) { advState.put(k, "ok"); host.log("diffusion : annonce " + (k + 1) + " émise (" + ds + ")"); }
                        else { advState.put(k, "échec " + status); host.log("✗ diffusion : annonce " + (k + 1) + " refusée (code " + status + (status == 1 ? " : trop longue, plus de 31 octets" : "") + ")"); }
                        host.changed();
                    });
                }
                @Override public void onAdvertisingSetStopped(AdvertisingSet set) { h.post(() -> { advState.remove(k); host.changed(); }); }
            };
            advs.add(acb);
            advState.put(k, "démarrage");
            try { adv.startAdvertisingSet(par, d.build(), resp, null, null, acb); }
            catch (Exception x) { advState.put(k, "échec"); host.log("✗ diffusion : annonce impossible (" + x.getMessage() + ")"); }
        }
        if (decl("hr")) h.postDelayed(hrLoop, Math.max(250, o("hr").optInt("per", 1000)));
        if (decl("ft")) h.postDelayed(ftLoop, 1000);
        if (decl("rs")) h.postDelayed(rsLoop, 1000);
        if (decl("ba")) h.postDelayed(baLoop, 5000);
        host.changed();
    }

    String label(BluetoothDevice d) { String n = null; try { n = d.getName(); } catch (Exception ignored) { } return (n != null ? n : "appareil") + " " + d.getAddress(); }

    final BluetoothGattServerCallback cb = new BluetoothGattServerCallback() {
        @Override public void onServiceAdded(int st, BluetoothGattService s) {
            h.post(() -> {
                if (!on || server == null) return;
                if (st != 0) host.log("✗ diffusion : service " + short16(s.getUuid()) + " refusé (statut " + st + ")");
                if (!toAdd.isEmpty()) server.addService(toAdd.poll());
                else advertiseAll();
            });
        }

        @Override public void onConnectionStateChange(BluetoothDevice d, int st, int ns) {
            h.post(() -> {
                if (!on || host.isCentral(d.getAddress())) return;
                if (ns == BluetoothProfile.STATE_CONNECTED) { clients.put(d.getAddress(), d); host.log("montre : " + label(d) + " connectée"); }
                else if (ns == BluetoothProfile.STATE_DISCONNECTED) { clients.remove(d.getAddress()); subs.remove(d.getAddress()); host.log("montre : " + label(d) + " déconnectée (statut " + st + ")"); }
                host.changed();
            });
        }

        @Override public void onCharacteristicReadRequest(BluetoothDevice d, int rid, int off, BluetoothGattCharacteristic c) {
            byte[] v = readValue(c.getUuid());
            byte[] part = off >= v.length ? new byte[0] : Arrays.copyOfRange(v, off, v.length);
            try { server.sendResponse(d, rid, BluetoothGatt.GATT_SUCCESS, off, part); } catch (Exception ignored) { }
            String k = d.getAddress() + c.getUuid();
            if (off == 0 && seenReads.add(k)) h.post(() -> host.log("montre : lit " + name16(c.getUuid()) + " → " + Ble.hex(v)));
        }

        @Override public void onDescriptorReadRequest(BluetoothDevice d, int rid, int off, BluetoothGattDescriptor de) {
            Set<UUID> s = subs.get(d.getAddress());
            boolean en = s != null && s.contains(de.getCharacteristic().getUuid());
            try { server.sendResponse(d, rid, BluetoothGatt.GATT_SUCCESS, 0, en ? new byte[]{1, 0} : new byte[]{0, 0}); } catch (Exception ignored) { }
        }

        @Override public void onDescriptorWriteRequest(BluetoothDevice d, int rid, BluetoothGattDescriptor de, boolean prep, boolean resp, int off, byte[] v) {
            UUID cu = de.getCharacteristic().getUuid();
            boolean en = v != null && v.length > 0 && (v[0] & 3) != 0;
            if (resp) try { server.sendResponse(d, rid, BluetoothGatt.GATT_SUCCESS, 0, v); } catch (Exception ignored) { }
            h.post(() -> {
                Set<UUID> s = subs.get(d.getAddress());
                if (s == null) { s = new HashSet<>(); subs.put(d.getAddress(), s); }
                if (en) s.add(cu); else s.remove(cu);
                clients.put(d.getAddress(), d);
                host.log("montre : " + (en ? "s'abonne à " : "se désabonne de ") + name16(cu));
                if (en && HRM.equals(cu)) sendHr();
                host.changed();
            });
        }

        @Override public void onCharacteristicWriteRequest(BluetoothDevice d, int rid, BluetoothGattCharacteristic c, boolean prep, boolean resp, int off, byte[] v) {
            if (resp) try { server.sendResponse(d, rid, BluetoothGatt.GATT_SUCCESS, 0, null); } catch (Exception ignored) { }
            UUID u = c.getUuid();
            byte op = v != null && v.length > 0 ? v[0] : 0;
            h.post(() -> {
                host.log("montre : écrit " + Ble.hex(v) + " sur " + name16(u) + " (accepté, non transmis au tapis)");
                // control points: answer "success" (response code 0x80 / 0x10, request, result 1)
                if (FCP.equals(u)) notifyAll(FCP, new byte[]{(byte) 0x80, op, 1});
                else if (SCP.equals(u)) notifyAll(SCP, new byte[]{0x10, op, 1});
            });
        }
    };

    JSONObject state() {
        JSONObject s = new JSONObject();
        try {
            JSONArray cl = new JSONArray(), ad = new JSONArray();
            for (Map.Entry<String, BluetoothDevice> e : clients.entrySet()) {
                Set<UUID> sb = subs.get(e.getKey());
                List<String> l = new ArrayList<>();
                if (sb != null) for (UUID c : sb) l.add(name16(c));
                cl.put(new JSONObject().put("name", label(e.getValue())).put("subs", String.join(", ", l)));
            }
            int nAdv = 0;
            for (int i = 0; i < advDesc.size(); i++) {
                String st = advState.containsKey(i) ? advState.get(i) : "";
                if ("ok".equals(st)) nAdv++;
                ad.put(new JSONObject().put("d", advDesc.get(i)).put("st", st));
            }
            long now = System.currentTimeMillis();
            JSONObject v = new JSONObject()
                    .put("hr", hr > 0 && now - hrT < 5000 ? hr : -1).put("hrSrc", hrSrc).put("batt", batt)
                    .put("sp", sp >= 0 && now - tmT < 5000 ? sp : -1).put("inc", inc).put("dist", distM()).put("dp", dplus).put("el", elS()).put("tmSrc", tmSrc);
            s.put("on", on).put("adv", nAdv > 0).put("advs", ad).put("error", error).put("clients", cl).put("sent", sent)
                    .put("name", bm != null ? bm.getAdapter().getName() : "").put("cfg", cfg).put("v", v);
        } catch (Exception ignored) { }
        return s;
    }

    static String fmt(double x) { return String.format(Locale.FRANCE, "%.1f", x); }
}
