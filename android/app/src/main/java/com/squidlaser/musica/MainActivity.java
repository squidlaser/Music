package com.squidlaser.musica;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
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

import java.util.ArrayList;

/**
 * L'app è la stessa pagina del sito, ma i file stanno dentro l'APK:
 * non serve internet e non si apre nessun browser.
 */
public class MainActivity extends Activity {

    private static final String START = "https://appassets.androidplatform.net/assets/www/index.html";
    private static final int PICK_FILES = 1;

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
        web.setBackgroundColor(Color.parseColor("#06192E"));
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
                return loader.shouldInterceptRequest(request.getUrl());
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

    // tasto Indietro: l'app va in secondo piano invece di chiudersi, così la musica continua
    @Override
    protected void onStop() { MusicService.nlog("app in secondo piano / schermo spento"); super.onStop(); }

    @Override
    protected void onStart() { super.onStart(); MusicService.nlog("app in primo piano"); }

    @Override
    public void onBackPressed() {
        moveTaskToBack(true);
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

        @JavascriptInterface
        public void keepScreenOn(final boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }
    }
}
