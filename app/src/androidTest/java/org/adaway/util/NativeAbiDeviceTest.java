package org.adaway.util;

import android.content.Context;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.adaway.BuildConfig;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import static org.junit.Assert.*;

/** Actual packaged executables on a disposable emulator; no root, route or trust-store changes. */
@RunWith(AndroidJUnit4.class)
public class NativeAbiDeviceTest {
    @Test public void packagedGraphicsPathSupportsNativeConicConversion() {
        assertGraphicsPathSupport();
    }

    /** Shared by API30/API35 tests; exercises JNI, including API34+ conic conversion. */
    public static void assertGraphicsPathSupport() {
        android.graphics.Path path = new android.graphics.Path();
        path.addOval(1f, 2f, 101f, 52f, android.graphics.Path.Direction.CW);
        for (androidx.graphics.path.PathIterator.ConicEvaluation evaluation :
                androidx.graphics.path.PathIterator.ConicEvaluation.values()) {
            androidx.graphics.path.PathIterator iterator = new androidx.graphics.path.PathIterator(path, evaluation, 0.25f);
            int commands = 0, conics = 0, quadratics = 0;
            float[] points = new float[8];
            while (iterator.hasNext()) {
                assertTrue("Native path iterator did not terminate", ++commands < 1000);
                androidx.graphics.path.PathSegment.Type type = iterator.next(points, 0);
                if (type == androidx.graphics.path.PathSegment.Type.Conic) conics++;
                if (type == androidx.graphics.path.PathSegment.Type.Quadratic) quadratics++;
                for (float point : points) assertTrue("Native conversion returned invalid coordinates", Float.isFinite(point));
            }
            assertTrue(commands >= 6);
            if (evaluation == androidx.graphics.path.PathIterator.ConicEvaluation.AsConic) assertTrue(conics >= 4);
            else { assertEquals(0, conics); assertTrue(quadratics >= 4); }
        }
    }

    @Test public void networkPolicyAllowsBothLoopbacksAndKeepsPublicHttpDisabled() {
        android.security.NetworkSecurityPolicy policy = android.security.NetworkSecurityPolicy.getInstance();
        assertTrue(policy.isCleartextTrafficPermitted("127.0.0.1"));
        assertTrue(policy.isCleartextTrafficPermitted("::1"));
        assertFalse(policy.isCleartextTrafficPermitted("198.51.100.1"));
    }

