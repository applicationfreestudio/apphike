package fr.freestudio.apphikecarte;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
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
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

/**
 * App Hike Carte : carte (page locale assets/carte.html, Leaflet) avec la position GPS et la boussole du téléphone.
 * Les capteurs sont lus ici en natif et transmis à la page (AHC.loc / AHC.head).
 */
public class MainActivity extends Activity implements SensorEventListener, LocationListener {
    final Handler h = new Handler(Looper.getMainLooper());
    WebView web;
    SensorManager sm;
    LocationManager lm;
    boolean pageOk = false, running = false;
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
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("file".equals(u.getScheme())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception e) { }
                return true;
            }
        });
        setContentView(web);
        web.loadUrl("file:///android_asset/carte.html");
        perm();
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
        if (!running || !hasPerm() || lm == null) return;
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
        if (now - lastHeadPush < 50) return;
        lastHeadPush = now;
        js("window.AHC&&AHC.head(" + String.format(java.util.Locale.US, "%.1f,%.2f,%d,%b", mag, decl, magAcc, declOk) + ")");
    }

    @Override public void onAccuracyChanged(Sensor s, int a) {
        if (s.getType() == Sensor.TYPE_MAGNETIC_FIELD) magAcc = a;
    }

    @Override protected void onResume() {
        super.onResume();
        running = true;
        if (sm != null) {
            Sensor rv = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            if (rv == null) rv = sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR);
            if (rv != null) sm.registerListener(this, rv, SensorManager.SENSOR_DELAY_UI);
            Sensor mf = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
            if (mf != null) sm.registerListener(this, mf, SensorManager.SENSOR_DELAY_NORMAL);
        }
        startLoc();
        pushPerm();
    }

    @Override protected void onPause() {
        super.onPause();
        running = false;
        if (sm != null) sm.unregisterListener(this);
        stopLoc();
    }

    @Override public void onBackPressed() {
        if (!pageOk) { super.onBackPressed(); return; }
        web.evaluateJavascript("window.AHC&&AHC.back?AHC.back():false", v -> { if (!"true".equals(v)) finish(); });
    }

    @Override public void onConfigurationChanged(Configuration c) { super.onConfigurationChanged(c); bars(); js("window.AHC&&AHC.theme()"); }
}
