package org.adaway.util;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.view.ContextThemeWrapper;
import android.widget.Toast;

import androidx.annotation.StringRes;

import org.adaway.R;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.concurrent.TimeUnit;


import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import timber.log.Timber;

import static org.adaway.model.root.ShellUtils.isBundledExecutableRunning;
import static org.adaway.model.root.ShellUtils.killBundledExecutable;
import static org.adaway.model.root.ShellUtils.runBundledExecutable;

import com.topjohnwu.superuser.Shell;

public class WebServerUtils {

    public static final String TEST_URL = "https://localhost/internal-test";
    /*
     * Use the IPv4-mapped loopback ([::ffff:127.0.0.1]) instead of a
     * plain 127.0.0.1 connection: on this device's kernel the loopback
     * uid column in /proc/net/tcp is zeroed for plain IPv4 / IPv6
     * connections, but preserved for v4-mapped sockets — which is what
     * per-app statistics rely on to identify the requesting app.
     */
    public static final String STATS_URL = "http://[::ffff:127.0.0.1]/internal-stats";
    public static final String WEB_SERVER_EXECUTABLE = "webserver";
    private static final String CA_CERT_FILE = "localhost-2410.crt";
    private static final String CA_KEY_FILE  = "localhost-2410.key";
    private static final String PREFS_WS = "compose_webserver";
    private static final java.util.concurrent.locks.ReentrantLock LISTENER_LOCK = new java.util.concurrent.locks.ReentrantLock();
    private static volatile Context lifecycleContext;
    private static final String PROBE_HTTPS = "https";
    private static final String PREF_HTTPS_PORT = "https_port";
    private static final String PREF_HTTP_PORT = "http_port";
    private static final String PREF_BIND_IP = "bind_ip";
    private static final String PREF_BIND_ALL = "bind_all";
    public static final String PREFS_BLOCK_REPLY_PREFIX = "block_reply_";

    /**
     * Captive portal login packages that must always stay in the allowlist
     * (their traffic passes through unblocked, otherwise the portal page
     * renders blank/white). Exposed publicly so the settings UI can render
     * the default allowlist entries with a warning note.
     * See: https://github.com/AdguardTeam/AdguardForAndroid/issues/2713
     */
    public static final String[] CAPTIVE_PORTAL_PACKAGES = {
            "com.google.android.captiveportallogin",
            "com.android.captiveportallogin",
            /*
             * On ColorOS/OxygenOS and other OEM builds the Wi-Fi sign-in dialog
             * is this component. Its captive-portal probes retry in a tight loop
             * when the answer is "blocked": measured on a real device it
             * produced ~240 requests/second (237k requests, all blocked, 3451
             * distinct TLS hosts in 16 minutes), which was by far the largest
             * CPU/battery cost this blocker caused. It is not an ad source, so
             * it belongs in the default allowlist next to the AOSP portals.
             */
            "com.android.wifi.dialog"
    };

    /** Whether the web server listens on all interfaces (LAN). Default false. */
    public static boolean isBindAll(Context context) {
        ListenerSettings settings = getListenerSettings(context);
        return "0.0.0.0".equals(settings.ipv4) && "::".equals(settings.ipv6);
    }