    private static int port(Set<Integer> used) throws Exception {
        for (;;) try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int candidate = socket.getLocalPort();
            if (used.add(candidate)) return candidate;
        }
    }

    private static org.json.JSONObject readJson(OkHttpClient client, int stats, String path) throws Exception {
        try (Response response = client.newCall(new Request.Builder()
                .url("http://127.0.0.1:" + stats + path).build()).execute()) {
            assertEquals("Management read failed: " + path, 200, response.code());
            assertNotNull(response.body());
            return new org.json.JSONObject(response.body().string());
        }
    }

    private static void counterDelta(org.json.JSONObject before, org.json.JSONObject after,
            long requests, long blocks) throws Exception {
        assertEquals("Web request accounting", requests,
                after.getLong("total_requests") - before.getLong("total_requests"));
        assertEquals("Local policy accounting", blocks,
                after.getLong("total_blocked") - before.getLong("total_blocked"));
    }

    /** Real packaged service, not reconstructed response/classification functions. */
    private static void verifyResponseEvidence(OkHttpClient client, File resources, int http,
            int stats, byte[] image, ContentResponseSettings policy) throws Exception {
        File config = new File(resources, ContentResponseSettings.FILE_NAME);
        org.json.JSONObject before = readJson(client, stats, "/internal-stats");
        String etag = null;
        assertTrue(policy.with("visible", true).publish(config,
                generation -> WebServerControl.reloadConfig(generation, stats)).confirmed);
        for (String host : new String[]{"127.0.0.1", "[::1]"}) {
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://" + host + ":" + http + "/")
                    .header("Accept", "text/html").header("Sec-Fetch-Dest", "document").build()).execute()) {
                assertEquals("Browser document must reach the same placeholder path", 200, response.code());
                assertEquals("image/webp", response.header("Content-Type"));
                assertNotNull(response.body()); assertArrayEquals(image, response.body().bytes());
                etag = response.header("ETag");
            }
        }
        org.json.JSONObject after = readJson(client, stats, "/internal-stats");
        counterDelta(before, after, 2, 2);
        assertEquals("Visible placeholders must not double-count the other category",
                before.getLong("blocked_other"), after.getLong("blocked_other"));
        assertEquals(2, after.getLong("blocked_images") - before.getLong("blocked_images"));
        assertNotNull("Actual placeholder must expose a cache validator", etag);
        before = after;
        for (String host : new String[]{"127.0.0.1", "[::1]"}) {
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://" + host + ":" + http + "/cached.png")
                    .header("If-None-Match", etag).build()).execute()) {
                assertEquals("Conditional placeholder response", 304, response.code());
            }
        }
        after = readJson(client, stats, "/internal-stats"); counterDelta(before, after, 2, 2);
        // Diagnostic receipts and polling must not manufacture traffic.
        before = after;
        assertTrue(ListenerArrivalCheck.received("127.0.0.1", http, "evidence.native.invalid"));
        assertTrue(ListenerArrivalCheck.received("::1", http, "evidence.native.invalid"));
        readJson(client, stats, "/internal-stats");
        after = readJson(client, stats, "/internal-stats"); counterDelta(before, after, 0, 0);
        before = after;
        for (String host : new String[]{"127.0.0.1", "[::1]"}) {
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://" + host + ":" + http + "/evidence-preflight")
                    .method("OPTIONS", null).header("Access-Control-Request-Method", "POST").build()).execute()) {
                assertEquals(204, response.code());
            }
        }
        after = readJson(client, stats, "/internal-stats"); counterDelta(before, after, 2, 0);
        org.json.JSONObject preflight = readJson(client, stats,
                "/internal-qlog?filterVersion=1&offset=0&limit=5&action=2&q=evidence-preflight");
        assertEquals(2, preflight.getInt("total"));
        for (int i = 0; i < 2; i++) assertEquals(204, preflight.getJSONArray("entries").getJSONObject(i).getInt("status"));
        before = after;
        assertTrue(policy.with("images", false).publish(config,
                generation -> WebServerControl.reloadConfig(generation, stats)).confirmed);
        try (Response response = client.newCall(new Request.Builder()
                .url("http://[::1]:" + http + "/evidence-old-needle.png?private=not-recorded").build()).execute()) {
            assertEquals(204, response.code());
        }
        for (int i = 0; i < 320; i++) {
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://127.0.0.1:" + http + "/evidence-new-" + i + ".png").build()).execute()) {
                assertEquals(204, response.code());
            }
        }
        org.json.JSONObject page = readJson(client, stats,
                "/internal-qlog?filterVersion=1&offset=0&limit=1&family=6&action=1&q=EVIDENCE-OLD-NEEDLE");
        assertEquals(1, page.getInt("filterVersion"));
        assertEquals("Matching history beyond page one was hidden", 1, page.getInt("total"));
        assertTrue(page.getInt("retainedTotal") > 300);
        assertTrue(page.getString("queryKey").matches("[0-9a-f]{64}"));
        org.json.JSONObject row = page.getJSONArray("entries").getJSONObject(0);
        assertEquals(6, row.getInt("family")); assertEquals(204, row.getInt("status"));
        assertEquals("/evidence-old-needle.png", row.getString("path"));
        assertTrue(row.getString("sequence").matches("[0-9]{1,20}"));
        assertFalse("Query values must never enter retained paths", row.toString().contains("not-recorded"));
        after = readJson(client, stats, "/internal-stats"); counterDelta(before, after, 321, 321);
        assertTrue(policy.publish(config, generation -> WebServerControl.reloadConfig(generation, stats)).confirmed);
        // A missing image is not a successful rendered placeholder, even if policy chose it.
        File picture = new File(resources, "img_01.webp"); assertTrue(picture.delete());
        try {
            for (String host : new String[]{"127.0.0.1", "[::1]"}) {
                try (Response response = client.newCall(new Request.Builder()
                        .url("http://" + host + ":" + http + "/missing-image.png").build()).execute()) {
                    assertEquals(404, response.code());
                }
            }
        } finally { Files.write(picture.toPath(), image); }
        page = readJson(client, stats,
                "/internal-qlog?filterVersion=1&offset=0&limit=5&q=missing-image.png");
        assertEquals(2, page.getInt("total"));
        for (int i = 0; i < 2; i++) assertEquals(404, page.getJSONArray("entries").getJSONObject(i).getInt("status"));
        System.out.println("Actual native evidence: v4/v6 browser bytes, single-count visible responses, 304, "
                + "diagnostic exclusion, retained-history filtering, missing-image status passed");
    }

    @Test public void packagedX86ExecutablesServeRealDualStackImagesAndTrustedTls() throws Exception {
        assertEquals("This job must build real x86 natives, not omit the webserver", "x86_64", BuildConfig.NATIVE_ABI);
        Context context = ApplicationProvider.getApplicationContext();
        File resources = new File(context.getCacheDir(), "native-abi-" + UUID.randomUUID());
        assertTrue(resources.mkdir());
        byte[] image;
        try (InputStream input = context.getAssets().open("img_01.webp")) {
            java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = input.read(buffer)) != -1;) output.write(buffer, 0, n);
            image = output.toByteArray();
        }
        assertEquals(109828, image.length);
        Files.write(new File(resources, "img_01.webp").toPath(), image);
        Files.write(new File(resources, "test.html").toPath(), "native ABI fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        File library = new File(context.getApplicationInfo().nativeLibraryDir);
        // Use the same selected-ABI guard as the app's real launch and listener-probe paths.
        NativeServerExecutable.verify(new File(library, "libwebserver_exec.so"), BuildConfig.NATIVE_ABI);
        File captureLog = new File(resources, "tcpdump.log");
        Process capture = new ProcessBuilder(new File(library, "libtcpdump_exec.so").getAbsolutePath(), "--version")
                .redirectErrorStream(true).redirectOutput(captureLog).start();
        try {
            assertTrue("Packaged tcpdump did not exit", capture.waitFor(5, TimeUnit.SECONDS));
            assertEquals("Packaged tcpdump failed to load", 0, capture.exitValue());
        } finally { if (capture.isAlive()) capture.destroyForcibly(); }
        Set<Integer> ports = new HashSet<>();
        int http = port(ports), https = port(ports), stats = port(ports);
        File log = new File(resources, "server.log");
        Process server = new ProcessBuilder(new File(library, "libwebserver_exec.so").getAbsolutePath(),
                "--resources", resources.getAbsolutePath(), "--http-port", Integer.toString(http),
                "--https-port", Integer.toString(https), "--stats-port", Integer.toString(stats),
                "--listen-ipv4", "127.0.0.1", "--listen-ipv6", "::1")
                .redirectErrorStream(true).redirectOutput(log).start();
        OkHttpClient client = WebServerNet.newLocalClient().newBuilder()
                .callTimeout(2, TimeUnit.SECONDS).build();
        try {
            boolean ready = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            while (System.nanoTime() < deadline && server.isAlive()) {
                try (Response response = client.newCall(new Request.Builder()
                        .url("http://127.0.0.1:" + stats + "/internal-stats").build()).execute()) {
                    if (response.code() == 200) { ready = true; break; }
                } catch (java.io.IOException retry) { Thread.sleep(50); }
            }
            if (!ready) fail("Actual native server failed startup: " + new String(Files.readAllBytes(log.toPath()), java.nio.charset.StandardCharsets.UTF_8));
            // Inject only DNS answers; selection, host-preserving HTTP exchange and native nonce
            // handler are production code. Duplicated A rows must not hide the real AAAA path.
            String[] answers = new String[21];
            java.util.Arrays.fill(answers, "127.0.0.1"); answers[20] = "::1";
            java.util.List<String> observed = new java.util.ArrayList<>();
            String domainReport = ListenerArrivalCheck.domainResult(
                    new ListenerSettings("127.0.0.1", "::1", http, https), "arrival.native-abi.invalid",
                    domain -> answers, (address, port) -> {
                        observed.add(address);
                        return ListenerArrivalCheck.received(address, port, "arrival.native-abi.invalid");
                    }, address -> InetAddress.getByName(address).isLoopbackAddress());
            assertEquals("Duplicate DNS rows hid a native listener: " + domainReport, 2, observed.size());
            assertTrue(observed.stream().anyMatch(address -> address.indexOf(':') >= 0));
            assertTrue(observed.stream().anyMatch(address -> address.indexOf(':') < 0));
            assertEquals("Both real HTTP exchanges must carry a fresh native receipt: " + domainReport,
                    2, domainReport.split("HTTP 请求已到达 AdAway", -1).length - 1);
            for (String host : new String[]{"127.0.0.1", "[::1]"}) {
                for (int i = 0; i < 2; i++) try (Response response = client.newCall(new Request.Builder()
                        .url("http://" + host + ":" + http + "/tile.png")
                        .header("Host", "ads.native-abi.invalid").build()).execute()) {
                    assertEquals(200, response.code());
                    assertNotNull(response.body());
                    assertEquals("image/webp", response.header("Content-Type"));
                    assertArrayEquals(image, response.body().bytes());
                }
            }
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType()); trust.load(null);
            try (InputStream input = Files.newInputStream(new File(resources, "localhost-2410.crt").toPath())) {
                trust.setCertificateEntry("isolated-server", CertificateFactory.getInstance("X.509").generateCertificate(input));
            }
            TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            managers.init(trust);
            SSLContext tls = SSLContext.getInstance("TLS"); tls.init(null, managers.getTrustManagers(), null);
            for (String ip : new String[]{"127.0.0.1", "::1"}) {
                ListenerTlsCheck.Result receipt = ListenerTlsCheck.check(ip, https, "localhost", address -> true, tls.getSocketFactory());
                assertEquals(ip + ": native OpenSSL failed encrypted receipt", ListenerTlsCheck.State.RECEIPT, receipt.state);
            }
            ContentResponseSettings policy = ContentResponseSettings.fromPreferences(java.util.Collections.emptyMap());
            File config = new File(resources, ContentResponseSettings.FILE_NAME);
            ContentResponseSettings.Saved saved = policy.with("images", false).publish(config,
                    generation -> WebServerControl.reloadConfig(generation, stats));
            assertTrue("Production control must acknowledge exactly the published generation", saved.confirmed);
            for (String host : new String[]{"127.0.0.1", "[::1]"}) {
                try (Response response = client.newCall(new Request.Builder()
                        .url("http://" + host + ":" + http + "/tile.png")
                        .header("Host", "ads.native-abi.invalid").build()).execute()) {
                    assertEquals("Published image-off policy did not reach native server", 204, response.code());
                }
            }
            Files.write(config.toPath(), "{\"reply_images\":2}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertFalse("Damaged config must not acknowledge another generation", WebServerControl.reloadConfig(saved.generation, stats));
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://127.0.0.1:" + http + "/tile.png")
                    .header("Host", "ads.native-abi.invalid").build()).execute()) {
                assertEquals("Rejected config must preserve the last running policy", 204, response.code());
            }
            ContentResponseSettings.Saved restored = policy.publish(config, generation -> WebServerControl.reloadConfig(generation, stats));
            assertTrue(restored.confirmed);
            File exemptions = new File(resources, "domain_allowlist.txt");
            Files.write(exemptions.toPath(), "allowed.test\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertTrue(WebServerControl.reloadConfig(restored.generation, stats));
            org.json.JSONObject observedRules = readJson(client, stats, "/internal-rule-state?host=allowed.test");
            assertEquals("allowed.test", observedRules.getString("host"));
            assertTrue(observedRules.getLong("allow_generation") > 0);
            assertTrue(observedRules.getBoolean("allow_match"));
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://127.0.0.1:" + http + "/internal-rule-state?host=allowed.test").build()).execute()) {
                assertEquals(403, response.code());
            }
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://127.0.0.1:" + stats + "/internal-rule-state?host=allowed.test")
                    .header("Origin", "https://example.test").build()).execute()) {
                assertEquals(403, response.code());
            }
            Files.write(exemptions.toPath(), "bad..test\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertFalse("Rejected domain exemptions must not ACK config reload", WebServerControl.reloadConfig(restored.generation, stats));
            Files.write(exemptions.toPath(), "allowed.test\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertTrue("Valid exemption replacement must recover", WebServerControl.reloadConfig(restored.generation, stats));
            assertTrue(exemptions.delete());
            assertTrue(WebServerControl.reloadConfig(restored.generation, stats));
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://127.0.0.1:" + http + "/control")
                    .post(new FormBody.Builder().add("cmd", "shutdown").build()).build()).execute()) {
                assertEquals("Response port must reject control commands", 403, response.code());
            }
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://127.0.0.1:" + stats + "/control")
                    .header("Origin", "https://ads.native-abi.invalid")
                    .post(new FormBody.Builder().add("cmd", "shutdown").build()).build()).execute()) {
                assertEquals("Web origins must not control the server", 403, response.code());
            }
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://127.0.0.1:" + stats + "/tile.png").build()).execute()) {
                assertEquals("Management port must not serve arbitrary resources", 404, response.code());
            }
            // Read the actual server log endpoint, not a reconstructed pure-function result.
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://127.0.0.1:" + stats + "/internal-qlog?offset=0&limit=100").build()).execute()) {
                assertEquals(200, response.code());
                assertNotNull(response.body());
                org.json.JSONArray entries = new org.json.JSONObject(response.body().string()).getJSONArray("entries");
                boolean denied = false, image4 = false, image6 = false, noContent = false;
                for (int i = 0; i < entries.length(); i++) {
                    org.json.JSONObject entry = entries.getJSONObject(i);
                    String path = entry.getString("path");
                    if (path.equals("/control") && entry.getInt("action") == 3 && entry.getInt("status") == 403) denied = true;
                    if (path.equals("/tile.png") && entry.getInt("action") == 1) {
                        if (entry.getInt("status") == 200) {
                            if (entry.getInt("family") == 4) image4 = true;
                            if (entry.getInt("family") == 6) image6 = true;
                        }
                        if (entry.getInt("status") == 204) noContent = true;
                    }
                }
                assertTrue("Refused controls must remain access-denied, not placeholder success", denied);
                assertTrue("Actual IPv4 image response metadata missing", image4);
                assertTrue("Actual IPv6 image response metadata missing", image6);
                assertTrue("Policy-off response must record its actual 204", noContent);
            }
            verifyResponseEvidence(client, resources, http, stats, image, policy);
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://127.0.0.1:" + stats + "/control")
                    .post(new FormBody.Builder().add("cmd", "shutdown").build()).build()).execute()) {
                assertEquals(200, response.code());
            }
            assertTrue("Actual native server failed normal shutdown", server.waitFor(5, TimeUnit.SECONDS));
            assertEquals(0, server.exitValue());
        } finally {
            if (server.isAlive()) { server.destroy(); if (!server.waitFor(2, TimeUnit.SECONDS)) server.destroyForcibly(); }
            client.dispatcher().executorService().shutdown(); client.connectionPool().evictAll();
        }
    }
}
