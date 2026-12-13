package fr.freestudio.apphikepont;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * App Hike Connexion (bridge): foreground service (permanent notification) holding the native Bluetooth (treadmill, belt)
 * and the local channel (WebSocket 127.0.0.1:47826) used by the App Hike page in Chrome.
 * If the page goes away for more than 10 s, the devices are released.
 */
public class PontService extends Service implements Ble.Out, Ble.Host, WsServer.Handler, Emu.Host {
    static final String STOP = "fr.freestudio.apphikepont.STOP";
    static PontService instance;
    static final List<String> LOG = new ArrayList<>();
    static Runnable onChange;

    final Handler h = new Handler(Looper.getMainLooper());
    Ble ble;
    WsServer ws;
    Emu watch;
    Audio audio;
    String error = "";
    boolean page;
    final Runnable releaseAll = () -> { if (!page) { log("page absente depuis 10 s : appareils libérés"); ble.closeAll(); ble.watched.clear(); ble.filters = null; changed(); } };

    /** Journal recording on/off (saved in the "journal" preferences, on by default). */
    static volatile boolean LOG_ON = true;
    static void loadLogOn(android.content.Context c) { LOG_ON = c.getSharedPreferences("journal", MODE_PRIVATE).getBoolean("on", true); }

    static void addLog(String s) {
        if (!LOG_ON) return;
        synchronized (LOG) {
            LOG.add(new SimpleDateFormat("HH:mm:ss", Locale.FRANCE).format(new Date()) + "  " + s);
            if (LOG.size() > 400) LOG.subList(0, 100).clear();
        }
    }

    @Override public void log(String s) { addLog(s); Runnable r = onChange; if (r != null) h.post(r); }

    @Override public boolean btAllowed() {
        if (Build.VERSION.SDK_INT >= 31)
            return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /** Audio state to App Hike (settings: speaker switch and list). */
    final Runnable pushAudio = () -> { try { if (page && audio != null) event(new JSONObject().put("t", "audio").put("s", audio.state())); } catch (Exception ignored) { } };

    @Override public void changed() {
        h.removeCallbacks(pushAudio);
        h.postDelayed(pushAudio, 400);
        h.removeCallbacks(updateNotif);
        h.postDelayed(updateNotif, 300);
        Runnable r = onChange;
        if (r != null) h.post(r);
    }

    final Runnable updateNotif = () -> {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && instance == this) nm.notify(1, notif());
    };

    String status() {
        String d = ble == null ? "" : ble.connectedNames();
        return (error.isEmpty() ? "" : error + " · ")
                + (page ? "App Hike connectée" : "En attente d'App Hike")
                + (d.isEmpty() ? "" : " · " + d)
                + (audio == null || audio.statusText().isEmpty() ? "" : " · " + audio.statusText())
                + (watch != null && watch.on ? " · diffusion : " + (watch.clients.isEmpty() ? "en attente" : "montre connectée") : "");
    }