    public static String getBindAddress(Context context) {
        return context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE).getString(PREF_BIND_IP, "");
    }

    public static ListenerSettings getListenerSettings(Context context) {
        // One atomic preference snapshot prevents a concurrent save from mixing
        // an old listener family with new ports. Diagnostics do not hold the
        // lifecycle lock while waiting for DNS or network responses.
        java.util.Map<String, ?> saved = context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE).getAll();
        int http = saved.get(PREF_HTTP_PORT) == null ? 80 : (Integer)saved.get(PREF_HTTP_PORT);
        int https = saved.get(PREF_HTTPS_PORT) == null ? 443 : (Integer)saved.get(PREF_HTTPS_PORT);
        if (saved.containsKey("listen_ipv4"))
            return new ListenerSettings((String)saved.get("listen_ipv4"), (String)saved.get("listen_ipv6"), http, https);
        boolean all = saved.get(PREF_BIND_ALL) != null && (Boolean)saved.get(PREF_BIND_ALL);
        return new ListenerSettings((String)saved.get(PREF_BIND_IP), all, http, https);
    }

    private static boolean saveListenerSettings(Context context, ListenerSettings settings) {
        return saveListenerSettings(context, settings, getManagedListenerAddresses(context));
    }

    public static java.util.Set<String> getManagedListenerAddresses(Context context) {
        return new java.util.HashSet<>(context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE)
                .getStringSet("managed_listener_addresses", java.util.Collections.emptySet()));
    }

    public static boolean isListenerAutoCreate(Context context) {
        // Existing explicitly managed installations retain their startup recovery.
        return context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE)
                .getBoolean("listener_auto_create", !getManagedListenerAddresses(context).isEmpty());
    }

    private static boolean saveListenerSettings(Context context, ListenerSettings settings, java.util.Set<String> managed) {
        return saveListenerSettings(context, settings, managed, isListenerAutoCreate(context));
    }

    private static boolean saveListenerSettings(Context context, ListenerSettings settings, java.util.Set<String> managed, boolean autoCreate) {
        SharedPreferences.Editor editor = context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE).edit()
                .putString(PREF_BIND_IP, settings.address).putBoolean(PREF_BIND_ALL, settings.all)
                .putInt(PREF_HTTP_PORT, settings.http).putInt(PREF_HTTPS_PORT, settings.https)
                .putStringSet("managed_listener_addresses", managed).putBoolean("listener_auto_create", autoCreate);
        if (settings.explicitPair) editor.putString("listen_ipv4", settings.ipv4).putString("listen_ipv6", settings.ipv6);
        else editor.remove("listen_ipv4").remove("listen_ipv6");
        boolean saved = editor.commit();
        if (saved) { sHttpPortCached = settings.http; sHttpsPortCached = settings.https; }
        return saved;
    }

    public static String checkListenerSettings(Context context, ListenerSettings settings) {
        LISTENER_LOCK.lock();
        try { return checkListenerSettingsLocked(context, settings); }
        finally { LISTENER_LOCK.unlock(); }
    }

    public static String checkArrivalDiagnostics(Context context, String adblockDomain, String hostsDomain) {
        return AdGuardArrivalDiagnostics.check(context, adblockDomain, hostsDomain);
    }

    public static String checkArrivalDiagnostics(Context context, String adblockDomain, String hostsDomain,
            ListenerDiagnosticSession session) throws IOException {
        return AdGuardArrivalDiagnostics.check(context, adblockDomain, hostsDomain, session);
    }

    private static String checkListenerSettingsLocked(Context context, ListenerSettings settings) {
        try {
            org.json.JSONObject report = listenerProbe(context, settings);
            String details = listenerProbeDescription(settings, report);
            return details + "。占用可能来自当前服务；应用时停止旧服务后复检。VPN："
                    + org.adaway.model.traffic.AndroidVpnObserver.read(context, false).name()
                    + "；Root 重定向：" + (org.adaway.model.root.HijackModel.isEnabled() ? "运行中" : "未检测到") + "。";
        } catch (Exception exception) { return "无法完成检测：" + exception.getMessage() + "。设置未改变。"; }
    }

    private static String listenerProbeDescription(ListenerSettings settings, org.json.JSONObject report) throws org.json.JSONException {
        if (settings.explicitPair)
            return "IPv4 HTTP：" + probeDescription(report.optInt("http4", -1)) + " / HTTPS：" + probeDescription(report.optInt("https4", -1))
                    + "；IPv6 HTTP：" + probeDescription(report.optInt("http6", -1)) + " / HTTPS：" + probeDescription(report.optInt("https6", -1));
        return "HTTP：" + probeDescription(report.getInt("http")) + "；HTTPS：" + probeDescription(report.getInt(PROBE_HTTPS));
    }

    private static String probeDescription(int status) {
        return switch (status) {
            case -1 -> "已关闭";
            case 0 -> "当前可绑定";
            case 1 -> "已被占用";
            case 2 -> "地址不属于本机";
            case 3 -> "权限不足或被系统保留";
            default -> "不可用";
        };
    }

    private static org.json.JSONObject listenerProbe(Context context, ListenerSettings settings) throws org.json.JSONException, IOException {
        for (String line : org.adaway.model.root.ShellUtils.checkBundledListener(context, settings.arguments()))
            if (line.startsWith("{\"http\":")) return new org.json.JSONObject(line);
        throw new org.json.JSONException("No listener probe result");
    }

    /** Save only after a stopped-instance probe, restoring the previous configuration on failure. */
    public static String applyListenerSettings(Context context, ListenerSettings settings) {
        return applyListenerSettings(context, settings, false);
    }

    /** Creation requires either the one-time action or the explicitly saved startup option. */
    public static String applyListenerSettings(Context context, ListenerSettings settings, boolean createMissing) {
        return applyListenerSettings(context, settings, createMissing, isListenerAutoCreate(context));
    }

    public static String applyListenerSettings(Context context, ListenerSettings settings, boolean createMissing, boolean autoCreate) {
        LISTENER_LOCK.lock();
        boolean rootLocked = false;
        try {
            rootLocked = acquireRootLifecycle(context);
            if (!rootLocked) return "未应用：服务器生命周期锁获取失败。原服务与配置保持不变。";
            return applyListenerSettingsLocked(context, settings, createMissing || autoCreate, autoCreate);
        } finally {
            if (rootLocked) releaseRootLifecycle();
            LISTENER_LOCK.unlock();
        }
    }

    private static String applyListenerSettingsLocked(Context context, ListenerSettings settings, boolean createMissing, boolean autoCreate) {
        try { NativeServerExecutable.verify(new File(context.getApplicationInfo().nativeLibraryDir, "libwebserver_exec.so"), org.adaway.BuildConfig.NATIVE_ABI); }
        catch (IOException exception) { return "未应用：" + exception.getMessage() + "。原服务与配置保持不变。"; }
        if ((BlockMode.current(context) == BlockMode.HIJACK || org.adaway.model.root.HijackModel.isEnabled())
                && !settings.supportsRootRedirect())
            return "未应用：Root 重定向需要 IPv4 回环监听。请在 IPv4 填写 127.0.0.1 或 0.0.0.0。";
        ListenerSettings previous = getListenerSettings(context);
        boolean previousAutoCreate = isListenerAutoCreate(context);
        if (org.adaway.model.root.HijackModel.isEnabled()
                && (previous.http != settings.http || previous.https != settings.https))
            return "未应用：当前 Root 重定向仍指向原端口。请先停用 Root 重定向，再修改监听端口。";
        boolean running = isBundledExecutableRunning(WEB_SERVER_EXECUTABLE);
        if (running && !org.adaway.model.root.ShellUtils.prepareBundledExecutable(context, WEB_SERVER_EXECUTABLE))
            return "未应用：当前服务器程序暂存失败。原服务与配置保持不变。";
        java.util.Set<String> previousManaged = getManagedListenerAddresses(context);
        java.util.Set<String> managed = new java.util.HashSet<>(previousManaged);
        ListenerAddressTransaction addresses = new ListenerAddressTransaction(new RootListenerAddresses());
        if (createMissing) {
            try { addresses.prepare(settings); managed.addAll(addresses.added()); }
            catch (IOException exception) {
                String cleanup = addresses.rollback();
                managed.addAll(addresses.added());
                if (!addresses.added().isEmpty()) saveListenerSettings(context, previous, managed);
                return "未应用：" + exception.getMessage() + (cleanup.isEmpty() ? "。原服务与配置保持不变。" : "。地址清理未完成：" + cleanup);
            }
        }
        boolean boot = org.adaway.model.root.MagiskBootScript.isInstalled();
        stopWebServer();
        try {
            org.json.JSONObject report = listenerProbe(context, settings);
            if (report.getInt("http") != 0 || report.getInt(PROBE_HTTPS) != 0
                    || (settings.explicitPair && (report.optInt("http6", -1) > 0 || report.optInt("https6", -1) > 0)))
                throw new IOException(listenerProbeDescription(settings, report));
            if (!saveListenerSettings(context, settings, managed, autoCreate)) throw new IOException("配置保存失败");
            if (boot && !org.adaway.model.root.MagiskBootScript.install(context)) throw new IOException("开机配置写入失败");
            startWebServer(context);
            if (!isCurrentWebServerReady(context)) throw new IOException("当前安装包中的新服务未就绪");
            String address = "IPv4 " + (settings.ipv4.isEmpty() ? "关闭" : settings.ipv4)
                    + " / IPv6 " + (settings.ipv6.isEmpty() ? "关闭" : settings.ipv6);
            String cleanup = cleanupUnusedListenerAddresses(context, settings, managed);
            return "已应用：HTTP " + settings.http + " / HTTPS " + settings.https + "；监听 " + address + "。"
                    + (addresses.added().isEmpty() ? "" : "已在 lo 创建本机地址。") + (autoCreate ? "已启用随服务器启动创建缺失地址；开机启动仍需启用开机脚本。" : "随启动创建已关闭。") + cleanup;
        } catch (Exception exception) {
            String cleanup = addresses.rollback();
            previousManaged.addAll(addresses.added());
            boolean ownershipSaved = saveListenerSettings(context, previous, previousManaged, previousAutoCreate);
            return restoreListenerSettings(context, previous, boot, running, exception.getMessage())
                    + (cleanup.isEmpty() ? "" : "地址清理未完成：" + cleanup)
                    + (ownershipSaved ? "" : "地址记录保存失败，请检查存储。" );
        }
    }

    private static String cleanupUnusedListenerAddresses(Context context, ListenerSettings settings, java.util.Set<String> managed) {
        RootListenerAddresses backend = new RootListenerAddresses();
        java.util.List<String> failed = new java.util.ArrayList<>();
        for (String address : new java.util.HashSet<>(managed)) {
            if (ListenerAddressTransaction.isSelected(settings, address)) continue;
            try { if (backend.exists(address)) backend.remove(address); managed.remove(address); }
            catch (IOException exception) { failed.add(address); }
        }
        if (!saveListenerSettings(context, settings, managed)) return "旧地址清理记录保存失败。";
        return failed.isEmpty() ? "" : "旧地址尚未清理：" + String.join("、", failed) + "；再次应用可重试。";
    }

    private static String restoreListenerSettings(Context context, ListenerSettings previous,
                                                 boolean boot, boolean running, String reason) {
        stopWebServer();
        boolean restored = saveListenerSettings(context, previous);
        if (boot) restored &= org.adaway.model.root.MagiskBootScript.install(context);
        if (running) startWebServer(context);
        String result = "未应用：" + reason + (restored ? "。已恢复原配置。" : "。原配置恢复失败，请检查存储权限。");
        if (running && !isCurrentWebServerReady(context)) result += "原服务尚未恢复，请检查服务日志。";
        return result;
    }

    private static boolean listenerReachable(ListenerSettings settings) {
        return ListenerStartupWait.await(() -> {
            for (String address : settings.probeAddresses()) {
                if (!portsReachable(address, settings.http, settings.https)) return false;
            }
            return isBundledExecutableRunning(WEB_SERVER_EXECUTABLE);
        }, 15_000);
    }

    private static boolean portsReachable(String address, int http, int https) {
        try {
            for (int port : new int[]{http, https}) {
                try (java.net.Socket socket = new java.net.Socket()) {
                    socket.connect(new java.net.InetSocketAddress(address, port), 300);
                }
            }
            return true;
        } catch (IOException exception) { return false; }
    }

    /** Configured HTTP listen port (default 80). */
    public static int getHttpPort(Context context) {
        return context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE)
                .getInt(PREF_HTTP_PORT, 80);
    }

    /** Configured HTTPS listen port (default 443). */
    public static int getHttpsPort(Context context) {
        return context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE)
                .getInt(PREF_HTTPS_PORT, 443);
    }

    public static void setWebServerSettings(Context context, boolean bindAll, int httpPort, int httpsPort) {
        LISTENER_LOCK.lock();
        try { setWebServerSettingsLocked(context, bindAll, httpPort, httpsPort); }
        finally { LISTENER_LOCK.unlock(); }
    }

    private static void setWebServerSettingsLocked(Context context, boolean bindAll, int httpPort, int httpsPort) {
        context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_BIND_ALL, bindAll)
                .putInt(PREF_HTTP_PORT, httpPort)
                .putInt(PREF_HTTPS_PORT, httpsPort)
                .apply();
        sHttpPortCached = httpPort;
        sHttpsPortCached = httpsPort;
    }

    private static volatile int sHttpPortCached = 80;
    private static volatile int sHttpsPortCached = 443;

    /** Load persisted ports into the static cache (called at app start). */
    public static void initPortCache(Context context) {
        lifecycleContext = context.getApplicationContext();
        sHttpPortCached = context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE)
                .getInt(PREF_HTTP_PORT, 80);
        sHttpsPortCached = context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE)
                .getInt(PREF_HTTPS_PORT, 443);
    }

    /**
     * Dedicated loopback management port: /internal-stats, /internal-ws and
     * /control are served here as well, so the statistics keep working even
     * when the user facing 80/443 ports are taken by AdGuard or the ROM
     * (binding 80 on 127.0.0.1 failed on at least one device because of that).
     */
    public static final int STATS_PORT = 8686;

    /** Port used by the stats client (fixed management port). */
    public static int getStatsHttpPort() {
        return STATS_PORT;
    }

    /**
     * Export the currently blocked hosts to the server's resource directory so
     * the transparent proxy can filter from the app's own rules - no hosts
     * file and no root hosts write is needed for that (AdGuard-like).
     *
     * @param context The application context.
     * @return The number of exported rules ({@code -1} on failure).
     */
    public static int exportBlockList(Context context) {
        java.io.File target = getResourcePath(context).resolve("blocklist.txt").toFile();
        int[] count = {0};
        try {
            org.adaway.model.source.AtomicRuleFile.write(target, writer -> {
                try (android.database.Cursor cursor =
                             org.adaway.db.AppDatabase.getInstance(context).hostEntryDao().getAllCursor()) {
                    int hostIdx = cursor.getColumnIndexOrThrow("host");
                    int typeIdx = cursor.getColumnIndexOrThrow("type");
                    int redirectionIdx = cursor.getColumnIndexOrThrow("redirection");
                    while (cursor.moveToNext()) {
                        String host = cursor.getString(hostIdx);
                        if (host == null || host.isEmpty()) continue;
                        if (count[0] >= org.adaway.model.source.BoundedSourceImport.MAX_ENTRIES)
                            throw new java.io.IOException("Block export exceeds entry limit");
                        boolean redirected = cursor.getInt(typeIdx) ==
                                org.adaway.db.entity.ListType.REDIRECTED.getValue();
                        String address = redirected ? cursor.getString(redirectionIdx) : "0.0.0.0";
                        if (address == null || address.isEmpty())
                            throw new java.io.IOException("Invalid replacement in block export");
                        writer.write(address);
                        writer.write(' ');
                        writer.write(host);
                        writer.write('\n');
                        count[0]++;
                    }
                }
            });
        } catch (Exception exception) {
            Timber.w(exception, "Failed to atomically export the block list; previous file preserved");
            return -1;
        }
        Timber.i("Exported %d blocked hosts to %s", count[0], target);
        // Keep both global and domain-scoped cosmetic output; newer Android
        // webserver.c uses cosmetic_rules.txt for per-domain element hiding.
        try {
            java.io.File css = getResourcePath(context).resolve("cosmetic.css").toFile();
            String content = org.adaway.model.source.CosmeticRules.toCss();
            org.adaway.model.source.AtomicRuleFile.write(css, writer -> writer.write(content));
            java.io.File scoped = getResourcePath(context).resolve("cosmetic_rules.txt").toFile();
            String scopedContent = org.adaway.model.source.CosmeticRules.toScopedRules();
            org.adaway.model.source.AtomicRuleFile.write(scoped,
                    writer -> writer.write(scopedContent));
            Timber.i("Exported %d cosmetic rules (%d bytes global, %d bytes scoped)",
                    org.adaway.model.source.CosmeticRules.getSeenCount(),
                    content.length(), scopedContent.length());
        } catch (Exception exception) {
            Timber.w(exception, "Failed to atomically export cosmetic rules");
        }
        return count[0];
    }

    /**
     * Read the JSON snapshot the server persists every few seconds
     * ({@code <resource>/stats.json}). Used as fallback when no HTTP port can
     * be reached, so the statistics screens are not blank.
     *
     * @param context The application context.
     * @return The parsed snapshot, or {@code null} when unavailable.
     */
    @androidx.annotation.Nullable
    public static org.json.JSONObject readStatsSnapshot(Context context) {
        java.io.File file = getResourcePath(context).resolve("stats.json").toFile();
        if (!file.isFile() || file.length() == 0 || file.length() > 2 * 1024 * 1024) return null;
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[(int) file.length()];
            int read = 0;
            while (read < buffer.length) {
                int n = in.read(buffer, read, buffer.length - read);
                if (n <= 0) break;
                read += n;
            }
            org.json.JSONObject snapshot = new org.json.JSONObject(new String(buffer, 0, read, "UTF-8"));
            if (snapshot.optLong("snapshot_ts", 0) <= 0) snapshot.put("snapshot_ts", file.lastModified() / 1000);
            return snapshot;
        } catch (Exception exception) {
            Timber.w(exception, "Failed to read the statistics snapshot");
            return null;
        }
    }

    /** Test page URL honoring the configured HTTPS port. */
    public static String getTestUrl(Context context) {
        if (getListenerSettings(context).explicitPair || !getBindAddress(context).isEmpty())
            return "http://127.0.0.1:" + STATS_PORT + "/internal-test";
        int port = getHttpsPort(context);
        return port == 443 ? "https://localhost/internal-test" :
                "https://localhost:" + port + "/internal-test";
    }
