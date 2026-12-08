import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SOHAN REAL SERVER-SIDE CHROMIUM 156 ENGINE v13.0-ULTRAMAX-60FPS
 * - True Bidirectional RFC-6455 WebSocket (/api/chrome/ws) -> Zero HTTP Overhead, TCP_NODELAY!
 * - Scroll-Sequence Ack Header for Client-Side 120Hz Zero-Lag Touch Prediction!
 * - Browser-Level CDP WebSocket (/devtools/browser/...) -> 100% Working File/APK/ZIP/Video Downloads!
 * - Live Network Media/APK/Stream Sniffer (Network.responseReceived) + Cookie Export for 16x Leecher!
 * - Dynamic Phone Full-Screen Aspect-Ratio Viewport Sync (Zero Black Bars)!
 * CREATED BY SOHAN
 */
public class CloudChromeController {

    public interface DownloadHook {
        void onDownloadStart(String guid, String url, String suggestedFilename);
        void onDownloadProgress(String guid, long receivedBytes, long totalBytes, String state, String completedFilePath);
    }

    public static class DetectedMedia {
        public final String url;
        public final String mime;
        public final String name;
        public final long sizeBytes;

        public DetectedMedia(String url, String mime, String name, long sizeBytes) {
            this.url = url;
            this.mime = mime;
            this.name = name;
            this.sizeBytes = sizeBytes;
        }
    }

    private static final int CDP_PORT = 9222;
    private static final String BASE_HOME = Files.isWritable(Paths.get("/home/user"))
            ? "/home/user" : System.getProperty("user.home", "/tmp");
    private static final Path HOME_HTML_PATH = Paths.get("/tmp/sohan_chrome_home.html");
    private static final Path PROFILE_DIR = Paths.get(BASE_HOME, "sohan_engine", "chrome_profile");
    private static final Path CACHE_DIR = Paths.get("/tmp/sohan_chrome_cache");
    private static final Path VAULT_DIR = Paths.get(BASE_HOME, "CloudVault");

