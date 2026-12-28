package com.tangxy.hermes;

import android.Manifest;
import android.app.DownloadManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Map;

import androidx.activity.OnBackPressedCallback;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;

import org.json.JSONObject;

public class MainActivity extends BridgeActivity {

    private static final String CHANNEL_ID = "hermes_messages";
    private static final int REQ_NOTIF = 1001;
    private static final int REQ_STORAGE = 1002;

    /** 来自系统分享（ACTION_SEND）的文本，等页面里的 __hermesShare 来取 */
    private String pendingShare = null;
    /** 通知点击带来的待打开会话 id，等页面来取 */
    private String pendingSession = null;
    /** 网页当前是否有可退的页面/弹层（由页面通过 HermesNative.setBackAvailable 同步） */
    private volatile boolean backAvailable = false;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ensureChannel();
        askNotificationPermission();
        attachBridge();
        handleShareIntent(getIntent());
        handleOpenSessionIntent(getIntent());

        // targetSdk 36 默认启用预测式返回，onBackPressed 不会被调用，必须用 OnBackPressedDispatcher。
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (handleBack()) return;
                // 已在连接器页：没有可退的页面 → 退到后台（默认行为）
                setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
                setEnabled(true);
            }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
        handleOpenSessionIntent(intent);
    }

    @Override
    public void onDestroy() {
        // 用户返回键退出（Activity finish）→ 一并停前台保活，别让通知悬挂
        try {
            if (isFinishing()) stopService(new Intent(this, KeepAliveService.class));
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    // ---------- 分享入口 ----------

    private void handleShareIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        String text = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (text == null || text.trim().isEmpty()) {
            text = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        }
        if (text == null || text.trim().isEmpty()) return;
        pendingShare = text.trim();
        deliverShare();
    }

    private void handleOpenSessionIntent(Intent intent) {
        if (intent == null) return;
        String sid = intent.getStringExtra("hermes_session");
        if (sid != null && !sid.trim().isEmpty()) {
            pendingSession = sid.trim();
            intent.removeExtra("hermes_session");
            deliverOpenSession();
        }
    }

    /** 通知深链：应用已在运行时 onNewIntent 直接通知页面消费 pendingSession（冷启动仍由页面 boot 时自查）。 */
    private void deliverOpenSession() {
        if (pendingSession == null) return;
        Bridge b = getBridge();
        WebView wv = b != null ? b.getWebView() : null;
        if (wv == null) return;
        final String js = "window.__hermesCheckPendingSession && window.__hermesCheckPendingSession()";
        wv.post(() -> {
            try {
                wv.evaluateJavascript(js, null);
            } catch (Exception ignored) {
            }
        });
    }

    private void deliverShare() {
        if (pendingShare == null) return;
        Bridge b = getBridge();
        WebView wv = b != null ? b.getWebView() : null;
        if (wv == null) return;
        final String js = "window.__hermesShare && window.__hermesShare(" + JSONObject.quote(pendingShare) + ")";
        wv.post(() -> {
            try {
                wv.evaluateJavascript(js, null);
            } catch (Exception ignored) {
            }
        });
    }

    // ---------- 通知 ----------

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "Hermes 消息", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("后台收到回复或审批请求时提醒");
                nm.createNotificationChannel(ch);
            }
        }
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    // ---------- JS 桥（页面里 window.HermesNative） ----------

    private void attachBridge() {
        Bridge b = getBridge();
        WebView wv = b != null ? b.getWebView() : null;
        if (wv != null) {
            // 发布包关闭 WebView 调试；混合内容与文件访问关死
            boolean debuggable = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            if (!debuggable) {
                WebView.setWebContentsDebuggingEnabled(false);
            }
            try {
                WebSettings ws = wv.getSettings();
                ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
                ws.setAllowFileAccess(false);
                ws.setAllowContentAccess(false);
            } catch (Throwable ignored) {
            }
            if (b != null) {
                b.setWebViewClient(new HardenedWebViewClient(this, b));
            }
            wv.addJavascriptInterface(new NativeBridge(), "HermesNative");
            attachDownloadListener(wv);
        }
    }

    /** 当前页面地址：由 HardenedWebViewClient.onPageStarted 更新，供 JS 桥做来源校验 */
    private volatile String currentPageUrl = "";

    /** 原生桥只对受信页面开放：连接器页（localhost/本地资源）或 https / 私网地址 */
    private boolean isTrustedPage() {
        String u = currentPageUrl;
        if (u == null || u.isEmpty()) return false;
        try {
            Uri uri = Uri.parse(u);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (scheme.equals("http") || scheme.equals("https")) {
                return isPrivateHost(host) || scheme.equals("https");
            }
            return scheme.equals("file") || scheme.equals("resource");
        } catch (Throwable e) {
            return false;
        }
    }

    /** 私网/本机 IP 或 localhost（与 Hub/连接器的地址规则保持一致） */
    private static boolean isPrivateHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT).trim();
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.equals("localhost")) return true;
        if (h.contains(":")) {
            return h.equals("::1") || h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80");
        }
        String[] parts = h.split("\\.");
        if (parts.length != 4) return false;
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            for (int i = 0; i < 4; i++) {
                int n = Integer.parseInt(parts[i]);
                if (n < 0 || n > 255) return false;
            }
            if (a == 10 || a == 127) return true;
            if (a == 192 && b == 168) return true;
            if (a == 172 && b >= 16 && b <= 31) return true;
            if (a == 169 && b == 254) return true;
            if (a == 100 && b >= 64 && b <= 127) return true; // Tailscale / CGNAT
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private void openExternal(Uri uri) {
        try {
            Intent it = new Intent(Intent.ACTION_VIEW, uri);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 导航策略：
     * - 连接器页（localhost）可以进入 https 或私网 http 地址；
     * - 已连上某台电脑后，同主机导航留在 WebView，其它主机（外链）交给系统浏览器；
     * - 非 http(s) 协议一律禁止；
     * - 子帧（iframe）请求一律拦截，避免第三方内容触达原生桥。
     */
    private static class HardenedWebViewClient extends BridgeWebViewClient {
        private final MainActivity activity;

        HardenedWebViewClient(MainActivity activity, Bridge bridge) {
            super(bridge);
            this.activity = activity;
        }

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            activity.currentPageUrl = url == null ? "" : url;
            super.onPageStarted(view, url, favicon);
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            try {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if (!scheme.equals("http") && !scheme.equals("https")) {
                    return true;
                }
                String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
                String curHost = "";
                try {
                    Uri cu = Uri.parse(activity.currentPageUrl == null ? "" : activity.currentPageUrl);
                    curHost = cu.getHost() == null ? "" : cu.getHost().toLowerCase(Locale.ROOT);
                } catch (Throwable ignored) {
                }
                if (!curHost.isEmpty() && curHost.equals(host)) {
                    return super.shouldOverrideUrlLoading(view, request);
                }
                boolean atConnector = curHost.isEmpty() || curHost.equals("localhost") || curHost.equals("127.0.0.1");
                if (atConnector && (scheme.equals("https") || isPrivateHost(host))) {
                    return super.shouldOverrideUrlLoading(view, request);
                }
                activity.openExternal(uri);
                return true;
            } catch (Throwable e) {
                return true;
            }
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            try {
                if (!request.isForMainFrame()) {
                    Map<String, String> hdrs = request.getRequestHeaders();
                    String dest = null;
                    if (hdrs != null) {
                        dest = hdrs.get("Sec-Fetch-Dest");
                        if (dest == null) dest = hdrs.get("sec-fetch-dest");
                    }
                    if ("iframe".equalsIgnoreCase(dest) || "frame".equalsIgnoreCase(dest)) {
                        return new WebResourceResponse("text/plain", "utf-8",
                                new ByteArrayInputStream(new byte[0]));
                    }
                }
            } catch (Throwable ignored) {
            }
            return super.shouldInterceptRequest(view, request);
        }
    }

    // ---------- 下载（WebView DownloadListener） ----------

    /** http/https 交给系统 DownloadManager 落盘；blob: 交给页面 JS 走 HermesNative.saveFile；其它协议忽略 */
    private void attachDownloadListener(WebView wv) {
        wv.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                try {
                    if (url == null || url.isEmpty()) return;
                    String lower = url.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("http://") || lower.startsWith("https://")) {
                        downloadViaSystem(url, userAgent, contentDisposition, mimetype);
                    } else if (lower.startsWith("blob:")) {
                        // blob 只活在 WebView 内存里，原生侧取不到字节 → 让页面 fetch 成 base64 再回调 saveFile
                        saveBlobViaJs(wv, url, mimetype);
                    }
                    // 其它协议（javascript:/file:/data:/content: 等）一律忽略，不让页面诱导启动外部组件
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void downloadViaSystem(String url, String userAgent, String contentDisposition, String mimetype) {
        String clean = sanitizeFileName(URLUtil.guessFileName(url, contentDisposition, mimetype));
        if (clean.isEmpty()) clean = "hermes_" + System.currentTimeMillis() + ".bin";
        String mime = (mimetype == null || mimetype.trim().isEmpty() || mimetype.indexOf('/') < 0)
                ? guessMimeType(clean) : mimetype.trim();
        String cookie = null;
        try {
            cookie = CookieManager.getInstance().getCookie(url);
        } catch (Throwable ignored) {
        }
        try {
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) throw new IllegalStateException("DownloadManager unavailable");
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setMimeType(mime);
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            if (userAgent != null && !userAgent.isEmpty()) req.addRequestHeader("User-Agent", userAgent);
            if (cookie != null && !cookie.isEmpty()) req.addRequestHeader("Cookie", cookie);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || hasLegacyWritePermission()) {
                // 公共下载目录：API 29+ 用 DownloadManager 无需存储权限
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Hermes/" + clean);
            } else {
                // Android 9 及以下又没有存储权限：退回应用自己的外部下载目录（无需权限）
                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (dir == null) throw new IllegalStateException("no external files dir");
                if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("mkdirs failed");
                req.setDestinationUri(Uri.fromFile(new File(dir, clean)));
            }
            dm.enqueue(req);
            toastOnUi("开始下载：" + clean);
        } catch (Throwable e) {
            // 系统下载器不可用 → 退回浏览器/外部应用接管
            try {
                Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(it);
            } catch (Throwable ignored) {
                toastOnUi("下载失败：" + clean);
            }
        }
    }

    /** blob: 下载兜底：页面里 fetch → FileReader(base64) → HermesNative.saveFile（页面自己有 JS 处理时不会走到这里） */
    private void saveBlobViaJs(final WebView wv, final String blobUrl, final String mimetype) {
        String m = mimetype == null ? "" : mimetype;
        String js = "(function(){try{"
                + "var u=" + JSONObject.quote(blobUrl) + ";"
                + "var m=" + JSONObject.quote(m) + ";"
                + "fetch(u).then(function(r){return r.blob();}).then(function(b){"
                + "var fr=new FileReader();"
                + "fr.onload=function(){try{"
                + "var s=String(fr.result||'');var i=s.indexOf(',');"
                + "var t=(b&&b.type)||m||'';"
                + "var ext=t.indexOf('pdf')>=0?'.pdf':t.indexOf('png')>=0?'.png':t.indexOf('jpeg')>=0?'.jpg':t.indexOf('text')>=0?'.txt':'.bin';"
                + "HermesNative.saveFile('hermes_'+Date.now()+ext, t, i>=0?s.substring(i+1):s);"
                + "}catch(e){}};"
                + "fr.readAsDataURL(b);}).catch(function(){});"
                + "}catch(e){}})();";
        try {
            wv.post(() -> {
                try {
                    wv.evaluateJavascript(js, null);
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    // ---------- 保存文件（HermesNative.saveFile 的落盘实现） ----------

    private static final int MAX_NAME_LEN = 120;

    /** 文件名清洗：只留 basename，去掉路径分隔符/控制字符/Windows 非法字符，限制长度 */
    static String sanitizeFileName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int cut = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (cut >= 0) s = s.substring(cut + 1);
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) continue;                 // 控制字符
            if ("/:*?\"<>|\\".indexOf(c) >= 0) continue;          // 路径分隔符 + Windows 非法字符
            sb.append(c);
        }
        s = sb.toString().trim();
        while (s.startsWith(".")) s = s.substring(1);            // 禁 "." / ".." / 隐藏文件
        while (s.endsWith(".") || s.endsWith(" ")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) return "";
        if (s.length() > MAX_NAME_LEN) {
            int dot = s.lastIndexOf('.');
            String ext = (dot > 0 && s.length() - dot <= 10) ? s.substring(dot) : "";
            if (ext.isEmpty()) {
                s = s.substring(0, MAX_NAME_LEN);
            } else {
                s = s.substring(0, MAX_NAME_LEN - ext.length()) + ext;
            }
            while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String guessMimeType(String name) {
        if (name == null) return "application/octet-stream";
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".txt") || n.endsWith(".log")) return "text/plain";
        if (n.endsWith(".md")) return "text/markdown";
        if (n.endsWith(".csv")) return "text/csv";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html";
        if (n.endsWith(".zip")) return "application/zip";
        if (n.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (n.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (n.endsWith(".pptx")) return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
        if (n.endsWith(".doc")) return "application/msword";
        if (n.endsWith(".xls")) return "application/vnd.ms-excel";
        if (n.endsWith(".ppt")) return "application/vnd.ms-powerpoint";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        return "application/octet-stream";
    }

    private boolean hasLegacyWritePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true;
        return ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** API 29+：MediaStore.Downloads + RELATIVE_PATH=Download/Hermes + IS_PENDING 两段式写入 */
    private String saveToDownloadsScoped(String name, String mime, byte[] bytes) {
        Uri uri = null;
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, name);
            v.put(MediaStore.Downloads.MIME_TYPE, mime);
            v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Hermes");
            v.put(MediaStore.Downloads.IS_PENDING, 1);
            uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return null;
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new IOException("openOutputStream returned null");
                os.write(bytes);
                os.flush();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            getContentResolver().update(uri, done, null, null);
            return uri.toString();
        } catch (Throwable e) {
            // 写一半失败：删掉这条 pending 记录，别在「下载」里留幽灵条目
            try {
                if (uri != null) getContentResolver().delete(uri, null, null);
            } catch (Throwable ignored) {
            }
            return null;
        }
    }

    /** API < 29：直接写 Environment.getExternalStoragePublicDirectory(DIRECTORY_DOWNLOADS)/Hermes；没权限返回 null */
    private String saveToDownloadsLegacy(String name, String mime, byte[] bytes) {
        if (!hasLegacyWritePermission()) {
            requestLegacyWritePermission();
            return null;
        }
        try {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Hermes");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File f = uniqueFile(dir, name);
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(bytes);
                fos.flush();
            }
            try {
                MediaScannerConnection.scanFile(getApplicationContext(),
                        new String[]{f.getAbsolutePath()}, new String[]{mime}, null);
            } catch (Throwable ignored) {
            }
            return f.getAbsolutePath();
        } catch (Throwable e) {
            return null;
        }
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    /** JS 桥跑在后台线程，弹权限/Toast 都切回 UI 线程 */
    private void requestLegacyWritePermission() {
        try {
            runOnUiThread(() -> {
                try {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                            && ContextCompat.checkSelfPermission(MainActivity.this,
                            Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                        ActivityCompat.requestPermissions(MainActivity.this,
                                new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
                    }
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void toastOnUi(final String msg) {
        try {
            runOnUiThread(() -> {
                try {
                    Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private class NativeBridge {

        /** 用系统浏览器打开下载页/外链（更新包下载用） */
        @JavascriptInterface
        public boolean openUrl(String url) {
            if (!isTrustedPage()) return false;
            try {
                if (url == null) return false;
                String u = url.trim();
                if (!(u.startsWith("http://") || u.startsWith("https://"))) return false;
                Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(u));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** 网页同步：当前是否有返回按钮或弹层可退 */
        @JavascriptInterface
        public boolean setBackAvailable(boolean on) {
            backAvailable = on;
            return true;
        }

        /** 冷启动时取走待处理的分享文本（取一次清空） */
        @JavascriptInterface
        public String getPendingShare() {
            if (!isTrustedPage()) return "";
            String s = pendingShare;
            pendingShare = null;
            return s == null ? "" : s;
        }

        /** 本机 Wi-Fi/局域网 IPv4 地址，供连接器扫描同一网段的 Hermes Hub */
        @JavascriptInterface
        public String getLocalIp() {
            if (!isTrustedPage()) return "";
            try {
                Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
                String fallback = "";
                while (nis != null && nis.hasMoreElements()) {
                    NetworkInterface ni = nis.nextElement();
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    Enumeration<InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress a = addrs.nextElement();
                        if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                            String ip = a.getHostAddress();
                            if (ip != null && !ip.startsWith("127.")) {
                                String n = ni.getName() == null ? "" : ni.getName();
                                if (n.startsWith("wlan") || n.startsWith("wifi")) return ip;
                                if (fallback.isEmpty()) fallback = ip;
                            }
                        }
                    }
                }
                return fallback;
            } catch (Exception e) {
                return "";
            }
        }

        /** 跨 origin 共享键值（服务器列表等）：getSharedPreferences("hermes_shared") */
        @JavascriptInterface
        public String getShared(String key) {
            if (!isTrustedPage()) return "";
            try {
                SharedPreferences sp = getSharedPreferences("hermes_shared", MODE_PRIVATE);
                return sp.getString(key == null ? "" : key, "");
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void setShared(String key, String value) {
            if (!isTrustedPage()) return;
            try {
                SharedPreferences sp = getSharedPreferences("hermes_shared", MODE_PRIVATE);
                sp.edit().putString(key == null ? "" : key, value == null ? "" : value).apply();
            } catch (Exception ignored) {
            }
        }

        /** 页面连接成功后调用：开/关前台保活服务 */
        @JavascriptInterface
        public void setKeepAlive(boolean on) {
            if (!isTrustedPage()) return;
            try {
                Intent svc = new Intent(MainActivity.this, KeepAliveService.class);
                if (on) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(svc);
                    } else {
                        startService(svc);
                    }
                } else {
                    stopService(svc);
                }
            } catch (Exception ignored) {
            }
        }

        /** 通知点击带来的待打开会话（取一次清空） */
        @JavascriptInterface
        public String getPendingOpenSession() {
            if (!isTrustedPage()) return "";
            String s = pendingSession;
            pendingSession = null;
            return s == null ? "" : s;
        }

        /**
         * 把页面给的 base64 存到系统「下载/Hermes」。
         * 用法：window.HermesNative.saveFile('报告.pdf', 'application/pdf', base64OrDataUrl)
         * API 29+ → MediaStore.Downloads（RELATIVE_PATH=Download/Hermes，IS_PENDING 两段写入）；
         * API &lt;= 28 → 直接写 Environment.getExternalStoragePublicDirectory(DIRECTORY_DOWNLOADS)/Hermes（需 WRITE_EXTERNAL_STORAGE）。
         * 线程：JS 桥跑在 WebView 的后台线程，Toast/权限申请都切回 UI 线程。
         * @return true 已落盘；参数非法/解码失败/无权限/IO 异常一律 false，不抛异常。
         */
        @JavascriptInterface
        public boolean saveFile(String name, String mime, String base64) {
            if (!isTrustedPage()) return false;
            try {
                if (base64 == null) return false;
                String data = base64.trim();
                if (data.isEmpty()) return false;
                // 兼容 data:xxx;base64, 前缀
                if (data.startsWith("data:")) {
                    int comma = data.indexOf(',');
                    if (comma < 0) return false;
                    data = data.substring(comma + 1);
                }
                data = data.replace("\n", "").replace("\r", "").replace(" ", "");
                if (data.isEmpty()) return false;
                byte[] bytes = Base64.decode(data, Base64.DEFAULT);
                if (bytes == null || bytes.length == 0) return false;

                String clean = sanitizeFileName(name);
                if (clean.isEmpty()) return false;
                String m = (mime == null || mime.trim().isEmpty() || mime.indexOf('/') < 0)
                        ? guessMimeType(clean) : mime.trim();

                String saved;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    saved = saveToDownloadsScoped(clean, m, bytes);
                } else {
                    saved = saveToDownloadsLegacy(clean, m, bytes);
                }
                if (saved == null) return false;
                toastOnUi("已保存到 下载/Hermes：" + clean);
                return true;
            } catch (Throwable e) {
                return false;
            }
        }

        /** 后台通知（带会话深链） */
        @JavascriptInterface
        public boolean notifyDeep(String title, String body, String sessionId) {
            if (!isTrustedPage()) return false;
            if (Build.VERSION.SDK_INT >= 33
                    && ContextCompat.checkSelfPermission(MainActivity.this,
                    Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            try {
                Intent it = new Intent(MainActivity.this, MainActivity.class);
                it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                if (sessionId != null && !sessionId.isEmpty()) it.putExtra("hermes_session", sessionId);
                int req = sessionId == null ? 0 : (sessionId.hashCode() & 0x7fffffff);
                PendingIntent pi = PendingIntent.getActivity(MainActivity.this, req, it,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                String t = title == null ? "Hermes" : title;
                String b = body == null ? "" : body;
                NotificationCompat.Builder nb = new NotificationCompat.Builder(MainActivity.this, CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_notify_chat)
                        .setContentTitle(t)
                        .setContentText(b)
                        .setStyle(new NotificationCompat.BigTextStyle().bigText(b))
                        .setAutoCancel(true)
                        .setContentIntent(pi)
                        .setPriority(NotificationCompat.PRIORITY_HIGH);
                NotificationManagerCompat.from(MainActivity.this)
                        .notify((int) (System.currentTimeMillis() % 100000), nb.build());
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** 切到后台时由页面调用：弹一条本地通知 */
        @JavascriptInterface
        public boolean notify(String title, String body) {
            if (!isTrustedPage()) return false;
            if (Build.VERSION.SDK_INT >= 33
                    && ContextCompat.checkSelfPermission(MainActivity.this,
                    Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            try {
                Intent it = new Intent(MainActivity.this, MainActivity.class);
                it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                PendingIntent pi = PendingIntent.getActivity(MainActivity.this, 0, it,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                String t = title == null ? "Hermes" : title;
                String b = body == null ? "" : body;
                NotificationCompat.Builder nb = new NotificationCompat.Builder(MainActivity.this, CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_notify_chat)
                        .setContentTitle(t)
                        .setContentText(b)
                        .setStyle(new NotificationCompat.BigTextStyle().bigText(b))
                        .setAutoCancel(true)
                        .setContentIntent(pi)
                        .setPriority(NotificationCompat.PRIORITY_HIGH);
                NotificationManagerCompat.from(MainActivity.this)
                        .notify((int) (System.currentTimeMillis() % 100000), nb.build());
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }

    // ---------- 返回键 ----------

    /** @return true 表示已处理（留在应用内）；false 表示让系统退出应用
     *  策略：非连接器页一律载回连接器（网页列表）；连接器页再按返回才退出。
     *  不看 WebView 历史：跨 origin/302 之后 copyBackForwardList 与 CDP 不一致（实测 goBackOrForward 落在登录页）。 */
    private boolean handleBack() {
        Bridge bridge = getBridge();
        if (bridge == null) return false;
        WebView webView = bridge.getWebView();
        if (webView == null) return false;

        String local = bridge.getLocalUrl(); // http://localhost —— 连接器页所在 origin
        String url = webView.getUrl();
        if (local == null) return false;
        if (url != null && url.startsWith(local)) {
            return false; // 已在连接器页 → 退出
        }
        if (backAvailable) {
            // 先让网页自己退：关闭 Sheet 或点可见的返回按钮
            webView.evaluateJavascript("window.__hermesNativeBack && window.__hermesNativeBack()", null);
            return true;
        }
        webView.loadUrl(local.endsWith("/") ? local : local + "/");
        return true;
    }
}