/**
     * Fetch the web server's statistics snapshot (uptime, blocked
     * request counts broken down by type, SNI certs issued, per-app
     * breakdown) as a parsed JSONObject. Returns null when the server
     * is not running or the response is unparseable.
     * <p>
     * IMPORTANT: the request must come from an IPv4-mapped IPv6 socket
     * ([::ffff:127.0.0.1]). On this device's kernel, plain IPv4/IPv6
     * loopback connections show uid 0 in /proc/net/tcp, so the web
     * server could never tell which app is asking; v4-mapped sockets
     * keep the real uid. Java (OkHttp and even raw Socket with a
     * v4-mapped Inet6Address) collapses the address back to IPv4, so
     * we spawn toybox nc instead — the native child keeps the app uid
     * and connects with a genuine v4-mapped socket (verified: uid is
     * preserved in /proc/net/tcp6).
     */
    @androidx.annotation.Nullable
    /** 统计快照委托：实现见 WebServerStats（IPv6 loopback 优先，规避 DNAT 劫持）。 */
    public static org.json.JSONObject getStats() {
        return WebServerStats.getStats();
    }

    /**
     * 分页读取服务端明细日志（服务端保留最近 10000 条）。
     *
     * @param offset 从最新往回跳过的条数。
     * @param limit  本次最多取多少条（服务端上限 1000）。
     * @return {"offset","limit","total","entries":[…]}；不可达时为 {@code null}。
     */
    @androidx.annotation.Nullable
    public static org.json.JSONObject getQueryLogPage(int offset, int limit) {
        return WebServerStats.getQueryLogPage(offset, limit);
    }
    private static void showToast(Context context, @StringRes int resId) {
        new android.os.Handler(android.os.Looper.getMainLooper())
                .post(() -> Toast.makeText(context, resId, Toast.LENGTH_LONG).show());
    }

    private static void showToast(Context context, String text) {
        new android.os.Handler(android.os.Looper.getMainLooper())
                .post(() -> Toast.makeText(context, text, Toast.LENGTH_LONG).show());
    }

    /**
     * Preference key of the pin-bypass policy (see {@link #getPinPolicyMode}).
     */
    private static final String PIN_POLICY_MODE = "pin_policy_mode";

    /**
     * Pin-bypass policy: what to do about apps that pin certificates.
     *
     * <p>Such an app can never be intercepted, and every blocked request turns
     * into a failed handshake plus an immediate retry. Measured on a real
     * device, one system component alone reached ~240 requests/second that way
     * (237k requests, all blocked, 3451 TLS hosts in 16 minutes). The server
     * implements two behaviours and the choice is the user's:</p>
     * <ul>
     *     <li>{@code off} (default): keep intercepting and blocking;</li>
     *     <li>{@code deny}: once an app is detected pinning, refuse its CONNECT
     *     requests without interception - the app stays blocked, but a retry
     *     costs one line of HTTP instead of a handshake and a signed
     *     certificate.</li>
     * </ul>
     *
     * @param context The application context.
     * @return The configured mode; {@code "off"} when unset.
     */
    public static String getPinPolicyMode(Context context) {
        return context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE)
                .getString(PIN_POLICY_MODE, "off");
    }

    /**
     * Store the pin-bypass policy and write it where the server reads it.
     *
     * @param context The application context.
     * @param mode    {@code "off"} or {@code "deny"}.
     */
    public static synchronized boolean setPinPolicyMode(Context context, String mode) {
        String value = "deny".equals(mode) ? "deny" : "off";
        try {
            writePinPolicyFile(context, value);
            context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE)
                    .edit().putString(PIN_POLICY_MODE, value).apply();
            return true;
        } catch (IOException exception) {
            Timber.w(exception, "Failed to publish pin policy");
            return false;
        }
    }

    private static void writePinPolicyFile(Context context, String mode) throws IOException {
        File file = getResourcePath(context).resolve("pin_policy.txt").toFile();
        org.adaway.model.source.AtomicRuleFile.write(file, writer -> writer.write("mode=" + mode + "\n"));
    }

    /**
     * Write {@code <resources>/pin_policy.txt} for the running server.
     *
     * @param context The application context.
     */
    public static synchronized void syncPinPolicyFile(Context context) {
        try {
            writePinPolicyFile(context, getPinPolicyMode(context));
        } catch (IOException exception) {
            Timber.w(exception, "Failed to write pin_policy.txt");
        }
    }

    private static final Object ALLOWLIST_FILE_LOCK = new Object();

    /** Atomically publish the shared UID allowlist used by the native request path. */
    public static void writeAllowlistFile(Context context, String content) throws IOException {
        synchronized (ALLOWLIST_FILE_LOCK) {
            File target = getResourcePath(context).resolve("allowlist.txt").toFile();
            org.adaway.model.source.AtomicRuleFile.write(target, writer -> writer.write(content));
        }
    }

    /**
     * Ensure allowlist.txt contains UIDs for captive portal login packages
     * so they can work properly (their traffic must pass through unblocked).
     * This fixes the issue where AdGuard blocks captive portal login apps
     * (com.google.android.captiveportallogin / com.android.captiveportallogin),
     * causing the portal page to show blank/white screen.
     * See: https://github.com/AdguardTeam/AdguardForAndroid/issues/2713
     */
    private static void ensureCaptivePortalAllowlist(Context context) {
        synchronized (ALLOWLIST_FILE_LOCK) {
            try {
                java.util.List<String> lines = new java.util.ArrayList<>();
                // Existing allowlist entries (if any)
                java.io.File allowlistFile = getResourcePath(context).resolve("allowlist.txt").toFile();
                if (allowlistFile.exists()) {
                    try (java.io.BufferedReader reader = new java.io.BufferedReader(
                            new java.io.InputStreamReader(
                                    new java.io.FileInputStream(allowlistFile), "UTF-8"))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (!line.trim().isEmpty()) lines.add(line.trim());
                        }
                    }
                }

                // Add UIDs for captive portal login packages
                for (String pkg : CAPTIVE_PORTAL_PACKAGES) {
                    try {
                        int uid = context.getPackageManager()
                                .getPackageUid(pkg, 0);
                        if (!lines.contains(String.valueOf(uid))) {
                            lines.add(String.valueOf(uid));
                            Timber.d("Added captive portal UID %d (%s) to allowlist", uid, pkg);
                        }
                    } catch (PackageManager.NameNotFoundException e) {
                        // Package not installed, skip
                    }
                }

                // Publish atomically so the native cache never sees a partial list.
                writeAllowlistFile(context, String.join("\n", lines));
            } catch (Exception e) {
                Timber.w(e, "Failed to ensure captive portal allowlist");
            }
        
        }
    }
    /**
     * Start the web server, killing any stale instance first and waiting for
     * the port to be released before relaunching.
     */
    /**
     * 启动 webserver 守护进程（libwebserver_exec.so）。
     *
     * 流程：
     *  1. ensureStaticResources() 生成/更新 CA 证书与拦截占位图；
     *  2. 检查原生库可执行文件存在且可读；
     *  3. 杀掉残留旧进程，等待端口释放；
     *  4. 以 root 身份（ShellUtils.runBundledExecutable）启动，
     *     传入 --bind/--http-port/--https-port 参数（来自偏好）。
     *  5. 确保 captive portal login 包的 UID 在 allowlist 中。
     *
     * 注意：所有 Toast 必须通过 showToast() 切到主线程，
     * 否则在后台线程调用会抛 CalledFromWrongThreadException。
     */
    /** Boot fallbacks may run together; recheck under the same lock before replacing a live server. */
    public static void ensureWebServer(Context context) {
        ensureCurrentWebServer(context);
    }

    /** Used by boot/update/self-recovery only. Statistics requests never hash native images. */
    public static boolean isCurrentWebServerReady(Context context) {
        return org.adaway.model.root.ShellUtils.isBundledExecutableCurrent(context, WEB_SERVER_EXECUTABLE)
                && listenerReachable(getListenerSettings(context));
    }

    /** Serial, bounded reconciliation: a reachable old image cannot pass as this APK. */
    public static boolean ensureCurrentWebServer(Context context) {
        boolean locked = false;
        boolean rootLocked = false;
        try {
            locked = LISTENER_LOCK.tryLock(10, TimeUnit.SECONDS);
            if (!locked) {
                Timber.w("Server lifecycle is busy; deferring current-image reconciliation");
                return false;
            }
            if (!org.adaway.helper.PreferenceHelper.getWebServerEnabled(context)) return false;
            // Healthy background checks only read identity/listeners: no helper copy or root lock file write.
            if (isCurrentWebServerReady(context)) return true;
            rootLocked = acquireRootLifecycle(context);
            if (!rootLocked) { Timber.w("Could not acquire cross-process server lifecycle lock"); return false; }
            if (isCurrentWebServerReady(context)) return true;
            // The user may have opted out while the native lock was pending.
            if (!org.adaway.helper.PreferenceHelper.getWebServerEnabled(context)
                    || Thread.currentThread().isInterrupted()) return false;
            startWebServerLocked(context);
            return isCurrentWebServerReady(context);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (rootLocked) releaseRootLifecycle();
            if (locked) LISTENER_LOCK.unlock();
        }
    }

    private static boolean acquireRootLifecycle(Context context) {
        if (LISTENER_LOCK.getHoldCount() > 1) return true;
        if (context == null) return false;
        lifecycleContext = context.getApplicationContext();
        return org.adaway.model.root.ShellUtils.acquireWebServerLifecycleLock(context);
    }

    private static void releaseRootLifecycle() {
        if (LISTENER_LOCK.getHoldCount() == 1)
            org.adaway.model.root.ShellUtils.releaseWebServerLifecycleLock();
    }

    public static void startWebServer(Context context) {
        LISTENER_LOCK.lock();
        boolean rootLocked = false;
        try {
            rootLocked = acquireRootLifecycle(context);
            if (rootLocked) startWebServerLocked(context);
            else showToast(context, R.string.pref_webserver_start_failed);
        } finally {
            if (rootLocked) releaseRootLifecycle();
            LISTENER_LOCK.unlock();
        }
    }

    private static void startWebServerLocked(Context context) {
        Timber.d("Starting web server…");
        try { NativeServerExecutable.verify(new File(context.getApplicationInfo().nativeLibraryDir, "libwebserver_exec.so"), org.adaway.BuildConfig.NATIVE_ABI); }
        catch (IOException exception) {
            Timber.e(exception, "Invalid packaged webserver");
            showToast(context, exception.getMessage());
            return;
        }
        ListenerSettings selected = getListenerSettings(context);
        ListenerAddressTransaction startupAddresses = new ListenerAddressTransaction(new RootListenerAddresses());
        boolean startupReady = false;
        try {
            if (isListenerAutoCreate(context)) {
                try {
                    startupAddresses.prepare(selected);
                    java.util.Set<String> managed = getManagedListenerAddresses(context);
                    managed.addAll(startupAddresses.added());
                    if (!saveListenerSettings(context, selected, managed)) throw new IOException("地址创建记录保存失败");
                } catch (IOException exception) {
                    showToast(context, "本机地址准备失败：" + exception.getMessage());
                    return;
                }
            }
            startupReady = launchPreparedWebServer(context, selected);
        } finally {
            if (!startupReady && !startupAddresses.added().isEmpty()) {
                java.util.List<String> attempted = startupAddresses.added();
                String cleanup = startupAddresses.rollback();
                java.util.Set<String> managed = getManagedListenerAddresses(context);
                managed.removeAll(attempted);
                // Keep any failed rollback addresses visible for a later retry.
                managed.addAll(startupAddresses.added());
                if (!saveListenerSettings(context, selected, managed)) showToast(context, "地址清理记录保存失败");
                if (!cleanup.isEmpty()) showToast(context, "启动失败，地址清理未完成：" + cleanup);
            }
        }
    }

    private static boolean launchPreparedWebServer(Context context, ListenerSettings selected) {
        Path resourcePath = getResourcePath(context);
        ensureStaticResources(context, resourcePath);
        applyBlockReplyConfig(context);

        // Verify binary exists and is executable (using java.io.File for better compatibility)
        File nativeLibDir = new File(context.getApplicationInfo().nativeLibraryDir);
        File binFile = new File(nativeLibDir, "lib" + WEB_SERVER_EXECUTABLE + "_exec.so");
        
        if (!binFile.exists()) {
            Timber.e("Webserver binary not found: %s", binFile.getAbsolutePath());
            showToast(context, "Webserver executable missing; please reinstall or check device compatibility.");
            return false;
        }
        
        if (!binFile.canRead()) {
            Timber.e("Webserver binary is not readable: %s", binFile.getAbsolutePath());
            showToast(context, "Webserver binary is not readable; check permissions.");
            return false;
        }

        // Publish a complete image and retain /proc/PID/exe before terminating the old server.
        // Configuration and resource paths stay in place; failure remains visible to the caller.
        if (!org.adaway.model.root.ShellUtils.prepareBundledExecutable(context, WEB_SERVER_EXECUTABLE)) {
            Timber.e("Could not prepare current webserver; previous process and configuration retained");
            showToast(context, R.string.pref_webserver_start_failed);
            return false;
        }
        if (isBundledExecutableRunning(WEB_SERVER_EXECUTABLE)) {
            Timber.d("Stopping stale webserver instance before restart.");
            stopWebServerLocked();
            if (isBundledExecutableRunning(WEB_SERVER_EXECUTABLE)) {
                Timber.e("Previous webserver did not stop; refusing overlapping launch");
                showToast(context, R.string.pref_webserver_start_failed);
                return false;
            }
        }

        // Ensure captive portal login UIDs are in allowlist.txt
        ensureCaptivePortalAllowlist(context);
        // And publish the user's pin-bypass policy for this server run
        syncPinPolicyFile(context);

        // --proxy-filter: requests that are not for a blocked host (they only
        // arrive here in the "hijack" blocking mode, where iptables redirects
        // the whole 80/443 traffic on the device) are forwarded to the real
        // origin server and filtered - AdGuard-like content filtering.
        /*
         * --debug makes mongoose log every connection/read/send. In the hijack
         * mode that is the whole device traffic, so verbose logging is opt-in
         * (Settings → Debug → detailed log) - it was the main CPU cost of the
         * server process.
         */
        String debugFlag = org.adaway.helper.PreferenceHelper.getDebugEnabled(context)
                ? " --debug" : "";
        // --proxy-filter turns the server into a transparent forwarder for every
        // host that is NOT in <resource>/blocklist.txt. In the normal 127.0.0.1
        // mode that silently UNBLOCKS anything missing from that (possibly
        // stale) export - ads simply loaded again - so the flag is now only
        // passed in hijack mode, where forwarding is the actual feature.
        String proxyFlag = org.adaway.util.BlockMode.current(context) == org.adaway.util.BlockMode.HIJACK
                ? " --proxy-filter" : "";
        // Hijack mode needs a FRESH <resource>/blocklist.txt: the server only
        // reads it at startup and on reload_config, and every host missing from
        // a stale export would be forwarded to the real origin (= not blocked).
        // Traffic/hosts change on every source update, so refresh it here.
        if (org.adaway.util.BlockMode.current(context) == org.adaway.util.BlockMode.HIJACK) {
            exportBlockList(context);
        }
        String params = "--resources " + resourcePath.toAbsolutePath() +
                debugFlag + proxyFlag + selected.arguments();
        boolean started = runBundledExecutable(context, WEB_SERVER_EXECUTABLE, params);
        boolean ready = started && isCurrentWebServerReady(context);
        if (!ready) {
            stopWebServer();
            Timber.e("Webserver failed to start; check logs in /data/local/tmp/webserver_start.log for details.");
            showToast(context, R.string.pref_webserver_start_failed);
        } else {
            Timber.i("Webserver started successfully");
        }
        return ready;
    }

    public static void stopWebServer() {
        LISTENER_LOCK.lock();
        boolean rootLocked = false;
        try {
            rootLocked = acquireRootLifecycle(lifecycleContext);
            if (rootLocked) stopWebServerLocked();
            else Timber.w("Could not acquire cross-process server lifecycle lock; not stopping server");
        } finally {
            if (rootLocked) releaseRootLifecycle();
            LISTENER_LOCK.unlock();
        }
    }

    private static void stopWebServerLocked() {
        killBundledExecutable(WEB_SERVER_EXECUTABLE);
        // SIGTERM is asynchronous. Re-probing immediately can mistake our old socket for a conflict.
        for (int attempt = 0; attempt < 10 && isBundledExecutableRunning(WEB_SERVER_EXECUTABLE); attempt++) {
            try { Thread.sleep(200); }
            catch (InterruptedException exception) { Thread.currentThread().interrupt(); return; }
        }
    }

    /**
     * Send a control command to the running web server via the /control endpoint.
     * Uses toybox nc (same as getStats()) to preserve v4-mapped socket uid.
     *
     * @param cmd one of "reload_images", "flush_stats", "shutdown"
     * @return response body string, or null on failure
     */
    @androidx.annotation.Nullable
    /** 控制命令委托：实现见 WebServerControl（nc + ::1，与统计同栈）。 */
    private static String sendControlCommand(String cmd) {
        return WebServerControl.sendControlCommand(cmd);
    }
    /**
     * Reload the server side configuration: block-reply switches plus the
     * blocked-host set used by the transparent proxy (--proxy-filter), which
     * is read from the system hosts file. Must be called after the hosts file
     * was regenerated, otherwise newly blocked hosts would be proxied instead
     * of blocked (and unblocked ones kept blocked).
     */
    public static boolean reloadConfig() {
        return WebServerControl.reloadConfigAcknowledged();
    }
    /** @see WebServerControl#reloadImages() */
    public static boolean reloadImages() { return WebServerControl.reloadImages(); }
    /** @see WebServerControl#flushStats() */
    public static boolean flushStats() { return WebServerControl.flushStats(); }
    /** @see WebServerControl#shutdown() */
    public static boolean shutdown() { return WebServerControl.shutdown(); }
    /**
     * 权威运行判定：OkHttp HTTP 探活（3s 超时）。
     * 进程检测（pgrep/ps，见 ShellUtils）在部分 ROM 会因 toybox 差异
     * 假阴性，而探活能真实反映服务可达性——两者结合使用。
     */
    /** 探活委托：实现见 WebServerState（双栈，IPv6 loopback 优先）。 */
    public static boolean isWebServerReachable(Context context) {
        return WebServerState.isWebServerReachable(context);
    }
    /** 进程检测委托。 */
    public static boolean isWebServerRunning() {
        return WebServerState.isWebServerRunning();
    }

    @StringRes
    /**
     * 计算 webserver 状态字符串资源 ID。
     *
     * 判定顺序：
     *  1. 进程未运行 → not_running
     *  2. HTTP 探活失败 → not_running
     *  3. 证书哈希与上次记录不一致（cert_hash 偏好）→ cert_expired
     *     （证书被重新生成，用户需重新安装 CA）
     *  4. 系统信任库存在 → installed_system（所有应用信任）
     *  5. 用户信任库存在 → installed（仅用户级）
     *  6. 否则 → not_installed
     *
     * 说明：证书哈希比较是纯文件级检测（MD5(subject DER)），
     * 不依赖 OS TLS 握手，避免网络安全配置差异导致的误报。
     */