    private static final String MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9 Pro XL) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    private static final String DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private final HttpClient httpClient;
    private final ExecutorService pool;
    private final DownloadHook downloadHook;

    private volatile Process chromiumProc;
    private volatile WebSocket browserWs; // Root /devtools/browser/... WS for 100% reliable downloads!
    private volatile WebSocket cdpWs;     // Active tab /devtools/page/... WS
    private volatile String attachedTargetId = "";

    private volatile boolean desktopMode = false;
    private volatile int vpWidth = 412;
    private volatile int vpHeight = 820;
    private volatile double clientAspectRatio = 820.0 / 412.0;

    private final Object frameMonitor = new Object();
    private volatile byte[] latestFrameBytes = new byte[0];
    private volatile String latestFrameMime = "image/webp";

    // ---- v13.1 Adaptive Stream Profile (client controlled) ----
    private volatile int screencastQuality = 52;
    private volatile int screencastNthFrame = 2;   // ~30fps
    private volatile int captureQuality = 80;

    // ---- v13.2 Bandwidth Governor (anti-buffering) ----
    private final java.util.concurrent.atomic.AtomicLong streamBytesSent = new java.util.concurrent.atomic.AtomicLong();
    private volatile double measuredClientMbps = 0.0;
    private volatile boolean governorEnabled = true;
    private volatile boolean governorStarted = false;
    private volatile int pageScrollY = 0;
    private int govBestQuality = 62;
    private int govWorstQuality = 62;
    private final AtomicLong latestFrameSeq = new AtomicLong(0L);
    private final AtomicLong latestAckScrollSeq = new AtomicLong(0L);
    private volatile long frameScrollAckSnapshot = 0L;

    private volatile long lastClientPollMs = 0L;
    private volatile long lastInputActionMs = 0L;
    private volatile boolean hdSettledFrameDone = true;

    private volatile String currentUrl = "sohan://home";
    private volatile String currentTitle = "SOHAN UltraChrome";
    private volatile int tabCount = 1;
    private volatile String recentDownloadName = "";
    private volatile long recentDownloadAtMs = 0L;
    private final ConcurrentHashMap<String, String> guidToName = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> guidStartNs = new ConcurrentHashMap<>();

    // Live network-sniffed video/audio/APK/archive streams on current page
    private final CopyOnWriteArrayList<DetectedMedia> detectedMediaList = new CopyOnWriteArrayList<>();

    // Active Android WebSocket clients for instant push notifications
    private final CopyOnWriteArrayList<WsClientSink> wsClients = new CopyOnWriteArrayList<>();

    private final AtomicInteger cmdIdSeq = new AtomicInteger(10);
    private final ConcurrentHashMap<Integer, CompletableFuture<String>> pendingCalls = new ConcurrentHashMap<>();
    private final AtomicBoolean screenshotInFlight = new AtomicBoolean(false);

    static class WsClientSink {
        final Socket socket;
        final OutputStream out;
        final Object writeLock = new Object();
        volatile boolean closed = false;

        WsClientSink(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        void sendText(String utf8) {
            if (closed) return;
            byte[] payload = utf8.getBytes(StandardCharsets.UTF_8);
            sendFrame(0x81, payload);
        }

        void sendBinary(byte[] payload) {
            if (closed) return;
            sendFrame(0x82, payload);
        }

        private void sendFrame(int firstByte, byte[] payload) {
            synchronized (writeLock) {
                if (closed) return;
                try {
                    int len = payload.length;
                    out.write(firstByte);
                    if (len <= 125) {
                        out.write(len);
                    } else if (len <= 65535) {
                        out.write(126);
                        out.write((len >> 8) & 0xFF);
                        out.write(len & 0xFF);
                    } else {
                        out.write(127);
                        for (int s = 56; s >= 0; s -= 8) {
                            out.write((int) (((long) len >> s) & 0xFF));
                        }
                    }
                    out.write(payload);
                    out.flush();
                } catch (IOException e) {
                    closeQuietly();
                }
            }
        }

        void closeQuietly() {
            closed = true;
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    public CloudChromeController(ExecutorService sharedPool, DownloadHook hook) {
        this.pool = sharedPool;
        this.downloadHook = hook;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .executor(sharedPool)
                .build();
        writeHomeHtml();
        startSmartSharpenerLoop();
        sharedPool.submit(this::ensureReady);
    }

    private void writeHomeHtml() {
        try {
            String html = "<!DOCTYPE html><html><head><meta charset='utf-8'/>" +
                    "<meta name='viewport' content='width=device-width,initial-scale=1'/>" +
                    "<title>SOHAN UltraChrome</title>" +
                    "<style>" +
                    "*{box-sizing:border-box}body{margin:0;background:linear-gradient(165deg,#040814,#061E1B);color:#F8FAFC;font-family:'Noto Sans Bengali',system-ui,sans-serif;padding:14px;min-height:100vh}" +
                    ".top{text-align:center;margin:4px 0 12px}" +
                    ".top h1{margin:0;font-size:22px;color:#34D399}" +
                    ".badge{display:inline-block;margin-top:5px;background:#064E3B;color:#A7F3D0;border:1px solid #10B981;border-radius:20px;padding:3px 11px;font-size:11px;font-weight:700}" +
                    "form{display:flex;background:#0F172A;border:2px solid #10B981;border-radius:26px;padding:4px 5px 4px 14px;margin-bottom:13px;box-shadow:0 5px 18px rgba(16,185,129,0.22)}" +
                    "input{flex:1;background:transparent;border:0;color:#fff;font-size:14.5px;outline:none}" +
                    "button{background:#10B981;color:#03140E;border:0;border-radius:20px;padding:9px 16px;font-weight:800;font-size:13.5px;cursor:pointer}" +
                    ".sec{font-size:11.5px;color:#94A3B8;font-weight:700;margin:9px 2px 7px}" +
                    ".grid{display:grid;grid-template-columns:repeat(4,1fr);gap:8px}" +
                    ".tile{display:block;background:#0F172A;border:1px solid #1E293B;border-radius:13px;padding:10px 3px;text-align:center;text-decoration:none;color:#E2E8F0;font-size:10.8px;font-weight:700}" +
                    ".tile.soc{border-color:#0EA5E9;background:#082038}" +
                    ".tile.hi{border-color:#10B981;background:#08261F}" +
                    ".tile.dl{border-color:#A855F7;background:#1B1033}" +
                    ".ic{font-size:21px;display:block;margin-bottom:4px}" +
                    ".foot{margin-top:12px;background:#0B1324;border:1px solid #0284C7;border-radius:12px;padding:10px;font-size:11.3px;color:#CBD5E1;line-height:1.45}" +
                    "</style></head><body>" +
                    "<div class='top'><h1>⚡ SOHAN UltraChrome v13</h1>" +
                    "<span class='badge'>🔥 WebSocket 120Hz Zero-Lag + ফুলস্ক্রিন + অটো ডাউনলোড</span></div>" +
                    "<form action='https://www.google.com/search' method='get'>" +
                    "<input name='q' placeholder='Google সার্চ বা যেকোনো ওয়েবসাইট...'/>" +
                    "<button type='submit'>সার্চ</button></form>" +
                    "<div class='sec'>📱 সুপার-স্মুথ সোশ্যাল মিডিয়া ও ভিডিও:</div>" +
                    "<div class='grid'>" +
                    "<a class='tile soc' href='https://m.facebook.com/'><span class='ic'>📘</span>Facebook</a>" +
                    "<a class='tile soc' href='https://m.youtube.com/'><span class='ic'>▶️</span>YouTube</a>" +
                    "<a class='tile soc' href='https://www.instagram.com/'><span class='ic'>📸</span>Instagram</a>" +
                    "<a class='tile soc' href='https://www.tiktok.com/'><span class='ic'>🎵</span>TikTok</a>" +
                    "<a class='tile soc' href='https://x.com/'><span class='ic'>𝕏</span>Twitter / X</a>" +
                    "<a class='tile soc' href='https://www.reddit.com/'><span class='ic'>💬</span>Reddit</a>" +
                    "<a class='tile soc' href='https://www.prothomalo.com/'><span class='ic'>📰</span>প্রথম আলো</a>" +
                    "<a class='tile soc' href='https://www.google.com/'><span class='ic'>🔎</span>Google</a>" +
                    "</div>" +
                    "<div class='sec'>⬇️ APK / গেম / মুভি ডাউনলোড ও গিগাবিট স্পিড টেস্ট:</div>" +
                    "<div class='grid'>" +
                    "<a class='tile dl' href='https://en.uptodown.com/android'><span class='ic'>📲</span>Uptodown APK</a>" +
                    "<a class='tile dl' href='https://www.apkmirror.com/'><span class='ic'>📦</span>APKMirror</a>" +
                    "<a class='tile dl' href='https://f-droid.org/en/packages/'><span class='ic'>🤖</span>F-Droid Apps</a>" +
                    "<a class='tile dl' href='https://www.pexels.com/videos/'><span class='ic'>🎬</span>4K Videos</a>" +
                    "<a class='tile hi' href='https://openspeedtest.com/Get-widget.php?Run=1'><span class='ic'>🚀</span>SpeedTest</a>" +
                    "<a class='tile hi' href='https://librespeed.org/'><span class='ic'>⚡</span>LibreSpeed</a>" +
                    "<a class='tile hi' href='https://www.speedtest.net/'><span class='ic'>🎯</span>Ookla</a>" +
                    "<a class='tile hi' href='https://ipinfo.io/json'><span class='ic'>🔍</span>Server IP</a>" +
                    "</div>" +
                    "<div class='foot'>💡 <b>ফুলস্ক্রিন ও জুম:</b> উপরের <b>⛶</b> বাটনে চাপলেই সম্পূর্ণ ফুলস্ক্রিন হয়ে যাবে, দুই আঙুলে পিঞ্চ করে জুম করতে পারবেন, আর যেকোনো APK/ZIP/MP4 ডাউনলোডে চাপ দিলেই সোজা ফোনের <b>Downloads</b>-এ নেমে যাবে!</div>" +
                    "</body></html>";
            Files.write(HOME_HTML_PATH, html.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    public synchronized boolean ensureReady() {
        try {
            if (chromiumProc == null || !chromiumProc.isAlive()) {
                bootChromiumProcess();
            }
            if (browserWs == null || browserWs.isOutputClosed() || browserWs.isInputClosed()) {
                attachBrowserRootWs();
            }
            if (cdpWs == null || cdpWs.isOutputClosed() || cdpWs.isInputClosed()) {
                attachToActivePageTarget(null);
            }
            return cdpWs != null;
        } catch (Exception e) {
            System.err.println("[CloudChrome] ensureReady error: " + e.getMessage());
            return false;
        }
    }

    private void bootChromiumProcess() throws Exception {
        Files.createDirectories(PROFILE_DIR);
        Files.createDirectories(CACHE_DIR);
        Files.createDirectories(VAULT_DIR);
        try { Files.deleteIfExists(PROFILE_DIR.resolve("SingletonLock")); } catch (Exception ignored) {}
        try { Files.deleteIfExists(PROFILE_DIR.resolve("SingletonCookie")); } catch (Exception ignored) {}
        try { Files.deleteIfExists(PROFILE_DIR.resolve("SingletonSocket")); } catch (Exception ignored) {}

        String bin = "chromium";
        for (String cand : new String[]{"/usr/bin/google-chrome-stable", "/usr/bin/google-chrome",
                "/usr/bin/chromium", "/usr/bin/chromium-browser"}) {
            if (Files.isExecutable(Paths.get(cand))) {
                bin = cand;
                break;
            }
        }
        ProcessBuilder pb = new ProcessBuilder(
                bin,
                "--headless=new",
                "--no-sandbox",
                "--disable-setuid-sandbox",
                "--disable-dev-shm-usage",
                "--enable-quic",
                "--num-raster-threads=4",
                "--enable-gpu-rasterization",
                "--ignore-gpu-blocklist",
                "--enable-zero-copy",
                "--disable-background-timer-throttling",
                "--disable-renderer-backgrounding",
                "--disable-backgrounding-occluded-windows",
                "--disable-ipc-flooding-protection",
                "--disable-popup-blocking",
                "--safebrowsing-disable-download-protection",
                "--renderer-process-limit=4",
                "--aggressive-cache-discard",
                "--disk-cache-dir=" + CACHE_DIR.toString(),
                "--disk-cache-size=268435456",
                "--enable-features=NetworkServiceInProcess2,ParallelDownloading,BackForwardCache,CanvasOopRasterization",
                "--remote-debugging-port=" + CDP_PORT,
                "--remote-allow-origins=*",
                "--user-data-dir=" + PROFILE_DIR.toString(),
                "--window-size=" + vpWidth + "," + vpHeight,
                "--autoplay-policy=no-user-gesture-required",
                "--disable-blink-features=AutomationControlled",
                "--no-first-run",
                "--no-default-browser-check",
                "--user-agent=" + MOBILE_UA,
                "file://" + HOME_HTML_PATH.toString()
        );
        pb.redirectErrorStream(true);
        chromiumProc = pb.start();
        final Process pRef = chromiumProc;
        pool.submit(() -> {
            try (InputStream in = pRef.getInputStream()) {
                byte[] buf = new byte[4096];
                while (in.read(buf) != -1) { /* drain */ }
            } catch (Exception ignored) {}
        });

        for (int i = 0; i < 32; i++) {
            try {
                String list = cdpHttpGet("http://127.0.0.1:" + CDP_PORT + "/json/version");
                if (list.contains("\"webSocketDebuggerUrl\"")) {
                    System.out.println("[CloudChrome v13.0] UltraMax Chromium 156 READY on 127.0.0.1:" + CDP_PORT);
                    return;
                }
            } catch (Exception ignored) {}
            Thread.sleep(160);
        }
    }

    /**
     * Connects to Browser-Level CDP WebSocket (/devtools/browser/...) so ALL downloads
     * across ALL tabs, iframes, redirects, and popups emit Browser.downloadWillBegin/Progress!
     */
    private synchronized void attachBrowserRootWs() {
        try {
            String ver = cdpHttpGet("http://127.0.0.1:" + CDP_PORT + "/json/version");
            String bwsUrl = jsonStr(ver, "webSocketDebuggerUrl");
            if (bwsUrl.isEmpty()) return;

            if (browserWs != null) {
                try { browserWs.abort(); } catch (Exception ignored) {}
                browserWs = null;
            }

            final StringBuilder bFrag = new StringBuilder(16384);
            browserWs = httpClient.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(4))
                    .buildAsync(URI.create(bwsUrl), new WebSocket.Listener() {
                        @Override
                        public void onOpen(WebSocket ws) {
                            ws.request(1);
                        }

                        @Override
                        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                            bFrag.append(data);
                            if (last) {
                                String msg = bFrag.toString();
                                bFrag.setLength(0);
                                try { onBrowserRootMessage(msg); } catch (Throwable ignored) {}
                            }
                            ws.request(1);
                            return null;
                        }

                        @Override
                        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
                            browserWs = null;
                            return null;
                        }

                        @Override
                        public void onError(WebSocket ws, Throwable err) {
                            browserWs = null;
                        }
                    }).get(4, TimeUnit.SECONDS);

            String dlCmd = "{\"id\":1,\"method\":\"Browser.setDownloadBehavior\",\"params\":{\"behavior\":\"allow\",\"downloadPath\":\""
                    + escJson(VAULT_DIR.toString()) + "\",\"eventsEnabled\":true}}";
            browserWs.sendText(dlCmd, true);
        } catch (Exception e) {
            System.err.println("[CloudChrome] attachBrowserRootWs error: " + e.getMessage());
        }
    }

    private void onBrowserRootMessage(String msg) {
        if (msg.contains("\"Browser.downloadWillBegin\"")) {
            String guid = jsonStr(msg, "guid");
            String dlUrl = jsonStr(msg, "url");
            String suggested = jsonStr(msg, "suggestedFilename");
            if (suggested.isEmpty()) suggested = "cloud_file_" + (System.currentTimeMillis() % 10000L);
            guidToName.put(guid, suggested);
            guidStartNs.put(guid, System.nanoTime());
            recentDownloadName = suggested;
            recentDownloadAtMs = System.currentTimeMillis();

            if (downloadHook != null && !guid.isEmpty()) {
                downloadHook.onDownloadStart(guid, dlUrl, suggested);
            }
            broadcastWsText("{\"ev\":\"dl\",\"state\":\"start\",\"name\":\"" + escJson(suggested) + "\",\"pct\":0,\"mbps\":0}");
            return;
        }

        if (msg.contains("\"Browser.downloadProgress\"")) {
            String guid = jsonStr(msg, "guid");
            long total = jsonLong(msg, "totalBytes", -1L);
            long recv = jsonLong(msg, "receivedBytes", 0L);
            String state = jsonStr(msg, "state");
            String filePath = unescapeJsonStr(jsonStr(msg, "filePath"));
            String name = guidToName.getOrDefault(guid, recentDownloadName);
            if (!filePath.isEmpty()) {
                try { name = Paths.get(filePath).getFileName().toString(); } catch (Exception ignored) {}
            }

            long t0 = guidStartNs.getOrDefault(guid, System.nanoTime());
            double dt = Math.max(0.05, (System.nanoTime() - t0) / 1_000_000_000.0);
            double mbps = (recv * 8.0) / (dt * 1_000_000.0);
            int pct = "completed".equalsIgnoreCase(state) ? 100
                    : (total > 0 ? (int) Math.min(99L, (recv * 100L) / total) : 50);

            if (downloadHook != null && !guid.isEmpty()) {
                downloadHook.onDownloadProgress(guid, recv, total, state, filePath);
            }
            broadcastWsText(String.format(Locale.US,
                    "{\"ev\":\"dl\",\"state\":\"%s\",\"name\":\"%s\",\"pct\":%d,\"mbps\":%.1f}",
                    escJson(state), escJson(name), pct, mbps));

            if ("completed".equalsIgnoreCase(state) || "canceled".equalsIgnoreCase(state)) {
                guidToName.remove(guid);
                guidStartNs.remove(guid);
            }
        }
    }

    static class PageTarget {
        String id = "";
        String title = "";
        String url = "";
        String wsUrl = "";
    }

    private List<PageTarget> listPageTargets() {
        List<PageTarget> pages = new ArrayList<>();
        try {
            String raw = cdpHttpGet("http://127.0.0.1:" + CDP_PORT + "/json/list");
            String[] blocks = raw.split("\\{\\s*\"description\"");
            for (int i = 1; i < blocks.length; i++) {
                String b = "{\"description\"" + blocks[i];
                String type = jsonStr(b, "type");
                String url = jsonStr(b, "url");
                if ("page".equals(type)
                        && !url.startsWith("chrome://")
                        && !url.startsWith("devtools://")
                        && !url.startsWith("chrome-untrusted://")) {
                    PageTarget pt = new PageTarget();
                    pt.id = jsonStr(b, "id");
                    pt.title = jsonStr(b, "title");
                    pt.url = url;
                    pt.wsUrl = jsonStr(b, "webSocketDebuggerUrl");
                    if (!pt.wsUrl.isEmpty()) pages.add(pt);
                }
            }
        } catch (Exception ignored) {}
        tabCount = Math.max(1, pages.size());
        return pages;
    }

    private synchronized void attachToActivePageTarget(String preferredId) throws Exception {
        List<PageTarget> pages = listPageTargets();
        if (pages.isEmpty()) return;

        PageTarget chosen = pages.get(0);
        if (preferredId != null && !preferredId.isEmpty()) {
            for (PageTarget p : pages) {
                if (preferredId.equals(p.id)) { chosen = p; break; }
            }
        } else if (!attachedTargetId.isEmpty()) {
            for (PageTarget p : pages) {
                if (attachedTargetId.equals(p.id)) { chosen = p; break; }
            }
        }

        if (cdpWs != null) {
            try { cdpWs.abort(); } catch (Exception ignored) {}
            cdpWs = null;
        }

        attachedTargetId = chosen.id;
        currentUrl = formatDisplayUrl(chosen.url);
        currentTitle = chosen.title.isEmpty() ? "SOHAN UltraChrome" : chosen.title;

        try { cdpHttpGet("http://127.0.0.1:" + CDP_PORT + "/json/activate/" + chosen.id); } catch (Exception ignored) {}

        final StringBuilder frag = new StringBuilder(65536);
        cdpWs = httpClient.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .buildAsync(URI.create(chosen.wsUrl), new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket webSocket) {
                        webSocket.request(1);
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        frag.append(data);
                        if (last) {
                            final String msg = frag.toString();
                            frag.setLength(0);
                            try { onCdpMessage(msg); } catch (Throwable ignored) {}
                        }
                        webSocket.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        cdpWs = null;
                        return null;
                    }

                    @Override
                    public void onError(WebSocket webSocket, Throwable error) {
                        cdpWs = null;
                    }
                }).get(5, TimeUnit.SECONDS);

        sendCdpAsync("Page.enable", "{}");
        sendCdpAsync("Runtime.enable", "{}");
        sendCdpAsync("Network.enable", "{}");

        // Block heavy ad/popup networks so social media & download sites fly 3x faster!
        sendCdpAsync("Network.setBlockedURLs",
                "{\"urls\":[\"*://*.doubleclick.net/*\",\"*://*.googlesyndication.com/*\",\"*://*.googleadservices.com/*\"," +
                "\"*://*.taboola.com/*\",\"*://*.outbrain.com/*\",\"*://*.popads.net/*\",\"*://*.exoclick.com/*\",\"*://*.adnxs.com/*\"]}");

        sendCdpAsync("Page.setDownloadBehavior",
                "{\"behavior\":\"allow\",\"downloadPath\":\"" + escJson(VAULT_DIR.toString()) + "\"}");

        // Stealth + keep target=_blank links & download popups inside current tab cleanly!
        String initJs = "Object.defineProperty(navigator,'webdriver',{get:()=>undefined});" +
                "window.open=function(u){if(u&&typeof u==='string')location.href=u;return window;};" +
                "document.addEventListener('click',function(e){var a=e.target&&e.target.closest?e.target.closest('a[target=\"_blank\"]'):null;if(a&&a.href){a.removeAttribute('target');}},true);";
        sendCdpAsync("Page.addScriptToEvaluateOnNewDocument", "{\"source\":\"" + escJson(initJs) + "\"}");

        applyViewportMetrics();
        startScreencast();
        if (!governorStarted) {
            governorStarted = true;
            startBandwidthGovernorLoop();
        }
        requestScreenshotWithQuality(80);
        broadcastMetaToWsClients();
    }

    private void applyViewportMetrics() {
        if (desktopMode) {
            vpWidth = 1280;
            vpHeight = 800;
        } else {
            vpWidth = 412;
            vpHeight = Math.max(540, Math.min(980, (int) Math.round(412.0 * clientAspectRatio)));
        }
        double dpr = desktopMode ? 1.15 : 1.25;
        String ua = desktopMode ? DESKTOP_UA : MOBILE_UA;

        sendCdpAsync("Network.setUserAgentOverride", "{\"userAgent\":\"" + escJson(ua) + "\"}");
        sendCdpAsync("Emulation.setDeviceMetricsOverride", String.format(Locale.US,
                "{\"width\":%d,\"height\":%d,\"deviceScaleFactor\":%.2f,\"mobile\":false}",
                vpWidth, vpHeight, dpr));
        sendCdpAsync("Emulation.setTouchEmulationEnabled",
                "{\"enabled\":" + (!desktopMode) + ",\"maxTouchPoints\":5}");
    }

    private void resizeViewportForClientScreen(int clientW, int clientH) {
        if (clientW <= 50 || clientH <= 50) return;
        double ratio = (double) clientH / (double) clientW;
        if (Math.abs(ratio - clientAspectRatio) < 0.03) return;
        clientAspectRatio = Math.max(1.2, Math.min(2.45, ratio));
        if (!desktopMode) {
            applyViewportMetrics();
            startScreencast();
            markUserInteraction();
        }
    }

    private void startScreencast() {
        // v13.2 — real phone-like resolution tiers (was a fixed blurry 515px)
        int maxW;
        if (desktopMode) {
            maxW = 1100;
        } else if (screencastQuality >= 68) {
            maxW = 780;   // crisp HD
        } else if (screencastQuality >= 56) {
            maxW = 660;
        } else {
            maxW = 540;
        }
        int maxH = desktopMode ? 700 : Math.min(1680, (int) Math.round(maxW * clientAspectRatio));
        sendCdpAsync("Page.startScreencast", String.format(Locale.US,
                "{\"format\":\"webp\",\"quality\":%d,\"maxWidth\":%d,\"maxHeight\":%d,\"everyNthFrame\":%d}",
                screencastQuality, maxW, maxH, screencastNthFrame));
    }

    /**
     * v13.2 Bandwidth Governor — samples real WS throughput every 2s and walks the
     * stream profile up/down so the phone never buffers. This is what stops the
     * "buffering / blurry / laggy" feeling on weak mobile links.
     */
    private void startBandwidthGovernorLoop() {
        Thread t = new Thread(() -> {
            long prevBytes = streamBytesSent.get();
            long prevMs = System.currentTimeMillis();
            while (true) {
                try {
                    Thread.sleep(2000);
                    if (!governorEnabled || wsClients.isEmpty()) {
                        prevBytes = streamBytesSent.get();
                        prevMs = System.currentTimeMillis();
                        continue;
                    }
                    long now = System.currentTimeMillis();
                    long curBytes = streamBytesSent.get();
                    long dBytes = curBytes - prevBytes;
                    long dMs = Math.max(200L, now - prevMs);
                    prevBytes = curBytes;
                    prevMs = now;
                    double mbps = (dBytes * 8.0) / (dMs / 1000.0) / 1_000_000.0;
                    measuredClientMbps = measuredClientMbps <= 0.01 ? mbps : (measuredClientMbps * 0.55 + mbps * 0.45);

                    if (dBytes <= 0) continue;   // page is static — nothing to tune

                    double budget = measuredClientMbps;
                    if (budget < 1.6) {
                        if (screencastQuality > 38 || screencastNthFrame < 3) {
                            screencastQuality = 38;
                            screencastNthFrame = 3;
                            restartScreencast();
                            System.out.println("[Governor] weak link " + String.format(Locale.US, "%.2f", budget) + " Mbps -> FAST profile");
                        }
                    } else if (budget < 3.4) {
                        if (screencastQuality > 46) {
                            screencastQuality = 46;
                            screencastNthFrame = 2;
                            restartScreencast();
                        }
                    } else if (budget > 9.0 && screencastQuality < 60) {
                        screencastQuality = 60;
                        screencastNthFrame = 2;
                        restartScreencast();
                    } else if (budget > 20.0 && screencastQuality < 70) {
                        screencastQuality = 70;
                        screencastNthFrame = 1;
                        restartScreencast();
                    }
                } catch (Throwable ignored) {}
            }
        }, "SohanBandwidthGovernor");
        t.setDaemon(true);
        t.start();
    }

    /** v13.1 — apply a quality/FPS change without dropping the stream. */
    private void restartScreencast() {
        try { sendCdpAsync("Page.stopScreencast", "{}"); } catch (Throwable ignored) {}
        startScreencast();
    }

    /** v13.1 — REAL touch tap (mobile pages often ignore synthetic mouse clicks). */
    private void dispatchTapEvents(int x, int y) throws Exception {
        if (!desktopMode) {
            sendCdpAsync("Input.dispatchTouchEvent", String.format(Locale.US,
                    "{\"type\":\"touchStart\",\"touchPoints\":[{\"x\":%d,\"y\":%d,\"radiusX\":11,\"radiusY\":11,\"force\":1.0,\"id\":1}]}",
                    x, y));
            Thread.sleep(20);
            sendCdpAsync("Input.dispatchTouchEvent", "{\"type\":\"touchEnd\",\"touchPoints\":[]}");
            // hover sync (mouseMoved only — never a second click)
            sendCdpAsync("Input.dispatchMouseEvent", String.format(Locale.US,
                    "{\"type\":\"mouseMoved\",\"x\":%d,\"y\":%d}", x, y));
        } else {
            sendCdpAsync("Input.dispatchMouseEvent", String.format(Locale.US,
                    "{\"type\":\"mouseMoved\",\"x\":%d,\"y\":%d}", x, y));
            sendCdpAsync("Input.dispatchMouseEvent", String.format(Locale.US,
                    "{\"type\":\"mousePressed\",\"x\":%d,\"y\":%d,\"button\":\"left\",\"clickCount\":1}", x, y));
            sendCdpAsync("Input.dispatchMouseEvent", String.format(Locale.US,
                    "{\"type\":\"mouseReleased\",\"x\":%d,\"y\":%d,\"button\":\"left\",\"clickCount\":1}", x, y));
        }
    }

    private void requestScreenshotWithQuality(int quality) {
        if (!screenshotInFlight.compareAndSet(false, true)) return;
        final long ackSnap = latestAckScrollSeq.get();
        CompletableFuture<String> fut = sendCdpWithFuture("Page.captureScreenshot",
                "{\"format\":\"webp\",\"quality\":" + quality + "}");
        fut.whenComplete((res, ex) -> {
            screenshotInFlight.set(false);
            if (res != null) {
                String b64 = jsonStr(res, "data");
                if (!b64.isEmpty()) storeNewFrameB64(b64, "image/webp", ackSnap);
            }
        });
    }

    private void markUserInteraction() {
        lastInputActionMs = System.currentTimeMillis();
        hdSettledFrameDone = false;
    }

    /**
     * Zero-Stall Smart Sharpener Loop:
     * NEVER interrupts scrolling! Only captures ONE crisp 84Q HD frame 260ms after touch settles!
     */
    private void startSmartSharpenerLoop() {
        Thread t = new Thread(() -> {
            long lastUrlSync = 0L;
            while (true) {
                try {
                    Thread.sleep(130);
                    long now = System.currentTimeMillis();
                    if (now - lastClientPollMs > 25_000L && wsClients.isEmpty()) continue;
                    if (cdpWs == null) continue;

                    if (!hdSettledFrameDone && lastInputActionMs > 0 && (now - lastInputActionMs >= 260L)) {
                        hdSettledFrameDone = true;
                        requestScreenshotWithQuality(84);
                    }

                    if (now - lastUrlSync > 1200L) {
                        lastUrlSync = now;
                        syncPageUrlAndTitleAsync();
                    }
                } catch (Throwable ignored) {}
            }
        }, "CloudChromeSharpener");
        t.setDaemon(true);
        t.start();
    }

    private void syncPageUrlAndTitleAsync() {
        CompletableFuture<String> fut = sendCdpWithFuture("Runtime.evaluate",
                "{\"expression\":\"JSON.stringify({u:location.href,t:document.title,y:(window.scrollY||document.documentElement.scrollTop||0)})\",\"returnByValue\":true}");
        fut.whenComplete((res, ex) -> {
            if (res != null) {
                String val = jsonStr(res, "value");
                if (!val.isEmpty()) {
                    String unescaped = unescapeJsonStr(val);
                    String u = jsonStr(unescaped, "u");
                    String ti = jsonStr(unescaped, "t");
                    pageScrollY = jsonInt(unescaped, "y", pageScrollY);
                    boolean changed = false;
                    if (!u.isEmpty()) {
                        String fmt = formatDisplayUrl(u);
                        if (!fmt.equals(currentUrl)) { currentUrl = fmt; changed = true; }
                    }
                    if (!ti.isEmpty() && !ti.equals(currentTitle)) {
                        currentTitle = ti;
                        changed = true;
                    }
                    if (changed) broadcastMetaToWsClients();
                }
            }
        });
    }

    private void onCdpMessage(String msg) {
        if (msg.startsWith("{\"id\":")) {
            int comma = msg.indexOf(',');
            if (comma > 6) {
                try {
                    int id = Integer.parseInt(msg.substring(6, comma).trim());
                    CompletableFuture<String> waiter = pendingCalls.remove(id);
                    if (waiter != null) waiter.complete(msg);
                } catch (Exception ignored) {}
            }
            return;
        }

        if (msg.contains("\"Page.screencastFrame\"")) {
            long ackSnap = latestAckScrollSeq.get();
            int sid = jsonInt(msg, "sessionId", -1);
            if (sid >= 0) {
                sendCdpAsync("Page.screencastFrameAck", "{\"sessionId\":" + sid + "}");
            }
            String b64 = jsonStr(msg, "data");
            if (!b64.isEmpty()) {
                storeNewFrameB64(b64, "image/webp", ackSnap);
            }
            return;
        }

        if (msg.contains("\"Page.frameNavigated\"") && !msg.contains("\"parentId\"")) {
            String u = jsonStr(msg, "url");
            if (!u.isEmpty()) {
                detectedMediaList.clear();
                currentUrl = formatDisplayUrl(u);
                broadcastMetaToWsClients();
                if (u.contains("google.com/sorry/")) {
                    Matcher qm = Pattern.compile("[?&]q=([^&]+)").matcher(u);
                    String fb = qm.find() ? "https://duckduckgo.com/?q=" + qm.group(1) : "https://duckduckgo.com/";
                    sendCdpAsync("Page.navigate", "{\"url\":\"" + escJson(fb) + "\"}");
                }
            }
            return;
        }

        if (msg.contains("\"Page.loadEventFired\"")) {
            syncPageUrlAndTitleAsync();
            requestScreenshotWithQuality(82);
            return;
        }

        // Live Network Sniffer: catches real video/audio/APK/ZIP/PDF streams inside ANY webpage!
        if (msg.contains("\"Network.responseReceived\"")) {
            String mime = jsonStr(msg, "mimeType").toLowerCase(Locale.US);
            String u = jsonStr(msg, "url");
            if (u.startsWith("http") && !u.contains("127.0.0.1") && !u.contains("googlesyndication") && !u.contains("doubleclick")) {
                boolean isMedia = mime.startsWith("video/") || mime.startsWith("audio/")
                        || mime.contains("mpegurl") || mime.contains("android.package-archive")
                        || mime.equals("application/zip") || mime.equals("application/pdf")
                        || u.matches("(?i).*\\.(mp4|mkv|webm|m3u8|mp3|m4a|apk|xapk|zip|rar|7z|pdf)(\\?.*)?$");
                if (isMedia && !u.endsWith(".ts") && !u.contains("&range=")) {
                    long len = jsonLong(msg, "encodedDataLength", -1L);
                    addDetectedMedia(u, mime, len);
                }
            }
        }
    }

    private void addDetectedMedia(String url, String mime, long len) {
        for (DetectedMedia dm : detectedMediaList) {
            if (dm.url.equals(url)) return;
        }
        String name = guessMediaName(url, mime);
        detectedMediaList.add(0, new DetectedMedia(url, mime, name, len));
        while (detectedMediaList.size() > 15) {
            detectedMediaList.remove(detectedMediaList.size() - 1);
        }
        broadcastMetaToWsClients();
    }

    private static String guessMediaName(String url, String mime) {
        try {
            String p = new URL(url).getPath();
            int sl = p.lastIndexOf('/');
            String last = sl >= 0 ? p.substring(sl + 1) : p;
            last = URLDecoder.decode(last, "UTF-8").replaceAll("[^a-zA-Z0-9._-]", "_");
            if (!last.isEmpty() && last.contains(".") && last.length() <= 90) return last;
        } catch (Exception ignored) {}
        String ext = mime.contains("apk") || mime.contains("package-archive") ? ".apk"
                : (mime.startsWith("audio") ? ".mp3" : (mime.contains("pdf") ? ".pdf" : (mime.contains("zip") ? ".zip" : ".mp4")));
        return "Cloud_Media_" + (System.currentTimeMillis() % 10000L) + ext;
    }

    private void storeNewFrameB64(String b64, String mime, long ackScroll) {
        try {
            byte[] img = Base64.getDecoder().decode(b64);
            if (img.length > 60) {
                latestFrameBytes = img;
                latestFrameMime = mime;
                frameScrollAckSnapshot = ackScroll;
                long seq = latestFrameSeq.incrementAndGet();
                synchronized (frameMonitor) {
                    frameMonitor.notifyAll();
                }
                pushBinaryFrameToWsClients(seq, ackScroll, img);
            }
        } catch (Exception ignored) {}
    }

    private void pushBinaryFrameToWsClients(long seq, long ackScroll, byte[] img) {
        if (wsClients.isEmpty()) return;
        // 21-byte header: ['S' (1B)] [seq (8B)] [ackScroll (8B)] [vpW (2B)] [vpH (2B)] + WebP bytes
        byte[] pkt = new byte[21 + img.length];
        streamBytesSent.addAndGet((long) pkt.length);
        ByteBuffer bb = ByteBuffer.wrap(pkt);
        bb.put((byte) 'S');
        bb.putLong(seq);
        bb.putLong(ackScroll);
        bb.putShort((short) vpWidth);
        bb.putShort((short) vpHeight);
        bb.put(img);

        for (WsClientSink sink : wsClients) {
            if (sink.closed) {
                wsClients.remove(sink);
            } else {
                sink.sendBinary(pkt);
            }
        }
    }

    private String streamProfileJson() {
        return String.format(Locale.US,
                "\"q\":%d,\"fpsN\":%d,\"mbps\":%.2f,\"quality\":%d",
                screencastQuality, 60 / Math.max(1, screencastNthFrame), measuredClientMbps, captureQuality);
    }

    private void broadcastMetaToWsClients() {
        if (wsClients.isEmpty()) return;
        String json = String.format(Locale.US,
                "{\"ev\":\"meta\",\"url\":\"%s\",\"title\":\"%s\",\"tabs\":%d,\"media\":%d,\"vp\":\"%dx%d\","
                        + streamProfileJson() + ",\"top\":" + (pageScrollY < 24 ? 1 : 0) + "}",
                escJson(currentUrl), escJson(currentTitle), tabCount, detectedMediaList.size(), vpWidth, vpHeight);
        broadcastWsText(json);
    }

    private void broadcastWsText(String json) {
        for (WsClientSink sink : wsClients) {
            if (sink.closed) {
                wsClients.remove(sink);
            } else {
                sink.sendText(json);
            }
        }
    }

    // ==================== 1. TRUE BIDIRECTIONAL RFC-6455 WEBSOCKET ENGINE ====================

    public void handleClientWebSocket(Socket sock) {
        ensureReady();
        WsClientSink sink = null;
        try {
            sock.setTcpNoDelay(true);
            sock.setKeepAlive(true);
            sock.setSoTimeout(45000);
            InputStream in = new BufferedInputStream(sock.getInputStream(), 16384);
            OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 32768);
            sink = new WsClientSink(sock, out);
            wsClients.add(sink);

            // Immediately send current metadata + latest frame!
            sink.sendText(String.format(Locale.US,
                    "{\"ev\":\"meta\",\"url\":\"%s\",\"title\":\"%s\",\"tabs\":%d,\"media\":%d,\"vp\":\"%dx%d\"}",
                    escJson(currentUrl), escJson(currentTitle), tabCount, detectedMediaList.size(), vpWidth, vpHeight));
            byte[] initImg = latestFrameBytes;
            if (initImg.length > 60) {
                ByteBuffer bb = ByteBuffer.allocate(21 + initImg.length);
                bb.put((byte) 'S');
                bb.putLong(latestFrameSeq.get());
                bb.putLong(latestAckScrollSeq.get());
                bb.putShort((short) vpWidth);
                bb.putShort((short) vpHeight);
                bb.put(initImg);
                sink.sendBinary(bb.array());
            } else {
                requestScreenshotWithQuality(78);
            }

            // Read RFC-6455 masked client frames continuously
            DataInputStream dis = new DataInputStream(in);
            final WsClientSink sinkRef = sink;
            while (!sink.closed) {
                int b0 = dis.readUnsignedByte();
                int opcode = b0 & 0x0F;
                int b1 = dis.readUnsignedByte();
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = dis.readUnsignedShort();
                } else if (len == 127) {
                    len = dis.readLong();
                }
                if (len < 0 || len > 262144) break;
                byte[] mask = new byte[4];
                if (masked) dis.readFully(mask);
                byte[] payload = new byte[(int) len];
                dis.readFully(payload);
                if (masked) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= mask[i & 3];
                    }
                }
                if (opcode == 0x8) { // Close
                    break;
                } else if (opcode == 0x9) { // Ping -> Pong
                    sink.sendFrame(0x8A, payload);
                } else if (opcode == 0x1) { // Text command!
                    String cmdLine = new String(payload, StandardCharsets.UTF_8);
                    handleFastWsCommand(cmdLine, sinkRef);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (sink != null) {
                wsClients.remove(sink);
                sink.closeQuietly();
            } else {
                try { sock.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void handleFastWsCommand(String line, WsClientSink sender) {
        lastClientPollMs = System.currentTimeMillis();
        if (line == null || line.isEmpty()) return;
        String[] parts = line.split("\\|", 6);
        String op = parts[0];

        switch (op) {
            case "scroll": {
                // scroll|<seq>|<nx>|<ny>|<dx>|<dy>
                if (parts.length >= 6) {
                    markUserInteraction();
                    long seq = parseLongSafe(parts[1], 0L);
                    int x = (int) Math.round(clamp01(parseDouble(parts[2], 0.5)) * vpWidth);
                    int y = (int) Math.round(clamp01(parseDouble(parts[3], 0.5)) * vpHeight);
                    int dx = (int) Math.round(parseDouble(parts[4], 0.0));
                    int dy = (int) Math.round(parseDouble(parts[5], 0.0));
                    if (seq > latestAckScrollSeq.get()) {
                        latestAckScrollSeq.set(seq);
                    }
                    sendCdpAsync("Input.dispatchMouseEvent", String.format(Locale.US,
                            "{\"type\":\"mouseWheel\",\"x\":%d,\"y\":%d,\"deltaX\":%d,\"deltaY\":%d}",
                            x, y, dx, dy));
                }
                break;
            }
            case "tap": {
                // tap|<nx>|<ny>
                if (parts.length >= 3) {
                    markUserInteraction();
                    final int x = (int) Math.round(clamp01(parseDouble(parts[1], 0.5)) * vpWidth);
                    final int y = (int) Math.round(clamp01(parseDouble(parts[2], 0.5)) * vpHeight);
                    pool.submit(() -> {
                        try {
                            dispatchTapAndDetectFocus(x, y, sender);
                        } catch (Exception ignored) {}
                    });
                }
                break;
            }
            case "swipe": {
                // swipe|<nx1>|<ny1>|<nx2>|<ny2>
                if (parts.length >= 5) {
                    markUserInteraction();
                    int x1 = (int) Math.round(clamp01(parseDouble(parts[1], 0.5)) * vpWidth);
                    int y1 = (int) Math.round(clamp01(parseDouble(parts[2], 0.7)) * vpHeight);
                    int x2 = (int) Math.round(clamp01(parseDouble(parts[3], 0.5)) * vpWidth);
                    int y2 = (int) Math.round(clamp01(parseDouble(parts[4], 0.25)) * vpHeight);
                    dispatchSmoothTouchSwipe(x1, y1, x2, y2);
                }
                break;
            }
            case "resize": {
                // resize|<w>|<h>
                if (parts.length >= 3) {
                    int cw = (int) parseLongSafe(parts[1], 412);
                    int ch = (int) parseLongSafe(parts[2], 820);
                    resizeViewportForClientScreen(cw, ch);
                }
                break;
            }
            case "nav": {
                if (parts.length >= 2) {
                    navigateInternal(parts[1]);
                }
                break;
            }
            case "key": {
                if (parts.length >= 2) {
                    markUserInteraction();
                    dispatchNamedKey(parts[1]);
                    scheduleQuickBurstScreenshots();
                }
                break;
            }
            case "video": {
                // video|play|pause|fs|mute|seek
                if (parts.length >= 2) {
                    markUserInteraction();
                    String a = parts[1];
                    String js;
                    if ("fs".equals(a)) {
                        js = "(function(){var v=document.querySelector('video');if(!v)return '0';"
                                + "if(v.requestFullscreen)v.requestFullscreen();else if(v.webkitRequestFullscreen)v.webkitRequestFullscreen();"
                                + "v.play&&v.play();return '1';})()";
                    } else if ("play".equals(a)) {
                        js = "(function(){var v=document.querySelector('video');if(!v)return '0';v.play();return '1';})()";
                    } else if ("pause".equals(a)) {
                        js = "(function(){var v=document.querySelector('video');if(!v)return '0';v.pause();return '1';})()";
                    } else if ("mute".equals(a)) {
                        js = "(function(){var v=document.querySelector('video');if(!v)return '0';v.muted=!v.muted;return v.muted?'1':'0';})()";
                    } else if ("seek".equals(a)) {
                        js = "(function(){var v=document.querySelector('video');if(!v)return '0';v.currentTime+=(parseFloat('"
                                + (parts.length >= 3 ? parts[2] : "10") + "')||10);return '1';})()";
                    } else {
                        js = "(function(){return '0';})()";
                    }
                    evalJsSync(js, 220);
                    scheduleQuickBurstScreenshots();
                }
                break;
            }
            case "find": {
                // find|<text>   — in-page highlight & scroll-to
                if (parts.length >= 2) {
                    markUserInteraction();
                    String q = escJson(parts[1]);
                    evalJsSync("(function(t){try{if(!t)return '0';var w=window.find?window.find(t,false,false,true):false;"
                            + "if(!w){var b=document.body;if(b){var tw=document.createTreeWalker(b,NodeFilter.SHOW_TEXT,null,false);"
                            + "var n;while((n=tw.nextNode())){if(n.nodeValue&&n.nodeValue.toLowerCase().indexOf(t.toLowerCase())>=0){"
                            + "var r=document.createRange();r.selectNodeContents(n);var s=window.getSelection();s.removeAllRanges();s.addRange(r);"
                            + "n.parentElement.scrollIntoView({block:'center'});w=true;break;}}}}return w?'1':'0';}catch(e){return '0';}})('"
                            + q + "')", 260);
                    scheduleQuickBurstScreenshots();
                }
                break;
            }
            case "dark": {
                // dark|0|1  — force dark mode on any site
                if (parts.length >= 2) {
                    boolean on = "1".equals(parts[1]);
                    String js = on
                            ? "(function(){var s=document.getElementById('sohan_dark');if(s)return '1';s=document.createElement('style');"
                              + "s.id='sohan_dark';s.textContent='html{background:#0b0f17!important;}"
                              + "*{background-color:transparent!important;color:#e5e7eb!important;border-color:#2b3444!important;}"
                              + "img,video,canvas,svg{filter:none!important;}a{color:#60a5fa!important;}';"
                              + "document.documentElement.appendChild(s);return '1';})()"
                            : "(function(){var s=document.getElementById('sohan_dark');if(s)s.remove();"
                              + "document.documentElement.style.background='';return '1';})()";
                    evalJsSync(js, 220);
                    scheduleQuickBurstScreenshots();
                }
                break;
            }
            case "adblock": {
                // adblock|0|1
                if (parts.length >= 2) {
                    boolean on = "1".equals(parts[1]);
                    if (on) {
                        sendCdpAsync("Network.enable", "{}");
                        sendCdpAsync("Network.setBlockedURLs",
                                "{\"urls\":[\"*://*.doubleclick.net/*\",\"*://*.googlesyndication.com/*\","
                                        + "\"*://*.googleadservices.com/*\",\"*://*.adservice.google.com/*\","
                                        + "\"*://*.taboola.com/*\",\"*://*.outbrain.com/*\",\"*://*.popads.net/*\","
                                        + "\"*://*.exoclick.com/*\",\"*://*.adnxs.com/*\",\"*://*.criteo.com/*\","
                                        + "\"*://*.pubmatic.com/*\",\"*://*.rubiconproject.com/*\",\"*://*.zedo.com/*\","
                                        + "\"*://*.mgid.com/*\",\"*://*.revcontent.com/*\",\"*://*.adroll.com/*\","
                                        + "\"*://*.quantserve.com/*\",\"*://*.scorecardresearch.com/*\","
                                        + "\"*://*.moatads.com/*\",\"*://*.yieldmo.com/*\"]}");
                        evalJsSync("(function(){var s=document.getElementById('sohan_adblock');if(s)return '1';"
                                + "s=document.createElement('style');s.id='sohan_adblock';"
                                + "s.textContent='[id*=ad-],[class*=ad-],[id*=ads],[class*=ads],iframe[src*=doubleclick],"
                                + ".adsbygoogle,[data-ad-slot]{display:none!important;}';"
                                + "document.documentElement.appendChild(s);return '1';})()", 200);
                    } else {
                        sendCdpAsync("Network.setBlockedURLs", "{\"urls\":[]}");
                    }
                    scheduleQuickBurstScreenshots();
                }
                break;
            }
            case "zoom": {
                // zoom|<0.5..3.0>  — real page zoom (CSS zoom, keeps text crisp)
                if (parts.length >= 2) {
                    double z = parseDouble(parts[1], 1.0);
                    z = Math.max(0.5, Math.min(3.0, z));
                    evalJsSync("(function(z){document.documentElement.style.zoom=z;"
                            + "document.documentElement.style.transformOrigin='0 0';return '1';})(" + z + ")", 200);
                    scheduleQuickBurstScreenshots();
                }
                break;
            }
            case "scrolltop": {
                markUserInteraction();
                evalJsSync("window.scrollTo({top:0,behavior:'smooth'});'ok'", 150);
                scheduleQuickBurstScreenshots();
                break;
            }
            case "quality": {
                // quality|<45..95>
                if (parts.length >= 2) {
                    int q = (int) parseLongSafe(parts[1], 80);
                    captureQuality = Math.max(45, Math.min(95, q));
                    screencastQuality = Math.max(35, Math.min(86, captureQuality - 26));
                    restartScreencast();
                    requestScreenshotWithQuality(captureQuality);
                }
                break;
            }
            case "fps": {
                // fps|<20..60>
                if (parts.length >= 2) {
                    int f = (int) parseLongSafe(parts[1], 30);
                    screencastNthFrame = f >= 50 ? 1 : (f >= 25 ? 2 : 3);
                    restartScreencast();
                }
                break;
            }
            case "ping": {
                sender.sendText("{\"ev\":\"pong\"}");
                break;
            }
        }
    }

    private void dispatchTapAndDetectFocus(int x, int y, WsClientSink wsReply) throws Exception {
        dispatchTapEvents(x, y);

        Thread.sleep(26);
        String focusCheck = evalJsSync(
                "(function(){var el=document.activeElement;if(!el)return '0';var t=(el.tagName||'').toLowerCase();" +
                "var role=(el.getAttribute&&el.getAttribute('role'))||'';" +
                "var ed=el.isContentEditable||role==='textbox'||t==='textarea'||(t==='input'&&!/^(button|submit|checkbox|radio|file|range|color|image|reset|hidden)$/i.test(el.type||'text'));" +
                "if(!ed)return '0';var tp=(t==='input'?(el.type||'text'):'text').toLowerCase();" +
                "var v=el.isContentEditable||role==='textbox'?(el.innerText||''):(tp==='password'?'':(el.value||''));" +
                "var ph=el.placeholder||el.getAttribute('aria-label')||'';" +
                "return '1|'+ph.substring(0,45)+'|'+v.substring(0,300);})()", 170);

        boolean isInput = focusCheck.startsWith("1|");
        String ph = "";
        String curVal = "";
        if (isInput) {
            String[] p = focusCheck.split("\\|", 3);
            if (p.length >= 2) ph = p[1];
            if (p.length >= 3) curVal = p[2];
        }
        scheduleQuickBurstScreenshots();
        if (wsReply != null && isInput) {
            wsReply.sendText(String.format(Locale.US,
                    "{\"ev\":\"focus\",\"inputFocused\":true,\"placeholder\":\"%s\",\"currentText\":\"%s\"}",
                    escJson(ph), escJson(curVal)));
        }
    }

    private void dispatchSmoothTouchSwipe(int x1, int y1, int x2, int y2) {
        pool.submit(() -> {
            try {
                sendCdpAsync("Input.dispatchTouchEvent", String.format(Locale.US,
                        "{\"type\":\"touchStart\",\"touchPoints\":[{\"x\":%d,\"y\":%d,\"radiusX\":8,\"radiusY\":8,\"force\":1.0,\"id\":1}]}", x1, y1));
                int steps = 6;
                for (int s = 1; s <= steps; s++) {
                    Thread.sleep(13);
                    int cx = x1 + ((x2 - x1) * s) / steps;
                    int cy = y1 + ((y2 - y1) * s) / steps;
                    sendCdpAsync("Input.dispatchTouchEvent", String.format(Locale.US,
                            "{\"type\":\"touchMove\",\"touchPoints\":[{\"x\":%d,\"y\":%d,\"radiusX\":8,\"radiusY\":8,\"force\":1.0,\"id\":1}]}", cx, cy));
                }
                Thread.sleep(13);
                sendCdpAsync("Input.dispatchTouchEvent", "{\"type\":\"touchEnd\",\"touchPoints\":[]}");
                sendCdpAsync("Input.dispatchMouseEvent", String.format(Locale.US,
                        "{\"type\":\"mouseWheel\",\"x\":%d,\"y\":%d,\"deltaX\":%d,\"deltaY\":%d}",
                        x1, y1, (x1 - x2), (y1 - y2)));
                scheduleQuickBurstScreenshots();
            } catch (Exception ignored) {}
        });
    }

    private void navigateInternal(String rawInput) {
        markUserInteraction();
        String rawUrl = rawInput == null ? "" : rawInput.trim();
        String target;
        if (rawUrl.isEmpty() || "sohan://home".equalsIgnoreCase(rawUrl)) {
            target = "file://" + HOME_HTML_PATH.toString();
        } else if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
            target = rawUrl;
        } else if (!rawUrl.contains(" ") && rawUrl.contains(".") && !rawUrl.startsWith(".")) {
            target = "https://" + rawUrl;
        } else {
            try {
                target = "https://www.google.com/search?q=" + URLEncoder.encode(rawUrl, "UTF-8");
            } catch (Exception e) {
                target = "https://www.google.com/";
            }
        }
        currentUrl = formatDisplayUrl(target);
        sendCdpAsync("Page.navigate", "{\"url\":\"" + escJson(target) + "\"}");
        broadcastMetaToWsClients();
        scheduleQuickBurstScreenshots();
    }

    private void dispatchNamedKey(String k) {
        if ("Backspace".equalsIgnoreCase(k)) {
            sendKey(8, "Backspace", "Backspace");
        } else if ("Enter".equalsIgnoreCase(k)) {
            sendKey(13, "Enter", "Enter");
        } else if ("Tab".equalsIgnoreCase(k)) {
            sendKey(9, "Tab", "Tab");
        } else if ("Escape".equalsIgnoreCase(k)) {
            sendKey(27, "Escape", "Escape");
        } else if ("PageDown".equalsIgnoreCase(k)) {
            sendKey(34, "PageDown", "PageDown");
        } else if ("PageUp".equalsIgnoreCase(k)) {
            sendKey(33, "PageUp", "PageUp");
        }
    }

    public static String computeWebSocketAccept(String secKey) throws Exception {
        String magic = secKey.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        return Base64.getEncoder().encodeToString(sha1.digest(magic.getBytes(StandardCharsets.US_ASCII)));
    }

    /**
     * Exports cookies for a given URL from Chromium so our 16-Thread Cloud Leecher
     * can download protected files at 2,000+ Mbps using the user's logged-in browser session!
     */
    public String getCookiesHeaderForUrl(String url) {
        try {
            CompletableFuture<String> fut = sendCdpWithFuture("Network.getCookies",
                    "{\"urls\":[\"" + escJson(url) + "\"]}");
            String raw = fut.get(1000, TimeUnit.MILLISECONDS);
            if (raw == null) return "";
            StringBuilder sb = new StringBuilder();
            Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"value\"\\s*:\\s*\"([^\"]*)\"").matcher(raw);
            while (m.find()) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(m.group(1)).append('=').append(m.group(2));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public List<DetectedMedia> getDetectedMediaList() {
        return new ArrayList<>(detectedMediaList);
    }

    // ==================== 2. HTTP STREAM & ACTION FALLBACK HANDLERS ====================

    public void handleStreamRequest(HttpExchange ex) throws IOException {
        lastClientPollMs = System.currentTimeMillis();
        Headers h = ex.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Content-Type", "application/octet-stream");
        h.set("Cache-Control", "no-store, no-cache, must-revalidate, no-transform");
        h.set("X-Accel-Buffering", "no");
        h.set("Connection", "keep-alive");

        ensureReady();
        if (latestFrameSeq.get() == 0L) {
            requestScreenshotWithQuality(78);
        }

        ex.sendResponseHeaders(200, 0);
        long sentSeq = 0L;
        String lastMetaSig = "";
        long streamStart = System.currentTimeMillis();

        try (DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(ex.getResponseBody(), 32768))) {
            while (System.currentTimeMillis() - streamStart < 600_000L) {
                lastClientPollMs = System.currentTimeMillis();
                long curSeq = latestFrameSeq.get();
                if (curSeq <= sentSeq) {
                    synchronized (frameMonitor) {
                        if (latestFrameSeq.get() <= sentSeq) {
                            try { frameMonitor.wait(1800); } catch (InterruptedException ignored) {}
                        }
                    }
                    curSeq = latestFrameSeq.get();
                }

                byte[] img = latestFrameBytes;
                String dl = (System.currentTimeMillis() - recentDownloadAtMs < 4500L) ? recentDownloadName : "";
                String metaSig = currentUrl + "|" + tabCount + "|" + dl + "|" + detectedMediaList.size();
                boolean metaChanged = !metaSig.equals(lastMetaSig);

                dos.writeByte('S'); dos.writeByte('F'); dos.writeByte('R'); dos.writeByte('M');
                dos.writeLong(curSeq <= sentSeq ? 0L : curSeq);
                if (metaChanged) {
                    lastMetaSig = metaSig;
                    byte[] metaBytes = buildMetaJson(dl).getBytes(StandardCharsets.UTF_8);
                    dos.writeInt(metaBytes.length);
                    dos.write(metaBytes);
                } else {
                    dos.writeInt(0);
                }
                if (curSeq <= sentSeq || img.length == 0) {
                    dos.writeInt(0);
                } else {
                    sentSeq = curSeq;
                    dos.writeInt(img.length);
                    dos.write(img);
                }
                dos.flush();
            }
        } catch (IOException ignored) {
        } finally {
            try { ex.close(); } catch (Exception ignored) {}
        }
    }

    private String buildMetaJson(String dl) {
        return "{\"url\":\"" + escJson(currentUrl) + "\",\"tabs\":" + tabCount +
                ",\"media\":" + detectedMediaList.size() +
                ",\"dl\":\"" + escJson(dl) + "\",\"vp\":\"" + vpWidth + "x" + vpHeight + "\"}";
    }

    public void handleFrameRequest(HttpExchange ex) throws IOException {
        lastClientPollMs = System.currentTimeMillis();
        Headers h = ex.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Cache-Control", "no-store, no-cache, must-revalidate, no-transform");

        ensureReady();

        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        long since = 0L;
        int waitMs = 800;
        try { since = Long.parseLong(q.getOrDefault("since", "0")); } catch (Exception ignored) {}
        try { waitMs = Math.min(1200, Math.max(0, Integer.parseInt(q.getOrDefault("wait", "800")))); } catch (Exception ignored) {}

        if (latestFrameSeq.get() == 0L) requestScreenshotWithQuality(78);
        if (latestFrameSeq.get() <= since && waitMs > 0) {
            synchronized (frameMonitor) {
                try { frameMonitor.wait(waitMs); } catch (InterruptedException ignored) {}
            }
        }

        byte[] frame = latestFrameBytes;
        long seq = latestFrameSeq.get();

        h.set("Content-Type", latestFrameMime);
        h.set("X-Frame-Seq", String.valueOf(seq));
        h.set("X-Scroll-Ack", String.valueOf(frameScrollAckSnapshot));
        h.set("X-Page-Url", URLEncoder.encode(currentUrl, "UTF-8"));
        h.set("X-Page-Title", URLEncoder.encode(currentTitle, "UTF-8"));
        h.set("X-Viewport", vpWidth + "x" + vpHeight);
        h.set("X-Tab-Count", String.valueOf(tabCount));

        if (seq <= since || frame.length == 0) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return;
        }
        ex.sendResponseHeaders(200, frame.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(frame);
        }
    }

    public void handleActionRequest(HttpExchange ex) throws IOException {
        lastClientPollMs = System.currentTimeMillis();
        Headers h = ex.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Content-Type", "application/json; charset=utf-8");

        ensureReady();

        String rawQuery = ex.getRequestURI().getRawQuery();
        Map<String, String> p = parseQuery(rawQuery);
        if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            InputStream in = ex.getRequestBody();
            while ((r = in.read(buf)) != -1) bos.write(buf, 0, r);
            p.putAll(parseQuery(new String(bos.toByteArray(), StandardCharsets.UTF_8)));
        }

        String cmd = p.getOrDefault("cmd", "");
        String respJson = "{\"ok\":true}";

        try {
            switch (cmd) {
                case "navigate": {
                    navigateInternal(p.getOrDefault("url", ""));
                    break;
                }
                case "resize": {
                    resizeViewportForClientScreen(
                            (int) parseLongSafe(p.get("w"), 412),
                            (int) parseLongSafe(p.get("h"), 820));
                    respJson = "{\"ok\":true,\"vp\":\"" + vpWidth + "x" + vpHeight + "\"}";
                    break;
                }
                case "tap": {
                    markUserInteraction();
                    int x = (int) Math.round(clamp01(parseDouble(p.get("nx"), 0.5)) * vpWidth);
                    int y = (int) Math.round(clamp01(parseDouble(p.get("ny"), 0.5)) * vpHeight);
                    dispatchTapEvents(x, y);
                    Thread.sleep(26);
                    String focusCheck = evalJsSync(
                            "(function(){var el=document.activeElement;if(!el)return '0';var t=(el.tagName||'').toLowerCase();" +
                            "var role=(el.getAttribute&&el.getAttribute('role'))||'';" +
                            "var ed=el.isContentEditable||role==='textbox'||t==='textarea'||(t==='input'&&!/^(button|submit|checkbox|radio|file|range|color|image|reset|hidden)$/i.test(el.type||'text'));" +
                            "if(!ed)return '0';var tp=(t==='input'?(el.type||'text'):'text').toLowerCase();" +
                            "var v=el.isContentEditable||role==='textbox'?(el.innerText||''):(tp==='password'?'':(el.value||''));" +
                            "var ph=el.placeholder||el.getAttribute('aria-label')||'';" +
                            "return '1|'+ph.substring(0,45)+'|'+v.substring(0,300);})()", 170);
                    boolean isInput = focusCheck.startsWith("1|");
                    String ph = "", curVal = "";
                    if (isInput) {
                        String[] pts = focusCheck.split("\\|", 3);
                        if (pts.length >= 2) ph = pts[1];
                        if (pts.length >= 3) curVal = pts[2];
                    }
                    scheduleQuickBurstScreenshots();
                    respJson = String.format(Locale.US,
                            "{\"ok\":true,\"inputFocused\":%b,\"placeholder\":\"%s\",\"currentText\":\"%s\"}",
                            isInput, escJson(ph), escJson(curVal));
                    break;
                }
                case "scroll": {
                    markUserInteraction();
                    long seq = parseLongSafe(p.get("seq"), 0L);
                    if (seq > latestAckScrollSeq.get()) latestAckScrollSeq.set(seq);
                    int x = (int) Math.round(clamp01(parseDouble(p.get("nx"), 0.5)) * vpWidth);
                    int y = (int) Math.round(clamp01(parseDouble(p.get("ny"), 0.5)) * vpHeight);
                    int dx = (int) Math.round(parseDouble(p.get("dx"), 0.0));
                    int dy = (int) Math.round(parseDouble(p.get("dy"), 0.0));
                    sendCdpAsync("Input.dispatchMouseEvent", String.format(Locale.US,
                            "{\"type\":\"mouseWheel\",\"x\":%d,\"y\":%d,\"deltaX\":%d,\"deltaY\":%d}", x, y, dx, dy));
                    break;
                }
                case "swipe": {
                    markUserInteraction();
                    int x1 = (int) Math.round(clamp01(parseDouble(p.get("nx1"), 0.5)) * vpWidth);
                    int y1 = (int) Math.round(clamp01(parseDouble(p.get("ny1"), 0.7)) * vpHeight);
                    int x2 = (int) Math.round(clamp01(parseDouble(p.get("nx2"), 0.5)) * vpWidth);
                    int y2 = (int) Math.round(clamp01(parseDouble(p.get("ny2"), 0.25)) * vpHeight);
                    dispatchSmoothTouchSwipe(x1, y1, x2, y2);
                    break;
                }
                case "type": {
                    markUserInteraction();
                    String text = p.getOrDefault("text", "");
                    boolean replace = "1".equals(p.getOrDefault("replace", "0"));
                    boolean pressEnter = "1".equals(p.getOrDefault("enter", "0"));
                    boolean pressTab = "1".equals(p.getOrDefault("tab", "0"));

                    if (replace) {
                        evalJsSync("(function(){var el=document.activeElement;if(el){if('value' in el){el.value='';el.dispatchEvent(new Event('input',{bubbles:true}));}else if(el.isContentEditable){el.innerText='';}}return 'ok';})()", 150);
                    }
                    if (!text.isEmpty()) {
                        sendCdpAsync("Input.insertText", "{\"text\":\"" + escJson(text) + "\"}");
                    }
                    if (pressTab) {
                        Thread.sleep(20);
                        sendKey(9, "Tab", "Tab");
                    } else if (pressEnter) {
                        Thread.sleep(25);
                        sendKey(13, "Enter", "Enter");
                    }
                    scheduleQuickBurstScreenshots();
                    break;
                }
                case "key": {
                    markUserInteraction();
                    dispatchNamedKey(p.getOrDefault("name", "Enter"));
                    scheduleQuickBurstScreenshots();
                    break;
                }
                case "quality": {
                    int q = (int) parseLongSafe(p.get("q"), 80);
                    captureQuality = Math.max(45, Math.min(95, q));
                    screencastQuality = Math.max(35, Math.min(86, captureQuality - 26));
                    restartScreencast();
                    requestScreenshotWithQuality(captureQuality);
                    respJson = "{\"ok\":true,\"quality\":" + captureQuality + "}";
                    break;
                }
                case "fps": {
                    int f = (int) parseLongSafe(p.get("v"), 30);
                    screencastNthFrame = f >= 50 ? 1 : (f >= 25 ? 2 : 3);
                    restartScreencast();
                    respJson = "{\"ok\":true,\"fps\":" + f + "}";
                    break;
                }
                case "back": {
                    markUserInteraction();
                    evalJsSync("history.back();'ok'", 160);
                    scheduleQuickBurstScreenshots();
                    break;
                }
                case "forward": {
                    markUserInteraction();
                    evalJsSync("history.forward();'ok'", 160);
                    scheduleQuickBurstScreenshots();
                    break;
                }
                case "reload": {
                    markUserInteraction();
                    sendCdpAsync("Page.reload", "{\"ignoreCache\":false}");
                    scheduleQuickBurstScreenshots();
                    break;
                }
                case "home": {
                    markUserInteraction();
                    currentUrl = "sohan://home";
                    sendCdpAsync("Page.navigate", "{\"url\":\"file://" + escJson(HOME_HTML_PATH.toString()) + "\"}");
                    broadcastMetaToWsClients();
                    scheduleQuickBurstScreenshots();
                    break;
                }
                case "desktop": {
                    markUserInteraction();
                    desktopMode = "1".equals(p.getOrDefault("on", "0"));
                    applyViewportMetrics();
                    startScreencast();
                    sendCdpAsync("Page.reload", "{\"ignoreCache\":false}");
                    broadcastMetaToWsClients();
                    scheduleQuickBurstScreenshots();
                    respJson = "{\"ok\":true,\"desktop\":" + desktopMode + "}";
                    break;
                }
                case "detected_media": {
                    StringBuilder sb = new StringBuilder("{\"ok\":true,\"media\":[");
                    List<DetectedMedia> list = getDetectedMediaList();
                    for (int i = 0; i < list.size(); i++) {
                        if (i > 0) sb.append(',');
                        DetectedMedia dm = list.get(i);
                        sb.append("{\"url\":\"").append(escJson(dm.url))
                                .append("\",\"name\":\"").append(escJson(dm.name))
                                .append("\",\"mime\":\"").append(escJson(dm.mime)).append("\"}");
                    }
                    sb.append("]}");
                    respJson = sb.toString();
                    break;
                }
                case "tabs": {
                    List<PageTarget> pages = listPageTargets();
                    StringBuilder sb = new StringBuilder("{\"ok\":true,\"activeId\":\"")
                            .append(escJson(attachedTargetId)).append("\",\"tabs\":[");
                    for (int i = 0; i < pages.size(); i++) {
                        if (i > 0) sb.append(',');
                        PageTarget pt = pages.get(i);
                        sb.append("{\"id\":\"").append(escJson(pt.id))
                                .append("\",\"title\":\"").append(escJson(pt.title.isEmpty() ? "Cloud Tab" : pt.title))
                                .append("\",\"url\":\"").append(escJson(formatDisplayUrl(pt.url))).append("\"}");
                    }
                    sb.append("]}");
                    respJson = sb.toString();
                    break;
                }
                case "newtab": {
                    markUserInteraction();
                    String u = p.getOrDefault("url", "file://" + HOME_HTML_PATH.toString());
                    CompletableFuture<String> fut = sendCdpWithFuture("Target.createTarget", "{\"url\":\"" + escJson(u) + "\"}");
                    String res = "";
                    try { res = fut.get(1500, TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
                    String newTid = jsonStr(res, "targetId");
                    Thread.sleep(150);
                    attachToActivePageTarget(newTid.isEmpty() ? null : newTid);
                    break;
                }
                case "switchtab": {
                    markUserInteraction();
                    String tid = p.getOrDefault("id", "");
                    if (!tid.isEmpty()) attachToActivePageTarget(tid);
                    break;
                }
                case "closetab": {
                    markUserInteraction();
                    String tid = p.getOrDefault("id", attachedTargetId);
                    List<PageTarget> pages = listPageTargets();
                    if (pages.size() > 1 && !tid.isEmpty()) {
                        try { cdpHttpGet("http://127.0.0.1:" + CDP_PORT + "/json/close/" + tid); } catch (Exception ignored) {}
                        Thread.sleep(120);
                        attachedTargetId = "";
                        attachToActivePageTarget(null);
                    }
                    break;
                }
            }
        } catch (Exception e) {
            respJson = "{\"ok\":false,\"error\":\"" + escJson(String.valueOf(e.getMessage())) + "\"}";
        }

        byte[] out = respJson.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, out.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(out);
        }
    }

    private int sendCdpAsync(String method, String paramsJson) {
        int id = cmdIdSeq.incrementAndGet();
        sendCdpRawId(id, method, paramsJson);
        return id;
    }

    private CompletableFuture<String> sendCdpWithFuture(String method, String paramsJson) {
        final int id = cmdIdSeq.incrementAndGet();
        final CompletableFuture<String> fut = new CompletableFuture<>();
        pendingCalls.put(id, fut);
        sendCdpRawId(id, method, paramsJson);
        pool.submit(() -> {
            try { Thread.sleep(1400); } catch (InterruptedException ignored) {}
            CompletableFuture<String> stale = pendingCalls.remove(id);
            if (stale != null && !stale.isDone()) stale.complete(null);
        });
        return fut;
    }

    private void sendCdpRawId(int id, String method, String paramsJson) {
        WebSocket ws = cdpWs;
        if (ws != null && !ws.isOutputClosed()) {
            String payload = "{\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":" + paramsJson + "}";
            synchronized (this) {
                try { ws.sendText(payload, true); } catch (Exception ignored) {}
            }
        }
    }

    private String evalJsSync(String expression, long timeoutMs) {
        CompletableFuture<String> fut = sendCdpWithFuture("Runtime.evaluate",
                "{\"expression\":\"" + escJson(expression) + "\",\"returnByValue\":true}");
        try {
            String raw = fut.get(timeoutMs, TimeUnit.MILLISECONDS);
            return raw != null ? unescapeJsonStr(jsonStr(raw, "value")) : "";
        } catch (Exception e) {
            return "";
        }
    }

    private void sendKey(int vk, String key, String code) {
        String pDown = String.format(Locale.US,
                "{\"type\":\"keyDown\",\"windowsVirtualKeyCode\":%d,\"nativeVirtualKeyCode\":%d,\"key\":\"%s\",\"code\":\"%s\"}",
                vk, vk, key, code);
        String pUp = String.format(Locale.US,
                "{\"type\":\"keyUp\",\"windowsVirtualKeyCode\":%d,\"nativeVirtualKeyCode\":%d,\"key\":\"%s\",\"code\":\"%s\"}",
                vk, vk, key, code);
        sendCdpAsync("Input.dispatchKeyEvent", pDown);
        sendCdpAsync("Input.dispatchKeyEvent", pUp);
    }

    private void scheduleQuickBurstScreenshots() {
        pool.submit(() -> {
            try {
                Thread.sleep(70);
                requestScreenshotWithQuality(65);
                Thread.sleep(200);
                requestScreenshotWithQuality(82);
                syncPageUrlAndTitleAsync();
            } catch (Exception ignored) {}
        });
    }

    public String getCurrentUrl() {
        return "sohan://home".equals(currentUrl) ? "" : currentUrl;
    }

    public boolean isRunning() {
        return chromiumProc != null && chromiumProc.isAlive();
    }

    public synchronized void restartChromeEngine() {
        try {
            if (cdpWs != null) { try { cdpWs.abort(); } catch (Exception ignored) {} cdpWs = null; }
            if (browserWs != null) { try { browserWs.abort(); } catch (Exception ignored) {} browserWs = null; }
            if (chromiumProc != null) { chromiumProc.destroyForcibly(); chromiumProc = null; }
            new ProcessBuilder("bash", "-c", "pkill -f '[r]emote-debugging-port=9222' 2>/dev/null || true")
                    .start().waitFor(2, TimeUnit.SECONDS);
            attachedTargetId = "";
            Thread.sleep(220);
            ensureReady();
        } catch (Exception ignored) {}
    }

    public void clearChromeCacheAndBoost() {
        sendCdpAsync("Network.clearBrowserCache", "{}");
        System.gc();
    }

    private static String formatDisplayUrl(String u) {
        if (u == null || u.isEmpty() || u.startsWith("file:///tmp/sohan_chrome_home")) {
            return "sohan://home";
        }
        return u;
    }

    private String cdpHttpGet(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(3))
                .GET().build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).body();
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static double parseDouble(String s, double def) {
        if (s == null || s.isEmpty()) return def;
        try { return Double.parseDouble(s.trim()); } catch (Exception e) { return def; }
    }

    private static long parseLongSafe(String s, long def) {
        if (s == null || s.isEmpty()) return def;
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return def; }
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<>();
        if (q == null || q.isEmpty()) return m;
        for (String part : q.split("&")) {
            int eq = part.indexOf('=');
            try {
                if (eq > 0) {
                    m.put(URLDecoder.decode(part.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(part.substring(eq + 1), "UTF-8"));
                }
            } catch (Exception ignored) {}
        }
        return m;
    }

    private static String jsonStr(String json, String key) {
        if (json == null || key == null) return "";
        String needle = "\"" + key + "\"";
        int pos = 0;
        int n = json.length();
        while (pos < n) {
            int kIdx = json.indexOf(needle, pos);
            if (kIdx < 0) return "";
            int i = kIdx + needle.length();
            while (i < n && Character.isWhitespace(json.charAt(i))) i++;
            if (i < n && json.charAt(i) == ':') {
                i++;
                while (i < n && Character.isWhitespace(json.charAt(i))) i++;
                if (i < n && json.charAt(i) == '"') {
                    i++;
                    int start = i;
                    while (i < n) {
                        char c = json.charAt(i);
                        if (c == '\\') i += 2;
                        else if (c == '"') return json.substring(start, i);
                        else i++;
                    }
                    return "";
                }
            }
            pos = kIdx + needle.length();
        }
        return "";
    }

    private static int jsonInt(String json, String key, int def) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
        }
        return def;
    }

    private static long jsonLong(String json, String key, long def) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        if (m.find()) {
            try { return Long.parseLong(m.group(1)); } catch (Exception ignored) {}
        }
        return def;
    }

    private static String unescapeJsonStr(String s) {
        if (s == null) return "";
        return s.replace("\\\"", "\"").replace("\\\\", "\\")
                .replace("\\/", "/").replace("\\n", "\n").replace("\\r", "");
    }

    private static String escJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "").replace("\t", " ");
    }
}
