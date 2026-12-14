package com.squidlaser.musica;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.content.pm.PackageManager;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * L'app è la stessa pagina del sito, ma i file stanno dentro l'APK:
 * non serve internet e non si apre nessun browser.
 */
public class MainActivity extends Activity {

    private static final String START = "https://appassets.androidplatform.net/assets/www/index.html";
    private static final int PICK_FILES = 1;
    private static final int PICK_FOLDER = 2;
    private static final int SAVE_BACKUP = 3;
    private static final int OPEN_BACKUP = 4;
    private static final int REQ_AUDIO = 6;
    private static final int WEB_COVER = 7;
    private volatile String audioJson = "[]";
    private volatile String scanJson = "[]";
    private String backupOut = null, backupIn = null;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private static MainActivity instance;
    private boolean askedNotif = false;

    /** Comandi dalla tendina/schermata di blocco verso la pagina (play, pause, next, prev, seek:ms). */
    static void remote(final String cmd) {
        final MainActivity a = instance;
        if (a == null || a.web == null) { MusicService.nlog("comando " + cmd + " PERSO: app non attiva"); return; }
        MusicService.nlog("comando " + cmd + " -> pagina");
        final String safe = cmd.replaceAll("[^a-z0-9:]", "");
        a.runOnUiThread(() -> a.web.evaluateJavascript("window.mmRemote&&mmRemote('" + safe + "')", null));
        // se la pagina non risponde ce ne accorgiamo nel registro
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instance = this;
        MusicService.nlog("app aperta" + (savedInstanceState != null ? " (ricreata dal sistema)" : ""));

        // i file dell'app vengono letti da dentro l'APK, con un indirizzo "finto" sicuro
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#021A15"));
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);           // playlist e impostazioni
        s.setDatabaseEnabled(true);             // brani salvati
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);

        web.addJavascriptInterface(new Bridge(), "AndroidApp");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if ("appassets.androidplatform.net".equals(u.getHost()) && "/music/".equals(u.getPath())) {
                    return Library.serve(MainActivity.this, u, request.getRequestHeaders());
                }
                return loader.shouldInterceptRequest(u);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if ("appassets.androidplatform.net".equals(u.getHost())) return false;
                // i link esterni si aprono fuori dall'app
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            // "+ Aggiungi" e "Scegli copertina": apre la scelta dei file di Android
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;

                boolean image = false;
                for (String a : params.getAcceptTypes()) {
                    if (a != null && (a.startsWith("image") || a.equals(".png") || a.equals(".jpg"))) { image = true; break; }
                }
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                if (image) {
                    i.setType("image/*");
                } else {
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/webm", "application/ogg"});
                }
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                try {
                    startActivityForResult(Intent.createChooser(i, image ? "Scegli copertina" : "Scegli i brani"), PICK_FILES);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(START);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == WEB_COVER) {
            if (resultCode != RESULT_OK) { js("window.mmWebCover&&mmWebCover('')"); return; }
            new Thread(() -> {
                try {
                    java.io.File f = new java.io.File(getCacheDir(), ImageSearchActivity.RESULT_FILE);
                    byte[] b;
                    try (java.io.FileInputStream fi = new java.io.FileInputStream(f)) {
                        ByteArrayOutputStream bo = new ByteArrayOutputStream();
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = fi.read(buf)) > 0) bo.write(buf, 0, n);
                        b = bo.toByteArray();
                    }
                    f.delete();
                    js("window.mmWebCover&&mmWebCover('" + Base64.encodeToString(b, Base64.NO_WRAP) + "')");
                } catch (Exception e) {
                    MusicService.nlog("copertina da Google non letta: " + e.getMessage());
                    js("window.mmWebCover&&mmWebCover('')");
                }
            }).start();
            return;
        }
        if (requestCode == PICK_FOLDER) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Library.addFolder(this, data.getData());
                MusicService.nlog("cartella aggiunta");
                js("window.mmFolderAdded&&mmFolderAdded()");
            }
            return;
        }
        if (requestCode == SAVE_BACKUP) {
            boolean ok = false;
            if (resultCode == RESULT_OK && data != null && data.getData() != null && backupOut != null) {
                try (OutputStream os = getContentResolver().openOutputStream(data.getData(), "wt")) {
                    os.write(backupOut.getBytes(StandardCharsets.UTF_8));
                    ok = true;
                } catch (Exception e) { MusicService.nlog("backup non salvato: " + e.getMessage()); }
            }
            backupOut = null;
            js("window.mmBackupSaved&&mmBackupSaved(" + ok + "," + (resultCode == RESULT_OK) + ")");
            return;
        }
        if (requestCode == OPEN_BACKUP) {
            backupIn = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                try (InputStream is = getContentResolver().openInputStream(data.getData())) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
                    backupIn = bo.toString("UTF-8");
                } catch (Exception e) { MusicService.nlog("backup non letto: " + e.getMessage()); }
            }
            if (resultCode == RESULT_OK) js("window.mmBackupOpened&&mmBackupOpened()");
            return;
        }
        if (requestCode != PICK_FILES || fileCallback == null) return;
        Uri[] result = null;
        if (resultCode == RESULT_OK && data != null) {
            ArrayList<Uri> list = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int k = 0; k < clip.getItemCount(); k++) list.add(clip.getItemAt(k).getUri());
            } else if (data.getData() != null) {
                list.add(data.getData());
            }
            result = list.toArray(new Uri[0]);
        }
        fileCallback.onReceiveValue(result);
        fileCallback = null;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_AUDIO) return;
        boolean ok = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        boolean blocked = !ok && permissions.length > 0 && !shouldShowRequestPermissionRationale(permissions[0]);
        js("window.mmAudioPerm&&mmAudioPerm(" + ok + "," + blocked + ")");
    }

    // tasto Indietro: l'app va in secondo piano invece di chiudersi, così la musica continua
    @Override
    protected void onStop() { MusicService.nlog("app in secondo piano / schermo spento"); super.onStop(); }

    @Override
    protected void onStart() { super.onStart(); MusicService.nlog("app in primo piano"); }

    @Override
    public void onBackPressed() {
        // prima chiude menu e schermate aperte nella pagina; se non c'è niente da chiudere, va in secondo piano
        if (web == null) { moveTaskToBack(true); return; }
        web.evaluateJavascript("window.mmBack?mmBack():false", r -> { if (!"true".equals(r)) moveTaskToBack(true); });
    }

    @Override
    protected void onDestroy() {
        MusicService.nlog("app chiusa (onDestroy)");
        if (instance == this) {
            instance = null;
            MusicService.stopAll(this);
        }
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    private void askNotificationPermission() {
        if (askedNotif || Build.VERSION.SDK_INT < 33) return;
        askedNotif = true;
        runOnUiThread(() -> {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 5);
            }
        });
    }

    private void js(final String code) {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); });
    }

    /** Piccole funzioni Android usate dalla pagina. */
    private class Bridge {
        // modalità Calamaro DJ: tiene lo schermo acceso
        // stato della musica: aggiorna la notifica e la schermata di blocco
        @JavascriptInterface
        public void mediaUpdate(String title, String artist, boolean playing, double posMs, double durMs) {
            if (playing) askNotificationPermission();
            MusicService.update(MainActivity.this, title == null ? "" : title, artist == null ? "" : artist,
                    playing, (long) posMs, (long) durMs);
        }

        // il telefono gestisce già da solo l'audio della pagina: smettiamo di chiederlo anche noi
        // ---------- cartelle di musica ----------
        @JavascriptInterface
        public String folders() { return Library.folders(MainActivity.this).toString(); }

        @JavascriptInterface
        public void pickFolder() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try { startActivityForResult(i, PICK_FOLDER); } catch (Exception e) { MusicService.nlog("scelta cartella non disponibile"); }
            });
        }

        @JavascriptInterface
        public void removeFolder(String uri) { Library.removeFolder(MainActivity.this, uri); }

        // scansione in sottofondo: alla fine la pagina riceve mmScanDone() e legge scanResult()
        @JavascriptInterface
        public void scanFolders() {
            new Thread(() -> {
                long t = System.currentTimeMillis();
                scanJson = Library.scan(MainActivity.this);
                MusicService.nlog("scansione cartelle in " + (System.currentTimeMillis() - t) + " ms");
                js("window.mmScanDone&&mmScanDone()");
            }).start();
        }

        @JavascriptInterface
        public String scanResult() { return scanJson; }

        // ---------- backup ----------
        @JavascriptInterface
        public void saveBackup(String json) {
            backupOut = json;
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/json");
                i.putExtra(Intent.EXTRA_TITLE, "SquidSound-backup-" + new SimpleDateFormat("yyyy-MM-dd", Locale.ITALY).format(new Date()) + ".json");
                try { startActivityForResult(i, SAVE_BACKUP); } catch (Exception e) { js("window.mmBackupSaved&&mmBackupSaved(false,true)"); }
            });
        }

        @JavascriptInterface
        public void openBackup() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain", "application/octet-stream"});
                try { startActivityForResult(i, OPEN_BACKUP); } catch (Exception ignored) { }
            });
        }

        @JavascriptInterface
        public String backupText() { String b = backupIn; backupIn = null; return b == null ? "" : b; }

        @JavascriptInterface
        public String version() {
            try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "?"; }
        }

        @JavascriptInterface
        public String nativeLog() { return MusicService.nlogText(); }

        @JavascriptInterface
        public void focusOff() {
            MusicService.setFocusEnabled(MainActivity.this, false);
        }

        // copertina piccola (data:image/...) per la notifica
        @JavascriptInterface
        public void mediaCover(String dataUrl) {
            MusicService.setCover(dataUrl);
        }

        // copertine e nomi da internet: scarica solo da iTunes e Deezer, in sottofondo;
        // alla fine la pagina riceve mmNet(id, ok, tipo, dati in base64)
        // l'audio esce da cuffie/casse Bluetooth? (hanno più ritardo)
        @JavascriptInterface
        public boolean btAudio() {
            try {
                android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
                if (Build.VERSION.SDK_INT >= 23) {
                    for (android.media.AudioDeviceInfo d : am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)) {
                        int t = d.getType();
                        if (t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == 26 /* BLE_HEADSET */ || t == 27 /* BLE_SPEAKER */) return true;
                    }
                    return false;
                }
                return am.isBluetoothA2dpOn();
            } catch (Exception e) { return false; }
        }

        // ---------- copertina da Google Immagini ----------
        @JavascriptInterface
        public void searchCoverWeb(final String query) {
            runOnUiThread(() -> {
                Intent i = new Intent(MainActivity.this, ImageSearchActivity.class);
                i.putExtra(ImageSearchActivity.EXTRA_Q, query == null ? "" : query);
                startActivityForResult(i, WEB_COVER);
            });
        }

        // ---------- selettore brani dentro l'app ----------
        @JavascriptInterface
        public boolean hasAudioPerm() {
            String p = Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_AUDIO : Manifest.permission.READ_EXTERNAL_STORAGE;
            return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
        }

        @JavascriptInterface
        public void askAudioPerm() {
            String p = Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_AUDIO : Manifest.permission.READ_EXTERNAL_STORAGE;
            runOnUiThread(() -> requestPermissions(new String[]{p}, REQ_AUDIO));
        }

        @JavascriptInterface
        public void openAppSettings() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
                catch (Exception ignored) { }
            });
        }

        @JavascriptInterface
        public void listAudio() {
            new Thread(() -> {
                audioJson = Library.listAudio(MainActivity.this);
                js("window.mmAudioList&&mmAudioList()");
            }).start();
        }

        @JavascriptInterface
        public String audioResult() { return audioJson; }

        @JavascriptInterface
        public void netGet(final String id, final String url) {
            final String sid = id == null ? "" : id.replaceAll("[^A-Za-z0-9]", "");
            new Thread(() -> {
                HttpURLConnection c = null;
                try {
                    Uri u = Uri.parse(url);
                    String h = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
                    boolean ok = "https".equals(u.getScheme()) && (h.equals("itunes.apple.com") || h.endsWith(".mzstatic.com")
                            || h.equals("api.deezer.com") || h.endsWith(".dzcdn.net") || h.equals("lrclib.net"));
                    if (!ok) throw new Exception("indirizzo non permesso");
                    c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(15000);
                    c.setRequestProperty("User-Agent", "SquidSound (https://squidlaser.github.io/Music/)");
                    int code = c.getResponseCode();
                    if (code != 200) throw new Exception("HTTP " + code);
                    String mime = c.getContentType() == null ? "" : c.getContentType().split(";")[0].trim().replaceAll("[^A-Za-z0-9/+.-]", "");
                    InputStream in = c.getInputStream();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        if (out.size() > 5 * 1024 * 1024) throw new Exception("file troppo grande");
                    }
                    in.close();
                    String b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
                    js("window.mmNet&&mmNet('" + sid + "',true,'" + mime + "','" + b64 + "')");
                } catch (Exception e) {
                    String msg = String.valueOf(e.getMessage()).replaceAll("[^A-Za-z0-9 .:]", " ");
                    js("window.mmNet&&mmNet('" + sid + "',false,'','" + msg + "')");
                } finally {
                    if (c != null) c.disconnect();
                }
            }).start();
        }

        @JavascriptInterface
        public void keepScreenOn(final boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }
    }
}
