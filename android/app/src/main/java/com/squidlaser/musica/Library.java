package com.squidlaser.musica;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import android.webkit.WebResourceResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Cartelle di musica del telefono: le ricorda, le scansiona e passa i file
 * alla pagina senza copiarli (così non occupano spazio due volte).
 */
class Library {

    private static final String PREFS = "musica";
    private static final String KEY = "folders";
    private static final String[] AUDIO_EXT = {"mp3", "m4a", "aac", "webm", "opus", "ogg", "oga", "wav", "flac", "mp4"};

    // ---------- cartelle salvate ----------
    static JSONArray folders(Context c) {
        try { return new JSONArray(prefs(c).getString(KEY, "[]")); } catch (Exception e) { return new JSONArray(); }
    }

    static void addFolder(Context c, Uri tree) {
        try {
            c.getContentResolver().takePersistableUriPermission(tree,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) { }
        JSONArray list = folders(c), out = new JSONArray();
        String s = tree.toString();
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o != null && !s.equals(o.optString("uri"))) out.put(o);
        }
        try {
            JSONObject o = new JSONObject();
            o.put("uri", s);
            o.put("name", folderName(tree));
            out.put(o);
        } catch (Exception ignored) { }
        prefs(c).edit().putString(KEY, out.toString()).apply();
    }

    static void removeFolder(Context c, String uri) {
        JSONArray list = folders(c), out = new JSONArray();
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o != null && !uri.equals(o.optString("uri"))) out.put(o);
        }
        prefs(c).edit().putString(KEY, out.toString()).apply();
        try {
            c.getContentResolver().releasePersistableUriPermission(Uri.parse(uri),
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) { }
    }

    private static String folderName(Uri tree) {
        String id = DocumentsContract.getTreeDocumentId(tree);      // es. "primary:Music/YouTube"
        String n = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
        return n.isEmpty() ? "Memoria del telefono" : n;
    }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    // ---------- scansione ----------
    static String scan(Context c) {
        JSONArray out = new JSONArray(), list = folders(c);
        for (int i = 0; i < list.length(); i++) {
            JSONObject f = list.optJSONObject(i);
            if (f == null) continue;
            Uri tree = Uri.parse(f.optString("uri"));
            try {
                walk(c.getContentResolver(), tree, DocumentsContract.getTreeDocumentId(tree), f.optString("name"), out, 0);
            } catch (Exception e) {
                MusicService.nlog("cartella non leggibile: " + f.optString("name") + " (" + e.getMessage() + ")");
            }
        }
        return out.toString();
    }

    private static void walk(ContentResolver r, Uri tree, String docId, String folder, JSONArray out, int depth) {
        if (depth > 6) return;
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] cols = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED};
        try (Cursor cur = r.query(kids, cols, null, null, null)) {
            if (cur == null) return;
            while (cur.moveToNext()) {
                String id = cur.getString(0), name = cur.getString(1), mime = cur.getString(2);
                if (name == null || name.startsWith(".")) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    walk(r, tree, id, folder, out, depth + 1);
                } else if (isAudio(name, mime)) {
                    try {
                        JSONObject o = new JSONObject();
                        o.put("id", id);
                        o.put("uri", DocumentsContract.buildDocumentUriUsingTree(tree, id).toString());
                        o.put("name", name);
                        o.put("mime", mime == null ? "" : mime);
                        o.put("size", cur.getLong(3));
                        o.put("mtime", cur.getLong(4));
                        o.put("folder", folder);
                        out.put(o);
                    } catch (Exception ignored) { }
                }
            }
        }
    }

    private static boolean isAudio(String name, String mime) {
        if (mime != null && mime.startsWith("audio/")) return true;
        String n = name.toLowerCase(Locale.ROOT);
        for (String e : AUDIO_EXT) if (n.endsWith("." + e)) return true;
        return false;
    }

    // ---------- tutti i brani del telefono (per il selettore dentro l'app) ----------
    static String listAudio(Context c) {
        JSONArray out = new JSONArray();
        Uri coll = android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        boolean q = android.os.Build.VERSION.SDK_INT >= 29;
        String pathCol = q ? android.provider.MediaStore.Audio.Media.RELATIVE_PATH : android.provider.MediaStore.Audio.Media.DATA;
        String[] proj = {android.provider.MediaStore.Audio.Media._ID, android.provider.MediaStore.Audio.Media.DISPLAY_NAME,
                android.provider.MediaStore.Audio.Media.TITLE, android.provider.MediaStore.Audio.Media.ARTIST,
                android.provider.MediaStore.Audio.Media.DURATION, android.provider.MediaStore.Audio.Media.MIME_TYPE, pathCol};
        String sel = android.provider.MediaStore.Audio.Media.IS_MUSIC + " != 0";
        try (Cursor cur = c.getContentResolver().query(coll, proj, sel, null, android.provider.MediaStore.Audio.Media.DATE_ADDED + " DESC")) {
            if (cur != null) while (cur.moveToNext()) {
                long id = cur.getLong(0);
                String path = cur.getString(6);
                if (!q && path != null) {   // vecchi Android: tiene solo la cartella
                    int k = path.lastIndexOf('/');
                    path = k > 0 ? path.substring(0, k) : "";
                    path = path.replaceFirst("^/storage/emulated/0/?", "");
                }
                JSONObject o = new JSONObject();
                o.put("id", "m:" + id);
                o.put("uri", android.content.ContentUris.withAppendedId(coll, id).toString());
                o.put("name", cur.getString(1) == null ? "" : cur.getString(1));
                o.put("title", cur.getString(2) == null ? "" : cur.getString(2));
                o.put("artist", cur.getString(3) == null ? "" : cur.getString(3));
                o.put("dur", cur.getLong(4));
                o.put("mime", cur.getString(5) == null ? "audio/mpeg" : cur.getString(5));
                o.put("path", path == null ? "" : path);
                out.put(o);
            }
        } catch (Exception e) {
            MusicService.nlog("elenco brani del telefono: " + e.getMessage());
        }
        return out.toString();
    }

    // ---------- passa un file alla pagina (con salti avanti/indietro) ----------
    static WebResourceResponse serve(Context c, Uri req, Map<String, String> reqHeaders) {
        String u = req.getQueryParameter("u");
        if (u == null) return null;
        Uri file = Uri.parse(u);
        ContentResolver r = c.getContentResolver();
        try {
            long size = -1;
            try (AssetFileDescriptor fd = r.openAssetFileDescriptor(file, "r")) {
                if (fd != null) size = fd.getLength();
            }
            if (size < 0) {
                try (Cursor cur = r.query(file, new String[]{OpenableColumns.SIZE}, null, null, null)) {
                    if (cur != null && cur.moveToFirst() && !cur.isNull(0)) size = cur.getLong(0);
                }
            }
            String mime = r.getType(file);
            if (mime == null || mime.equals("application/octet-stream")) {
                String ext = MimeTypeMap.getFileExtensionFromUrl(u);
                String m2 = ext == null ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase(Locale.ROOT));
                mime = m2 != null ? m2 : "audio/mpeg";
            }

            long start = 0, end = size - 1;
            String range = null;
            for (Map.Entry<String, String> h : reqHeaders.entrySet()) {
                if ("range".equalsIgnoreCase(h.getKey())) range = h.getValue();
            }
            boolean partial = false;
            if (range != null && range.startsWith("bytes=") && size > 0) {
                String[] p = range.substring(6).split(",")[0].trim().split("-", -1);
                try {
                    if (p[0].isEmpty()) {                 // "bytes=-500": ultimi 500 byte
                        start = Math.max(0, size - Long.parseLong(p[1]));
                    } else {
                        start = Long.parseLong(p[0]);
                        if (p.length > 1 && !p[1].isEmpty()) end = Math.min(size - 1, Long.parseLong(p[1]));
                    }
                    partial = true;
                } catch (NumberFormatException ignored) { }
            }
            Map<String, String> headers = new HashMap<>();
            headers.put("Accept-Ranges", "bytes");
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Cache-Control", "no-cache");

            if (partial && size > 0 && start >= size) {
                headers.put("Content-Range", "bytes */" + size);
                return new WebResourceResponse(mime, null, 416, "Range Not Satisfiable", headers, null);
            }

            InputStream in = openAt(r, file, start);
            if (in == null) return null;
            if (partial && size > 0) {
                long len = end - start + 1;
                headers.put("Content-Range", "bytes " + start + "-" + end + "/" + size);
                headers.put("Content-Length", String.valueOf(len));
                return new WebResourceResponse(mime, null, 206, "Partial Content", headers, new Limited(in, len));
            }
            if (size >= 0) headers.put("Content-Length", String.valueOf(size));
            return new WebResourceResponse(mime, null, 200, "OK", headers, in);
        } catch (Exception e) {
            MusicService.nlog("file non apribile: " + e.getMessage());
            Map<String, String> h = new HashMap<>();
            h.put("Access-Control-Allow-Origin", "*");
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", h, null);
        }
    }

    /**
     * Apre il file già posizionato al byte "start".
     * Prima usava skip(), che su alcuni telefoni salta meno byte del dovuto senza dirlo:
     * il lettore riceveva un pezzo sbagliato del brano (tempo che torna indietro, poi errore di lettura).
     */
    private static InputStream openAt(ContentResolver r, Uri file, long start) throws IOException {
        try {
            android.os.ParcelFileDescriptor pfd = r.openFileDescriptor(file, "r");
            if (pfd != null) {
                java.io.FileInputStream fis = new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd);
                try {
                    if (start > 0) fis.getChannel().position(start);
                    if (start == 0 || fis.getChannel().position() == start) return fis;
                } catch (Exception e) {
                    MusicService.nlog("posizionamento non riuscito, salto a mano: " + e.getMessage());
                }
                try { fis.close(); } catch (Exception ignored) { }
            }
        } catch (Exception e) {
            MusicService.nlog("descrittore non disponibile: " + e.getMessage());
        }
        // ripiego: salta leggendo davvero, così la posizione è sempre esatta
        InputStream in = r.openInputStream(file);
        if (in == null) return null;
        long left = start;
        byte[] buf = new byte[64 * 1024];
        while (left > 0) {
            long k = in.skip(left);
            if (k > 0) { left -= k; continue; }
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) break;
            left -= n;
        }
        return in;
    }

    /** Legge al massimo "left" byte (per le richieste di un pezzo di file). */
    private static class Limited extends FilterInputStream {
        private long left;
        Limited(InputStream in, long n) { super(in); left = n; }
        @Override public int read() throws IOException {
            if (left <= 0) return -1;
            int b = super.read();
            if (b >= 0) left--;
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = super.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }
}