public static int getWebServerState(Context context) {
        // 运行判定：进程检测（多策略）或探活任一通过；HTTP 探活失败不再影响证书基于的运行判定
        if (!isWebServerRunning() && !isWebServerReachable(context)) return R.string.pref_webserver_state_not_running;

// Check if certificate has changed since last check
        // Check if certificate has changed since last check
        String currentHash = computeCertHash(context);
        SharedPreferences prefs = context.getSharedPreferences(PREFS_WS, Context.MODE_PRIVATE);
        String storedHash = prefs.getString("cert_hash", null);
        
        if (currentHash != null && storedHash != null && !currentHash.equals(storedHash)) {
            // Certificate has changed — cache is stale, need reinstall
            return R.string.pref_webserver_state_running_cert_expired;
        }
        // Store current hash for next comparison
        if (currentHash != null) {
            prefs.edit().putString("cert_hash", currentHash).apply();
        }

        /*
         * BUG FIX: previously determined "is the cert installed" by
         * actually performing an HTTPS handshake (HttpsURLConnection) and
         * relying on network_security_config's per-domain trust-anchor
         * override to correctly consult both the system and user cert
         * stores. Confirmed on a real device this doesn't reliably
         * reflect reality: opening the exact same test URL in a real
         * browser (a separate process) worked perfectly with no
         * certificate warning at all, while this check kept reporting
         * "not installed" even after fully force-closing and restarting
         * AdAway itself (ruling out any per-process trust-manager
         * caching as the explanation). Don't depend on live OS-level TLS
         * trust resolution for a yes/no answer we can determine more
         * directly: check whether a file matching our CA's hash exists in
         * either the system or user trust-anchor directory.
         *
         * Report system vs. user cert separately (rather than a single
         * merged "installed" boolean) so the status line actually answers
         * whether the cert ended up trusted at the system level or only
         * the user level — the two have meaningfully different trust
         * scope (system certs are honored by apps that ignore user-added
         * ones), and this can change without any action inside AdAway
         * itself, e.g. a Magisk "move certificates"-style module
         * promoting an already-installed user cert to system on the next
         * boot.
         */
        if (isSystemCertificateInstalled(context)) {
            return R.string.pref_webserver_state_running_and_installed_system;
        }
        return isUserCertificateInstalled(context)
                ? R.string.pref_webserver_state_running_and_installed
                : R.string.pref_webserver_state_running_not_installed;
    }

    /** Compute MD5-based subject hash of the CA certificate file. Returns null on error. */
    private static String computeCertHash(Context context) {
        try {
            Path certFile = getResourcePath(context).resolve(CA_CERT_FILE);
            if (!Files.isRegularFile(certFile)) return null;
            java.security.cert.CertificateFactory cf = 
                java.security.cert.CertificateFactory.getInstance("X.509");
            java.security.cert.X509Certificate cert;
            try (java.io.InputStream is = Files.newInputStream(certFile)) {
                cert = (java.security.cert.X509Certificate) cf.generateCertificate(is);
            }
            byte[] subjectDer = cert.getSubjectX500Principal().getEncoded();
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");  // NOSONAR: 证书主体哈希必须用 MD5，Android 的 c_rehash 文件名算法规定如此，不是安全用途
            byte[] digest = md.digest(subjectDer);
            long hash = ((long)(digest[0] & 0xFF)) 
                      | ((digest[1] & 0xFFL) << 8) 
                      | ((digest[2] & 0xFFL) << 16) 
                      | ((digest[3] & 0xFFL) << 24);
            return String.format("%08x", hash);
        } catch (Exception e) {
            Timber.w(e, "Failed to compute certificate hash.");
            return null;
        }
    }

    /**
     * Install AdAway's CA into the user trust store (KeyChain).
     * Works on all Android versions but requires the user to confirm.
     */
    /**
     * 引导用户安装 CA 证书（KeyChain 系统弹窗）。
     *
     * Android 11+ 禁止应用静默安装 CA，必须由用户在
     * “设置 → 安全 → 加密与凭据 → 安装证书”中手动确认。
     * 这里构造 KeyChain.createInstallIntent() 并附带证书字节。
     */
