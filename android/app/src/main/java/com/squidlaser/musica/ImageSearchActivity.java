package com.squidlaser.musica;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Google Immagini dentro l'app: tieni premuto su un'immagine e diventa la copertina del brano.
 * Il risultato (JPEG già rimpicciolito) viene scritto in cache/cover_pick.jpg.
 */
public class ImageSearchActivity extends Activity {

    static final String EXTRA_Q = "q";
    static final String RESULT_FILE = "cover_pick.jpg";

    private WebView web;
    private TextView hint;
    private ProgressBar bar;
    private boolean busy = false;

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.parseColor("#021A15"));
        String q = getIntent().getStringExtra(EXTRA_Q);
        if (q == null) q = "";

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#021A15"));

        // barra in alto: tasto Indietro + suggerimento
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(12), dp(10), dp(12), dp(10));
        top.setBackgroundColor(Color.parseColor("#04271F"));

        TextView back = new TextView(this);
        back.setText("← Indietro");
        back.setTextColor(Color.parseColor("#02231B"));
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        back.setTypeface(Typeface.DEFAULT_BOLD);
        back.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#5FF0C0"));
        bg.setCornerRadius(dp(10));
        back.setBackground(bg);
        back.setOnClickListener(v -> finish());
        top.addView(back);

        hint = new TextView(this);
        hint.setText("Tocca una foto per ingrandirla, poi tienila premuta per usarla come copertina");
        hint.setTextColor(Color.parseColor("#BFEFDD"));
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        hp.leftMargin = dp(12);
        top.addView(hint, hp);
        root.addView(top);

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String sc = request.getUrl().getScheme();
                return !("https".equals(sc) || "http".equals(sc));   // niente app esterne
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int p) {
                bar.setProgress(p);
                bar.setVisibility(p >= 100 ? View.INVISIBLE : View.VISIBLE);
            }
        });
        web.setOnLongClickListener(v -> {
            WebView.HitTestResult r = web.getHitTestResult();
            int t = r.getType();
            if (t == WebView.HitTestResult.IMAGE_TYPE) {
                askUse(r.getExtra());
                return true;
            }
            if (t == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                Handler h = new Handler(Looper.getMainLooper()) {
                    @Override
                    public void handleMessage(Message msg) {
                        String src = msg.getData().getString("src");
                        askUse(src != null ? src : r.getExtra());
                    }
                };
                web.requestFocusNodeHref(h.obtainMessage());
                return true;
            }
            return false;
        });
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        web.loadUrl("https://www.google.com/search?tbm=isch&q=" + Uri.encode(q));
    }

    private void askUse(final String url) {
        if (url == null || url.isEmpty() || busy) return;
        new AlertDialog.Builder(this)
                .setTitle("Usare questa immagine?")
                .setMessage("Diventa la copertina del brano.")
                .setPositiveButton("Usa come copertina", (d, w) -> download(url))
                .setNegativeButton("Annulla", null)
                .show();
    }

    private void download(final String url) {
        busy = true;
        hint.setText("Scarico l'immagine…");
        new Thread(() -> {
            String err = null;
            try {
                byte[] data;
                if (url.startsWith("data:")) {
                    int c = url.indexOf(',');
                    if (c < 0 || !url.substring(0, c).contains("base64")) throw new Exception("immagine non valida");
                    data = Base64.decode(url.substring(c + 1), Base64.DEFAULT);
                } else {
                    Uri u = Uri.parse(url);
                    if (!"https".equals(u.getScheme()) && !"http".equals(u.getScheme())) throw new Exception("indirizzo non valido");
                    HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
                    con.setConnectTimeout(10000);
                    con.setReadTimeout(20000);
                    con.setInstanceFollowRedirects(true);
                    con.setRequestProperty("User-Agent", web.getSettings().getUserAgentString());
                    int code = con.getResponseCode();
                    if (code != 200) throw new Exception("HTTP " + code);
                    InputStream in = con.getInputStream();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        if (out.size() > 15 * 1024 * 1024) throw new Exception("immagine troppo grande");
                    }
                    in.close();
                    con.disconnect();
                    data = out.toByteArray();
                }
                // rimpicciolisce a massimo 1400 px e salva in JPEG
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, o);
                if (o.outWidth <= 0) throw new Exception("non è un'immagine");
                int sample = 1;
                while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= 1400) sample *= 2;
                o = new BitmapFactory.Options();
                o.inSampleSize = sample;
                Bitmap b = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                if (b == null) throw new Exception("non è un'immagine");
                int m = Math.max(b.getWidth(), b.getHeight());
                if (m > 1400) {
                    float k = 1400f / m;
                    b = Bitmap.createScaledBitmap(b, Math.round(b.getWidth() * k), Math.round(b.getHeight() * k), true);
                }
                File f = new File(getCacheDir(), RESULT_FILE);
                try (FileOutputStream fo = new FileOutputStream(f)) {
                    b.compress(Bitmap.CompressFormat.JPEG, 92, fo);
                }
                MusicService.nlog("copertina da Google: " + b.getWidth() + "x" + b.getHeight());
            } catch (Exception e) {
                err = e.getMessage();
            }
            final String fe = err;
            runOnUiThread(() -> {
                busy = false;
                if (fe == null) {
                    setResult(RESULT_OK);
                    finish();
                } else {
                    hint.setText("Tocca una foto per ingrandirla, poi tienila premuta per usarla come copertina");
                    Toast.makeText(this, "Non riesco a usare questa immagine (" + fe + "). Prova a ingrandirla o scegline un'altra.", Toast.LENGTH_LONG).show();
                }
            });
        }).start();
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
