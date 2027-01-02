package fr.freestudio.apphikecarte;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.OnNmeaMessageListener;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * App Hike Carte : carte (page locale assets/carte.html, Leaflet) avec la position GPS et la boussole du téléphone.
 * Les capteurs sont lus ici en natif et transmis à la page (AHC.loc / AHC.head).
 */
public class MainActivity extends Activity implements SensorEventListener, LocationListener {
    final Handler h = new Handler(Looper.getMainLooper());
    WebView web;
    SensorManager sm;
    LocationManager lm;
    boolean pageOk = false, running = false, eco = false, compassOn = true, gpsOn = true;
    float decl = 0f;
    boolean declOk = false;
    int magAcc = -1, sats = -1, satsFix = -1;
    double mslAlt = Double.NaN;
    long mslT = 0, lastHeadPush = 0;
    final float[] rm = new float[9];

    boolean dark() { return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES; }

    void bars() {
        int c = dark() ? Color.parseColor("#171815") : Color.parseColor("#F6F5F1");
        getWindow().setStatusBarColor(c);
        getWindow().setNavigationBarColor(c);
        if (Build.VERSION.SDK_INT >= 30 && getWindow().getInsetsController() != null) {
            int m = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            getWindow().getInsetsController().setSystemBarsAppearance(dark() ? 0 : m, m);
        } else getWindow().getDecorView().setSystemUiVisibility(dark() ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
    }

    class Bridge {
        @JavascriptInterface public void askPerm() { h.post(MainActivity.this::perm); }
        @JavascriptInterface public void openSettings() {
            h.post(() -> { try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); } catch (Exception e) { } });
        }
        @JavascriptInterface public void keepOn(boolean on) {
            h.post(() -> { if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); });
        }
        @JavascriptInterface public String version() {
            try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "?"; }
        }
        @JavascriptInterface public boolean hasCompass() { return sm != null && (sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null || sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR) != null); }
        // modèle d'URL des tuiles d'un fond ({z} {x} {y}), servi par https://tuiles.apphike/<id>/z/x/y (cartes hors ligne d'abord)
        @JavascriptInterface public void setTpl(String id, String tpl) { if (id.matches("[a-z0-9]+")) TPL.put(id, tpl); }
        @JavascriptInterface public void dlStart(String id, double n, double s, double e, double w, int z0, int z1, int th) { download(id, n, s, e, w, z0, z1, th); }
        // mode économie : GPS toutes les 5 s, boussole ralentie
        @JavascriptInterface public void setEco(boolean on) { h.post(() -> { eco = on; if (running) { regSensors(); startLoc(); } }); }
        @JavascriptInterface public void gps(boolean on) { h.post(() -> { gpsOn = on; if (running) { if (on) startLoc(); else stopLoc(); } pushPerm(); }); }
        @JavascriptInterface public void compass(boolean on) { h.post(() -> { compassOn = on; if (running) regSensors(); }); }
        // luminosité de la fenêtre de l'app (-1 = celle du téléphone)
        @JavascriptInterface public void setBright(float v) {
            h.post(() -> { WindowManager.LayoutParams lp = getWindow().getAttributes(); lp.screenBrightness = v < 0 ? WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE : Math.max(0.02f, Math.min(1f, v)); getWindow().setAttributes(lp); });
        }
        // requête texte (recherche de lieu), réponse dans AHC.httpCb(id, statut, texte)
        @JavascriptInterface public void http(String id, String url) {
            new Thread(() -> {
                int st = 0; String t = "";
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(8000); c.setReadTimeout(12000);
                    c.setRequestProperty("User-Agent", "AppHikeCarte/1.0 (Android; app de randonnee App Hike)");
                    c.setRequestProperty("Accept-Language", "fr");
                    st = c.getResponseCode();
                    InputStream in = st < 400 ? c.getInputStream() : c.getErrorStream();
                    if (in != null) { ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] b = new byte[8192]; int k; while ((k = in.read(b)) > 0) bo.write(b, 0, k); t = bo.toString("UTF-8"); }
                    c.disconnect();
                } catch (Exception e) { t = String.valueOf(e.getMessage()); }
                final int fs = st; final String ft = t;
                h.post(() -> js("AHC.httpCb(" + JSONObject.quote(id) + "," + fs + "," + JSONObject.quote(ft) + ")"));
            }).start();
        }
        // présence des tuiles : spec "z,x,y;z,x,y…" → chaîne de 0/1
        @JavascriptInterface public String have(String id, String spec) {
            if (!id.matches("[a-z0-9]+")) return "";
            StringBuilder sb = new StringBuilder();
            for (String t : spec.split(";")) { if (t.isEmpty()) continue; String[] p = t.split(","); try { File f = tileFile(id, Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2])); sb.append(f.exists() && f.length() > 0 ? '1' : '0'); } catch (Exception e) { sb.append('0'); } }
            return sb.toString();
        }
        @JavascriptInterface public void dlTiles(String id, String spec, int th) {
            java.util.ArrayList<int[]> L = new java.util.ArrayList<>();
            for (String t : spec.split(";")) { if (t.isEmpty()) continue; String[] p = t.split(","); try { L.add(new int[]{Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2])}); } catch (Exception e) { } }
            runDl(id, L, th);
        }
        @JavascriptInterface public void dlCancel() { dlStop.set(true); }
        @JavascriptInterface public String offInfo() {
            JSONObject o = new JSONObject();
            try { File[] L = new File(getFilesDir(), "tuiles").listFiles(); if (L != null) for (File d : L) { long[] c = new long[2]; du(d, c); JSONObject x = new JSONObject(); x.put("n", c[0]); x.put("b", c[1]); o.put(d.getName(), x); } } catch (Exception e) { }
            return o.toString();
        }
        @JavascriptInterface public void offClear(String id) { if (id.matches("[a-z0-9]+")) rm(new File(new File(getFilesDir(), "tuiles"), id)); }
        @JavascriptInterface public void ready() { h.post(() -> { pageOk = true; pushPerm(); if (hasPerm()) startLoc(); }); }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        bars();
        sm = (SensorManager) getSystemService(SENSOR_SERVICE);
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        web = new WebView(this);
        web.setBackgroundColor(dark() ? Color.parseColor("#171815") : Color.parseColor("#F6F5F1"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setAllowFileAccess(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setUserAgentString(s.getUserAgentString() + " AppHikeCarte");
        web.addJavascriptInterface(new Bridge(), "AHN");
        web.setWebChromeClient(new android.webkit.WebChromeClient() { // boîtes confirm() + choix de fichier (GPX)
            @Override public boolean onShowFileChooser(WebView v, android.webkit.ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT); i.addCategory(Intent.CATEGORY_OPENABLE); i.setType("*/*");
                try { startActivityForResult(Intent.createChooser(i, "Ouvrir un fichier GPX"), 7); } catch (Exception e) { fileCb = null; cb.onReceiveValue(null); return false; }
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("tuiles.apphike".equals(u.getHost())) return tile(u);
                return null;
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("file".equals(u.getScheme())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception e) { }
                return true;
            }
        });
        setContentView(web);
        new Thread(() -> { rm(new File(getCacheDir(), "rendu-nb")); rm(new File(getCacheDir(), "rendu-nb2")); rm(new File(getCacheDir(), "rendu-nb3")); rm(new File(getCacheDir(), "rendu-nb4")); rm(new File(getCacheDir(), "rendu-nb5")); rm(new File(getCacheDir(), "rendu-nb6")); rm(new File(getCacheDir(), "rendu-nb7")); rm(new File(getCacheDir(), "rendu-nb8")); }).start();   // tuiles converties avec l'ancien rendu
        web.loadUrl("file:///android_asset/carte.html");
        perm();
    }

    final ConcurrentHashMap<String, String> TPL = new ConcurrentHashMap<>();
    final AtomicBoolean dlStop = new AtomicBoolean(false);
    volatile boolean dlRun = false;

    static void du(File f, long[] c) { File[] L = f.listFiles(); if (L == null) { c[0]++; c[1] += f.length(); return; } for (File x : L) du(x, c); }
    static void rm(File f) { File[] L = f.listFiles(); if (L != null) for (File x : L) rm(x); f.delete(); }

    File tileFile(String id, int z, int x, int y) { return new File(getFilesDir(), "tuiles/" + id + "/" + z + "/" + x + "/" + y); }

    static byte[] fetch(String u) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(8000); c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", "AppHikeCarte/1.0 (Android)");
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            String ct = c.getContentType();
            if (ct != null && !ct.startsWith("image/")) throw new Exception("réponse non image (" + ct + ")");
            InputStream in = c.getInputStream(); ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] b = new byte[16384]; int k;
            while ((k = in.read(b)) > 0) bo.write(b, 0, k);
            return bo.toByteArray();
        } finally { c.disconnect(); }
    }

    static String mime(byte[] b) { return b.length > 3 && (b[0] & 0xff) == 0x89 && b[1] == 'P' ? "image/png" : "image/jpeg"; }

    /* Rendu « nuit, traits blancs » (v2) : ne garde que ce qui est plus sombre que son voisinage immédiat (les traits :
       courbes, sentiers, rivières, textes) et l'affiche en blanc sur fond noir. Les zones unies (ombrage du relief, forêts,
       bâti) restent en gris très sombre. Les traits peu marqués à l'origine (courbes de niveau) sortent en gris discret.
       Calcul sur le téléphone. */
    static void boxBlur(float[] a, float[] tmp, int w, int hh, int r) {
        int k = 2 * r + 1;
        for (int pass = 0; pass < 2; pass++) {
            for (int y = 0; y < hh; y++) { float s = 0; int o = y * w;
                for (int x = -r - 1; x < r; x++) s += a[o + Math.max(0, Math.min(w - 1, x))];
                for (int x = 0; x < w; x++) { s += a[o + Math.min(w - 1, x + r)] - a[o + Math.max(0, x - r - 1)]; tmp[o + x] = s / k; } }
            for (int x = 0; x < w; x++) { float s = 0;
                for (int y = -r - 1; y < r; y++) s += tmp[Math.max(0, Math.min(hh - 1, y)) * w + x];
                for (int y = 0; y < hh; y++) { s += tmp[Math.min(hh - 1, y + r) * w + x] - tmp[Math.max(0, y - r - 1) * w + x]; a[y * w + x] = s / k; } }
        }
    }

    static float cl(float x) { return x < 0 ? 0 : x > 1 ? 1 : x; }

    static byte[] nightWhite(byte[] src, int tx, int ty, int z) {
        android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeByteArray(src, 0, src.length);
        if (bm == null) return src;
        int w = bm.getWidth(), hh = bm.getHeight(), n = w * hh;
        int[] px = new int[n]; bm.getPixels(px, 0, w, 0, 0, w, hh); bm.recycle();
        float[] Y = new float[n], bg = new float[n], tmp = new float[n], v = new float[n], veg = new float[n], sat = new float[n], lineA = new float[n];
        for (int i = 0; i < n; i++) {
            int c = px[i];
            float r = ((c >> 16) & 255) / 255f, g = ((c >> 8) & 255) / 255f, b = (c & 255) / 255f;
            float y = (c >>> 24) < 128 ? 1f : .2126f * r + .7152f * g + .0722f * b;
            Y[i] = y; bg[i] = y;
            // végétation (contours de forêt, symboles d'arbres, broussailles) : vert net, g > b et g ≥ r → non affichée
            float mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
            sat[i] = mx > 0 ? (mx - mn) / mx : 0f;
            veg[i] = Math.max(0f, Math.min(1f, ((g - b) - .12f) / .06f)) * Math.max(0f, Math.min(1f, ((g - r) + .03f) / .03f));
        }
        boxBlur(bg, tmp, w, hh, w >= 384 ? 4 : 2);                 // voisinage (tuiles @2x : rayon 4 px)
        // seuil de suppression des courbes de niveau : plus strict aux grands zooms, où Thunderforest les dessine plus contrastées
        final float T0 = z >= 16 ? .22f : z >= 15 ? .19f : z >= 14 ? .16f : .13f, T1 = T0 + .14f, RELIEF = .16f;
        for (int i = 0; i < n; i++) {
            // seuil : les traits peu contrastés (courbes de niveau) sont supprimés, les autres vont jusqu'au blanc
            float line = Math.max(0f, Math.min(1f, (bg[i] - Y[i] - T0) / (T1 - T0)));
            line = (float) Math.pow(line, .7);
            float d = bg[i] - Y[i];
            // renforcement : balisage coloré (points rouges/bleus) et pointillés sombres neutres (chemins), seuil plus bas
            float col = cl((sat[i] - .30f) / .15f) * cl((d - .03f) / .08f);
            float dash = sat[i] < .25f ? cl((d - .07f) / .10f) * cl((.55f - Y[i]) / .2f) : 0f;
            line = Math.max(line, (float) Math.pow(Math.max(col, dash), .6)) * (1f - veg[i]);
            float base = Math.max(0f, Math.min(RELIEF, (.95f - bg[i]) * RELIEF * 2f));
            v[i] = Math.max(line, base); lineA[i] = line;
        }
        // aplats d'eau (bleu clair) : hachures obliques blanches, rive soulignée ; textes bleus posés sur l'eau
        // redessinés en blanc plein épaissi, sur un fond noir qui déborde d'environ 4 px
        float[] wm = new float[n], near = new float[n], tw = new float[n], blk = new float[n], we = new float[n];
        for (int i = 0; i < n; i++) {
            int c = px[i]; float r = ((c >> 16) & 255) / 255f, g = ((c >> 8) & 255) / 255f, b = (c & 255) / 255f;
            wm[i] = Y[i] > .45f ? cl((b - r - .10f) / .08f) * cl((b - g + .03f) / .05f) : 0f;
            // lettre bleue sur l'eau : bleu franc et sombre, ou nettement plus sombre que son voisinage (lettres pâles, bords adoucis)
            tw[i] = (b - r > .05f && ((b - r > .15f && Y[i] < .72f) || bg[i] - Y[i] > .05f)) ? 1f : 0f;
        }
        boxBlur(wm, tmp, w, hh, 2);
        for (int i = 0; i < n; i++) { we[i] = wm[i] > .5f ? 1f : 0f; near[i] = we[i]; }
        boxBlur(near, tmp, w, hh, 6);
        for (int i = 0; i < n; i++) tw[i] = (tw[i] > 0 && near[i] > .3f) ? 1f : 0f;
        boxBlur(tw, tmp, w, hh, 1);
        for (int i = 0; i < n; i++) { tw[i] = tw[i] > .12f ? 1f : 0f; blk[i] = tw[i]; }
        boxBlur(blk, tmp, w, hh, 4);
        float[] wb = we.clone(); boxBlur(wb, tmp, w, hh, 1);
        final int P = 10;
        for (int yy = 0; yy < hh; yy++) for (int xx = 0; xx < w; xx++) {
            int i = yy * w + xx;
            if (we[i] > 0) {
                int ph = (int) (((long) tx * w + xx + (long) ty * hh + yy) % P);
                float hatch = cl(1.2f - Math.min(ph, P - ph)) * .55f;
                v[i] = Math.max(near[i] > .3f ? 0f : lineA[i], hatch);
            }
            if (Math.abs(we[i] - wb[i]) > .2f) v[i] = Math.max(v[i], .9f);
            if (blk[i] > .01f) { v[i] = 0f; we[i] = 1f; }
            if (tw[i] > 0) v[i] = 1f;
        }
        int[] out = new int[n];
        for (int yy = 0; yy < hh; yy++) for (int xx = 0; xx < w; xx++) {
            int i = yy * w + xx; float best = v[i];
            if (we[i] > 0 && tw[i] == 0) { int g8 = Math.round(best * 255f); out[i] = 0xff000000 | (g8 << 16) | (g8 << 8) | g8; continue; }
            if (xx > 0) { float q = v[i - 1]; if (q > best + .08f && q > .35f) best = q; }
            if (xx < w - 1) { float q = v[i + 1]; if (q > best + .08f && q > .35f) best = q; }
            if (yy > 0) { float q = v[i - w]; if (q > best + .08f && q > .35f) best = q; }
            if (yy < hh - 1) { float q = v[i + w]; if (q > best + .08f && q > .35f) best = q; }
            int g8 = Math.round(best * 255f);
            out[i] = 0xff000000 | (g8 << 16) | (g8 << 8) | g8;
        }
        android.graphics.Bitmap ob = android.graphics.Bitmap.createBitmap(out, w, hh, android.graphics.Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        ob.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bo); ob.recycle();
        return bo.toByteArray();
    }

    WebResourceResponse tile(Uri u) {
        try {
            java.util.List<String> p = u.getPathSegments();
            String id = p.get(0); int z = Integer.parseInt(p.get(1)), x = Integer.parseInt(p.get(2)), y = Integer.parseInt(p.get(3));
            String rd = u.getQueryParameter("r");
            File rf = "nb".equals(rd) ? new File(getCacheDir(), "rendu-nb9/" + id + "/" + z + "/" + x + "/" + y) : null;
            if (rf != null && rf.exists() && rf.length() > 0) { byte[] rb = java.nio.file.Files.readAllBytes(rf.toPath()); return new WebResourceResponse("image/png", null, new ByteArrayInputStream(rb)); }
            File f = tileFile(id, z, x, y);
            byte[] b;
            if (f.exists() && f.length() > 0) { b = java.nio.file.Files.readAllBytes(f.toPath()); }
            else {
                String t = TPL.get(id);
                if (t == null) throw new Exception("fond inconnu");
                b = fetch(t.replace("{z}", "" + z).replace("{x}", "" + x).replace("{y}", "" + y));
                // cache des tuiles affichées (autorisé par Thunderforest : « tiles may be cached on-device for offline use »)
                try { f.getParentFile().mkdirs(); File tmp = new File(f.getPath() + ".v"); try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(b); } tmp.renameTo(f); } catch (Exception ignored) { }
            }
            if (rf != null) {
                b = nightWhite(b, x, y, z);
                try { rf.getParentFile().mkdirs(); try (FileOutputStream o = new FileOutputStream(rf)) { o.write(b); } } catch (Exception ignored) { }
            }
            return new WebResourceResponse(mime(b), null, new ByteArrayInputStream(b));
        } catch (Exception e) {
            WebResourceResponse r = new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
            r.setStatusCodeAndReasonPhrase(404, "Not Found");
            return r;
        }
    }

    static int tx(double lon, int z) { return (int) Math.floor((lon + 180) / 360 * (1 << z)); }
    static int ty(double lat, int z) { double r = Math.toRadians(lat); return (int) Math.floor((1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * (1 << z)); }

    void download(String id, double n, double s, double e, double w, int z0, int z1, int th) {
        if (dlRun) return;
        String t = TPL.get(id);
        if (t == null) { js("AHC.dl({err:'fond inconnu',fin:true})"); return; }
        java.util.ArrayList<int[]> L = new java.util.ArrayList<>();
        for (int z = z0; z <= z1; z++) { int x0 = tx(w, z), x1 = tx(e, z), y0 = ty(n, z), y1 = ty(s, z); for (int x = x0; x <= x1; x++) for (int y = y0; y <= y1; y++) L.add(new int[]{z, x, y}); }
        runDl(id, L, th);
    }

    void runDl(String id, java.util.List<int[]> L, int th) {
        if (dlRun) return;
        String t = TPL.get(id);
        if (t == null) { js("AHC.dl({err:'fond inconnu',fin:true})"); return; }
        dlRun = true; dlStop.set(false);
        new Thread(() -> {
            final int tot = L.size(); AtomicInteger done = new AtomicInteger(), err = new AtomicInteger(), got = new AtomicInteger();
            final String[] lastErr = {""};
            ExecutorService ex = Executors.newFixedThreadPool(Math.max(1, Math.min(4, th)));
            for (int[] k : L) ex.submit(() -> {
                if (dlStop.get()) return;
                File f = tileFile(id, k[0], k[1], k[2]);
                if (!(f.exists() && f.length() > 0)) {
                    for (int a = 0; a < 3; a++) {
                        try { byte[] b = fetch(t.replace("{z}", "" + k[0]).replace("{x}", "" + k[1]).replace("{y}", "" + k[2])); f.getParentFile().mkdirs(); File tmp = new File(f.getPath() + ".part"); try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(b); } tmp.renameTo(f); got.incrementAndGet(); break; }
                        catch (Exception x) { if (a == 2) { err.incrementAndGet(); lastErr[0] = String.valueOf(x.getMessage()); } else try { Thread.sleep(600); } catch (Exception y) { } }
                    }
                }
                int d = done.incrementAndGet();
                if (d % 25 == 0) h.post(() -> js("AHC.dl({id:'" + id + "',done:" + d + ",tot:" + tot + ",err:" + err.get() + "})"));
            });
            ex.shutdown();
            try { ex.awaitTermination(6, java.util.concurrent.TimeUnit.HOURS); } catch (Exception x) { }
            dlRun = false;
            final String le = lastErr[0];
            h.post(() -> js("AHC.dl({id:'" + id + "',done:" + done.get() + ",tot:" + tot + ",err:" + err.get() + ",got:" + got.get() + ",stop:" + dlStop.get() + ",fin:true,msg:" + JSONObject.quote(le) + "})"));
        }).start();
    }

    android.webkit.ValueCallback<Uri[]> fileCb;

    @Override protected void onActivityResult(int rc, int res, Intent d) {
        super.onActivityResult(rc, res, d);
        if (rc == 7 && fileCb != null) { fileCb.onReceiveValue(res == RESULT_OK && d != null && d.getData() != null ? new Uri[]{d.getData()} : null); fileCb = null; }
    }

    boolean hasPerm() { return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED; }

    void perm() {
        if (hasPerm()) { startLoc(); pushPerm(); return; }
        requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, 1);
    }

    @Override public void onRequestPermissionsResult(int rc, String[] p, int[] g) {
        pushPerm();
        if (hasPerm()) startLoc();
    }

    void js(String code) { if (pageOk && web != null) web.evaluateJavascript(code, null); }

    void pushPerm() {
        boolean gpsOn = lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
        js("window.AHC&&AHC.perm(" + hasPerm() + "," + gpsOn + ")");
    }

    final GnssStatus.Callback gnss = new GnssStatus.Callback() {
        @Override public void onSatelliteStatusChanged(GnssStatus st) {
            int n = st.getSatelliteCount(), u = 0;
            for (int i = 0; i < n; i++) if (st.usedInFix(i)) u++;
            sats = n; satsFix = u;
        }
    };

    // Altitude au-dessus du niveau de la mer : lue dans la trame NMEA GGA (le Location donne l'altitude sur l'ellipsoïde).
    final OnNmeaMessageListener nmea = (msg, ts) -> {
        try {
            if (msg.length() > 6 && msg.startsWith("$") && msg.substring(3, 6).equals("GGA")) {
                String[] f = msg.split(",");
                if (f.length > 9 && f[6].length() > 0 && !f[6].equals("0") && f[9].length() > 0) { mslAlt = Double.parseDouble(f[9]); mslT = System.currentTimeMillis(); }
            }
        } catch (Exception e) { }
    };

    @SuppressLint("MissingPermission")
    void startLoc() {
        if (!running || !gpsOn || !hasPerm() || lm == null) return;
        try {
            stopLoc();
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, this, Looper.getMainLooper());
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000, 0, this, Looper.getMainLooper());
            Location last = null;
            for (String p : lm.getProviders(true)) { Location l = lm.getLastKnownLocation(p); if (l != null && (last == null || l.getTime() > last.getTime())) last = l; }
            if (last != null) send(last, true);
            lm.registerGnssStatusCallback(gnss, h);
            lm.addNmeaListener(nmea, h);
        } catch (Exception e) { js("window.AHC&&AHC.err(" + JSONObject.quote(String.valueOf(e.getMessage())) + ")"); }
    }

    void stopLoc() {
        try { if (lm != null) { lm.removeUpdates(this); lm.unregisterGnssStatusCallback(gnss); lm.removeNmeaListener(nmea); } } catch (Exception e) { }
    }

    Location best = null;

    void send(Location l, boolean old) {
        try {
            // on ignore une position réseau si une position GPS récente et plus précise existe
            if (best != null && LocationManager.NETWORK_PROVIDER.equals(l.getProvider()) && LocationManager.GPS_PROVIDER.equals(best.getProvider())
                && l.getTime() - best.getTime() < 10000 && best.getAccuracy() <= l.getAccuracy()) return;
            best = l;
            if (!declOk || Math.random() < 0.01) {
                GeomagneticField gf = new GeomagneticField((float) l.getLatitude(), (float) l.getLongitude(), (float) l.getAltitude(), System.currentTimeMillis());
                decl = gf.getDeclination(); declOk = true;
            }
            JSONObject o = new JSONObject();
            o.put("lat", l.getLatitude()); o.put("lon", l.getLongitude());
            o.put("acc", l.hasAccuracy() ? l.getAccuracy() : -1);
            o.put("t", l.getTime()); o.put("p", l.getProvider()); o.put("old", old);
            boolean msl = !Double.isNaN(mslAlt) && System.currentTimeMillis() - mslT < 5000 && LocationManager.GPS_PROVIDER.equals(l.getProvider());
            if (msl) { o.put("alt", mslAlt); o.put("altk", "msl"); }
            else if (l.hasAltitude()) { o.put("alt", l.getAltitude()); o.put("altk", "ell"); }
            if (Build.VERSION.SDK_INT >= 26 && l.hasVerticalAccuracy()) o.put("vacc", l.getVerticalAccuracyMeters());
            if (l.hasSpeed()) o.put("spd", l.getSpeed());
            o.put("sat", sats); o.put("satu", satsFix); o.put("decl", decl);
            js("window.AHC&&AHC.loc(" + o + ")");
        } catch (Exception e) { }
    }

    @Override public void onLocationChanged(Location l) { send(l, false); }
    @Override public void onProviderEnabled(String p) { pushPerm(); startLoc(); }
    @Override public void onProviderDisabled(String p) { pushPerm(); }
    @Override public void onStatusChanged(String p, int s, Bundle b) { }

    @Override public void onSensorChanged(SensorEvent e) {
        int t = e.sensor.getType();
        if (t == Sensor.TYPE_MAGNETIC_FIELD) { return; }
        SensorManager.getRotationMatrixFromVector(rm, e.values);
        // cap = direction du haut du téléphone (à plat) ou de l'arrière du téléphone (tenu droit), projetée à l'horizontale
        double hx = rm[1] - rm[2], hy = rm[4] - rm[5];
        if (Math.hypot(hx, hy) < 1e-3) return;
        double mag = Math.toDegrees(Math.atan2(hx, hy));
        if (mag < 0) mag += 360;
        long now = System.currentTimeMillis();
        if (now - lastHeadPush < (eco ? 250 : 50)) return;
        lastHeadPush = now;
        js("window.AHC&&AHC.head(" + String.format(java.util.Locale.US, "%.1f,%.2f,%d,%b", mag, decl, magAcc, declOk) + ")");
    }

    @Override public void onAccuracyChanged(Sensor s, int a) {
        if (s.getType() == Sensor.TYPE_MAGNETIC_FIELD) magAcc = a;
    }

    @Override protected void onResume() {
        super.onResume();
        running = true;
        regSensors();
        startLoc();
        h.removeCallbacks(batTick); h.post(batTick);
        pushPerm();
    }

    @Override protected void onPause() {
        super.onPause();
        running = false;
        if (sm != null) sm.unregisterListener(this);
        stopLoc();
        h.removeCallbacks(batTick);
    }

    void regSensors() {
        if (sm == null) return;
        sm.unregisterListener(this);
        if (!compassOn) return;
        Sensor rv = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (rv == null) rv = sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR);
        if (rv != null) sm.registerListener(this, rv, eco ? SensorManager.SENSOR_DELAY_NORMAL : SensorManager.SENSOR_DELAY_UI);
        Sensor mf = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
        if (mf != null) sm.registerListener(this, mf, SensorManager.SENSOR_DELAY_NORMAL);
    }

    // batterie : niveau, courant instantané (µA), charge restante (µAh), toutes les 10 s
    final Runnable batTick = new Runnable() {
        @Override public void run() {
            try {
                BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
                Intent bi = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                int lv = bi != null ? bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) : -1, sc = bi != null ? bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100) : 100;
                int stt = bi != null ? bi.getIntExtra(BatteryManager.EXTRA_STATUS, -1) : -1, mv = bi != null ? bi.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) : 0;
                boolean chg = stt == BatteryManager.BATTERY_STATUS_CHARGING || stt == BatteryManager.BATTERY_STATUS_FULL;
                long cur = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW), cc = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
                if (cur == Long.MIN_VALUE) cur = 0; if (cc == Long.MIN_VALUE) cc = 0;
                js("window.AHC&&AHC.bat&&AHC.bat(" + (lv >= 0 ? 100.0 * lv / sc : -1) + "," + cur + "," + cc + "," + chg + "," + mv + ")");
            } catch (Exception e) { }
            h.postDelayed(this, 10000);
        }
    };

    @Override public void onBackPressed() {
        if (!pageOk) { super.onBackPressed(); return; }
        web.evaluateJavascript("window.AHC&&AHC.back?AHC.back():false", v -> { if (!"true".equals(v)) finish(); });
    }

    @Override public void onConfigurationChanged(Configuration c) { super.onConfigurationChanged(c); bars(); js("window.AHC&&AHC.theme()"); }
}