public static void installUserCertificate(Context context) {
        Path certFile = getResourcePath(context).resolve(CA_CERT_FILE);
        if (!Files.isRegularFile(certFile)) {
            Toast.makeText(context, R.string.pref_webserver_certificate_enable_first,
                    Toast.LENGTH_LONG).show();
            return;
        }
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            X509Certificate cert;
            try (InputStream is = Files.newInputStream(certFile)) {
                cert = (X509Certificate) cf.generateCertificate(is);
            }
            Intent intent = android.security.KeyChain.createInstallIntent();
            intent.putExtra(android.security.KeyChain.EXTRA_CERTIFICATE, cert.getEncoded());
            intent.putExtra(android.security.KeyChain.EXTRA_NAME, "ADBlock CA");
            context.startActivity(intent);
        } catch (IOException | CertificateException e) {
            Timber.w(e, "Failed to prepare certificate for install.");
        }
    }

    /**
     * One-tap trust (root devices): copy the CA directly into Android's
     * user-added CA store (/data/misc/user/0/cacerts-added/<hash>.0) via
     * root shell. No KeyChain confirmation dialog needed. The system
     * re-scans this directory when certificates change.
     *
     * @return true if the copy + permission commands all succeeded.
     */
    public static boolean installCertificateToSystemStore(Context context) {
        Path certFile = getResourcePath(context).resolve(CA_CERT_FILE);
        if (!Files.isRegularFile(certFile)) return false;
        String hash;
        try {
            hash = computeSubjectHashOld(certFile);
        } catch (IOException | CertificateException | NoSuchAlgorithmException e) {
            Timber.w(e, "Failed to compute certificate hash.");
            return false;
        }
        String dest = "/data/misc/user/0/cacerts-added/" + hash + ".0";
        String src = certFile.toAbsolutePath().toString();
        try {
            Shell.Result r = Shell.cmd(
                    "cp '" + src + "' '" + dest + "'",
                    "chmod 644 '" + dest + "'",
                    "chown system:system '" + dest + "'"
            ).exec();
            boolean ok = r.isSuccess();
            if (ok) {
                // Touch the store dir so Android's trust store rescans it.
                Shell.cmd("chmod 644 /data/misc/user/0/cacerts-added").exec();
            }
            Timber.d("System-store CA install: %s", ok ? "success" : "failed: " + r.getOut());
            return ok;
        } catch (Exception e) {
            Timber.w(e, "Root shell install failed.");
            return false;
        }
    }

    /**
     * 名字忠实的别名：它写的是**用户库**（{@code /data/misc/user/0/cacerts-added}），
     * 不是系统库。
     *
     * <p>旧名 {@link #installCertificateToSystemStore} 保留是为了不打断既有调用点，
     * 但界面文案必须说清"用户信任库"—— targetSdk&gt;=24 的 App 默认不信任用户库，
     * 用户以为装了系统级证书、HTTPS 却仍然失败，正是这个错位造成的。
     * 真实级别请用 {@link #certificateTrustLevel} 判定（它会把 APEX / apexdata 也算上）。</p>
     */
    /**
     * 真正清除服务端统计：计数（保留运行时长起点）、历史曲线、查询日志、按应用统计。
     *
     * <p>走回环管理端口（{@link #STATS_PORT}）的 /internal-reset，与统计轮询同一入口，
     * 因此不受对外监听端口/HTTPS 配置影响；1 秒节流由服务端负责。</p>
     *
     * @return 仅当服务端返回 200 时为 true；连不上（服务未启动）返回 false。
     */
    public static boolean resetStatistics(Context context) {
        java.net.HttpURLConnection conn = null;
        try {
            java.net.URL url = new java.net.URL(
                    "http://127.0.0.1:" + STATS_PORT + "/internal-reset?what=all");
            conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            Timber.d("statistics reset: HTTP %d", code);
            return code == 200;
        } catch (Exception e) {
            Timber.w(e, "statistics reset failed");
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static boolean installCertificateToUserStore(Context context) {
        return installCertificateToSystemStore(context);
    }

    /**
     * Remove the CA again from Android's user-added trust store (root devices).
     *
     * <p>Until now the app could only *add* the CA: a user who no longer wanted
     * it had to find {@code /data/misc/user/0/cacerts-added/<hash>.0} by hand.
     * The file is deleted through the same root shell used for the install and
     * the store directory is touched so Android re-scans it.</p>
     *
     * @return {@code true} when the file is gone afterwards.
     */
    public static boolean uninstallCertificateFromSystemStore(Context context) {
        Path certFile = getResourcePath(context).resolve(CA_CERT_FILE);
        if (!Files.isRegularFile(certFile)) return false;
        String hash;
        try {
            hash = computeSubjectHashOld(certFile);
        } catch (IOException | CertificateException | NoSuchAlgorithmException e) {
            Timber.w(e, "Failed to compute certificate hash.");
            return false;
        }
        String dest = "/data/misc/user/0/cacerts-added/" + hash + ".0";
        try {
            Shell.cmd("rm -f '" + dest + "'").exec();
            // Touch the directory so the platform trust store re-scans it.
            Shell.cmd("chmod 644 /data/misc/user/0/cacerts-added").exec();
        } catch (Exception e) {
            Timber.w(e, "Root shell removal failed.");
            return false;
        }
        // Verify instead of trusting the shell result.
        return !isUserCertificateInstalled(context);
    }

    /** 信任级别：证书不在任何库里。 */
    public static final int TRUST_NONE = 0;
    /** 只在用户库（/data/misc/user/0/cacerts-added）：targetSdk>=24 的 App 默认不信任它。 */
    public static final int TRUST_USER = 1;
    /** 在系统库里（/system 或 APEX 或 apexdata）：系统级信任，才是"系统证书"。 */
    public static final int TRUST_SYSTEM = 2;

    /**
     * 探测本应用 CA 的真实信任级别。
     *
     * <p>为什么需要它：{@link #installCertificateToUserStore} 实际只写**用户库**，
     * 而界面文案长期写作"系统信任库"—— 用户以为装了系统级证书，实际上 targetSdk>=24
     * 的 App 默认根本不信任用户库，HTTPS 中间人照样失败。这个方法把事实查清楚：</p>
     *
     * <ul>
     *   <li>{@code /data/misc/user/0/cacerts-added/}&nbsp;— 用户库（需手动/一键写入）</li>
     *   <li>{@code /system/etc/security/cacerts/}&nbsp;— 传统系统库（只读分区）</li>
     *   <li>{@code /apex/com.android.conscrypt/cacerts/}&nbsp;— Android 14+ 实际读取的 APEX 库</li>
     *   <li>{@code /data/misc/apexdata/com.android.conscrypt/cacerts/}&nbsp;— <b>可更新证书库：
     *       它一旦非空，Conscrypt 优先读它</b>，所以只覆盖 APEX 是不够的</li>
     * </ul>
     *
     * <p>一次 root 调用查完四处，避免多次 shell 往返。</p>
     *
     * @return {@link #TRUST_SYSTEM} / {@link #TRUST_USER} / {@link #TRUST_NONE}；
     *         无 root 或命令失败时按"用户库是否存在"降级判断。
     */
    public static int certificateTrustLevel(Context context) {
        Path certFile = getResourcePath(context).resolve(CA_CERT_FILE);
        if (!Files.isRegularFile(certFile)) return TRUST_NONE;
        String hash;
        try {
            hash = computeSubjectHashOld(certFile);
        } catch (IOException | CertificateException | NoSuchAlgorithmException e) {
            Timber.w(e, "Failed to compute certificate hash.");
            return TRUST_NONE;
        }
        String name = hash + ".0";
        boolean userStore = isUserCertificateInstalled(context);
        /* 系统库三条路径任一命中即视为系统级；APEX 目录带动态版本号，用 glob 兜住。 */
        String cmd =
                "S=/system/etc/security/cacerts/" + name + "; "
                        + "A=/apex/com.android.conscrypt/cacerts/" + name + "; "
                        + "D=/data/misc/apexdata/com.android.conscrypt/cacerts/" + name + "; "
                        + "if [ -f \"$S\" ] || [ -f \"$A\" ] || [ -f \"$D\" ] "
                        + "|| ls /apex/com.android.conscrypt@*/cacerts/" + name + " >/dev/null 2>&1; "
                        + "then echo TRUST_SYSTEM; else echo TRUST_USER_ONLY; fi";
        try {
            Shell.Result r = Shell.cmd(cmd).exec();
            /*
             * Shell.Result#getOut() 返回的是 List<String>（每行一项），不是单个 String ——
             * 之前按字符串拼接写，编译期就报 "List<String> cannot be converted to String"。
             * 这里逐行匹配，且用全限定类型名，避免为一行代码新增 import。
             */
            java.util.List<String> lines = r.getOut();
            boolean systemHit = false;
            boolean userOnlyHit = false;
            if (lines != null) {
                for (String line : lines) {
                    if (line == null) continue;
                    if (line.contains("TRUST_SYSTEM")) systemHit = true;
                    if (line.contains("TRUST_USER_ONLY")) userOnlyHit = true;
                }
            }
            if (systemHit) return TRUST_SYSTEM;
            if (userOnlyHit) return userStore ? TRUST_USER : TRUST_NONE;
        } catch (Exception e) {
            Timber.w(e, "Trust-level probe failed.");
        }
        return userStore ? TRUST_USER : TRUST_NONE;
    }

    /**
     * Check whether AdAway's CA is installed as a *user* trust anchor by
     * looking directly at the on-disk file Android's KeyChain writes
     * user-installed CA certs to, rather than performing a live HTTPS
     * handshake and hoping network_security_config's per-domain trust
     * anchor override kicks in. See the comment in getWebServerState() for why.
     */
    /**
     * 检查 AdAway CA 是否已安装为"用户"信任锚。
     *
     * 直接检查 KeyChain 写入的证书文件
     * /data/misc/user/0/cacerts-added/<subject_hash_old>.0 是否存在
     * （需要 root 读取），文件名哈希与 OpenSSL c_rehash 一致。
     */
public static boolean isUserCertificateInstalled(Context context) {
        Path certFile = getResourcePath(context).resolve(CA_CERT_FILE);
        if (!Files.isRegularFile(certFile)) return false;
        String hash;
        try {
            hash = computeSubjectHashOld(certFile);
        } catch (IOException | CertificateException | NoSuchAlgorithmException e) {
            Timber.w(e, "Failed to compute certificate hash.");
            return false;
        }
        // Standard AOSP location for KeyChain-installed user CA certs
        // since Android 4.0 (ICS) - readable directly with root, same
        // approach as isSystemCertificateInstalled() above.
        try {
            return Shell.cmd("test -f /data/misc/user/0/cacerts-added/" + hash + ".0")
                        .exec().isSuccess();
        } catch (Exception e) {
            Timber.w(e, "Root shell check for user cert failed.");
            return false;
        }
    }

    /**
     * 返回 CA 证书剩余有效天数（负数=已过期，null=无法读取）。
     * 概览页/设置页据此提示“证书剩余 X 天”。
     */
    @androidx.annotation.Nullable
    public static Long getCertificateDaysLeft(Context context) {
        try {
            Path certFile = getResourcePath(context).resolve(CA_CERT_FILE);
            if (!Files.isRegularFile(certFile)) return null;
            java.security.cert.CertificateFactory cf =
                    java.security.cert.CertificateFactory.getInstance("X.509");
            java.security.cert.X509Certificate cert;
            try (InputStream is = Files.newInputStream(certFile)) {
                cert = (java.security.cert.X509Certificate) cf.generateCertificate(is);
            }
            long now = System.currentTimeMillis();
            return (cert.getNotAfter().getTime() - now) / (24L * 3600 * 1000);
        } catch (Exception e) {
            Timber.w(e, "Failed to read cert validity.");
            return null;
        }
    }

    /**
     * 返回 CA 证书 SHA-256 指纹（冒号分隔大写十六进制），
     * 便于用户在信任库中核对安装的是否为同一证书。
     */
    @androidx.annotation.Nullable
    public static String getCertificateFingerprint(Context context) {
        try {
            Path certFile = getResourcePath(context).resolve(CA_CERT_FILE);
            if (!Files.isRegularFile(certFile)) return null;
            java.security.cert.CertificateFactory cf =
                    java.security.cert.CertificateFactory.getInstance("X.509");
            java.security.cert.X509Certificate cert;
            try (InputStream is = Files.newInputStream(certFile)) {
                cert = (java.security.cert.X509Certificate) cf.generateCertificate(is);
            }
            byte[] der = cert.getEncoded();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(der);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < digest.length; i++) {
                if (i > 0) sb.append(':');
                sb.append(String.format("%02X", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            Timber.w(e, "Failed to compute cert fingerprint.");
            return null;
        }
    }

    /**
     * Check whether AdAway's CA is already present in the system trust store
     * - e.g. via a Magisk "move certificates"-style module promoting an
     * already-installed user cert, since this app no longer attempts a
     * direct root-based system install itself.
     * <p>
     * BUG FIX: this used to check only /system/etc/security/cacerts.
     * Confirmed on-device report: a cert correctly moved to the system
     * store by an external tool still showed as "user" here. Reason:
     * starting Android 14 (and some earlier devices that already received
     * a Conscrypt Mainline module update), the trust store apps actually
     * consult at runtime moved to /apex/com.android.conscrypt/cacerts, a
     * read-only APEX container - /system/etc/security/cacerts is no
     * longer read at all on those devices, even though it still physically
     * exists and even root can still write to it. This is a well-documented
     * platform change (see e.g. httptoolkit.com/blog/android-14-breaks-
     * system-certificate-installation), and it's exactly why this app
     * removed its own root-based *install* attempt earlier - properly
     * injecting into the APEX path requires bind-mounting into every app's
     * Zygote-inherited mount namespace, well beyond a one-shot root shell
     * command. Detection is simpler: just check whichever path this
     * device actually has. Prefer the APEX path when it exists (it's the
     * one that matters on any device that has it), falling back to the
     * legacy /system path for older devices that never had a conscrypt
     * APEX module at all.
     */
    /**
     * 检查 CA 是否已进入"系统"信任库。
     *
     * Android 14+ 实际读取的是 /apex/com.android.conscrypt/cacerts
     * （只读 APEX），旧设备仍是 /system/etc/security/cacerts；
     * 优先检测 APEX 路径，不存在时回退旧路径。
     */
public static boolean isSystemCertificateInstalled(Context context) {
        Path certFile = getResourcePath(context).resolve(CA_CERT_FILE);
        if (!Files.isRegularFile(certFile)) return false;
        String hash;
        try {
            hash = computeSubjectHashOld(certFile);
        } catch (IOException | CertificateException | NoSuchAlgorithmException e) {
            Timber.w(e, "Failed to compute certificate hash.");
            return false;
        }
        try {
            boolean hasApexStore = Shell.cmd("test -d /apex/com.android.conscrypt/cacerts")
                                         .exec().isSuccess();
            String certsDir = hasApexStore
                    ? "/apex/com.android.conscrypt/cacerts/"
                    : "/system/etc/security/cacerts/";
            return Shell.cmd("test -f " + certsDir + hash + ".0").exec().isSuccess();
        } catch (Exception e) {
            Timber.w(e, "Root shell check for system cert failed.");
            return false;
        }
    }

    /**
     * Compute OpenSSL's "subject_hash_old" for a certificate - the legacy
     * c_rehash filename convention ("<hash>.0") the Android system trust
     * store still uses under /system/etc/security/cacerts. It's the first
     * 4 bytes of MD5(DER-encoded subject name), read as a little-endian
     * unsigned 32-bit integer and printed as 8 lowercase hex digits.
     * Reimplemented here in pure Java so this app never depends on an
     * `openssl` CLI binary actually existing on the device.
     */
    /**
     * 计算 OpenSSL subject_hash_old（c_rehash 文件名哈希）。
     *
     * 算法：MD5(DER 编码的 subject DN)，取前 4 字节按
     * 小端序拼成 32 位整数，格式化为 8 位十六进制。
     * 纯 Java 实现，避免依赖设备上的 openssl 二进制。
     */
private static String computeSubjectHashOld(Path certFile)
            throws IOException, CertificateException, NoSuchAlgorithmException {
        X509Certificate cert;
        try (InputStream is = Files.newInputStream(certFile)) {
            cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(is);
        }
        byte[] subjectDer = cert.getSubjectX500Principal().getEncoded();
        byte[] digest = MessageDigest.getInstance("MD5").digest(subjectDer);  // NOSONAR: subject_hash_old 按 OpenSSL/Android 规定就是 MD5(DER subject)，改动会让证书文件名对不上系统
        long hash = (digest[0] & 0xFFL)
                | ((digest[1] & 0xFFL) << 8)
                | ((digest[2] & 0xFFL) << 16)
                | ((digest[3] & 0xFFL) << 24);
        return String.format("%08x", hash);
    }

    public static void copyCertificate(ContextThemeWrapper wrapper, Uri uri) {
        Path certFile = getResourcePath(wrapper).resolve(CA_CERT_FILE);
        if (!Files.isRegularFile(certFile)) {
            Toast.makeText(wrapper, R.string.pref_webserver_certificate_enable_first,
                    Toast.LENGTH_LONG).show();
            return;
        }
        ContentResolver cr = wrapper.getContentResolver();
        try (OutputStream os = cr.openOutputStream(uri)) {
            if (os == null) throw new IOException("Cannot open " + uri);
            Files.copy(certFile, os);
        } catch (IOException e) {
            Timber.w(e, "Failed to copy certificate.");
        }
    }

    /*
     * 设置键后缀（SonarCloud java:S1192）：同一个字面量原本散在三处 —— 写 block_config.json、
     * 读设置、以及 setter 里再写一次。抽成常量后既满足规则，也消掉"改一处漏两处"的风险
     * （这三处必须始终一致，否则开关会在界面显示已开、服务端却读不到）。
     */
    private static final String REPLY_VISIBLE = "visible";
    private static final String REPLY_DEDUP = "dedup";
    private static final String REPLY_RETRY_GUARD = "retry_guard";
    private static final String REPLY_CACHE_REUSE = "cache_reuse";
    private static final String REPLY_CIRCUIT_BREAKER = "circuit_breaker";
    private static final String REPLY_RULE_OVERRIDE = "rule_override";

    private static final Object CONTENT_SETTINGS_LOCK = new Object();

    public static ContentResponseSettings loadContentResponseSettings(Context context) throws IOException {
        synchronized (CONTENT_SETTINGS_LOCK) {
            return ContentResponseSettings.read(getResourcePath(context).resolve(ContentResponseSettings.FILE_NAME).toFile(),
                    context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE).getAll());
        }
    }

    /** The atomically published file is authoritative; preferences mirror legacy public keys. */
    public static ContentResponseSettings.Saved saveContentResponseSettings(Context context,
            ContentResponseSettings settings) throws IOException {
        synchronized (CONTENT_SETTINGS_LOCK) {
            if (settings.enabled(REPLY_RULE_OVERRIDE)) {
                String rules = ContentResponseRules.read(getResourcePath(context).resolve(ContentResponseRules.FILE_NAME).toFile());
                if (ContentResponseRules.validate(rules).isEmpty()) throw new IOException("Save at least one domain response rule first");
            }
            ContentResponseSettings.Saved saved = settings.publish(
                    getResourcePath(context).resolve(ContentResponseSettings.FILE_NAME).toFile(), WebServerControl::reloadConfig);
            SharedPreferences.Editor editor = context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE).edit();
            settings.values().forEach((key, value) -> editor.putBoolean(PREFS_BLOCK_REPLY_PREFIX + key, value));
            editor.putBoolean(PREFS_BLOCK_REPLY_PREFIX + REPLY_CACHE_REUSE, false);
            if (!editor.commit()) Timber.w("Response file saved; legacy preference mirror was not persisted");
            return saved;
        }
    }

    public static String loadContentResponseRules(Context context) throws IOException {
        synchronized (CONTENT_SETTINGS_LOCK) {
            return ContentResponseRules.read(getResourcePath(context).resolve(ContentResponseRules.FILE_NAME).toFile());
        }
    }

    /** Rules are a separate saved document, not part of the configuration-generation acknowledgement. */
    public static String saveContentResponseRules(Context context, String input) throws IOException {
        synchronized (CONTENT_SETTINGS_LOCK) {
            return ContentResponseRules.save(getResourcePath(context).resolve(ContentResponseRules.FILE_NAME).toFile(), input);
        }
    }

    /** Compatibility entry point used at startup; it preserves a previously published settings file. */
    public static void applyBlockReplyConfig(Context context) {
        try { updateContentResponseSettings(context, settings -> settings); }
        catch (IOException error) { Timber.w(error, "Response settings publication failed; keeping previous file"); }
    }

    /** Serialize read/modify/publication across startup and both settings interfaces. */
    public static ContentResponseSettings.Saved updateContentResponseSettings(Context context,
            java.util.function.UnaryOperator<ContentResponseSettings> edit) throws IOException {
        synchronized (CONTENT_SETTINGS_LOCK) {
            return saveContentResponseSettings(context, edit.apply(loadContentResponseSettings(context)));
        }
    }

    private static void setContentResponseSetting(Context context, String key, boolean enabled) {
        try { updateContentResponseSettings(context, settings -> settings.with(key, enabled)); }
        catch (IOException error) { Timber.w(error, "Response settings publication failed; keeping previous file"); }
    }

    /** 当前是否开启「可见型占位」（默认关）。 */
    public static boolean isBlockReplyVisible(Context context) {
        return context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREFS_BLOCK_REPLY_PREFIX + REPLY_VISIBLE, false);
    }

    /**
     * 打开/关闭「可见型占位」并立刻生效。
     *
     * <p>开启后，页面本身 / iframe / 嵌入对象被拦时也返回占位图：用户能一眼看出
     * "这里被拦了"，而不是整片空白或破图。默认关闭，关闭时行为与历史版本完全一致。</p>
     */
    public static void setBlockReplyVisible(Context context, boolean enabled) {
        setContentResponseSetting(context, REPLY_VISIBLE, enabled);
    }

    /** F5：请求去重是否开启（默认关）。 */
    public static boolean isDedupEnabled(Context context) {
        return context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREFS_BLOCK_REPLY_PREFIX + REPLY_DEDUP, false);
    }

    /**
     * 打开/关闭请求去重（默认关）。
     *
     * <p>开启后，同一 (uid, 域) 在一秒滑动窗口内的重复请求返回空 204，包括不同 URI。
     * 这会改变图片、脚本等资源的响应，可能隐藏占位图；不是内容缓存。</p>
     */
    public static void setDedupEnabled(Context context, boolean enabled) {
        setContentResponseSetting(context, REPLY_DEDUP, enabled);
    }

    /** F5：重试护栏是否开启（默认关）。 */
    public static boolean isRetryGuardEnabled(Context context) {
        return context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREFS_BLOCK_REPLY_PREFIX + REPLY_RETRY_GUARD, false);
    }

    /**
     * 打开/关闭重试护栏（默认关）。
     *
     * <p>开启后，同一 uid 在 10 秒内对同一域超过 40 次即判定为风暴，随后 30 秒直接快速
     * 失败并记录日志；冷却结束自动恢复探测。</p>
     */
    public static void setRetryGuardEnabled(Context context, boolean enabled) {
        setContentResponseSetting(context, REPLY_RETRY_GUARD, enabled);
    }

    /** Retired: the legacy shortcut replaced real responses with an empty 204. */
    public static boolean isCacheReuseEnabled(Context context) {
        return false;
    }

    /** Compatibility entry point: old callers can only clear the retired option. */
    public static void setCacheReuseEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(PREFS_BLOCK_REPLY_PREFIX + REPLY_CACHE_REUSE, false).apply();
        applyBlockReplyConfig(context);
    }

    /** F5：按域熔断是否开启（默认关）。 */
    public static boolean isCircuitBreakerEnabled(Context context) {
        return context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREFS_BLOCK_REPLY_PREFIX + REPLY_CIRCUIT_BREAKER, false);
    }

    /**
     * 打开/关闭按域熔断（默认关）。
     *
     * <p>与重试风暴护栏的分工：护栏看"某个应用 × 某个域"，熔断看"整个域" —— 同一个域被
     * 多个应用一起打成死循环时，只有熔断能兜住。</p>
     */
    public static void setCircuitBreakerEnabled(Context context, boolean enabled) {
        setContentResponseSetting(context, REPLY_CIRCUIT_BREAKER, enabled);
    }

    /** F4：按域覆盖响应策略是否开启（默认关）。 */
    public static boolean isRuleOverrideEnabled(Context context) {
        return context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREFS_BLOCK_REPLY_PREFIX + REPLY_RULE_OVERRIDE, false);
    }

    /**
     * 打开/关闭按域覆盖响应策略（默认关）。
     *
     * <p>开启后，服务端会读 &lt;resources&gt;/rule_overrides.txt（一行一条
     * {@code <域> = <状态码>}），命中的域改用指定状态码回答 —— 仍然是"被拦"，
     * 只是回法由用户决定。旧的 unclassified 请求不受影响。</p>
     */
    public static void setRuleOverrideEnabled(Context context, boolean enabled) {
        setContentResponseSetting(context, REPLY_RULE_OVERRIDE, enabled);
    }

    public static Path getResourcePath(Context context) {
        return context.getFilesDir().toPath().resolve(WEB_SERVER_EXECUTABLE);
    }

    // ── Private helpers ──────────────────────────────────────────

    private static synchronized void ensureStaticResources(Context context, Path target) {
        android.content.res.AssetManager am = context.getAssets();
        try {
            if (!Files.isDirectory(target)) Files.createDirectories(target);
            inflateResource(am, "test.html", target);
            /*
             * BUG FIX (usability): this used to require contiguous,
             * zero-padded numbering (img_00, img_01, ...) - deleting one
             * image meant renaming every image after it to close the gap.
             * Scan all assets for anything actually matching the block-
             * image naming pattern instead (any suffix, e.g. img_00.png,
             * img_cat.jpg, img_2024-ad.webp all qualify) and inflate
             * whatever's found - deleting one doesn't touch any other
             * file's name. Matches the equivalent scan_block_images() on
             * the native side.
             *
             * BUG FIX (stale defaults): the old code only inflated a
             * given image when its output file was missing, so updating
             * the bundled assets in a new APK never replaced the images
             * already inflated on a device (overlay install keeps
             * files/webserver). Detect asset changes via a content hash
             * of all bundled block images stored in a version file, and
             * re-inflate (i.e. reset to the new defaults) only when the
             * APK's assets actually differ - user-customized images are
             * untouched as long as the APK itself didn't change.
             */
            String[] assetNames = am.list("");
            if (assetNames != null) {
                String assetsHash = computeBlockImageAssetsHash(am, assetNames);
                Path versionFile = target.resolve(BLOCK_IMAGES_VERSION_FILE);
                String storedHash = Files.isRegularFile(versionFile)
                        ? new String(Files.readAllBytes(versionFile), java.nio.charset.StandardCharsets.UTF_8)
                        : "";
                boolean assetsChanged = !assetsHash.equals(storedHash);
                boolean noInflatedSlots = listBlockImageSlots(target).isEmpty();
                if (assetsChanged || noInflatedSlots) {
                    // Clear any previously inflated (or user-customized)
                    // images so the new defaults are extracted below.
                    for (Path slot : listBlockImageSlots(target)) {
                        Files.deleteIfExists(slot);
                    }
                    for (String assetName : assetNames) {
                        if (BLOCK_IMAGE_ASSET_PATTERN.matcher(assetName).matches()) {
                            inflateBlockImageAsset(am, assetName, target);
                        }
                    }
                    Files.write(versionFile,
                            assetsHash.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            }
        } catch (IOException e) {
            Timber.w(e, "Failed to inflate web server resources.");
        }
        // Delete stale cert (missing SAN / EKU) so server regenerates on next start
        deleteStaleServerCert(target);
    }

    /**
     * Name of the marker file holding the content hash of the bundled
     * block-image assets. Used to detect APK upgrades that changed the
     * default images so they get re-inflated (see ensureStaticResources()).
     */
    private static final String BLOCK_IMAGES_VERSION_FILE = "block_images.version";

    /**
     * Compute a content hash over every bundled block-image asset (file
     * name + bytes). Any change to the image set - new images, edited
     * bytes, renamed/deleted files - produces a different hash, which is
     * how the app knows the defaults changed in a new APK.
     */
    private static String computeBlockImageAssetsHash(
            android.content.res.AssetManager am, String[] assetNames) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        for (String assetName : assetNames) {
            if (!BLOCK_IMAGE_ASSET_PATTERN.matcher(assetName).matches()) continue;
            md.update(assetName.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try (InputStream in = am.open(assetName)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /**
     * Matches any block-placeholder source asset: "img_" + anything +
     * one of the accepted image extensions. No numbering/padding
     * requirement - "img_00.png", "img_cat.jpg", "img_2024-ad.webp" all
     * match.
     */
    private static final java.util.regex.Pattern BLOCK_IMAGE_ASSET_PATTERN =
            java.util.regex.Pattern.compile("^img_.+\\.(?:webp|png|jpe?g)$");

    /**
     * Inflate a single block-placeholder source asset (e.g. "img_00.png",
     * "img_cat.jpg") into the resource directory as "<base name>.webp" -
     * copied as-is if it's already WebP (fast path, byte-for-byte),
     * otherwise decoded and re-encoded once via the same
     * decode-then-Bitmap.CompressFormat.WEBP path already used by the
     * in-app runtime picker (setCustomBlockImage()). Skipped if that
     * output file already exists - ensureStaticResources() only needs to
     * do this once per image, not on every server start.
     */
    private static void inflateBlockImageAsset(android.content.res.AssetManager am, String assetName, Path target)
            throws IOException {
        String baseName = assetName.substring(0, assetName.lastIndexOf('.'));
        Path out = target.resolve(baseName + ".webp");
        if (Files.isRegularFile(out)) return; // already inflated

        try (InputStream in = am.open(assetName)) {
            if (assetName.endsWith(".webp")) {
                Files.copy(in, out);
            } else {
                Bitmap bitmap = BitmapFactory.decodeStream(in);
                if (bitmap == null) {
                    Timber.w("Couldn't decode %s as an image, skipping.", assetName);
                    return;
                }
                try (OutputStream os = Files.newOutputStream(out)) {
                    if (!bitmap.compress(Bitmap.CompressFormat.WEBP, 85, os))
                        throw new IOException("WebP compression failed for " + assetName);
                } finally {
                    bitmap.recycle();
                }
            }
        }
    }

    /**
     * List the currently-inflated block-placeholder images in a resource
     * directory (files matching "img_*.webp", whatever their exact
     * names). Shared by setCustomBlockImage()/resetBlockImagesToDefault()
     * so neither hardcodes a numbering scheme independently of what
     * ensureStaticResources()/scan_block_images() (native side) actually
     * use.
     */
    private static java.util.List<Path> listBlockImageSlots(Path resourceDir) {
        java.util.List<Path> result = new java.util.ArrayList<>();
        if (!Files.isDirectory(resourceDir)) return result;
        try (java.util.stream.Stream<Path> stream = Files.list(resourceDir)) {
            stream.filter(p -> {
                String name = p.getFileName().toString();
                return name.startsWith("img_") && name.endsWith(".webp");
            }).sorted().forEach(result::add);
        } catch (IOException e) {
            Timber.w(e, "Failed to list block image slots.");
        }
        return result;
    }

    private static void deleteStaleServerCert(Path dir) {
        Path certFile = dir.resolve(CA_CERT_FILE);
        if (!Files.isRegularFile(certFile)) return;
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            X509Certificate cert;
            try (InputStream is = Files.newInputStream(certFile)) {
                cert = (X509Certificate) cf.generateCertificate(is);
            }
            boolean hasSan = cert.getSubjectAlternativeNames() != null
                    && !cert.getSubjectAlternativeNames().isEmpty();
            java.util.List<String> eku = cert.getExtendedKeyUsage();
            boolean hasServerAuth = eku != null && eku.contains("1.3.6.1.5.5.7.3.1");
            boolean[] ku = cert.getKeyUsage();
            boolean hasDigitalSig = ku != null && ku[0];

            if (!hasSan || !hasServerAuth || !hasDigitalSig) {
                Timber.d("Stale CA cert detected — deleting for regeneration.");
                Files.deleteIfExists(certFile);
                Files.deleteIfExists(dir.resolve(CA_KEY_FILE));
            }
        } catch (Exception e) {
            Timber.w(e, "Could not inspect cert; deleting for safety.");
            try { Files.deleteIfExists(certFile); Files.deleteIfExists(dir.resolve(CA_KEY_FILE)); }
            catch (IOException ignored) {}
        }
    }

    /**
     * Replace only the primary block-placeholder image (img_00.webp,
     * served by the native web server in place of blocked ads) with a
     * single image the user picked.
     * <p>
     * Decodes whatever format was picked (JPEG/PNG/etc.) and re-encodes it
     * as WEBP before writing, since that's the only format the native
     * server's MIME-type mapping (and file extension it looks for) knows
     * about. Only the first slot is replaced so the remaining default
     * placeholders keep their visual variety - the server picks one
     * image at random per request.
     *
     * @return true if the image was decoded and written successfully.
     */
    public static synchronized boolean setCustomBlockImage(Context context, Uri imageUri) {
        Bitmap bitmap = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream in = context.getContentResolver().openInputStream(imageUri)) {
                if (in == null) return false;
                BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = BlockImageFiles.sampleSize(bounds.outWidth, bounds.outHeight);
            try (InputStream in = context.getContentResolver().openInputStream(imageUri)) {
                if (in == null) return false;
                bitmap = BitmapFactory.decodeStream(in, null, options);
            }
            if (bitmap == null) return false;
            Bitmap.CompressFormat format = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
            Path dir = getResourcePath(context);
            Files.createDirectories(dir);
            java.util.List<Path> slots = listBlockImageSlots(dir);
            Path out = slots.isEmpty() ? dir.resolve("img_00.webp") : slots.get(0);
            final Bitmap decoded = bitmap;
            BlockImageFiles.replace(out, os -> {
                if (!decoded.compress(format, 90, os)) throw new IOException("WebP compression failed");
            });
            return true;
        } catch (IOException | RuntimeException e) {
            Timber.w(e, "Failed to save custom block image");
            return false;
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    /** Restore bundled placeholders without touching certificates or test resources.
     * Stage all defaults before replacing any live file. Each replacement is atomic.
     */
    public static synchronized boolean resetBlockImagesToDefault(Context context) {
        Path dir = getResourcePath(context);
        Path staging = null;
        try {
            Files.createDirectories(dir);
            android.content.res.AssetManager assets = context.getAssets();
            String[] names = assets.list("");
            if (names == null) return false;
            staging = Files.createTempDirectory(dir, ".image-reset-");
            for (String name : names) {
                if (!BLOCK_IMAGE_ASSET_PATTERN.matcher(name).matches()) continue;
                inflateBlockImageAsset(assets, name, staging);
                Path expected = staging.resolve(name.substring(0, name.lastIndexOf('.')) + ".webp");
                if (!Files.isRegularFile(expected) || Files.size(expected) == 0)
                    throw new IOException("Could not restore " + name);
            }
            java.util.List<Path> defaults = listBlockImageSlots(staging);
            if (defaults.isEmpty()) return false;
            java.util.Set<String> keep = new java.util.HashSet<>();
            for (Path image : defaults) {
                String name = image.getFileName().toString();
                Files.move(image, dir.resolve(name), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                keep.add(name);
            }
            for (Path slot : listBlockImageSlots(dir)) {
                if (!keep.contains(slot.getFileName().toString())) Files.deleteIfExists(slot);
            }
            final String hash = computeBlockImageAssetsHash(assets, names);
            BlockImageFiles.replace(dir.resolve(BLOCK_IMAGES_VERSION_FILE),
                    os -> os.write(hash.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            return true;
        } catch (IOException | RuntimeException e) {
            Timber.w(e, "Failed to reset block images");
            return false;
        } finally {
            if (staging != null) {
                try (java.util.stream.Stream<Path> files = Files.list(staging)) {
                    for (Path file : (Iterable<Path>) files::iterator) Files.deleteIfExists(file);
                } catch (IOException e) { Timber.w(e, "Failed to clean staged images"); }
                try { Files.deleteIfExists(staging); }
                catch (IOException e) { Timber.w(e, "Failed to clean image staging directory"); }
            }
        }
    }

    private static void inflateResource(android.content.res.AssetManager am,
                                        String name, Path target) throws IOException {
        // test.html is bundled with the APK. Refresh it on every server start
        // so upgrades do not keep serving an obsolete test page.
        Path out = target.resolve(name);
        try (InputStream in = am.open(name)) {
            Files.copy(in, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
