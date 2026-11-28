package ua.metryky.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.FileProvider;

import com.google.mlkit.vision.documentscanner.GmsDocumentScanner;
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends ComponentActivity {
    private WebView web;
    private ValueCallback<Uri[]> fileCb;
    private Uri cameraUri;
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final Map<Integer, HttpURLConnection> conns = new ConcurrentHashMap<>();
    private ActivityResultLauncher<Intent> pickLauncher;
    private ActivityResultLauncher<Uri> cameraLauncher;
    private ActivityResultLauncher<IntentSenderRequest> scanLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setSupportMultipleWindows(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setTextZoom(100);

        web.addJavascriptInterface(new Bridge(), "Android");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                String sc = u.getScheme();
                if ("http".equals(sc) || "https".equals(sc)) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                    return true;
                }
                return false;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                if (params.isCaptureEnabled()) {
                    try {
                        File f = new File(getCacheDir(), "cam_" + System.currentTimeMillis() + ".jpg");
                        cameraUri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", f);
                        cameraLauncher.launch(cameraUri);
                        return true;
                    } catch (Exception ignored) { }
                }
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "application/pdf"});
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                try {
                    pickLauncher.launch(i);
                } catch (Exception e) {
                    fileCb.onReceiveValue(null);
                    fileCb = null;
                    return false;
                }
                return true;
            }
        });

        pickLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
            Uri[] out = null;
            Intent d = res.getData();
            if (res.getResultCode() == RESULT_OK && d != null) {
                ClipData cd = d.getClipData();
                if (cd != null && cd.getItemCount() > 0) {
                    out = new Uri[cd.getItemCount()];
                    for (int k = 0; k < cd.getItemCount(); k++) out[k] = cd.getItemAt(k).getUri();
                } else if (d.getData() != null) {
                    out = new Uri[]{d.getData()};
                }
            }
            if (fileCb != null) { fileCb.onReceiveValue(out); fileCb = null; }
        });

        cameraLauncher = registerForActivityResult(new ActivityResultContracts.TakePicture(), ok -> {
            if (fileCb != null) {
                fileCb.onReceiveValue(Boolean.TRUE.equals(ok) && cameraUri != null ? new Uri[]{cameraUri} : null);
                fileCb = null;
            }
        });

        scanLauncher = registerForActivityResult(new ActivityResultContracts.StartIntentSenderForResult(), res -> {
            if (res.getResultCode() != RESULT_OK || res.getData() == null) { js("window.__scanDone&&__scanDone()"); return; }
            GmsDocumentScanningResult r = GmsDocumentScanningResult.fromActivityResultIntent(res.getData());
            if (r == null || r.getPages() == null) { js("window.__scanDone&&__scanDone()"); return; }
            List<GmsDocumentScanningResult.Page> pages = r.getPages();
            pool.submit(() -> {
                for (GmsDocumentScanningResult.Page p : pages) {
                    try {
                        byte[] b = readAll(getContentResolver().openInputStream(p.getImageUri()));
                        String data = "data:image/jpeg;base64," + Base64.encodeToString(b, Base64.NO_WRAP);
                        js("window.__scanned(" + JSONObject.quote(data) + ")");
                    } catch (Exception ignored) { }
                }
                js("window.__scanDone&&__scanDone()");
            });
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                web.evaluateJavascript("(window.__back&&window.__back())?'y':'n'", v -> {
                    if (v == null || !v.contains("y")) finish();
                });
            }
        });

        web.loadUrl("file:///android_asset/index.html");
    }

    private void js(String code) {
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    private static byte[] readAll(InputStream is) throws Exception {
        if (is == null) return new byte[0];
        try (InputStream in = is) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }

    private void startScan() {
        try {
            GmsDocumentScannerOptions opts = new GmsDocumentScannerOptions.Builder()
                    .setGalleryImportAllowed(true)
                    .setPageLimit(100)
                    .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                    .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                    .build();
            GmsDocumentScanner scanner = GmsDocumentScanning.getClient(opts);
            scanner.getStartScanIntent(this)
                    .addOnSuccessListener(sender -> scanLauncher.launch(new IntentSenderRequest.Builder(sender).build()))
                    .addOnFailureListener(e -> js("window.__scanFail&&__scanFail()"));
        } catch (Exception e) {
            js("window.__scanFail&&__scanFail()");
        }
    }

    private void doRequest(int id, String url, String headersJson, String body) {
        HttpURLConnection c = null;
        int code = 0;
        String txt;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            conns.put(id, c);
            c.setRequestMethod("POST");
            c.setConnectTimeout(30000);
            c.setReadTimeout(900000);
            c.setDoOutput(true);
            JSONObject h = new JSONObject(headersJson);
            Iterator<String> it = h.keys();
            while (it.hasNext()) { String k = it.next(); c.setRequestProperty(k, h.getString(k)); }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(b.length);
            try (OutputStream os = c.getOutputStream()) { os.write(b); }
            code = c.getResponseCode();
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            txt = new String(readAll(is), StandardCharsets.UTF_8);
        } catch (Exception e) {
            code = 0;
            txt = String.valueOf(e.getMessage());
        } finally {
            conns.remove(id);
            if (c != null) c.disconnect();
        }
        js("window.__nativeResp(" + id + "," + code + "," + JSONObject.quote(txt) + ")");
    }

    private File writeCache(String name, String text) throws Exception {
        File dir = new File(getCacheDir(), "share");
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, name);
        try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(text.getBytes(StandardCharsets.UTF_8)); }
        return f;
    }

    private class Bridge {
        @JavascriptInterface public void scan() { runOnUiThread(MainActivity.this::startScan); }

        @JavascriptInterface public void request(int id, String url, String headers, String body) {
            pool.submit(() -> doRequest(id, url, headers, body));
        }

        @JavascriptInterface public void cancel(int id) {
            HttpURLConnection c = conns.remove(id);
            if (c != null) pool.submit(c::disconnect);
        }

        @JavascriptInterface public void copy(String t) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("metryky", t));
            });
        }

        @JavascriptInterface public void share(String name, String text) {
            runOnUiThread(() -> {
                try {
                    File f = writeCache(name, text);
                    Uri u = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", f);
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType("text/plain");
                    i.putExtra(Intent.EXTRA_STREAM, u);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, "Поділитися розшифровкою"));
                } catch (Exception ignored) { }
            });
        }

        @JavascriptInterface public String saveText(String name, String text) {
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Metryky");
                    Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (u == null) return "";
                    try (OutputStream os = getContentResolver().openOutputStream(u)) {
                        if (os == null) return "";
                        os.write(text.getBytes(StandardCharsets.UTF_8));
                    }
                    return "Завантаження/Metryky/" + name;
                }
                share(name, text);
                return "";
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface public void keepAwake(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }
    }
}
