package com.tangxy.agenthub;

import android.Manifest;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import androidx.activity.OnBackPressedCallback;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends BridgeActivity {

    private static final String CHANNEL_ID = "hermes_messages";
    /**
     * 当前通知渠道。Android 的渠道锁屏可见性只在渠道首次创建时生效，改写既有渠道不会生效，
     * 因此用新渠道 ID 承载新通知（存量安装也能拿到 PRIVATE 锁屏级别），旧渠道迁移时清理。
     */
    private static final String CHANNEL_ID_V2 = "hermes_messages_v2";
    private static final String CHANNEL_NAME = "AgentHub 消息";
    private static final String DEFAULT_NOTIFICATION_TITLE = "AgentHub";
    private static final String LOCK_SCREEN_GENERIC_BODY = "有一项请求需要你处理";
    private static final int REQ_NOTIF = 1001;
    private static final int REQ_STORAGE = 1002;
    /** 用户确认过的服务器来源（完整 origin）持久化白名单 */
    private static final String PREF_TRUSTED_ORIGINS = "hermes_trusted_origins";
    private static final String KEY_TRUSTED_ORIGINS = "origins";

    private static final String PREF_NOTIFY_STATE = "hermes_notify_state";
    private static final String KEY_NOTIFY_REQUEST_COUNT = "request_count";
    private static final String KEY_NOTIFY_AUTO_PROMPT_COUNT = "auto_prompt_count";
    private static final String KEY_NOTIFY_AUTO_PROMPTED = "auto_prompted";
    private static final String KEY_NOTIFY_LAST_REQUEST_AT = "last_requested_at";
    private static final String KEY_NOTIFY_LAST_RESULT = "last_result";

    private static final String PREF_PENDING_SHARES = "hermes_pending_shares";
    private static final String KEY_PENDING_SHARES = "items";
    /** 已 ACK/消费/撤销的 shareId（防系统回放原始 Intent 造成重复交付） */
    private static final String KEY_PENDING_SHARES_CLOSED = "closed_ids";

    private static final String PREF_PENDING_TARGET = "hermes_pending_target";
    /** 旧单槽键：仅用于读取 3.11 开发版残留数据（迁移后清除） */
    private static final String KEY_PENDING_TARGET_JSON = "json";
    private static final String KEY_PENDING_TARGET_AT = "received_at";
    private static final String KEY_PENDING_TARGET_ITEMS = "items";
    /** 已投出通知的随机凭据哈希（SHA-256）：入站通知/深链 Intent 必须命中才被接受 */
    private static final String KEY_ISSUED_TOKENS = "issued_tokens";

    private static final String ACTION_OPEN_NOTIFICATION_TARGET =
            "com.tangxy.agenthub.action.OPEN_NOTIFICATION_TARGET";
    private static final String ACTION_OPEN_LEGACY_SESSION =
            "com.tangxy.agenthub.action.OPEN_LEGACY_SESSION";
    private static final String EXTRA_TARGET_V2 = "hermes_target_v2";
    /** 本应用投出通知时写入的一次性随机凭据（外部应用不可知，防伪造 Intent 跳转） */
    private static final String EXTRA_NOTIF_TOKEN = "hermes_notification_token";
    private static final String EXTRA_SHARE_ID = "hermes_share_id";
    private static final String EXTRA_LEGACY_SESSION = "hermes_session";
    private static final String KEY_STATE_SHARE_ID = "state_share_id";

    private static final long PENDING_TARGET_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final long PENDING_SHARE_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final int MAX_PENDING_SHARES = 20;
    private static final int MAX_CLOSED_SHARE_IDS = 60;
    private static final int MAX_PENDING_TARGETS = 5;
    private static final int MAX_ISSUED_TOKENS = 50;

    private static final class ShareItem {
        final String shareId;
        final String text;
        final long createdAt;

        ShareItem(String shareId, String text, long createdAt) {
            this.shareId = shareId;
            this.text = text;
            this.createdAt = createdAt;
        }
    }

    private static final class PendingTargetItem {
        final String json;
        final String eventId;
        final String origin;
        final String serverId;
        final long at;
        final String tokenHash;

        PendingTargetItem(String json, String eventId, String origin, String serverId, long at,
                          String tokenHash) {
            this.json = json;
            this.eventId = eventId;
            this.origin = origin;
            this.serverId = serverId;
            this.at = at;
            this.tokenHash = tokenHash;
        }
    }

    private static final class IssuedNotification {
        final String tokenHash;
        final String origin;
        final String serverId;
        final String eventId;

        IssuedNotification(String tokenHash, String origin, String serverId, String eventId) {
            this.tokenHash = tokenHash;
            this.origin = origin == null ? "" : origin;
            this.serverId = serverId == null ? "" : serverId;
            this.eventId = eventId == null ? "" : eventId;
        }
    }

    /** 来自系统分享（ACTION_SEND）的待交付项：V2 用 shareId+text 顺序保留，兼容旧文本读取 */
    private final Object shareLock = new Object();
    private final ArrayList<ShareItem> pendingShares = new ArrayList<>();
    /** 已 ACK/消费/撤销的 shareId：系统重建回放同一 Intent 时不得再次入队交付 */
    private final ArrayList<String> closedShareIds = new ArrayList<>();
    /** 本轮 ACTION_SEND 确定的 shareId（写入 savedInstanceState，进程被杀重建时据此回退复用） */
    private String activeShareId = null;
    /** 重建 Activity 时从 savedInstanceState 恢复的本轮 shareId（只允许复用这一个） */
    private String restoredShareId = null;
    /** 通知点击带来的待打开会话 id（旧 V1 协议裸 SID），等旧页面来取 */
    private volatile String pendingSession = null;
    /** 通知目标 V2：多槽（按 origin+serverId+eventId 去重，最多 MAX_PENDING_TARGETS 条，各自 24h 过期） */
    private final ArrayList<PendingTargetItem> pendingTargets = new ArrayList<>();
    /** 已投出通知的业务身份（origin+serverId+eventId）与随机凭据哈希：ACK/撤销/过期即移除 */
    private final ArrayList<IssuedNotification> issuedNotifications = new ArrayList<>();
    /** 网页当前是否有可退的页面/弹层（由页面通过 HermesNative.setBackAvailable 同步） */
    private volatile boolean backAvailable = false;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            try {
                restoredShareId = savedInstanceState.getString(KEY_STATE_SHARE_ID);
            } catch (Throwable ignored) {
            }
        }
        ensureChannel();
        // 冷启动自动弹窗只做一次，且不计入「页面请求次数」（见 getNotificationStateV2 的 requestCount）
        askNotificationPermissionOnCreate();
        loadPendingShares();
        loadPendingTargets();
        attachBridge();
        // 通知点击/显式入口：仅当 Intent 通过严格校验（action + data + 本应用投出的凭据）时才会跳转。
        // 普通启动（点图标）不再自动跳到残留的待处理通知目标，由页面调用 getPendingNotificationTarget 决定。
        handleNotificationTargetIntent(getIntent());
        try {
            handleShareIntent(getIntent());
        } finally {
            // 重建回退只对本次启动 Intent 分发有效一次：之后 onNewIntent 的新分享不得再复用旧 shareId。
            // 只清 restoredShareId，保留 activeShareId 供 onSaveInstanceState 继续保存本轮 shareId。
            synchronized (shareLock) {
                restoredShareId = null;
            }
        }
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
        handleNotificationTargetIntent(intent);
        handleOpenSessionIntent(intent);
    }

    @Override
    public void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        try {
            // 用本 Activity 记住的本轮 shareId（Intent extra 在消费后已清除，不能作为唯一来源），
            // 这样进程被杀后从最近任务重建时能回退复用同一 shareId，而不是新造 UUID 重复交付。
            String id = activeShareId;
            if (isValidShareId(id)) outState.putString(KEY_STATE_SHARE_ID, id.trim());
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIF) {
            try {
                boolean granted = grantResults != null && grantResults.length > 0
                        && grantResults[0] == PackageManager.PERMISSION_GRANTED;
                SharedPreferences sp = getSharedPreferences(PREF_NOTIFY_STATE, MODE_PRIVATE);
                sp.edit()
                        .putString(KEY_NOTIFY_LAST_RESULT, granted ? "granted" : "denied")
                        .putLong(KEY_NOTIFY_LAST_REQUEST_AT, System.currentTimeMillis())
                        .apply();
            } catch (Throwable ignored) {
            }
        }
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

    // ---------- 分享入口（V2 shareId 契约，兼容旧文本行为） ----------

    private static boolean isValidShareId(String id) {
        if (id == null) return false;
        String s = id.trim();
        if (s.length() < 8 || s.length() > 96) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    private void loadPendingShares() {
        synchronized (shareLock) {
            pendingShares.clear();
            closedShareIds.clear();
            try {
                SharedPreferences sp = getSharedPreferences(PREF_PENDING_SHARES, MODE_PRIVATE);
                String closedRaw = sp.getString(KEY_PENDING_SHARES_CLOSED, "");
                if (closedRaw != null && !closedRaw.isEmpty()) {
                    JSONArray arr = new JSONArray(closedRaw);
                    for (int i = 0; i < arr.length(); i++) {
                        String id = arr.optString(i, "");
                        if (isValidShareId(id)) closedShareIds.add(id.trim());
                    }
                }
                String raw = sp.getString(KEY_PENDING_SHARES, "");
                if (raw != null && !raw.isEmpty()) {
                    JSONArray arr = new JSONArray(raw);
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String id = o.optString("shareId", "");
                        String shareText = o.optString("text", "");
                        long at = o.optLong("createdAt", 0L);
                        if (!isValidShareId(id) || shareText.isEmpty() || at <= 0) continue;
                        String sid = id.trim();
                        // 已 ACK 的 shareId 不再回到队列（防系统回放原始 Intent 重复交付）
                        boolean closed = false;
                        for (String c : closedShareIds) {
                            if (c.equals(sid)) {
                                closed = true;
                                break;
                            }
                        }
                        if (closed) continue;
                        pendingShares.add(new ShareItem(sid, shareText, at));
                    }
                }
            } catch (Throwable ignored) {
            }
            pruneExpiredSharesLocked();
            savePendingSharesLocked();
        }
    }

    private void saveClosedShareIdsLocked() {
        try {
            JSONArray arr = new JSONArray();
            for (String id : closedShareIds) arr.put(id);
            SharedPreferences sp = getSharedPreferences(PREF_PENDING_SHARES, MODE_PRIVATE);
            sp.edit().putString(KEY_PENDING_SHARES_CLOSED, arr.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private void addClosedShareIdLocked(String shareId) {
        if (!isValidShareId(shareId)) return;
        String id = shareId.trim();
        closedShareIds.remove(id);
        closedShareIds.add(id);
        while (closedShareIds.size() > MAX_CLOSED_SHARE_IDS) closedShareIds.remove(0);
        saveClosedShareIdsLocked();
    }

    private boolean containsShareLocked(String shareId) {
        if (shareId == null) return false;
        for (ShareItem it : pendingShares) {
            if (it.shareId.equals(shareId)) return true;
        }
        return false;
    }

    private boolean isSameShareTextLocked(String shareId, String text) {
        if (shareId == null || text == null) return false;
        for (ShareItem it : pendingShares) {
            if (it.shareId.equals(shareId)) return text.equals(it.text);
        }
        return false;
    }

    private boolean isClosedShareLocked(String shareId) {
        if (shareId == null) return false;
        for (String c : closedShareIds) {
            if (c.equals(shareId)) return true;
        }
        return false;
    }

    private void pruneExpiredSharesLocked() {
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (int i = pendingShares.size() - 1; i >= 0; i--) {
            long at = pendingShares.get(i).createdAt;
            if (at <= 0 || now - at > PENDING_SHARE_TTL_MS) {
                pendingShares.remove(i);
                changed = true;
            }
        }
        while (pendingShares.size() > MAX_PENDING_SHARES) {
            pendingShares.remove(0);
            changed = true;
        }
        if (changed) savePendingSharesLocked();
    }

    private void savePendingSharesLocked() {
        try {
            JSONArray arr = new JSONArray();
            for (ShareItem it : pendingShares) {
                JSONObject o = new JSONObject();
                o.put("shareId", it.shareId);
                o.put("text", it.text);
                o.put("createdAt", it.createdAt);
                arr.put(o);
            }
            SharedPreferences sp = getSharedPreferences(PREF_PENDING_SHARES, MODE_PRIVATE);
            sp.edit().putString(KEY_PENDING_SHARES, arr.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private boolean removeShareLocked(String shareId) {
        if (shareId == null) return false;
        for (int i = 0; i < pendingShares.size(); i++) {
            if (shareId.equals(pendingShares.get(i).shareId)) {
                pendingShares.remove(i);
                addClosedShareIdLocked(shareId);
                savePendingSharesLocked();
                return true;
            }
        }
        return false;
    }

    /** 消费/丢弃后清除分享 Intent 上的文本与 ID：同一进程内重建不再当新分享处理（跨进程靠 closedShareIds） */
    private void consumeShareIntentExtras(Intent intent) {
        if (intent == null) return;
        try {
            intent.removeExtra(Intent.EXTRA_TEXT);
            intent.removeExtra(Intent.EXTRA_SUBJECT);
            intent.removeExtra(EXTRA_SHARE_ID);
        } catch (Throwable ignored) {
        }
    }

    /** 清理本轮分享临时态：非分享/无正文路径必须调用，避免旧 shareId 残留污染后续新分享 */
    private void clearShareIntentState() {
        synchronized (shareLock) {
            activeShareId = null;
            restoredShareId = null;
        }
    }

    private void handleShareIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) {
            clearShareIntentState();
            return;
        }
        String text = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (text == null || text.trim().isEmpty()) {
            text = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        }
        if (text == null || text.trim().isEmpty()) {
            clearShareIntentState();
            return;
        }
        final String clean = text.trim();

        String incomingId = "";
        try {
            String rawId = intent.getStringExtra(EXTRA_SHARE_ID);
            if (isValidShareId(rawId)) incomingId = rawId.trim();
        } catch (Throwable ignored) {
        }

        boolean closed = false;
        String shareId = null;
        synchronized (shareLock) {
            pruneExpiredSharesLocked();
            boolean exists = !incomingId.isEmpty() && containsShareLocked(incomingId);
            // 只信任仍存在于待交付队列、或本 Activity 重建前写入 savedInstanceState 的 ID；
            // 外部 ACTION_SEND 不能伪造 shareId 冒充已交付项。
            if (!incomingId.isEmpty() && !exists && !incomingId.equals(restoredShareId)) {
                incomingId = "";
            }
            if (incomingId.isEmpty() && restoredShareId != null && isValidShareId(restoredShareId)) {
                // 进程被杀后从最近任务重建：getIntent() 是系统保存的原始 Intent（不含运行期 putExtra），
                // 用重建前保存的 shareId 回退，避免同一段文本以新 UUID 重复交付。
                String restored = restoredShareId.trim();
                boolean pending = containsShareLocked(restored);
                if (pending && isSameShareTextLocked(restored, clean)) {
                    incomingId = restored;
                    exists = true;
                } else if (!pending && isClosedShareLocked(restored)) {
                    // 已 ACK 的分享被系统回放：不得再次交付
                    closed = true;
                } else if (!pending) {
                    incomingId = restored;
                }
                // pending 但正文不一致：不复用旧 shareId（旧项留在队列），本次按新分享入队，避免丢正文
            }
            if (!closed && !exists) {
                String candidate = incomingId.isEmpty()
                        ? "share_" + UUID.randomUUID().toString()
                        : incomingId;
                if (isClosedShareLocked(candidate)) {
                    closed = true;
                } else {
                    try {
                        intent.putExtra(EXTRA_SHARE_ID, candidate);
                    } catch (Throwable ignored) {
                    }
                    pendingShares.add(new ShareItem(candidate, clean, System.currentTimeMillis()));
                    while (pendingShares.size() > MAX_PENDING_SHARES) pendingShares.remove(0);
                    savePendingSharesLocked();
                    shareId = candidate;
                }
            } else if (!closed) {
                shareId = incomingId;
            }
            // 记下本轮 shareId 供 savedInstanceState 保存；已 ACK 回放则不再记录
            activeShareId = closed ? null : shareId;
            restoredShareId = null;
        }
        // 无论入队、复用还是判定已 ACK，都清除 Intent 上的文本与 shareId，防止同一 Intent 再次被消费
        consumeShareIntentExtras(intent);
        if (!closed) deliverShare();
    }

    private void handleOpenSessionIntent(Intent intent) {
        if (intent == null) return;
        // 仅接受本应用通知投出的显式 action + data + 一次性凭据；外部应用伪造的 hermes_session 一律忽略
        if (!ACTION_OPEN_LEGACY_SESSION.equals(intent.getAction())) return;
        Uri data = intent.getData();
        if (data == null || !"agenthub".equals(data.getScheme())
                || !"legacy-session".equals(data.getHost())) return;
        String sid;
        String token;
        try {
            sid = intent.getStringExtra(EXTRA_LEGACY_SESSION);
            token = intent.getStringExtra(EXTRA_NOTIF_TOKEN);
        } catch (Throwable ignored) {
            return;
        }
        if (sid == null || sid.trim().isEmpty()) return;
        sid = sid.trim();
        String pathSid = data.getLastPathSegment();
        if (pathSid == null || !sid.equals(pathSid)) return;
        String tokenHash = (token == null || token.isEmpty()) ? null : sha256Hex(token);
        if (tokenHash == null) return;
        boolean issued;
        synchronized (this) {
            issued = removeIssuedTokenLocked(tokenHash) != null;
            if (issued) saveIssuedTokensLocked();
        }
        if (!issued) return;
        try {
            intent.removeExtra(EXTRA_LEGACY_SESSION);
            intent.removeExtra(EXTRA_NOTIF_TOKEN);
            intent.setData(null);
        } catch (Throwable ignored) {
        }
        pendingSession = sid;
        deliverOpenSession();
    }

    /** 通知深链（V1 旧协议）：应用已在运行时 onNewIntent 直接通知页面消费 pendingSession（冷启动仍由页面 boot 时自查）。 */
    private void deliverOpenSession() {
        if (pendingSession == null) return;
        // 只投递给受信页面（连接器页或已确认 origin），不可信页不消费、保留待打开目标
        if (!isTrustedPage()) return;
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

    /**
     * 把待处理分享投递给当前页面。只有受信页面才注入：
     * - 新页面：优先调用 window.__hermesShareV2({shareId,text})；交付后保留待交付项，等页面
     *   明确保存/取消后调用 HermesNative.ackPendingShare(shareId) 才清除（重建/热投递复用同一 shareId）。
     * - 旧页面：回退 window.__hermesShare(text)，成功即消费队首，保持旧文本行为兼容。
     */
    private void deliverShare() {
        if (!isTrustedPage()) return;
        final String shareId;
        final String text;
        synchronized (shareLock) {
            pruneExpiredSharesLocked();
            if (pendingShares.isEmpty()) return;
            ShareItem it = pendingShares.get(0);
            shareId = it.shareId;
            text = it.text;
        }
        Bridge b = getBridge();
        WebView wv = b != null ? b.getWebView() : null;
        if (wv == null) return;
        final String js = "(function(){try{"
                + "if(typeof window.__hermesShareV2==='function'){"
                + "window.__hermesShareV2({shareId:" + JSONObject.quote(shareId)
                + ",text:" + JSONObject.quote(text) + "});"
                + "return '__hermes_share_v2_ok__';}"
                + "if(typeof window.__hermesShare==='function'){"
                + "window.__hermesShare(" + JSONObject.quote(text) + ");"
                + "return '__hermes_share_ok__';}"
                + "}catch(e){}return '';})()";
        wv.post(() -> {
            try {
                wv.evaluateJavascript(js, value -> {
                    try {
                        if (value == null) return;
                        if (value.contains("__hermes_share_v2_ok__")) {
                            // V2 已交付但不消费：保留至页面明确保存/取消（ackPendingShare）
                            return;
                        }
                        if (value.contains("__hermes_share_ok__")) {
                            // 旧文本桥：沿用旧语义，交付成功后消费队首
                            boolean removed;
                            synchronized (shareLock) {
                                removed = removeShareLocked(shareId);
                            }
                            if (removed) deliverShare();
                        }
                    } catch (Throwable ignored) {
                    }
                });
            } catch (Exception ignored) {
            }
        });
    }

    /** 页面加载完成：仅当当前页受信时才投递待处理分享与通知深链 */
    private void deliverPendingToTrustedPage() {
        if (!isTrustedPage()) return;
        deliverShare();
        deliverOpenSession();
        deliverNotificationTarget();
    }

    // ---------- 通知 ----------

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                try {
                    NotificationChannel ch = new NotificationChannel(
                            CHANNEL_ID_V2, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH);
                    ch.setDescription("后台收到回复或审批请求时提醒");
                    // 锁屏默认隐藏敏感内容。渠道的锁屏可见性只在首次创建时生效（系统忽略后续修改），
                    // 所以新通知统一走 CHANNEL_ID_V2：新装与存量安装都能拿到 PRIVATE。
                    ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
                    nm.createNotificationChannel(ch);
                    // 旧渠道 hermes_messages（3.10 及之前创建，无锁屏级别）：迁移时清理，避免重复渠道与不可用的旧通知。
                    // 旧渠道不存在时 getNotificationChannel 返回 null，不做任何删除。
                    if (nm.getNotificationChannel(CHANNEL_ID) != null) {
                        nm.deleteNotificationChannel(CHANNEL_ID);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void recordNotificationRequestStarted() {
        try {
            SharedPreferences sp = getSharedPreferences(PREF_NOTIFY_STATE, MODE_PRIVATE);
            int count = sp.getInt(KEY_NOTIFY_REQUEST_COUNT, 0) + 1;
            sp.edit()
                    .putInt(KEY_NOTIFY_REQUEST_COUNT, count)
                    .putLong(KEY_NOTIFY_LAST_REQUEST_AT, System.currentTimeMillis())
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 冷启动自动弹窗：只在从未自动弹过时弹一次，计入 autoPromptCount，不计入「页面请求次数」requestCount
     * （否则每次启动都会把 requestCount 顶成「页面已请求过」，与 Web 侧语义脱节）。
     */
    private void askNotificationPermissionOnCreate() {
        if (Build.VERSION.SDK_INT < 33) return;
        try {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED) return;
            SharedPreferences sp = getSharedPreferences(PREF_NOTIFY_STATE, MODE_PRIVATE);
            if (sp.getBoolean(KEY_NOTIFY_AUTO_PROMPTED, false)) return;
            sp.edit()
                    .putBoolean(KEY_NOTIFY_AUTO_PROMPTED, true)
                    .putInt(KEY_NOTIFY_AUTO_PROMPT_COUNT, sp.getInt(KEY_NOTIFY_AUTO_PROMPT_COUNT, 0) + 1)
                    .putLong(KEY_NOTIFY_LAST_REQUEST_AT, System.currentTimeMillis())
                    .apply();
        } catch (Throwable ignored) {
            return;
        }
        try {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        } catch (Throwable ignored) {
        }
    }

    /** 页面显式请求授权（requestNotifyPermission）：才计入 requestCount，供 getNotificationStateV2 的 canRequest 判断。 */
    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            recordNotificationRequestStarted();
            try {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 运行时权限 + 系统通知总开关都打开才算能发通知（用户关掉应用通知后不再误报成功）。 */
    private boolean canPostNotifications() {
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        try {
            if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return false;
        } catch (Throwable ignored) {
        }
        return true;
    }

    /** 渠道被用户关闭（importance == NONE）时视为不可投递；仅用于 V2 桥与状态查询，避免改变旧接口语义。 */
    private boolean isNotificationChannelBlocked() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID_V2);
            return ch != null && ch.getImportance() == NotificationManager.IMPORTANCE_NONE;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int stableInt(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            int v = ((d[0] & 0xff) << 24) | ((d[1] & 0xff) << 16)
                    | ((d[2] & 0xff) << 8) | (d[3] & 0xff);
            v = v & 0x7fffffff;
            return v == 0 ? 1 : v;
        } catch (Throwable e) {
            int h = (input == null ? "" : input).hashCode() & 0x7fffffff;
            return h == 0 ? 1 : h;
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16));
                sb.append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (Throwable e) {
            return null;
        }
    }

    /** 每次投出通知生成的随机凭据（256 bit）：只有本应用知道，外部应用无法伪造通知点击/深链 Intent。 */
    private static String newNotificationToken() {
        return (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "");
    }

    /** 通知身份键：origin + serverId + eventId（防不同来源同 eventId 互相覆盖/改写 PendingIntent）。 */
    private static String notificationKey(String origin, String serverId, String eventId) {
        return (origin == null ? "" : origin) + "\u0000"
                + (serverId == null ? "" : serverId) + "\u0000"
                + (eventId == null ? "" : eventId);
    }

    private static String v2NotificationTag(String origin, String serverId, String eventId) {
        return "v2|" + notificationKey(origin, serverId, eventId);
    }

    private static int v2NotificationId(String origin, String serverId, String eventId) {
        return stableInt("notif:v2:" + notificationKey(origin, serverId, eventId));
    }

    private static int v2PendingIntentRequestCode(String origin, String serverId, String eventId) {
        return stableInt("pi:v2:" + notificationKey(origin, serverId, eventId));
    }

    /** 通知 PendingIntent 的显式 data（scheme/host/path + origin/server 标识，供入站校验与身份隔离）。 */
    private static Uri notificationDataUri(String host, String idPart, String origin, String serverId) {
        Uri.Builder b = new Uri.Builder();
        b.scheme("agenthub");
        b.authority(host);
        b.appendPath(idPart);
        if (origin != null && !origin.isEmpty()) b.appendQueryParameter("o", origin);
        if (serverId != null && !serverId.isEmpty()) b.appendQueryParameter("s", serverId);
        return b.build();
    }

    private static String jsonString(JSONObject in, String key) {
        if (in == null || key == null) return null;
        Object o = in.opt(key);
        if (o == null || o == JSONObject.NULL || JSONObject.NULL.equals(o)) return null;
        if (!(o instanceof String)) return null;
        return (String) o;
    }

    private static String cleanTargetField(String raw, int maxLen, boolean required) {
        if (raw == null) return required ? null : "";
        String s = raw.trim();
        if (s.length() > maxLen) return null;
        if (required && s.isEmpty()) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) return null;
        }
        return s;
    }

    private static Long parseCreatedAt(JSONObject in) {
        Object o = in.opt("createdAt");
        if (o == null || o == JSONObject.NULL || JSONObject.NULL.equals(o)) return null;
        try {
            long v;
            if (o instanceof Number) v = ((Number) o).longValue();
            else if (o instanceof String) v = Long.parseLong(((String) o).trim());
            else return null;
            return v > 0 ? v : null;
        } catch (Throwable e) {
            return null;
        }
    }

    /** 规范化并校验通知目标 V2 结构；缺字段/超长/控制字符/非 http(s) origin 一律拒绝。 */
    private JSONObject normalizeNotificationTarget(JSONObject in) {
        if (in == null) return null;
        try {
            Object vObj = in.opt("v");
            int v = -1;
            if (vObj instanceof Number) v = ((Number) vObj).intValue();
            else if (vObj instanceof String) v = Integer.parseInt(((String) vObj).trim());
            if (v != 2) return null;

            String eventId = cleanTargetField(jsonString(in, "eventId"), 160, true);
            String serverId = cleanTargetField(jsonString(in, "serverId"), 160, true);
            String originRaw = cleanTargetField(jsonString(in, "origin"), 512, true);
            String profile = cleanTargetField(jsonString(in, "profile"), 160, true);
            String sid = cleanTargetField(jsonString(in, "sid"), 512, true);
            String kind = cleanTargetField(jsonString(in, "kind"), 64, true);
            if (eventId == null || serverId == null || originRaw == null
                    || profile == null || sid == null || kind == null) return null;
            String origin = originOf(originRaw);
            if (origin == null) return null;
            Long createdAt = parseCreatedAt(in);
            if (createdAt == null) return null;

            JSONObject out = new JSONObject();
            out.put("v", 2);
            out.put("eventId", eventId);
            out.put("serverId", serverId);
            out.put("origin", origin);
            out.put("profile", profile);
            out.put("sid", sid);
            out.put("kind", kind);
            String requestId = jsonString(in, "requestId");
            if (requestId != null) {
                requestId = cleanTargetField(requestId, 512, false);
                if (requestId == null) return null;
                if (!requestId.isEmpty()) out.put("requestId", requestId);
            }
            out.put("createdAt", createdAt.longValue());
            return out;
        } catch (Throwable e) {
            return null;
        }
    }

    private boolean isTrustedNotificationOrigin(String origin) {
        if (origin == null || origin.isEmpty()) return false;
        return isConnectorOrigin(origin) || isOriginWhitelisted(origin);
    }

    // ---------- 待处理通知目标（多槽 + 入站凭据） ----------

    private synchronized void savePendingTargetsLocked() {
        try {
            JSONArray arr = new JSONArray();
            for (PendingTargetItem it : pendingTargets) {
                JSONObject o = new JSONObject();
                o.put("target", it.json);
                o.put("at", it.at);
                if (it.tokenHash != null) o.put("tokenHash", it.tokenHash);
                arr.put(o);
            }
            SharedPreferences sp = getSharedPreferences(PREF_PENDING_TARGET, MODE_PRIVATE);
            sp.edit()
                    .putString(KEY_PENDING_TARGET_ITEMS, arr.toString())
                    .remove(KEY_PENDING_TARGET_JSON)
                    .remove(KEY_PENDING_TARGET_AT)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private synchronized void saveIssuedTokensLocked() {
        try {
            JSONArray arr = new JSONArray();
            for (IssuedNotification n : issuedNotifications) {
                JSONObject o = new JSONObject();
                o.put("h", n.tokenHash);
                o.put("o", n.origin);
                o.put("s", n.serverId);
                o.put("e", n.eventId);
                arr.put(o);
            }
            SharedPreferences sp = getSharedPreferences(PREF_PENDING_TARGET, MODE_PRIVATE);
            sp.edit().putString(KEY_ISSUED_TOKENS, arr.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 记录刚投出通知凭据（入站校验用）；同 origin+serverId+eventId 的旧记录被新凭据替换。 */
    private synchronized void recordIssuedTokenLocked(String tokenHash, String origin, String serverId,
                                                      String eventId) {
        if (tokenHash == null || tokenHash.isEmpty()) return;
        String o = origin == null ? "" : origin;
        String s = serverId == null ? "" : serverId;
        String e = eventId == null ? "" : eventId;
        for (int i = issuedNotifications.size() - 1; i >= 0; i--) {
            IssuedNotification n = issuedNotifications.get(i);
            if (n.origin.equals(o) && n.serverId.equals(s) && n.eventId.equals(e)) {
                issuedNotifications.remove(i);
            }
        }
        issuedNotifications.add(new IssuedNotification(tokenHash, o, s, e));
        while (issuedNotifications.size() > MAX_ISSUED_TOKENS) issuedNotifications.remove(0);
        saveIssuedTokensLocked();
    }

    private synchronized boolean hasIssuedTokenLocked(String tokenHash) {
        if (tokenHash == null || tokenHash.isEmpty()) return false;
        for (IssuedNotification n : issuedNotifications) {
            if (n.tokenHash.equals(tokenHash)) return true;
        }
        return false;
    }

    private synchronized IssuedNotification removeIssuedTokenLocked(String tokenHash) {
        if (tokenHash == null || tokenHash.isEmpty()) return null;
        for (int i = 0; i < issuedNotifications.size(); i++) {
            if (issuedNotifications.get(i).tokenHash.equals(tokenHash)) {
                return issuedNotifications.remove(i);
            }
        }
        return null;
    }

    /** 撤销来源时移除该 origin 的全部已投出通知记录（调用方负责撤通知）。 */
    private synchronized ArrayList<IssuedNotification> removeIssuedByOriginLocked(String removedOrigin) {
        ArrayList<IssuedNotification> out = new ArrayList<>();
        for (int i = issuedNotifications.size() - 1; i >= 0; i--) {
            IssuedNotification n = issuedNotifications.get(i);
            if (n.origin.isEmpty()) continue;
            boolean drop = (removedOrigin != null && removedOrigin.equals(n.origin))
                    || !isTrustedNotificationOrigin(n.origin);
            if (drop) out.add(issuedNotifications.remove(i));
        }
        if (!out.isEmpty()) saveIssuedTokensLocked();
        return out;
    }

    private void loadPendingTargets() {
        synchronized (this) {
            pendingTargets.clear();
            issuedNotifications.clear();
            try {
                SharedPreferences sp = getSharedPreferences(PREF_PENDING_TARGET, MODE_PRIVATE);
                String issuedRaw = sp.getString(KEY_ISSUED_TOKENS, "");
                if (issuedRaw != null && !issuedRaw.isEmpty()) {
                    JSONArray arr = new JSONArray(issuedRaw);
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String h = o.optString("h", "");
                        if (h == null || h.isEmpty()) continue;
                        issuedNotifications.add(new IssuedNotification(h, o.optString("o", ""),
                                o.optString("s", ""), o.optString("e", "")));
                    }
                }
                String itemsRaw = sp.getString(KEY_PENDING_TARGET_ITEMS, "");
                if (itemsRaw != null && !itemsRaw.isEmpty()) {
                    JSONArray arr = new JSONArray(itemsRaw);
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        addPendingTargetLocked(o.optString("target", ""), o.optLong("at", 0L),
                                o.optString("tokenHash", null), false);
                    }
                } else {
                    // 兼容 3.11 开发版单槽存储（json + received_at），迁移后清除旧键
                    String json = sp.getString(KEY_PENDING_TARGET_JSON, "");
                    long at = sp.getLong(KEY_PENDING_TARGET_AT, 0L);
                    if (json != null && !json.isEmpty() && at > 0) {
                        addPendingTargetLocked(json, at, null, false);
                    }
                }
            } catch (Throwable ignored) {
            }
            prunePendingTargetsLocked();
            savePendingTargetsLocked();
        }
    }

    /** 加入一条已校验目标（同 origin+serverId+eventId 覆盖旧条目；超上限丢最旧并撤其通知）。 */
    private synchronized PendingTargetItem addPendingTargetLocked(String raw, long at,
                                                                  String tokenHash, boolean persist) {
        if (raw == null || raw.isEmpty() || at <= 0) return null;
        if (System.currentTimeMillis() - at > PENDING_TARGET_TTL_MS) return null;
        try {
            JSONObject t = normalizeNotificationTarget(new JSONObject(raw));
            if (t == null) return null;
            String origin = t.optString("origin", "");
            if (!isTrustedNotificationOrigin(origin)) return null;
            String eventId = t.optString("eventId", "");
            String serverId = t.optString("serverId", "");
            for (int i = pendingTargets.size() - 1; i >= 0; i--) {
                PendingTargetItem old = pendingTargets.get(i);
                if (old.eventId.equals(eventId) && old.origin.equals(origin)
                        && old.serverId.equals(serverId)) {
                    pendingTargets.remove(i);
                }
            }
            PendingTargetItem item =
                    new PendingTargetItem(t.toString(), eventId, origin, serverId, at, tokenHash);
            pendingTargets.add(item);
            while (pendingTargets.size() > MAX_PENDING_TARGETS) {
                PendingTargetItem dropped = pendingTargets.remove(0);
                removeIssuedTokenLocked(dropped.tokenHash);
                cancelNotificationV2(dropped.origin, dropped.serverId, dropped.eventId);
            }
            if (persist) savePendingTargetsLocked();
            return item;
        } catch (Throwable e) {
            return null;
        }
    }

    /** 过期 / 来源已撤销 / 超上限的目标清理：同时撤掉对应通知，避免托盘留下点不开的通知。 */
    private synchronized void prunePendingTargetsLocked() {
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (int i = pendingTargets.size() - 1; i >= 0; i--) {
            PendingTargetItem it = pendingTargets.get(i);
            if (it.at <= 0 || now - it.at > PENDING_TARGET_TTL_MS
                    || !isTrustedNotificationOrigin(it.origin)) {
                pendingTargets.remove(i);
                removeIssuedTokenLocked(it.tokenHash);
                cancelNotificationV2(it.origin, it.serverId, it.eventId);
                changed = true;
            }
        }
        while (pendingTargets.size() > MAX_PENDING_TARGETS) {
            PendingTargetItem dropped = pendingTargets.remove(0);
            removeIssuedTokenLocked(dropped.tokenHash);
            cancelNotificationV2(dropped.origin, dropped.serverId, dropped.eventId);
            changed = true;
        }
        if (changed) {
            savePendingTargetsLocked();
            saveIssuedTokensLocked();
        }
    }

    /** 指定 origin 的最新一条未过期目标（多目标互不覆盖，按 origin 取）。 */
    private synchronized PendingTargetItem newestPendingTargetForOriginLocked(String origin) {
        prunePendingTargetsLocked();
        if (origin == null || origin.isEmpty()) return null;
        for (int i = pendingTargets.size() - 1; i >= 0; i--) {
            PendingTargetItem it = pendingTargets.get(i);
            if (origin.equals(it.origin)) return it;
        }
        return null;
    }

    /** 撤掉某条 V2 通知（tag/id 与投递时同一派生规则：origin+serverId+eventId）。 */
    private void cancelNotificationV2(String origin, String serverId, String eventId) {
        try {
            NotificationManagerCompat.from(this)
                    .cancel(v2NotificationTag(origin, serverId, eventId),
                            v2NotificationId(origin, serverId, eventId));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 处理通知点击 Intent（冷启动 onCreate / 热入口 onNewIntent）。返回是否带有效 V2 目标。
     * D1：只接受本应用投出的通知点击 —— action、data（scheme/host/eventId/origin/serverId）与
     * 一次性凭据（EXTRA_NOTIF_TOKEN，必须命中已投出记录）全部匹配；外部应用伪造的
     * hermes_target_v2 extra 一律忽略，不再强制跳白名单 origin。
     */
    private boolean handleNotificationTargetIntent(Intent intent) {
        if (intent == null) return false;
        if (!ACTION_OPEN_NOTIFICATION_TARGET.equals(intent.getAction())) return false;
        Uri data = intent.getData();
        if (data == null || !"agenthub".equals(data.getScheme())
                || !"notification".equals(data.getHost())) return false;
        String raw;
        String token;
        try {
            raw = intent.getStringExtra(EXTRA_TARGET_V2);
            token = intent.getStringExtra(EXTRA_NOTIF_TOKEN);
        } catch (Throwable ignored) {
            return false;
        }
        if (raw == null || raw.trim().isEmpty()) return false;
        if (token == null || token.isEmpty()) return false;
        String tokenHash = sha256Hex(token);
        if (tokenHash == null) return false;
        try {
            JSONObject target = normalizeNotificationTarget(new JSONObject(raw));
            if (target == null) return false;
            String origin = target.optString("origin", "");
            String eventId = target.optString("eventId", "");
            String serverId = target.optString("serverId", "");
            if (!isTrustedNotificationOrigin(origin)) return false;
            String pathEvent = data.getLastPathSegment();
            if (pathEvent == null || !eventId.equals(pathEvent)) return false;
            String dataOrigin = data.getQueryParameter("o");
            String dataServer = data.getQueryParameter("s");
            if (dataOrigin == null || !origin.equals(dataOrigin)) return false;
            if (dataServer == null || !serverId.equals(dataServer)) return false;
            PendingTargetItem item;
            synchronized (this) {
                if (!hasIssuedTokenLocked(tokenHash)) return false;
                item = addPendingTargetLocked(target.toString(), System.currentTimeMillis(),
                        tokenHash, true);
            }
            if (item == null) return false;
            // 消费掉 Intent 上的 extra/data：同一进程内重建/重复处理不再当新点击
            try {
                intent.removeExtra(EXTRA_TARGET_V2);
                intent.removeExtra(EXTRA_NOTIF_TOKEN);
                intent.setData(null);
            } catch (Throwable ignored) {
            }
            navigateToTargetOriginIfNeeded(origin);
            deliverNotificationTarget();
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 仅允许跳到仍可信的规范化 origin 根路径，不加载网页指定的任意 URL。 */
    private void navigateToTargetOriginIfNeeded(String targetOrigin) {
        if (targetOrigin == null || targetOrigin.isEmpty()) return;
        if (!isTrustedNotificationOrigin(targetOrigin)) return;
        String current = originOf(livePageUrl());
        if (targetOrigin.equals(current)) return;
        Bridge b = getBridge();
        final WebView wv = b != null ? b.getWebView() : null;
        if (wv == null) return;
        final String url = targetOrigin + "/";
        runOnUiThread(() -> {
            try {
                wv.loadUrl(url);
            } catch (Throwable ignored) {
            }
        });
    }

    /** 仅向「当前主框架受信页且 origin 与目标一致」的页面投递通知目标回调；多目标按当前页 origin 取最新一条。 */
    private void deliverNotificationTarget() {
        if (!isTrustedPage()) return;
        String pageOrigin = originOf(livePageUrl());
        if (pageOrigin == null) return;
        PendingTargetItem item;
        synchronized (this) {
            item = newestPendingTargetForOriginLocked(pageOrigin);
        }
        if (item == null) return;
        Bridge b = getBridge();
        WebView wv = b != null ? b.getWebView() : null;
        if (wv == null) return;
        final String js = "window.__hermesCheckPendingTarget && window.__hermesCheckPendingTarget()";
        wv.post(() -> {
            try {
                wv.evaluateJavascript(js, null);
            } catch (Exception ignored) {
            }
        });
    }

    private Notification buildPublicGenericNotification(PendingIntent pi) {
        NotificationCompat.Builder pub = new NotificationCompat.Builder(MainActivity.this, CHANNEL_ID_V2)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(DEFAULT_NOTIFICATION_TITLE)
                .setContentText(LOCK_SCREEN_GENERIC_BODY)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                // Public version 只含通用提示，不含标题/正文/命令/摘录
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);
        return pub.build();
    }

    private NotificationCompat.Builder newPrivateNotificationBuilder(String title, String body, PendingIntent pi) {
        String t = (title == null || title.trim().isEmpty()) ? DEFAULT_NOTIFICATION_TITLE : title;
        String b = body == null ? "" : body;
        return new NotificationCompat.Builder(MainActivity.this, CHANNEL_ID_V2)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(t)
                .setContentText(b)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(b))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE);
    }

    /**
     * V2 通知：tag/id/requestCode/data 全部由 origin + serverId + eventId 派生（不同来源同 eventId 不再互相覆盖，
     * FLAG_UPDATE_CURRENT 也无法被跨来源改写）；额外的 hermes_notification_token 是一次性随机凭据，
     * 只有本应用投出的通知点击才能通过入站校验。
     */
    private boolean postNotificationV2(JSONObject target, String title, String body) {
        try {
            String eventId = target.getString("eventId");
            String origin = target.optString("origin", "");
            String serverId = target.optString("serverId", "");
            String token = newNotificationToken();
            String tokenHash = sha256Hex(token);
            if (tokenHash == null) return false;
            Intent it = new Intent(MainActivity.this, MainActivity.class);
            it.setAction(ACTION_OPEN_NOTIFICATION_TARGET);
            it.setPackage(getPackageName());
            it.setData(notificationDataUri("notification", eventId, origin, serverId));
            it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            it.putExtra(EXTRA_TARGET_V2, target.toString());
            it.putExtra(EXTRA_NOTIF_TOKEN, token);
            int reqCode = v2PendingIntentRequestCode(origin, serverId, eventId);
            PendingIntent pi = PendingIntent.getActivity(MainActivity.this, reqCode, it,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            NotificationCompat.Builder nb = newPrivateNotificationBuilder(title, body, pi);
            nb.setPublicVersion(buildPublicGenericNotification(pi));
            synchronized (this) {
                recordIssuedTokenLocked(tokenHash, origin, serverId, eventId);
            }
            NotificationManagerCompat.from(MainActivity.this)
                    .notify(v2NotificationTag(origin, serverId, eventId),
                            v2NotificationId(origin, serverId, eventId), nb.build());
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private boolean postLegacyNotification(String title, String body, String sessionId, boolean deep) {
        try {
            String sid = sessionId == null ? "" : sessionId.trim();
            boolean withSession = deep && !sid.isEmpty();
            Intent it = new Intent(MainActivity.this, MainActivity.class);
            it.setPackage(getPackageName());
            it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int reqCode;
            String tokenHash = null;
            if (withSession) {
                // V1 深链同样要求显式 action + data + 一次性凭据，外部伪造的 hermes_session 不再被接受
                String token = newNotificationToken();
                tokenHash = sha256Hex(token);
                if (tokenHash == null) return false;
                it.setAction(ACTION_OPEN_LEGACY_SESSION);
                it.setData(notificationDataUri("legacy-session", sid, null, null));
                it.putExtra(EXTRA_LEGACY_SESSION, sid);
                it.putExtra(EXTRA_NOTIF_TOKEN, token);
                reqCode = stableInt("pi:v1:" + sid);
            } else {
                reqCode = stableInt("pi:legacy-generic");
            }
            PendingIntent pi = PendingIntent.getActivity(MainActivity.this, reqCode, it,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            NotificationCompat.Builder nb = newPrivateNotificationBuilder(title, body, pi);
            nb.setPublicVersion(buildPublicGenericNotification(pi));
            if (tokenHash != null) {
                synchronized (this) {
                    recordIssuedTokenLocked(tokenHash, "", "", sid);
                }
            }
            NotificationManagerCompat nm = NotificationManagerCompat.from(MainActivity.this);
            if (withSession) {
                nm.notify(stableInt("notif:v1:" + sid), nb.build());
            } else {
                nm.notify((int) (System.currentTimeMillis() % 100000), nb.build());
            }
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private static String importanceName(int importance) {
        if (importance == NotificationManager.IMPORTANCE_NONE) return "none";
        if (importance == NotificationManager.IMPORTANCE_MIN) return "min";
        if (importance == NotificationManager.IMPORTANCE_LOW) return "low";
        if (importance == NotificationManager.IMPORTANCE_DEFAULT) return "default";
        if (importance == NotificationManager.IMPORTANCE_HIGH) return "high";
        if (importance == NotificationManager.IMPORTANCE_MAX) return "max";
        return "unknown";
    }

    /** getNotificationStateV2 的 JSON 结果：运行时授权、系统开关、渠道、请求历史与可请求/需设置状态。 */
    private String buildNotificationStateJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("v", 2);
            int api = Build.VERSION.SDK_INT;
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            boolean supported = nm != null;
            boolean runtimeGranted = true;
            String runtime = "not_required";
            if (api >= 33) {
                runtimeGranted = ContextCompat.checkSelfPermission(MainActivity.this,
                        Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
                runtime = runtimeGranted ? "granted" : "denied";
            }
            boolean appEnabled = false;
            try {
                appEnabled = NotificationManagerCompat.from(MainActivity.this).areNotificationsEnabled();
            } catch (Throwable ignored) {
            }
            boolean channelExists = false;
            int importance = -1;
            String importanceStr = "unknown";
            boolean channelEnabled = false;
            String channelName = CHANNEL_NAME;
            boolean legacyChannelExists = false;
            if (api >= 26 && nm != null) {
                try {
                    NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID_V2);
                    if (ch != null) {
                        channelExists = true;
                        importance = ch.getImportance();
                        channelEnabled = importance != NotificationManager.IMPORTANCE_NONE;
                        importanceStr = importanceName(importance);
                        if (ch.getName() != null && !ch.getName().toString().isEmpty()) {
                            channelName = ch.getName().toString();
                        }
                    }
                    legacyChannelExists = nm.getNotificationChannel(CHANNEL_ID) != null;
                } catch (Throwable ignored) {
                }
            }
            SharedPreferences sp = getSharedPreferences(PREF_NOTIFY_STATE, MODE_PRIVATE);
            int requestCount = sp.getInt(KEY_NOTIFY_REQUEST_COUNT, 0);
            int autoPromptCount = sp.getInt(KEY_NOTIFY_AUTO_PROMPT_COUNT, 0);
            long lastRequestedAt = sp.getLong(KEY_NOTIFY_LAST_REQUEST_AT, 0L);
            String lastResult = sp.getString(KEY_NOTIFY_LAST_RESULT, "");
            boolean shouldShowRationale = false;
            if (api >= 33) {
                try {
                    shouldShowRationale = ActivityCompat.shouldShowRequestPermissionRationale(
                            MainActivity.this, Manifest.permission.POST_NOTIFICATIONS);
                } catch (Throwable ignored) {
                }
            }
            // 只要系统还可能弹窗（从未请求过，或用户未「不再询问」）才允许再请求；
            // 冷启动自动弹窗（autoPromptCount）也会消耗掉「从未请求」的机会。
            boolean canRequest = api >= 33 && !runtimeGranted
                    && (requestCount + autoPromptCount == 0 || shouldShowRationale);
            boolean needsSettings = false;
            String status;
            if (!supported) {
                status = "unsupported";
            } else if (api >= 33 && !runtimeGranted) {
                if (canRequest) status = "can_request";
                else {
                    status = "denied";
                    needsSettings = true;
                }
            } else if (!appEnabled) {
                status = "needs_settings";
                needsSettings = true;
            } else if (api >= 26 && channelExists && !channelEnabled) {
                status = "channel_disabled";
                needsSettings = true;
            } else if (api >= 26 && !channelExists) {
                status = "unknown";
            } else if (appEnabled && runtimeGranted) {
                status = "allowed";
            } else {
                status = "unknown";
            }
            o.put("supported", supported);
            o.put("apiLevel", api);
            o.put("runtimePermission", runtime);
            o.put("permissionGranted", runtimeGranted);
            o.put("appNotificationsEnabled", appEnabled);
            o.put("channelId", CHANNEL_ID_V2);
            o.put("channelName", channelName);
            o.put("channelExists", channelExists);
            o.put("channelImportance", importance);
            o.put("channelImportanceName", importanceStr);
            o.put("channelEnabled", channelEnabled);
            o.put("legacyChannelId", CHANNEL_ID);
            o.put("legacyChannelExists", legacyChannelExists);
            o.put("requestCount", requestCount);
            o.put("autoPromptCount", autoPromptCount);
            o.put("requestedBefore", requestCount > 0);
            o.put("lastRequestedAt", lastRequestedAt);
            o.put("lastResult", lastResult);
            o.put("shouldShowRationale", shouldShowRationale);
            o.put("canRequest", canRequest);
            o.put("needsSettings", needsSettings);
            o.put("openSettingsSupported", true);
            o.put("status", status);
            o.put("checkedAt", System.currentTimeMillis());
            return o.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    /**
     * 只打开本应用的系统通知设置页，不接收任何包名参数。
     * D7：原实现把 startActivity 丢给 runOnUiThread 后立即 return true，设备上无对应 Settings 页时也报成功。
     * 现在改为等待 UI 线程真正执行 startActivity 的结果（异常即 false），调用方才能区分成功/失败。
     */
    private boolean openAppNotificationSettings() {
        try {
            final Intent it;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                it = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                it.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            } else {
                it = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                it.setData(Uri.parse("package:" + getPackageName()));
            }
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (Looper.myLooper() == Looper.getMainLooper()) {
                try {
                    startActivity(it);
                    return true;
                } catch (Throwable e) {
                    return false;
                }
            }
            final boolean[] ok = new boolean[1];
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            runOnUiThread(() -> {
                try {
                    startActivity(it);
                    ok[0] = true;
                } catch (Throwable ignored) {
                    ok[0] = false;
                } finally {
                    latch.countDown();
                }
            });
            try {
                if (!latch.await(3, java.util.concurrent.TimeUnit.SECONDS)) return false;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
            return ok[0];
        } catch (Throwable e) {
            return false;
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

    // ---------- 原生来源白名单（完整 origin：scheme + host + port） ----------

    /** 解析完整 origin；仅接受 http/https，默认端口归一化（与浏览器 URL.origin 一致） */
    private static String originOf(String url) {
        if (url == null) return null;
        String s = url.trim();
        if (s.isEmpty()) return null;
        try {
            // authority 段含 '@'（userinfo）或 '\'（Chromium 视作路径分隔符）时直接拒绝，
            // 避免 Uri.parse 与 Chromium 对同一 URL 的 authority 解析不一致
            int sep = s.indexOf("://");
            if (sep >= 0) {
                String rest = s.substring(sep + 3);
                int end = rest.length();
                for (int i = 0; i < rest.length(); i++) {
                    char c = rest.charAt(i);
                    if (c == '/' || c == '?' || c == '#') {
                        end = i;
                        break;
                    }
                }
                String authority = rest.substring(0, end);
                if (authority.indexOf('@') >= 0 || authority.indexOf('\\') >= 0) return null;
            }
            Uri u = Uri.parse(s);
            String scheme = u.getScheme();
            if (scheme == null) return null;
            scheme = scheme.toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return null;
            String host = u.getHost();
            if (host == null || host.isEmpty()) return null;
            host = host.toLowerCase(Locale.ROOT);
            if (host.startsWith("[") && host.endsWith("]")) {
                host = host.substring(1, host.length() - 1);
            }
            int port = u.getPort();
            if (port < -1 || port > 65535) return null;
            if (scheme.equals("http") && (port == -1 || port == 80)) port = -1;
            if (scheme.equals("https") && (port == -1 || port == 443)) port = -1;
            return port == -1 ? scheme + "://" + host : scheme + "://" + host + ":" + port;
        } catch (Throwable e) {
            return null;
        }
    }

    /** 连接器页面自身 origin（bridge.getLocalUrl()），始终可信 */
    private String connectorOrigin() {
        try {
            Bridge b = getBridge();
            if (b == null) return null;
            return originOf(b.getLocalUrl());
        } catch (Throwable e) {
            return null;
        }
    }

    private boolean isConnectorOrigin(String origin) {
        if (origin == null) return false;
        String c = connectorOrigin();
        return c != null && c.equals(origin);
    }

    /**
     * 当前页面地址（现取现判）：优先读 WebView.getUrl()，拿不到再回退 onPageStarted 的缓存。
     * JS 桥线程调用 WebView.getUrl() 需要切回主线程；主线程直接读。
     */
    private String livePageUrl() {
        String live = null;
        try {
            Bridge b = getBridge();
            WebView wv = b != null ? b.getWebView() : null;
            if (wv != null) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    live = wv.getUrl();
                } else {
                    final String[] box = new String[1];
                    final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                    wv.post(() -> {
                        try {
                            box[0] = wv.getUrl();
                        } catch (Throwable ignored) {
                        }
                        latch.countDown();
                    });
                    try {
                        if (latch.await(1, java.util.concurrent.TimeUnit.SECONDS)) live = box[0];
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (live != null && !live.isEmpty()) return live;
        return currentPageUrl;
    }

    /** 仅连接器页面本身（完整 origin 匹配）可调用授权类桥方法 */
    private boolean isConnectorPage() {
        return isConnectorOrigin(originOf(livePageUrl()));
    }

    /** 受信页面：连接器页，或当前页面完整 origin 在用户确认过的原生白名单中 */
    private boolean isTrustedPage() {
        String origin = originOf(livePageUrl());
        if (origin == null) return false;
        return isConnectorOrigin(origin) || isOriginWhitelisted(origin);
    }

    private synchronized Set<String> loadTrustedOrigins() {
        Set<String> out = new HashSet<>();
        try {
            SharedPreferences sp = getSharedPreferences(PREF_TRUSTED_ORIGINS, MODE_PRIVATE);
            Set<String> raw = sp.getStringSet(KEY_TRUSTED_ORIGINS, null);
            if (raw != null) out.addAll(raw);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private synchronized void persistTrustedOrigins(Set<String> origins) {
        try {
            SharedPreferences sp = getSharedPreferences(PREF_TRUSTED_ORIGINS, MODE_PRIVATE);
            sp.edit().putStringSet(KEY_TRUSTED_ORIGINS, new HashSet<>(origins)).apply();
        } catch (Throwable ignored) {
        }
    }

    private synchronized boolean isOriginWhitelisted(String origin) {
        if (origin == null) return false;
        return loadTrustedOrigins().contains(origin);
    }

    private synchronized boolean addTrustedOrigin(String origin) {
        if (origin == null) return false;
        Set<String> set = loadTrustedOrigins();
        if (set.add(origin)) persistTrustedOrigins(set);
        return true;
    }

    private synchronized boolean removeTrustedOrigin(String origin) {
        if (origin == null) return false;
        Set<String> set = loadTrustedOrigins();
        if (set.remove(origin)) persistTrustedOrigins(set);
        return true;
    }

    private void invalidatePendingAfterRevoke(String removedOrigin) {
        final ArrayList<PendingTargetItem> droppedTargets = new ArrayList<>();
        final ArrayList<IssuedNotification> droppedIssued = new ArrayList<>();
        synchronized (this) {
            for (int i = pendingTargets.size() - 1; i >= 0; i--) {
                PendingTargetItem it = pendingTargets.get(i);
                boolean drop = (removedOrigin != null && removedOrigin.equals(it.origin))
                        || !isTrustedNotificationOrigin(it.origin);
                if (drop) {
                    pendingTargets.remove(i);
                    removeIssuedTokenLocked(it.tokenHash);
                    droppedTargets.add(it);
                }
            }
            if (!droppedTargets.isEmpty()) savePendingTargetsLocked();
            // D3：已投出但尚未点击的通知也按 origin 一并失效（撤销来源后托盘里不再留可点通知）
            droppedIssued.addAll(removeIssuedByOriginLocked(removedOrigin));
            saveIssuedTokensLocked();
        }
        for (PendingTargetItem it : droppedTargets) {
            cancelNotificationV2(it.origin, it.serverId, it.eventId);
        }
        for (IssuedNotification n : droppedIssued) {
            if (!n.origin.isEmpty()) cancelNotificationV2(n.origin, n.serverId, n.eventId);
        }
        // 待交付分享没有来源字段：最后一个服务来源被撤销时一并失效，避免改投其他来源
        if (loadTrustedOrigins().isEmpty()) {
            synchronized (shareLock) {
                if (!pendingShares.isEmpty()) {
                    for (ShareItem it : pendingShares) addClosedShareIdLocked(it.shareId);
                    pendingShares.clear();
                    savePendingSharesLocked();
                }
            }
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
     * - 主框架只允许留在 WebView 的目标：连接器页，或完整 origin 已在用户确认过的白名单中；
     * - 其它 http(s) 外链交给系统浏览器；同主机不同端口按不同 origin 区分；
     * - 非 http(s) 协议、子帧（iframe）导航一律拦截；
     * - 桥的信任判断同样基于顶层页面完整 origin，不再按「https / 私网」放行。
     */
    private static class HardenedWebViewClient extends BridgeWebViewClient {
        private final MainActivity activity;

        HardenedWebViewClient(MainActivity activity, Bridge bridge) {
            super(bridge);
            this.activity = activity;
        }

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            String u = url == null ? "" : url;
            activity.currentPageUrl = u;
            super.onPageStarted(view, u, favicon);
            try {
                // 未确认的 http(s) 页面不允许在壳里生效：立即停止加载并退回连接器页
                String scheme = Uri.parse(u).getScheme();
                scheme = scheme == null ? "" : scheme.toLowerCase(Locale.ROOT);
                if (scheme.equals("http") || scheme.equals("https")) {
                    String origin = originOf(u);
                    boolean allowed = origin != null
                            && (activity.isConnectorOrigin(origin) || activity.isOriginWhitelisted(origin));
                    if (!allowed) {
                        Bridge b = activity.getBridge();
                        String local = b != null ? b.getLocalUrl() : null;
                        if (local != null && !local.isEmpty()) {
                            try {
                                view.stopLoading();
                            } catch (Throwable ignored) {
                            }
                            activity.currentPageUrl = "";
                            view.loadUrl(local.endsWith("/") ? local : local + "/");
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            activity.deliverPendingToTrustedPage();
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            try {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if (!scheme.equals("http") && !scheme.equals("https")) {
                    return true;
                }
                if (!request.isForMainFrame()) {
                    return true;
                }
                String targetOrigin = originOf(uri.toString());
                if (targetOrigin == null) return true;
                if (activity.isConnectorOrigin(targetOrigin) || activity.isOriginWhitelisted(targetOrigin)) {
                    // 连接器或已确认 origin：直接交给 WebView 正常加载，不进 Capacitor super
                    return false;
                }
                activity.openExternal(uri);
                return true;
            } catch (Throwable e) {
                return true;
            }
        }

        private static String headerValue(Map<String, String> hdrs, String name) {
            if (hdrs == null || name == null) return null;
            String v = hdrs.get(name);
            if (v != null) return v;
            for (Map.Entry<String, String> e : hdrs.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) return e.getValue();
            }
            return null;
        }

        private static WebResourceResponse blockedResponse() {
            try {
                return new WebResourceResponse("text/plain", "utf-8", 403, "Blocked", null,
                        new ByteArrayInputStream(new byte[0]));
            } catch (Throwable e) {
                return new WebResourceResponse("text/plain", "utf-8",
                        new ByteArrayInputStream(new byte[0]));
            }
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            try {
                if (request != null && request.getUrl() != null) {
                    if (request.isForMainFrame()) {
                        Uri uri = request.getUrl();
                        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                        if (scheme.equals("http") || scheme.equals("https")) {
                            String targetOrigin = originOf(uri.toString());
                            boolean allowed = targetOrigin != null
                                    && (activity.isConnectorOrigin(targetOrigin)
                                    || activity.isOriginWhitelisted(targetOrigin));
                            if (!allowed) {
                                // 主框架只允许连接器或已确认 origin：挡住 302/表单 POST/meta refresh 等未确认页面
                                return blockedResponse();
                            }
                        }
                        return super.shouldInterceptRequest(view, request);
                    }
                    Map<String, String> hdrs = request.getRequestHeaders();
                    String dest = headerValue(hdrs, "Sec-Fetch-Dest");
                    boolean frameNav = "iframe".equalsIgnoreCase(dest)
                            || "frame".equalsIgnoreCase(dest)
                            || "document".equalsIgnoreCase(dest);
                    if (!frameNav && (dest == null || dest.isEmpty())) {
                        String accept = headerValue(hdrs, "Accept");
                        if (accept != null && accept.toLowerCase(Locale.ROOT).contains("text/html")) {
                            frameNav = true;
                        }
                    }
                    if (frameNav) {
                        return blockedResponse();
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
        if (clean.isEmpty()) clean = "agenthub_" + System.currentTimeMillis() + ".bin";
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
                // 公共下载目录：API 29+ 用 DownloadManager 无需存储权限；新下载写 Download/AgentHub
                // 旧 Download/Hermes 目录保持原样可读（不迁移、不删除）
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "AgentHub/" + clean);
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
                + "HermesNative.saveFile('agenthub_'+Date.now()+ext, t, i>=0?s.substring(i+1):s);"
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

    /** API 29+：MediaStore.Downloads + RELATIVE_PATH=Download/AgentHub + IS_PENDING 两段式写入（旧 Download/Hermes 保留可读） */
    private String saveToDownloadsScoped(String name, String mime, byte[] bytes) {
        Uri uri = null;
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, name);
            v.put(MediaStore.Downloads.MIME_TYPE, mime);
            v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AgentHub");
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

    /** API < 29：直接写 Environment.getExternalStoragePublicDirectory(DIRECTORY_DOWNLOADS)/AgentHub；没权限返回 null */
    private String saveToDownloadsLegacy(String name, String mime, byte[] bytes) {
        if (!hasLegacyWritePermission()) {
            requestLegacyWritePermission();
            return null;
        }
        try {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "AgentHub");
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

        /**
         * 连接器页确认某台电脑后调用：把完整 origin 写入原生白名单。
         * 非连接器页一律返回 false（远端页面不能给自己授权）。
         */
        @JavascriptInterface
        public boolean confirmServer(String url) {
            if (!isConnectorPage()) return false;
            String origin = originOf(url);
            if (origin == null) return false;
            if (isConnectorOrigin(origin)) return true;
            return addTrustedOrigin(origin);
        }

        /** 连接器页删除某台电脑后调用：从原生白名单移除该 origin。非连接器页返回 false */
        @JavascriptInterface
        public boolean removeServer(String url) {
            if (!isConnectorPage()) return false;
            String origin = originOf(url);
            if (origin == null) return false;
            boolean removed = removeTrustedOrigin(origin);
            if (removed && !isConnectorOrigin(origin)) invalidatePendingAfterRevoke(origin);
            return removed;
        }

        /** 任意受信页可撤销某个 origin 的原生信任（只减不增）；非法/不在白名单无害返回 */
        @JavascriptInterface
        public boolean revokeServer(String url) {
            if (!isTrustedPage()) return false;
            String origin = originOf(url);
            if (origin == null) return false;
            if (isConnectorOrigin(origin)) return false;
            boolean removed = removeTrustedOrigin(origin);
            if (removed) invalidatePendingAfterRevoke(origin);
            return removed;
        }

        /**
         * 跨源切机（壳内）：仅受信页可调用。
         * 目标 origin 已在原生白名单 → 主线程 webView.loadUrl(fullUrl)（保留 handoff hash）；
         * 目标未确认 → 主线程载回连接器页并带 #add=<encode(fullUrl)> 让用户确认；
         * 非 http(s) 或非法 URL → false。
         */
        @JavascriptInterface
        public boolean openServer(String fullUrl) {
            if (!isTrustedPage()) return false;
            try {
                if (fullUrl == null) return false;
                final String target = fullUrl.trim();
                if (target.isEmpty()) return false;
                final String targetOrigin = originOf(target);
                if (targetOrigin == null) return false;
                Bridge b = getBridge();
                final WebView wv = b != null ? b.getWebView() : null;
                if (wv == null) return false;

                if (isConnectorOrigin(targetOrigin) || isOriginWhitelisted(targetOrigin)) {
                    runOnUiThread(() -> {
                        try {
                            wv.loadUrl(target);
                        } catch (Throwable ignored) {
                        }
                    });
                    return true;
                }

                String local = b.getLocalUrl();
                if (local == null || local.isEmpty()) return false;
                String base = local.endsWith("/") ? local : local + "/";
                final String connectorUrl;
                try {
                    connectorUrl = base + "#add="
                            + URLEncoder.encode(target, "UTF-8").replace("+", "%20");
                } catch (Exception e) {
                    return false;
                }
                runOnUiThread(() -> {
                    try {
                        wv.loadUrl(connectorUrl);
                    } catch (Throwable ignored) {
                    }
                });
                return true;
            } catch (Throwable e) {
                return false;
            }
        }

        /** 通知权限实际状态（供设置页读取，不再依赖 Web Notification 猜测） */
        @JavascriptInterface
        public boolean isNotifyEnabled() {
            if (!isTrustedPage()) return false;
            try {
                return NotificationManagerCompat.from(MainActivity.this).areNotificationsEnabled();
            } catch (Throwable e) {
                return false;
            }
        }

        /** 设置页请求通知授权：UI 线程调用现有 askNotificationPermission() */
        @JavascriptInterface
        public void requestNotifyPermission() {
            if (!isTrustedPage()) return;
            runOnUiThread(() -> {
                try {
                    askNotificationPermission();
                } catch (Throwable ignored) {
                }
            });
        }

        /**
         * 通知状态 V2（仅受信主框架页面）：返回 JSON 字符串。
         * 字段：v, supported, apiLevel, runtimePermission, permissionGranted,
         * appNotificationsEnabled, channelId, channelName, channelExists, channelImportance,
         * channelImportanceName, channelEnabled, requestCount, requestedBefore,
         * lastRequestedAt, lastResult, shouldShowRationale, canRequest, needsSettings,
         * openSettingsSupported, status(allowed|can_request|denied|needs_settings|channel_disabled|unsupported|unknown),
         * checkedAt。失败返回空串。
         */
        @JavascriptInterface
        public String getNotificationStateV2() {
            if (!isTrustedPage()) return "";
            return buildNotificationStateJson();
        }

        /** 只打开本应用的系统通知设置页（仅受信页面；不接收包名参数） */
        @JavascriptInterface
        public boolean openNotificationSettings() {
            if (!isTrustedPage()) return false;
            return openAppNotificationSettings();
        }

        /** 只读壳版本：返回 {"versionName":"...","versionCode":N} JSON 字符串（仅受信页面） */
        @JavascriptInterface
        public String getShellVersion() {
            if (!isTrustedPage()) return "";
            try {
                PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                long code = Build.VERSION.SDK_INT >= 28
                        ? pi.getLongVersionCode() : (long) pi.versionCode;
                JSONObject o = new JSONObject();
                o.put("versionName", pi.versionName == null ? "" : pi.versionName);
                o.put("versionCode", code);
                return o.toString();
            } catch (Throwable e) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("versionName", "");
                    o.put("versionCode", 0);
                    return o.toString();
                } catch (Throwable ignored) {
                    return "";
                }
            }
        }

        /** 网页同步：当前是否有返回按钮或弹层可退 */
        @JavascriptInterface
        public boolean setBackAvailable(boolean on) {
            backAvailable = on;
            return true;
        }

        /**
         * 待处理分享 V2（仅受信主框架页面）：返回队首 {"shareId":"...","text":"..."} JSON；
         * 只读不消费，页面保存/取消后需调用 ackPendingShare(shareId)。无待处理项返回空串。
         */
        @JavascriptInterface
        public String getPendingShareV2() {
            if (!isTrustedPage()) return "";
            synchronized (shareLock) {
                pruneExpiredSharesLocked();
                if (pendingShares.isEmpty()) return "";
                ShareItem it = pendingShares.get(0);
                try {
                    JSONObject o = new JSONObject();
                    o.put("shareId", it.shareId);
                    o.put("text", it.text);
                    return o.toString();
                } catch (Throwable e) {
                    return "";
                }
            }
        }

        /** 明确保存/取消共享后 ACK：只清除匹配的 shareId，然后尝试投递下一项（仅受信页面） */
        @JavascriptInterface
        public boolean ackPendingShare(String shareId) {
            if (!isTrustedPage()) return false;
            if (!isValidShareId(shareId)) return false;
            boolean removed;
            synchronized (shareLock) {
                removed = removeShareLocked(shareId.trim());
            }
            if (removed) deliverShare();
            return removed;
        }

        /** 旧文本契约（取一次清空；仅受信页面可取）：返回队首文本并消费，兼容旧 Web 页面 */
        @JavascriptInterface
        public String getPendingShare() {
            if (!isTrustedPage()) return "";
            String text = "";
            boolean hasMore = false;
            synchronized (shareLock) {
                pruneExpiredSharesLocked();
                if (!pendingShares.isEmpty()) {
                    ShareItem it = pendingShares.remove(0);
                    addClosedShareIdLocked(it.shareId);
                    savePendingSharesLocked();
                    text = it.text;
                    hasMore = !pendingShares.isEmpty();
                }
            }
            if (hasMore) deliverShare();
            return text == null ? "" : text;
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
            // 受信页（连接器或用户已确认 origin）可写共享配置；原生白名单只能由连接器 confirmServer 增加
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

        /** 通知点击带来的待打开会话（V1 旧协议，取一次清空；仅受信页面可取） */
        @JavascriptInterface
        public String getPendingOpenSession() {
            if (!isTrustedPage()) return "";
            synchronized (MainActivity.this) {
                String s = pendingSession;
                pendingSession = null;
                return s == null ? "" : s;
            }
        }

        /**
         * 通知目标 V2（仅受信主框架页面）：返回当前待处理目标 JSON 字符串；
         * 只读不消费，要求当前页面完整 origin 与 target.origin 一致；处理成功后调用
         * ackNotificationTarget(eventId)。过期（24h）或来源已撤销自动失效返回空串。
         * 多目标时返回与当前页 origin 一致的最新一条（各目标互不覆盖）。
         */
        @JavascriptInterface
        public String getPendingNotificationTarget() {
            if (!isTrustedPage()) return "";
            String pageOrigin = originOf(livePageUrl());
            if (pageOrigin == null) return "";
            synchronized (MainActivity.this) {
                PendingTargetItem it = newestPendingTargetForOriginLocked(pageOrigin);
                if (it == null) return "";
                if (!isTrustedNotificationOrigin(it.origin)) return "";
                return it.json;
            }
        }

        /**
         * 通知目标处理成功（origin/登录/Profile/在线/openSession 确认后）按 eventId ACK（仅受信页面）。
         * D3：ACK 时同时撤掉对应通知，并把该通知的入站凭据作废（同一 Intent 回放/外部伪造不再被接受）。
         */
        @JavascriptInterface
        public boolean ackNotificationTarget(String eventId) {
            if (!isTrustedPage()) return false;
            if (eventId == null || eventId.trim().isEmpty()) return false;
            final String id = eventId.trim();
            String pageOrigin = originOf(livePageUrl());
            if (pageOrigin == null) return false;
            PendingTargetItem removed = null;
            synchronized (MainActivity.this) {
                for (int i = pendingTargets.size() - 1; i >= 0; i--) {
                    PendingTargetItem it = pendingTargets.get(i);
                    if (it.eventId.equals(id) && it.origin.equals(pageOrigin)) {
                        removed = pendingTargets.remove(i);
                        removeIssuedTokenLocked(removed.tokenHash);
                        savePendingTargetsLocked();
                        saveIssuedTokensLocked();
                        break;
                    }
                }
            }
            if (removed == null) return false;
            cancelNotificationV2(removed.origin, removed.serverId, removed.eventId);
            return true;
        }

        /**
         * 把页面给的 base64 存到系统「下载/AgentHub」（旧 Download/Hermes 文件保留可读）。
         * 用法：window.HermesNative.saveFile('报告.pdf', 'application/pdf', base64OrDataUrl)
         * API 29+ → MediaStore.Downloads（RELATIVE_PATH=Download/AgentHub，IS_PENDING 两段写入）；
         * API &lt;= 28 → 直接写 Environment.getExternalStoragePublicDirectory(DIRECTORY_DOWNLOADS)/AgentHub（需 WRITE_EXTERNAL_STORAGE）。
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
                toastOnUi("已保存到 下载/AgentHub：" + clean);
                return true;
            } catch (Throwable e) {
                return false;
            }
        }

        /**
         * 通知 V2（仅受信主框架页面）：targetJson 必须为
         * {v:2,eventId,serverId,origin,profile,sid,kind,requestId?,createdAt}；
         * origin 必须等于当前受信页面完整 origin（且在白名单/连接器），不接受网页指定其他来源。
         */
        @JavascriptInterface
        public boolean notifyDeepV2(String title, String body, String targetJson) {
            if (!isTrustedPage()) return false;
            // D6：运行时权限 + 应用通知总开关 + 渠道未被关闭，任一不满足都如实返回 false
            if (!canPostNotifications()) return false;
            if (isNotificationChannelBlocked()) return false;
            try {
                JSONObject target = normalizeNotificationTarget(new JSONObject(targetJson == null ? "" : targetJson));
                if (target == null) return false;
                String origin = target.optString("origin", "");
                String pageOrigin = originOf(livePageUrl());
                if (pageOrigin == null || !pageOrigin.equals(origin)) return false;
                if (!isTrustedNotificationOrigin(origin)) return false;
                return postNotificationV2(target, title, body);
            } catch (Throwable e) {
                return false;
            }
        }

        /** 旧接口：裸 SID 深链通知（V1 兼容）；保留文本行为，新页面应改用 notifyDeepV2 */
        @JavascriptInterface
        public boolean notifyDeep(String title, String body, String sessionId) {
            if (!isTrustedPage()) return false;
            if (!canPostNotifications()) return false;
            return postLegacyNotification(title, body, sessionId, true);
        }

        /** 切到后台时由页面调用：弹一条本地通知（旧接口，V1 兼容） */
        @JavascriptInterface
        public boolean notify(String title, String body) {
            if (!isTrustedPage()) return false;
            if (!canPostNotifications()) return false;
            return postLegacyNotification(title, body, null, false);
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
        if (isConnectorOrigin(originOf(url))) {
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