    Notification notif() {
        // "Ouvrir": App Hike Connexion in full mode (Bluetooth data server and all its settings unfolded)
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class).putExtra("complet", true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, PontService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "pont")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("App Hike Connexion active")
                .setContentText(status())
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Ouvrir App Hike Connexion", open).build())
                .addAction(new Notification.Action.Builder(null, "Arrêter", stop).build())
                .build();
    }

    @Override public void onCreate() {
        super.onCreate();
        loadLogOn(this);
        instance = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("pont", "App Hike Connexion", NotificationManager.IMPORTANCE_LOW));
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, notif(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        else startForeground(1, notif());
        ble = new Ble(this, this, this);
        ws = new WsServer(this);
        new Thread(() -> {
            try { ws.start(); }
            catch (Exception e) { h.post(() -> { error = "canal local indisponible (" + e.getMessage() + ")"; log("✗ " + error); changed(); }); }
        }, "ws-start").start();
        watch = new Emu(this, this, ble);
        h.postDelayed(keepAlive, 15000);
        if (getSharedPreferences("watch", MODE_PRIVATE).getBoolean("on", false)) watch.start();
        audio = new Audio(this, this);
        try { audio.start(); } catch (Exception e) { log("✗ audio : " + e.getMessage()); }
        log("App Hike Connexion démarrée");
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        if (i != null && STOP.equals(i.getAction())) { stopSelf(); return START_NOT_STICKY; }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        instance = null;
        h.removeCallbacksAndMessages(null);
        if (ws != null) ws.stop();
        if (watch != null) watch.stop();
        if (audio != null) audio.stop();
        if (ble != null) ble.closeAll();
        log("App Hike Connexion arrêtée");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }

    // ------------------------------------------------------------ channel -> page
    @Override public void reply(int rq, Object value, String errName, String errMsg) {
        try {
            JSONObject o = new JSONObject().put("t", "res").put("rq", rq).put("ok", errName == null);
            if (errName == null) o.put("v", value == null ? JSONObject.NULL : value);
            else o.put("n", errName).put("e", errMsg == null ? "" : errMsg);
            event(o);
        } catch (Exception ignored) { }
    }

    @Override public void event(JSONObject e) {
        if (ws != null) ws.send(e.toString());
    }

    // ------------------------------------------------------------ devices -> diffusion (test bench)
    @Override public void ready(String id, android.bluetooth.BluetoothGatt g) { if (watch != null) watch.ready(id, g); }
    @Override public void value(String id, java.util.UUID s, java.util.UUID c, byte[] v) { rx.put(id, System.currentTimeMillis()); if (watch != null) watch.value(id, s, c, v); }

    // ------------------------------------------------------------ keep-alive: every 15 s, a device silent for 15 s is read once;
    // two reads without answer = silent link -> closed so that App Hike reconnects it (works with the screen off).
    final java.util.Map<String, Long> rx = new java.util.HashMap<>();
    final java.util.Map<String, Integer> kaFail = new java.util.HashMap<>();
    final Runnable keepAlive = new Runnable() {
        @Override public void run() {
            long now = System.currentTimeMillis();
            for (Ble.Conn c : new java.util.ArrayList<>(ble.conns.values())) {
                if (!c.connected || c.g == null) continue;
                Long l = rx.get(c.id);
                if (l != null && now - l < 15000) { kaFail.remove(c.id); continue; }
                java.util.UUID sv, ch;
                if (c.g.getService(Emu.FTM) != null) { sv = Emu.FTM; ch = Emu.FEA; }
                else if (c.g.getService(Emu.BAS) != null) { sv = Emu.BAS; ch = Emu.BAT; }
                else continue;
                final String id = c.id;
                final Ble.Conn cc = c;
                ble.internal(id, "read", sv, ch, false, v -> {
                    if (v != null) { rx.put(id, System.currentTimeMillis()); if (kaFail.remove(id) != null) log("signe de vie : " + ble.nameOf(id) + " répond de nouveau"); return; }
                    int n = kaFail.containsKey(id) ? kaFail.get(id) + 1 : 1;
                    kaFail.put(id, n);
                    log("signe de vie : " + ble.nameOf(id) + " sans réponse (" + n + "/2)");
                    if (n >= 2) {
                        kaFail.remove(id);
                        log("⚠ liaison muette avec " + ble.nameOf(id) + " : fermée pour que App Hike la rouvre");
                        try { cc.g.disconnect(); } catch (Exception ignored) { }
                    }
                });
            }
            h.postDelayed(this, 15000);
        }
    };
    @Override public void gone(String id) { if (watch != null) watch.gone(id); }

    // ------------------------------------------------------------ page -> channel (reader thread: posted to the main thread)
    @Override public void onOpen(String origin) {
        h.post(() -> {
            page = true;
            h.removeCallbacks(releaseAll);
            log("App Hike connectée (" + origin + ")");
            String v;
            try { v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { v = "?"; }
            try { event(new JSONObject().put("t", "hello").put("v", v).put("devices", ble.allowed())); } catch (Exception ignored) { }
            changed();
        });
    }

    @Override public void onClose() {
        h.post(() -> {
            page = false;
            log("App Hike déconnectée");
            h.removeCallbacks(releaseAll);
            h.postDelayed(releaseAll, 10000);
            changed();
        });
    }

    @Override public void onLog(String s) { h.post(() -> log(s)); }

    @Override public boolean isCentral(String a) { return ble != null && ble.conns.containsKey(a); }

    @Override public void onText(String text) {
        h.post(() -> {
            try {
                JSONObject m = new JSONObject(text);
                String f = m.optString("f");
                int rq = m.optInt("rq", -1);
                JSONArray a = m.optJSONArray("a");
                if (a == null) a = new JSONArray();
                switch (f) {
                    case "scan": ble.scan(a.optString(0, "{}"), a.optBoolean(1)); break;
                    case "allow": ble.allow(a.optString(0), a.isNull(1) ? null : a.optString(1)); break;
                    case "watch": ble.watch(a.optString(0), a.optBoolean(1)); break;
                    case "connect": ble.connect(rq, a.optString(0)); break;
                    case "disconnect": ble.disconnect(a.optString(0)); break;
                    case "op": ble.op(rq, a.optString(0), a.optString(1), a.optString(2), a.optString(3), a.optString(4), a.optBoolean(5)); break;
                    case "ping": event(new JSONObject().put("t", "pong")); break;
                    case "audio": pushAudio.run(); break;
                    case "audioCon": if (audio != null) audio.connectNow(a.optString(0)); break;
                    case "audioDis": if (audio != null) audio.disconnectNow(a.optString(0)); break;
                    default: if (rq >= 0) reply(rq, null, "NotSupportedError", "fonction inconnue : " + f);
                }
            } catch (Exception e) { log("message illisible : " + e.getMessage()); }
        });
    }
}
