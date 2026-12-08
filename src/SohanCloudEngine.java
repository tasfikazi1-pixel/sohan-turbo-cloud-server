import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.Security;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * SOHAN CLOUD TURBO ENGINE v9.0-CHROME-ULTRA
 * 100% Pure Java Gigabit 16-Thread Leecher + Cookie/Session Forwarding + Cloud 4K Video Extractor
 * + SHAREit Bi-Directional Transfer + Fixed Zero-White-Screen Cloud Proxy.
 * CREATED BY SOHAN
 */
public class SohanCloudEngine {

    private static final int PORT = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
    private static final String NTFY_TOPIC = System.getenv().getOrDefault("NTFY_TOPIC", "sohan_turbo_max_v8_live");
    private static final String BASE_HOME = Files.isWritable(Paths.get("/home/user"))
            ? "/home/user" : System.getProperty("user.home", "/tmp");
    private static final Path VAULT_DIR = Paths.get(BASE_HOME, "CloudVault");
    private static final Path ENGINE_DIR = Paths.get(BASE_HOME, "sohan_engine");
    private static final Path LIVE_TUNNEL_FILE = ENGINE_DIR.resolve("live_tunnel.txt");
    private static final String DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9 Pro XL) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

    private static final ExecutorService httpPool = Executors.newCachedThreadPool();
    private static final ExecutorService dlPool = Executors.newCachedThreadPool();
    private static final HttpClient CLOUD_HTTP2_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(12))
            .executor(httpPool)
            .build();
    private static final ConcurrentHashMap<String, CloudJob> jobs = new ConcurrentHashMap<>();
    private static final ConcurrentLinkedDeque<String> jobOrder = new ConcurrentLinkedDeque<>();

    private static final long bootMs = System.currentTimeMillis();
    private static volatile String activeTunnelUrl = "";
    private static volatile String tunnelProvider = "starting";
    private static volatile double lastVerifiedMbps = 0.0;
    private static volatile String cloudPublicIp = "Detecting...";
    private static volatile String cloudOrg = "Google Cloud 10Gbps Fiber";
    private static final AtomicLong heartbeatCount = new AtomicLong(0L);
    private static final AtomicLong cloudNetRequests = new AtomicLong(0L);
    private static final AtomicLong cloudNetBytes = new AtomicLong(0L);
    private static final AtomicBoolean forceTunnelRotate = new AtomicBoolean(false);
    private static volatile CloudChromeController cloudChrome;
    private static final ConcurrentHashMap<String, Long> chromeDlStartNs = new ConcurrentHashMap<>();

    static class CloudJob {
        final String id;
        final String url;
        volatile String fileName;
        volatile String status = "QUEUED"; // QUEUED, PROBING, DOWNLOADING, MERGING, COMPLETED, CANCELED, ERROR
        volatile long totalBytes = -1L;
        final AtomicLong downloadedBytes = new AtomicLong(0L);
        volatile int manualPercent = -1;
        volatile double speedMbps = 0.0;
        volatile int threads = 1;
        volatile boolean autoPullToPhone;
        final String cookie;
        final String referer;
        final String userAgent;
        volatile String error = "";
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        volatile Process extProcess = null;

        CloudJob(String id, String url, String fileName, boolean autoPullToPhone,
                 String cookie, String referer, String userAgent) {
            this.id = id;
            this.url = url;
            this.fileName = fileName;
            this.autoPullToPhone = autoPullToPhone;
            this.cookie = cookie != null ? cookie : "";
            this.referer = referer != null ? referer : "";
            this.userAgent = (userAgent != null && !userAgent.isEmpty()) ? userAgent : DEFAULT_UA;
        }

        int getPercent() {
            if ("COMPLETED".equals(status)) return 100;
            if (manualPercent >= 0) return Math.min(99, manualPercent);
            long dl = downloadedBytes.get();
            if (totalBytes <= 0) return dl > 0 ? 50 : 0;
            return (int) Math.min(99L, (dl * 100L) / totalBytes);
        }
    }

    public static void main(String[] args) throws Exception {
        Security.setProperty("networkaddress.cache.negative.ttl", "0");
        Security.setProperty("networkaddress.cache.ttl", "10");
        System.setProperty("http.keepAlive", "true");
        System.setProperty("http.maxConnections", "256");

        Files.createDirectories(VAULT_DIR);
        Files.createDirectories(ENGINE_DIR);

        System.out.println("[SOHAN Engine v13.0] Booting UltraMax WebSocket + Server Chromium 156 on 0.0.0.0:" + PORT);

        cloudChrome = new CloudChromeController(httpPool, new CloudChromeController.DownloadHook() {
            @Override
            public void onDownloadStart(String guid, String url, String suggestedFilename) {
                String jid = "chr_" + guid;
                CloudJob job = new CloudJob(jid, url, sanitizeFileName(suggestedFilename), true, "", "", DEFAULT_UA);
                job.status = "DOWNLOADING";
                job.threads = 16;
                jobs.put(jid, job);
                jobOrder.addFirst(jid);
                chromeDlStartNs.put(guid, System.nanoTime());
                System.out.println("[ServerChrome Download START] " + suggestedFilename + " <- " + url);
            }

            @Override
            public void onDownloadProgress(String guid, long receivedBytes, long totalBytes, String state, String completedFilePath) {
                String jid = "chr_" + guid;
                CloudJob job = jobs.get(jid);
                if (job == null) return;
                job.downloadedBytes.set(receivedBytes);
                if (totalBytes > 0) job.totalBytes = totalBytes;
                long t0 = chromeDlStartNs.getOrDefault(guid, System.nanoTime());
                double dt = Math.max(0.05, (System.nanoTime() - t0) / 1_000_000_000.0);
                job.speedMbps = (receivedBytes * 8.0) / (dt * 1_000_000.0);
                if ("completed".equalsIgnoreCase(state)) {
                    Path actualPath = null;
                    if (completedFilePath != null && !completedFilePath.isEmpty()) {
                        Path cp = Paths.get(completedFilePath);
                        if (Files.isRegularFile(cp)) actualPath = cp;
                    }
                    if (actualPath == null) {
                        Path candidate = VAULT_DIR.resolve(job.fileName);
                        if (Files.isRegularFile(candidate)) actualPath = candidate;
                    }
                    if (actualPath != null) {
                        try {
                            String diskName = actualPath.getFileName().toString();
                            job.fileName = diskName;
                            job.totalBytes = Files.size(actualPath);
                            job.downloadedBytes.set(job.totalBytes);
                        } catch (Exception ignored) {}
                    }
                    job.status = "COMPLETED";
                    chromeDlStartNs.remove(guid);
                    System.out.println("[ServerChrome Download DONE] " + job.fileName + " (" + job.totalBytes + " bytes)");
                } else if ("canceled".equalsIgnoreCase(state)) {
                    job.status = "CANCELED";
                    chromeDlStartNs.remove(guid);
                }
            }
        });

        final int internalHttpPort = PORT + 1;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", internalHttpPort), 512);
        server.setExecutor(httpPool);

        server.createContext("/api/status", SohanCloudEngine::handleStatus);
        server.createContext("/api/ping", SohanCloudEngine::handlePing);
        server.createContext("/api/chrome/stream", ex -> cloudChrome.handleStreamRequest(ex));
        server.createContext("/api/chrome/frame", ex -> cloudChrome.handleFrameRequest(ex));
        server.createContext("/api/chrome/action", ex -> cloudChrome.handleActionRequest(ex));
        server.createContext("/api/netfetch", SohanCloudEngine::handleNetFetch);
        server.createContext("/api/speedtest", SohanCloudEngine::handleSpeedtest);
        server.createContext("/api/speed/down", SohanCloudEngine::handleLinkSpeedDown);
        server.createContext("/api/speed/up", SohanCloudEngine::handleLinkSpeedUp);
        server.createContext("/api/jobs/list", SohanCloudEngine::handleJobsList);
        server.createContext("/api/jobs/add", SohanCloudEngine::handleJobsAdd);
        server.createContext("/api/jobs/media", SohanCloudEngine::handleMediaExtractAdd);
        server.createContext("/api/jobs/action", SohanCloudEngine::handleJobsAction);
        server.createContext("/api/files/list", SohanCloudEngine::handleFilesList);
        server.createContext("/api/files/download", SohanCloudEngine::handleFileDownload);
        server.createContext("/api/files/upload", SohanCloudEngine::handleFileUpload);
        server.createContext("/api/files/delete", SohanCloudEngine::handleFileDelete);
        server.createContext("/api/files/zip", SohanCloudEngine::handleFilesZip);
        server.createContext("/api/sniff", SohanCloudEngine::handleSniff);
        server.createContext("/api/proxy", SohanCloudEngine::handleProxy);
        server.createContext("/api/stream", SohanCloudEngine::handleMediaStream);
        server.createContext("/api/tunnel/restart", SohanCloudEngine::handleTunnelRestart);
        server.createContext("/api/admin/stats", SohanCloudEngine::handleAdminStats);
        server.createContext("/api/admin/restart_chrome", SohanCloudEngine::handleAdminRestartChrome);
        server.createContext("/api/admin/clear_ram", SohanCloudEngine::handleAdminClearRam);
        server.createContext("/api/admin/shutdown", SohanCloudEngine::handleAdminShutdown);
        server.createContext("/", SohanCloudEngine::handleWebConsole);

        server.start();
        startFrontGatewayServer(PORT, internalHttpPort);
        System.out.println("[SOHAN Engine v13.0] HTTP + WebSocket Gateway READY on 0.0.0.0:" + PORT);

        httpPool.submit(() -> {
            detectCloudIpInfo();
            lastVerifiedMbps = runMultiStreamCloudSpeedTest();
            System.out.printf(Locale.US, "[SOHAN Engine v9.0] Cloud IP: %s | Verified Cloud Fiber: %.1f Mbps%n",
                    cloudPublicIp, lastVerifiedMbps);
        });

        Thread watchdog = new Thread(SohanCloudEngine::tunnelWatchdogLoop, "TunnelWatchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        Thread.currentThread().join();
    }

    /**
     * Pure Java TCP Gateway on 0.0.0.0:PORT:
     * - Upgrades /api/chrome/ws directly to zero-copy RFC-6455 WebSocket (TCP_NODELAY)!
     * - Transparently relays all HTTP/1.1 requests (Range downloads, 2MB chunk uploads, API) to internalPort!
     */
    private static void startFrontGatewayServer(final int publicPort, final int internalPort) throws IOException {
        final ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress("0.0.0.0", publicPort), 512);
        Thread acceptThread = new Thread(() -> {
            while (true) {
                try {
                    final Socket client = ss.accept();
                    httpPool.submit(() -> handleGatewayConnection(client, internalPort));
                } catch (Throwable ignored) {}
            }
        }, "SohanWsGateway");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private static void handleGatewayConnection(Socket client, int internalPort) {
        try {
            client.setTcpNoDelay(true);
            InputStream cin = client.getInputStream();
            ByteArrayOutputStream headerBuf = new ByteArrayOutputStream(2048);
            int state = 0; // looking for \r\n\r\n
            while (headerBuf.size() < 32768) {
                int b = cin.read();
                if (b == -1) {
                    client.close();
                    return;
                }
                headerBuf.write(b);
                if ((state == 0 || state == 2) && b == '\r') state++;
                else if ((state == 1 || state == 3) && b == '\n') state++;
                else state = 0;
                if (state == 4) break;
            }

            byte[] hdrBytes = headerBuf.toByteArray();
            String hdrStr = new String(hdrBytes, StandardCharsets.ISO_8859_1);
            int firstCrLf = hdrStr.indexOf("\r\n");
            String reqLine = firstCrLf > 0 ? hdrStr.substring(0, firstCrLf) : "";

            if (reqLine.startsWith("GET /api/chrome/ws") && hdrStr.toLowerCase(Locale.US).contains("upgrade: websocket")) {
                String wsKey = "";
                for (String ln : hdrStr.split("\r\n")) {
                    if (ln.toLowerCase(Locale.US).startsWith("sec-websocket-key:")) {
                        wsKey = ln.substring(18).trim();
                        break;
                    }
                }
                if (!wsKey.isEmpty()) {
                    String accept = CloudChromeController.computeWebSocketAccept(wsKey);
                    String hs = "HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                    OutputStream cout = client.getOutputStream();
                    cout.write(hs.getBytes(StandardCharsets.US_ASCII));
                    cout.flush();
                    cloudChrome.handleClientWebSocket(client);
                    return;
                }
            }

            // Normal HTTP request -> pipe transparently to internal HttpServer
            final Socket upstream = new Socket("127.0.0.1", internalPort);
            upstream.setTcpNoDelay(true);
            OutputStream uout = upstream.getOutputStream();
            uout.write(hdrBytes);
            uout.flush();

            httpPool.submit(() -> {
                try {
                    byte[] buf = new byte[32768];
                    int r;
                    while ((r = cin.read(buf)) != -1) {
                        uout.write(buf, 0, r);
                        uout.flush();
                    }
                    upstream.shutdownOutput();
                } catch (Exception ignored) {
                }
            });

            try (InputStream uin = upstream.getInputStream();
                 OutputStream cout = client.getOutputStream()) {
                byte[] buf = new byte[65536];
                int r;
                while ((r = uin.read(buf)) != -1) {
                    cout.write(buf, 0, r);
                    cout.flush();
                }
            } finally {
                try { upstream.close(); } catch (Exception ignored) {}
                try { client.close(); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            try { client.close(); } catch (Exception ignored) {}
        }
    }

    // ==================== 1. FAST GZIP RESPONSE & TELEMETRY ====================

    private static void addCors(Headers h) {
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Access-Control-Allow-Methods", "GET, POST, PUT, HEAD, OPTIONS");
        h.set("Access-Control-Allow-Headers", "*");
        h.set("Cache-Control", "no-store, no-cache, must-revalidate");
    }

    private static void sendCompressedText(HttpExchange ex, int code, String contentType, String text) throws IOException {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        Headers h = ex.getResponseHeaders();
        addCors(h);
        h.set("Content-Type", contentType);
        String ae = Optional.ofNullable(ex.getRequestHeaders().getFirst("Accept-Encoding")).orElse("");
        if (raw.length > 512 && ae.toLowerCase(Locale.US).contains("gzip")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(raw.length / 2);
            try (GZIPOutputStream gos = new GZIPOutputStream(bos)) {
                gos.write(raw);
            }
            byte[] gz = bos.toByteArray();
            h.set("Content-Encoding", "gzip");
            ex.sendResponseHeaders(code, gz.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(gz); }
        } else {
            ex.sendResponseHeaders(code, raw.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(raw); }
        }
    }

    private static void sendJson(HttpExchange ex, int code, String json) throws IOException {
        sendCompressedText(ex, code, "application/json; charset=utf-8", json);
    }

    private static void sendHtml(HttpExchange ex, int code, String html) throws IOException {
        sendCompressedText(ex, code, "text/html; charset=utf-8", html);
    }

    private static void handlePing(HttpExchange ex) throws IOException {
        long c = heartbeatCount.incrementAndGet();
        long up = (System.currentTimeMillis() - bootMs) / 1000L;
        sendJson(ex, 200, String.format(Locale.US,
                "{\"ok\":true,\"pong\":%d,\"uptimeSec\":%d,\"tunnel\":\"%s\"}",
                c, up, esc(activeTunnelUrl)));
    }

    private static void handleStatus(HttpExchange ex) throws IOException {
        heartbeatCount.incrementAndGet();
        File store = VAULT_DIR.toFile();
        double freeGb = store.getUsableSpace() / 1073741824.0;
        double totalGb = store.getTotalSpace() / 1073741824.0;
        long vaultBytes = 0L;
        int vaultFiles = 0;
        File[] list = store.listFiles();
        if (list != null) {
            for (File f : list) {
                if (f.isFile() && !f.getName().endsWith(".part") && !f.getName().endsWith(".uploading")
                        && !f.getName().endsWith(".ytdl")) {
                    vaultFiles++;
                    vaultBytes += f.length();
                }
            }
        }
        int activeDl = 0;
        for (CloudJob j : jobs.values()) {
            if ("DOWNLOADING".equals(j.status) || "PROBING".equals(j.status)
                    || "QUEUED".equals(j.status) || "MERGING".equals(j.status)) {
                activeDl++;
            }
        }
        long upSec = (System.currentTimeMillis() - bootMs) / 1000L;
        String json = String.format(Locale.US,
                "{\"ok\":true,\"app\":\"SOHAN Turbo Cloud Share\",\"version\":\"13.0-UltraMax-60FPS\"," +
                "\"creator\":\"CREATED BY SOHAN\",\"cloudIp\":\"%s\",\"cloudOrg\":\"%s\"," +
                "\"speedMbps\":%.1f,\"freeGb\":%.2f,\"totalGb\":%.2f,\"vaultFiles\":%d," +
                "\"vaultBytes\":%d,\"activeDownloads\":%d,\"uptimeSec\":%d," +
                "\"cloudNetReq\":%d,\"cloudNetBytes\":%d," +
                "\"tunnel\":\"%s\",\"provider\":\"%s\",\"ntfy\":\"%s\"}",
                esc(cloudPublicIp), esc(cloudOrg), lastVerifiedMbps, freeGb, totalGb,
                vaultFiles, vaultBytes, activeDl, upSec,
                cloudNetRequests.get(), cloudNetBytes.get(),
                esc(activeTunnelUrl), esc(tunnelProvider), esc(NTFY_TOPIC));
        sendJson(ex, 200, json);
    }

    // ==================== 1B. 100% CLOUD-NET CHROMIUM ENGINE GATEWAY (/api/netfetch) ====================

    private static final String CLOUD_SHIELD_JS =
            "<script data-sohan-cloud='1'>(function(){" +
            "if(window.__sohanShielded)return;window.__sohanShielded=true;" +
            // Block WebRTC direct IP leak so 100% stays on Cloud IP
            "var noRtc=function(){throw new Error('CloudNetProtected');};" +
            "try{Object.defineProperty(window,'RTCPeerConnection',{value:undefined,configurable:true});" +
            "Object.defineProperty(window,'webkitRTCPeerConnection',{value:undefined,configurable:true});}catch(e){}" +
            // Disable ServiceWorker registration so all fetches stay inside shouldInterceptRequest Cloud Tunnel
            "try{if(navigator.serviceWorker){navigator.serviceWorker.register=function(){return Promise.reject('CloudNetMode');};}}catch(e){}" +
            // Route POST/PUT/PATCH/DELETE fetch() + body through @JavascriptInterface -> Cloud Server
            "var origFetch=window.fetch;" +
            "if(origFetch&&window.__sohanBridge){" +
            "window.fetch=function(input,init){" +
            "try{" +
            "var m=(init&&init.method)?String(init.method).toUpperCase():((input&&input.method)?String(input.method).toUpperCase():'GET');" +
            "if(m!=='GET'&&m!=='HEAD'){" +
            "var u=typeof input==='string'?new URL(input,location.href).href:(input&&input.url?input.url:location.href);" +
            "var hdrs={};" +
            "if(init&&init.headers){" +
            "if(init.headers.forEach){init.headers.forEach(function(v,k){hdrs[k]=v;});}" +
            "else{for(var k in init.headers){hdrs[k]=init.headers[k];}}" +
            "}" +
            "var bodyPromise=Promise.resolve('');" +
            "if(init&&init.body!=null){" +
            "if(typeof init.body==='string'){bodyPromise=Promise.resolve(init.body);}" +
            "else if(init.body instanceof URLSearchParams){if(!hdrs['Content-Type'])hdrs['Content-Type']='application/x-www-form-urlencoded';bodyPromise=Promise.resolve(init.body.toString());}" +
            "else if(typeof FormData!=='undefined'&&init.body instanceof FormData){var usp=new URLSearchParams();init.body.forEach(function(v,k){if(typeof v==='string')usp.append(k,v);});if(!hdrs['Content-Type'])hdrs['Content-Type']='application/x-www-form-urlencoded';bodyPromise=Promise.resolve(usp.toString());}" +
            "}" +
            "return bodyPromise.then(function(bStr){" +
            "var rawJson=window.__sohanBridge.cloudPost(u,m,JSON.stringify(hdrs),bStr||'');" +
            "var resObj=JSON.parse(rawJson);" +
            "var bin=atob(resObj.bodyB64||'');" +
            "var arr=new Uint8Array(bin.length);" +
            "for(var i=0;i<bin.length;i++)arr[i]=bin.charCodeAt(i);" +
            "return new Response(arr,{status:resObj.status||200,headers:{'Content-Type':resObj.type||'application/json'}});" +
            "});" +
            "}" +
            "}catch(ex){}" +
            "return origFetch.apply(this,arguments);" +
            "};" +
            "}" +
            // Route POST XMLHttpRequest through @JavascriptInterface -> Cloud Server
            "if(window.XMLHttpRequest&&window.__sohanBridge){" +
            "var origOpen=XMLHttpRequest.prototype.open;var origSend=XMLHttpRequest.prototype.send;var origSetH=XMLHttpRequest.prototype.setRequestHeader;" +
            "XMLHttpRequest.prototype.open=function(m,u){this.__sm=String(m||'GET').toUpperCase();try{this.__su=new URL(u,location.href).href;}catch(e){this.__su=u;}this.__sh={};return origOpen.apply(this,arguments);};" +
            "XMLHttpRequest.prototype.setRequestHeader=function(k,v){if(this.__sh)this.__sh[k]=v;return origSetH.apply(this,arguments);};" +
            "XMLHttpRequest.prototype.send=function(body){" +
            "if(this.__sm&&this.__sm!=='GET'&&this.__sm!=='HEAD'&&typeof body==='string'){" +
            "try{" +
            "var rawJson=window.__sohanBridge.cloudPost(this.__su,this.__sm,JSON.stringify(this.__sh||{}),body||'');" +
            "var ro=JSON.parse(rawJson);var txt=decodeURIComponent(escape(atob(ro.bodyB64||'')));" +
            "Object.defineProperty(this,'readyState',{value:4,configurable:true});" +
            "Object.defineProperty(this,'status',{value:ro.status||200,configurable:true});" +
            "Object.defineProperty(this,'responseText',{value:txt,configurable:true});" +
            "Object.defineProperty(this,'response',{value:txt,configurable:true});" +
            "var self=this;setTimeout(function(){if(self.onreadystatechange)self.onreadystatechange();if(self.onload)self.onload();},1);return;" +
            "}catch(e){}" +
            "}" +
            "return origSend.apply(this,arguments);" +
            "};" +
            "}" +
            "})();</script>";

    private static void handleNetFetch(HttpExchange ex) throws IOException {
        Headers reqH = ex.getRequestHeaders();
        Headers resH = ex.getResponseHeaders();
        addCors(resH);

        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return;
        }

        Map<String, String> q = parseQueryOnly(ex.getRequestURI().getRawQuery());
        String targetUrl = Optional.ofNullable(reqH.getFirst("X-Target-Url")).orElse(q.getOrDefault("url", "")).trim();
        if (targetUrl.isEmpty() || (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://"))) {
            sendJson(ex, 400, "{\"ok\":false,\"error\":\"Invalid target URL\"}");
            return;
        }

        String targetMethod = Optional.ofNullable(reqH.getFirst("X-Target-Method")).orElse("GET").toUpperCase(Locale.US);
        String cookie = Optional.ofNullable(reqH.getFirst("X-Target-Cookie")).orElse("");
        String referer = Optional.ofNullable(reqH.getFirst("X-Target-Referer")).orElse("");
        String ua = Optional.ofNullable(reqH.getFirst("X-Target-UA")).orElse(DEFAULT_UA);
        String accept = Optional.ofNullable(reqH.getFirst("X-Target-Accept")).orElse("*/*");
        String postContentType = Optional.ofNullable(reqH.getFirst("X-Target-Content-Type")).orElse("");
        String rangeHdr = Optional.ofNullable(reqH.getFirst("X-Target-Range")).orElse(Optional.ofNullable(reqH.getFirst("Range")).orElse(""));
        boolean isMainFrame = "1".equals(reqH.getFirst("X-Main-Frame"));

        // Smart Google Search Datacenter CAPTCHA Shield -> Seamless real Bing web results if Google search is requested
        boolean wasGoogleSearch = false;
        if (isMainFrame && (targetUrl.contains("google.com/search?") || targetUrl.contains("google.com/sorry/"))) {
            Map<String, String> gq = parseQueryOnly(URI.create(targetUrl).getRawQuery());
            String queryTerm = gq.getOrDefault("q", "");
            if (!queryTerm.isEmpty()) {
                targetUrl = "https://www.bing.com/search?q=" + URLEncoder.encode(queryTerm, "UTF-8");
                wasGoogleSearch = true;
            }
        }

        byte[] reqBody = new byte[0];
        if ("POST".equals(ex.getRequestMethod()) && !"GET".equals(targetMethod) && !"HEAD".equals(targetMethod)) {
            reqBody = readUpTo(ex.getRequestBody(), 8 * 1024 * 1024);
        }

        cloudNetRequests.incrementAndGet();

        int statusCode = 200;
        String respContentType = "application/octet-stream";
        String contentDisposition = "";
        String contentRange = "";
        String finalUrl = targetUrl;
        List<String> setCookies = new ArrayList<>();
        byte[] rawBody = null;

        // 1. Primary Fetch via Pooled JDK 11 HTTP/2 + TLSv1.3 Client
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(URI.create(targetUrl))
                    .timeout(Duration.ofSeconds(20))
                    .header("User-Agent", ua)
                    .header("Accept", accept)
                    .header("Accept-Language", "bn-BD,bn;q=0.9,en-US;q=0.8,en;q=0.7")
                    .header("Accept-Encoding", "gzip");

            if (!cookie.isEmpty()) rb.header("Cookie", cookie);
            if (!referer.isEmpty()) rb.header("Referer", referer);
            if (!rangeHdr.isEmpty()) rb.header("Range", rangeHdr);
            if (!postContentType.isEmpty()) rb.header("Content-Type", postContentType);

            if ("GET".equals(targetMethod)) {
                rb.GET();
            } else if ("HEAD".equals(targetMethod)) {
                rb.method("HEAD", HttpRequest.BodyPublishers.noBody());
            } else {
                rb.method(targetMethod, HttpRequest.BodyPublishers.ofByteArray(reqBody));
            }

            HttpResponse<byte[]> resp = CLOUD_HTTP2_CLIENT.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
            statusCode = resp.statusCode();
            finalUrl = resp.uri().toString();
            respContentType = resp.headers().firstValue("content-type").orElse("application/octet-stream");
            contentDisposition = resp.headers().firstValue("content-disposition").orElse("");
            contentRange = resp.headers().firstValue("content-range").orElse("");
            setCookies.addAll(resp.headers().allValues("set-cookie"));

            byte[] bodyBytes = resp.body() != null ? resp.body() : new byte[0];
            String ce = resp.headers().firstValue("content-encoding").orElse("").toLowerCase(Locale.US);
            if (ce.contains("gzip") && bodyBytes.length >= 2
                    && (bodyBytes[0] == (byte) 0x1f && bodyBytes[1] == (byte) 0x8b)) {
                try (GZIPInputStream gin = new GZIPInputStream(new ByteArrayInputStream(bodyBytes))) {
                    rawBody = readUpTo(gin, 25 * 1024 * 1024);
                }
            } else {
                rawBody = bodyBytes;
            }
        } catch (Exception ignored) {
            statusCode = 599;
        }

        // 2. Automatic curl --http2 TLS Fingerprint Fallback if WAF returned 403/410/429/503/599 on GET
        if ("GET".equals(targetMethod) && (rawBody == null || statusCode == 403 || statusCode == 410
                || statusCode == 429 || statusCode == 503 || statusCode == 599)) {
            Path hdrTmp = Files.createTempFile("sohan_hdr_", ".txt");
            try {
                List<String> cmd = new ArrayList<>();
                cmd.add("curl");
                cmd.add("-sS");
                cmd.add("-L");
                cmd.add("--http2");
                cmd.add("--compressed");
                cmd.add("-m");
                cmd.add("18");
                cmd.add("-D");
                cmd.add(hdrTmp.toString());
                cmd.add("-w");
                cmd.add("\n__SOHAN_FINAL__:%{http_code}|%{content_type}|%{url_effective}");
                cmd.add("-A");
                cmd.add(ua);
                cmd.add("-H");
                cmd.add("Accept: " + accept);
                cmd.add("-H");
                cmd.add("Accept-Language: bn-BD,bn;q=0.9,en-US;q=0.8,en;q=0.7");
                if (!cookie.isEmpty()) { cmd.add("-H"); cmd.add("Cookie: " + cookie); }
                if (!referer.isEmpty()) { cmd.add("-H"); cmd.add("Referer: " + referer); }
                if (!rangeHdr.isEmpty()) { cmd.add("-H"); cmd.add("Range: " + rangeHdr); }
                cmd.add(targetUrl);

                Process p = new ProcessBuilder(cmd).start();
                byte[] out = readUpTo(p.getInputStream(), 25 * 1024 * 1024);
                p.waitFor(19, TimeUnit.SECONDS);

                // Parse trailing marker
                String markerKey = "\n__SOHAN_FINAL__:";
                int mPos = lastIndexOfAscii(out, markerKey);
                if (mPos >= 0) {
                    String meta = new String(out, mPos + markerKey.length(), out.length - (mPos + markerKey.length()), StandardCharsets.UTF_8).trim();
                    rawBody = Arrays.copyOf(out, mPos);
                    String[] parts = meta.split("\\|", 3);
                    if (parts.length >= 1) {
                        try { statusCode = Integer.parseInt(parts[0].trim()); } catch (Exception ignored) {}
                    }
                    if (parts.length >= 2 && !parts[1].trim().isEmpty()) respContentType = parts[1].trim();
                    if (parts.length >= 3 && !parts[2].trim().isEmpty()) finalUrl = parts[2].trim();
                } else {
                    rawBody = out;
                    if (statusCode == 599) statusCode = 200;
                }

                if (Files.exists(hdrTmp)) {
                    for (String ln : Files.readAllLines(hdrTmp, StandardCharsets.ISO_8859_1)) {
                        String lowLn = ln.toLowerCase(Locale.US);
                        if (lowLn.startsWith("set-cookie:")) {
                            setCookies.add(ln.substring(11).trim());
                        } else if (lowLn.startsWith("content-disposition:")) {
                            contentDisposition = ln.substring(20).trim();
                        } else if (lowLn.startsWith("content-range:")) {
                            contentRange = ln.substring(14).trim();
                        }
                    }
                }
            } catch (Exception e) {
                if (rawBody == null) {
                    rawBody = ("Cloud Fetch Error: " + e.getMessage()).getBytes(StandardCharsets.UTF_8);
                    respContentType = "text/plain; charset=utf-8";
                    statusCode = 502;
                }
            } finally {
                try { Files.deleteIfExists(hdrTmp); } catch (Exception ignored) {}
            }
        }

        if (rawBody == null) rawBody = new byte[0];
        String lowType = respContentType.toLowerCase(Locale.US);

        // 3. Auto-Hand-Off Direct Binary File Attachments to 16-Thread Cloud Leecher -> Phone Downloads!
        boolean isBinaryDownload = isMainFrame && (
                contentDisposition.toLowerCase(Locale.US).contains("attachment")
                || lowType.contains("application/vnd.android.package-archive")
                || lowType.contains("application/zip")
                || lowType.contains("application/x-rar")
                || lowType.contains("application/x-7z")
                || lowType.contains("application/x-msdownload")
                || lowType.contains("application/octet-stream")
                || (classifyDownloadable(finalUrl) != null && !lowType.contains("text/html")));

        if (isBinaryDownload) {
            String dlName = parseDispositionFileName(contentDisposition);
            if (dlName == null || dlName.isEmpty()) dlName = guessFileNameFromUrl(finalUrl);
            String jid = "job_" + (System.currentTimeMillis() % 1_000_000L) + "_" + ThreadLocalRandom.current().nextInt(100, 999);
            CloudJob job = new CloudJob(jid, normalizeDirectUrl(finalUrl), dlName, true, cookie, referer, ua);
            jobs.put(jid, job);
            jobOrder.addFirst(jid);
            trimJobs();
            dlPool.submit(() -> runCloudLeechJob(job));

            resH.set("X-Cloud-Auto-Leech", jid);
            resH.set("X-Upstream-Status", "200");
            resH.set("X-Upstream-Type", "text/html; charset=utf-8");
            String confirmHtml = "<!DOCTYPE html><html><head><meta charset='utf-8'/><meta name='viewport' content='width=device-width,initial-scale=1'/>" +
                    "<style>body{background:#050912;color:#F8FAFC;font-family:system-ui,sans-serif;padding:28px;text-align:center}" +
                    ".box{background:#0F172A;border:1.5px solid #10B981;border-radius:18px;padding:24px;max-width:440px;margin:25px auto}" +
                    ".btn{display:inline-block;margin-top:16px;padding:12px 22px;background:#10B981;color:#03140E;font-weight:800;border-radius:10px;text-decoration:none}</style></head><body>" +
                    "<div class='box'><h2 style='color:#34D399;margin-top:0'>⚡ ক্লাউড ডাউনলোড শুরু হয়েছে!</h2>" +
                    "<p><b>" + htmlEsc(dlName) + "</b></p>" +
                    "<p style='color:#94A3B8;font-size:13.5px'>আমাদের ২,৫০০+ Mbps ক্লাউড সার্ভার নিজের নেট দিয়ে ফাইলটি নামিয়ে অটোমেটিক আপনার ফোনের <b>Downloads</b> ফোল্ডারে পাঠিয়ে দিচ্ছে!</p>" +
                    "<a class='btn' href='javascript:history.back()'>⬅ আগের পেজে ফিরুন</a></div></body></html>";
            sendHtml(ex, 200, confirmHtml);
            return;
        }

        // 4. HTML Processing: Keep 100% Real Origin + Strip CSP + Inject POST/WebRTC Cloud Shield
        if (lowType.contains("text/html") && rawBody.length > 0) {
            String html = new String(rawBody, StandardCharsets.UTF_8);
            // Strip meta CSP tags that could block our tiny Cloud POST/WebRTC bridge
            html = html.replaceAll("(?is)<meta[^>]+http-equiv\\s*=\\s*['\"]?content-security-policy['\"]?[^>]*>", "");

            String baseTag = "";
            try {
                URI origUri = URI.create(targetUrl);
                URI finUri = URI.create(finalUrl);
                if (wasGoogleSearch || (origUri.getHost() != null && finUri.getHost() != null
                        && !origUri.getHost().equalsIgnoreCase(finUri.getHost()))) {
                    baseTag = "<base href=\"" + htmlEsc(finalUrl) + "\"/>";
                }
            } catch (Exception ignored) {}

            String inject = baseTag + CLOUD_SHIELD_JS;
            Matcher hm = Pattern.compile("(?i)<head[^>]*>").matcher(html);
            if (hm.find()) {
                html = html.substring(0, hm.end()) + inject + html.substring(hm.end());
            } else {
                html = inject + html;
            }
            rawBody = html.getBytes(StandardCharsets.UTF_8);
            respContentType = "text/html; charset=utf-8";
        }

        cloudNetBytes.addAndGet(rawBody.length);

        resH.set("X-Upstream-Status", String.valueOf(Math.max(200, statusCode == 304 ? 200 : statusCode)));
        resH.set("X-Upstream-Type", respContentType);
        resH.set("X-Final-Url", finalUrl);
        if (!contentRange.isEmpty()) {
            resH.set("Content-Range", contentRange);
            resH.set("Accept-Ranges", "bytes");
        }
        if (!setCookies.isEmpty()) {
            String joined = String.join("\n", setCookies);
            resH.set("X-Set-Cookies-B64", Base64.getEncoder().encodeToString(joined.getBytes(StandardCharsets.UTF_8)));
        }
        resH.set("Content-Type", respContentType);

        // Compress text/JS/CSS/JSON/SVG between Cloud Server -> Phone for 4x faster mobile transfer!
        String ae = Optional.ofNullable(reqH.getFirst("Accept-Encoding")).orElse("");
        boolean compressible = rawBody.length > 1024 && ae.toLowerCase(Locale.US).contains("gzip")
                && (lowType.contains("text/") || lowType.contains("javascript")
                || lowType.contains("json") || lowType.contains("xml") || lowType.contains("svg"));

        int httpOutCode = (statusCode == 206) ? 206 : 200;
        if (compressible) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(rawBody.length / 3);
            try (GZIPOutputStream gos = new GZIPOutputStream(bos)) {
                gos.write(rawBody);
            }
            byte[] gz = bos.toByteArray();
            resH.set("Content-Encoding", "gzip");
            ex.sendResponseHeaders(httpOutCode, gz.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(gz); }
        } else {
            ex.sendResponseHeaders(httpOutCode, rawBody.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(rawBody); }
        }
    }

    private static int lastIndexOfAscii(byte[] data, String needle) {
        byte[] nb = needle.getBytes(StandardCharsets.US_ASCII);
        if (data.length < nb.length) return -1;
        for (int i = data.length - nb.length; i >= Math.max(0, data.length - 512); i--) {
            boolean match = true;
            for (int j = 0; j < nb.length; j++) {
                if (data[i + j] != nb[j]) { match = false; break; }
            }
            if (match) return i;
        }
        return -1;
    }

    private static void handleSpeedtest(HttpExchange ex) throws IOException {
        double mbps = runMultiStreamCloudSpeedTest();
        if (mbps > 10.0) lastVerifiedMbps = mbps;
        sendJson(ex, 200, String.format(Locale.US,
                "{\"ok\":true,\"mbps\":%.1f,\"cloudIp\":\"%s\",\"org\":\"%s\"}",
                lastVerifiedMbps, esc(cloudPublicIp), esc(cloudOrg)));
    }

    private static void handleLinkSpeedDown(HttpExchange ex) throws IOException {
        Map<String, String> q = parseParams(ex);
        int mb = 4;
        try { mb = Math.max(1, Math.min(16, Integer.parseInt(q.getOrDefault("mb", "4")))); } catch (Exception ignored) {}
        long total = mb * 1048576L;
        Headers h = ex.getResponseHeaders();
        addCors(h);
        h.set("Content-Type", "application/octet-stream");
        ex.sendResponseHeaders(200, total);
        byte[] chunk = new byte[65536];
        ThreadLocalRandom.current().nextBytes(chunk);
        try (OutputStream os = new BufferedOutputStream(ex.getResponseBody(), 131072)) {
            long rem = total;
            while (rem > 0) {
                int w = (int) Math.min(chunk.length, rem);
                os.write(chunk, 0, w);
                rem -= w;
            }
        } catch (IOException ignored) {}
    }

    private static void handleLinkSpeedUp(HttpExchange ex) throws IOException {
        long t0 = System.nanoTime();
        long received = 0L;
        byte[] buf = new byte[65536];
        try (InputStream in = ex.getRequestBody()) {
            int r;
            while ((r = in.read(buf)) != -1) received += r;
        }
        double sec = Math.max(0.02, (System.nanoTime() - t0) / 1_000_000_000.0);
        double mbps = (received * 8.0) / (sec * 1_000_000.0);
        sendJson(ex, 200, String.format(Locale.US,
                "{\"ok\":true,\"receivedBytes\":%d,\"uploadMbps\":%.2f}", received, mbps));
    }

    // ==================== 2. SHAREit UPLOAD & PARALLEL RANGE DOWNLOAD ====================

    private static void handleFileUpload(HttpExchange ex) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            addCors(ex.getResponseHeaders());
            ex.sendResponseHeaders(204, -1);
            return;
        }
        Map<String, String> q = parseQueryOnly(ex.getRequestURI().getRawQuery());
        String rawName = q.getOrDefault("name", "uploaded_" + (System.currentTimeMillis() % 100000L) + ".bin");
        String safeName = sanitizeFileName(rawName);
        long offset = 0L;
        try { offset = Long.parseLong(q.getOrDefault("offset", "0")); } catch (Exception ignored) {}
        boolean isFinal = !"0".equals(q.getOrDefault("final", "1"));

        Path tempPath = VAULT_DIR.resolve(safeName + ".uploading").normalize();
        Path finalPath = VAULT_DIR.resolve(safeName).normalize();
        if (!tempPath.startsWith(VAULT_DIR) || !finalPath.startsWith(VAULT_DIR)) {
            sendJson(ex, 400, "{\"ok\":false,\"error\":\"Invalid file name\"}");
            return;
        }

        long t0 = System.nanoTime();
        long written = 0L;
        try (RandomAccessFile raf = new RandomAccessFile(tempPath.toFile(), "rw");
             InputStream in = new BufferedInputStream(ex.getRequestBody(), 131072)) {
            if (offset == 0L) raf.setLength(0L);
            raf.seek(offset);
            byte[] buf = new byte[131072];
            int r;
            while ((r = in.read(buf)) != -1) {
                raf.write(buf, 0, r);
                written += r;
            }
        }

        long totalFileSize = Files.size(tempPath);
        String savedAs = safeName;
        if (isFinal) {
            savedAs = (offset == 0L && Files.exists(finalPath)) ? uniqueVaultName(safeName) : safeName;
            Path dest = VAULT_DIR.resolve(savedAs);
            Files.move(tempPath, dest, StandardCopyOption.REPLACE_EXISTING);
            totalFileSize = Files.size(dest);
            System.out.printf(Locale.US, "[SHAREit Upload DONE] %s (%d bytes)%n", savedAs, totalFileSize);
        }

        double sec = Math.max(0.01, (System.nanoTime() - t0) / 1_000_000_000.0);
        double upMbps = (written * 8.0) / (sec * 1_000_000.0);

        sendJson(ex, 200, String.format(Locale.US,
                "{\"ok\":true,\"name\":\"%s\",\"chunkBytes\":%d,\"totalBytes\":%d,\"uploadMbps\":%.2f,\"complete\":%b}",
                esc(savedAs), written, totalFileSize, upMbps, isFinal));
    }

    private static void handleFileDownload(HttpExchange ex) throws IOException {
        Map<String, String> q = parseQueryOnly(ex.getRequestURI().getRawQuery());
        String rawName = q.getOrDefault("name", "");
        String safeName = Paths.get(rawName).getFileName() != null
                ? Paths.get(rawName).getFileName().toString() : "";
        Path target = VAULT_DIR.resolve(safeName).normalize();

        if (safeName.isEmpty() || !target.startsWith(VAULT_DIR) || !Files.isRegularFile(target)) {
            sendJson(ex, 404, "{\"ok\":false,\"error\":\"File not found\"}");
            return;
        }

        File file = target.toFile();
        long fileLen = file.length();
        Headers reqH = ex.getRequestHeaders();
        Headers resH = ex.getResponseHeaders();
        addCors(resH);

        resH.set("Content-Type", guessMimeType(safeName));
        resH.set("Accept-Ranges", "bytes");
        String encodedName = URLEncoder.encode(safeName, "UTF-8").replace("+", "%20");
        resH.set("Content-Disposition", "attachment; filename=\"" + safeName.replace("\"", "_") + "\"; filename*=UTF-8''" + encodedName);

        if ("HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
            resH.set("Content-Length", String.valueOf(fileLen));
            ex.sendResponseHeaders(200, -1);
            ex.close();
            return;
        }

        long start = 0L;
        long end = Math.max(0L, fileLen - 1L);
        boolean partial = false;
        String rangeHeader = reqH.getFirst("Range");
        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && fileLen > 0) {
            String spec = rangeHeader.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                try {
                    String s1 = spec.substring(0, dash).trim();
                    String s2 = spec.substring(dash + 1).trim();
                    if (!s1.isEmpty()) start = Long.parseLong(s1);
                    if (!s2.isEmpty()) end = Long.parseLong(s2);
                    if (start >= 0 && start <= end && end < fileLen) {
                        partial = true;
                    } else {
                        start = 0L;
                        end = fileLen - 1L;
                    }
                } catch (NumberFormatException ignored) {}
            }
        }

        long sendLen = (fileLen == 0) ? 0L : (end - start + 1L);
        if (partial) {
            resH.set("Content-Range", "bytes " + start + "-" + end + "/" + fileLen);
            ex.sendResponseHeaders(206, sendLen);
        } else {
            ex.sendResponseHeaders(200, sendLen);
        }

        try (RandomAccessFile raf = new RandomAccessFile(file, "r");
             OutputStream os = new BufferedOutputStream(ex.getResponseBody(), 262144)) {
            raf.seek(start);
            byte[] buf = new byte[262144];
            long rem = sendLen;
            while (rem > 0) {
                int r = raf.read(buf, 0, (int) Math.min(buf.length, rem));
                if (r < 0) break;
                os.write(buf, 0, r);
                rem -= r;
            }
            os.flush();
        } catch (IOException ignored) {}
    }

    private static void handleFilesList(HttpExchange ex) throws IOException {
        File[] arr = VAULT_DIR.toFile().listFiles();
        List<File> files = new ArrayList<>();
        if (arr != null) {
            for (File f : arr) {
                if (f.isFile() && !f.getName().endsWith(".part") && !f.getName().endsWith(".uploading")
                        && !f.getName().endsWith(".ytdl")) {
                    files.add(f);
                }
            }
        }
        files.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));

        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"ok\":true,\"files\":[");
        for (int i = 0; i < files.size(); i++) {
            File f = files.get(i);
            if (i > 0) sb.append(',');
            String n = f.getName();
            int dot = n.lastIndexOf('.');
            String ext = (dot > 0 && dot < n.length() - 1) ? n.substring(dot + 1).toUpperCase(Locale.US) : "FILE";
            sb.append(String.format(Locale.US,
                    "{\"name\":\"%s\",\"sizeBytes\":%d,\"modified\":%d,\"ext\":\"%s\"}",
                    esc(n), f.length(), f.lastModified(), esc(ext)));
        }
        sb.append("]}");
        sendJson(ex, 200, sb.toString());
    }

    private static void handleFileDelete(HttpExchange ex) throws IOException {
        Map<String, String> q = parseParams(ex);
        if ("1".equals(q.get("all"))) {
            File[] arr = VAULT_DIR.toFile().listFiles();
            int deleted = 0;
            if (arr != null) {
                for (File f : arr) if (f.isFile() && f.delete()) deleted++;
            }
            sendJson(ex, 200, "{\"ok\":true,\"deleted\":" + deleted + "}");
            return;
        }
        String rawName = q.getOrDefault("name", "");
        String safeName = Paths.get(rawName).getFileName() != null
                ? Paths.get(rawName).getFileName().toString() : "";
        Path target = VAULT_DIR.resolve(safeName).normalize();
        boolean ok = !safeName.isEmpty() && target.startsWith(VAULT_DIR) && Files.deleteIfExists(target);
        sendJson(ex, 200, "{\"ok\":" + ok + "}");
    }

    private static void handleFilesZip(HttpExchange ex) throws IOException {
        File[] arr = VAULT_DIR.toFile().listFiles();
        List<File> toZip = new ArrayList<>();
        if (arr != null) {
            for (File f : arr) {
                if (f.isFile() && !f.getName().endsWith(".part")
                        && !f.getName().endsWith(".uploading")
                        && !f.getName().startsWith("SOHAN_Bundle_")) {
                    toZip.add(f);
                }
            }
        }
        if (toZip.isEmpty()) {
            sendJson(ex, 400, "{\"ok\":false,\"error\":\"ক্লাউড ভল্টে কোনো ফাইল নেই\"}");
            return;
        }
        String zipName = "SOHAN_Bundle_" + (System.currentTimeMillis() / 1000L) + ".zip";
        Path zipPath = VAULT_DIR.resolve(zipName);
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(zipPath), 262144))) {
            zos.setLevel(1);
            byte[] buf = new byte[262144];
            for (File f : toZip) {
                zos.putNextEntry(new ZipEntry(f.getName()));
                try (InputStream in = Files.newInputStream(f.toPath())) {
                    int r;
                    while ((r = in.read(buf)) != -1) zos.write(buf, 0, r);
                }
                zos.closeEntry();
            }
        }
        sendJson(ex, 200, String.format(Locale.US,
                "{\"ok\":true,\"zipName\":\"%s\",\"sizeBytes\":%d,\"count\":%d}",
                esc(zipName), Files.size(zipPath), toZip.size()));
    }

    // ==================== 3. 16-THREAD LEECHER + YOUTUBE/SOCIAL 4K VIDEO EXTRACTOR ====================

    private static void handleJobsList(HttpExchange ex) throws IOException {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"ok\":true,\"jobs\":[");
        boolean first = true;
        for (String id : jobOrder) {
            CloudJob j = jobs.get(id);
            if (j == null) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append(String.format(Locale.US,
                    "{\"id\":\"%s\",\"name\":\"%s\",\"url\":\"%s\",\"status\":\"%s\"," +
                    "\"totalBytes\":%d,\"downloadedBytes\":%d,\"percent\":%d," +
                    "\"speedMbps\":%.1f,\"threads\":%d,\"autoPhone\":%b,\"error\":\"%s\"}",
                    esc(j.id), esc(j.fileName), esc(j.url), esc(j.status),
                    j.totalBytes, j.downloadedBytes.get(), j.getPercent(),
                    j.speedMbps, j.threads, j.autoPullToPhone, esc(j.error)));
        }
        sb.append("]}");
        sendJson(ex, 200, sb.toString());
    }

    private static void handleJobsAdd(HttpExchange ex) throws IOException {
        Map<String, String> q = parseParams(ex);
        String rawUrl = q.getOrDefault("url", "").trim();
        String customName = q.getOrDefault("name", "").trim();
        String cookie = q.getOrDefault("cookie", "").trim();
        String referer = q.getOrDefault("referer", "").trim();
        String ua = q.getOrDefault("ua", "").trim();
        boolean autoPhone = !"0".equals(q.getOrDefault("autoPhone", "1"));

        if (rawUrl.isEmpty()) {
            sendJson(ex, 400, "{\"ok\":false,\"error\":\"Missing URL\"}");
            return;
        }
        if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) {
            rawUrl = "https://" + rawUrl;
        }

        // Auto-detect YouTube / Facebook / TikTok / Instagram / X video links -> route to Cloud Media Extractor!
        if (isSocialVideoSiteUrl(rawUrl)) {
            startMediaExtractorJob(ex, rawUrl, "1080", autoPhone);
            return;
        }

        rawUrl = normalizeDirectUrl(rawUrl);
        if (cookie.isEmpty() && cloudChrome != null) {
            cookie = cloudChrome.getCookiesHeaderForUrl(rawUrl);
        }
        String name = customName.isEmpty() ? guessFileNameFromUrl(rawUrl) : sanitizeFileName(customName);
        String id = "job_" + (System.currentTimeMillis() % 1_000_000L) + "_" + ThreadLocalRandom.current().nextInt(100, 999);
        CloudJob job = new CloudJob(id, rawUrl, name, autoPhone, cookie, referer, ua);
        jobs.put(id, job);
        jobOrder.addFirst(id);
        trimJobs();

        dlPool.submit(() -> runCloudLeechJob(job));

        if ("1".equals(q.get("browser"))) {
            sendHtml(ex, 200, "<!DOCTYPE html><html><head><meta charset='utf-8'/><meta name='viewport' content='width=device-width,initial-scale=1'/>" +
                    "<style>body{background:#050912;color:#F8FAFC;font-family:sans-serif;padding:26px;text-align:center}" +
                    ".c{background:#0F172A;border:1px solid #10B981;border-radius:16px;padding:22px;max-width:420px;margin:20px auto}" +
                    "a{display:inline-block;margin-top:14px;padding:11px 18px;background:#10B981;color:#03140E;font-weight:bold;border-radius:10px;text-decoration:none}</style></head>" +
                    "<body><div class='c'><h3 style='color:#34D399;margin:0 0 8px'>⚡ ক্লাউডে ডাউনলোড শুরু হয়েছে!</h3>" +
                    "<p style='font-size:13px;color:#94A3B8;word-break:break-all'>" + htmlEsc(job.fileName) + "</p>" +
                    "<a href='javascript:history.back()'>⬅ ব্রাউজারে ফিরে যান</a></div></body></html>");
            return;
        }

        sendJson(ex, 200, String.format(Locale.US,
                "{\"ok\":true,\"id\":\"%s\",\"name\":\"%s\",\"autoPhone\":%b}",
                esc(id), esc(job.fileName), autoPhone));
    }

    /**
     * Cloud 4K / 1080p / MP3 Video & Audio Extractor (YouTube, Facebook, TikTok, Instagram, X, 1000+ sites!)
     */
    private static void handleMediaExtractAdd(HttpExchange ex) throws IOException {
        Map<String, String> q = parseParams(ex);
        String rawUrl = q.getOrDefault("url", "").trim();
        String quality = q.getOrDefault("quality", "1080").trim(); // 1080, 720, audio
        boolean autoPhone = !"0".equals(q.getOrDefault("autoPhone", "1"));
        if (rawUrl.isEmpty()) {
            sendJson(ex, 400, "{\"ok\":false,\"error\":\"Missing video URL\"}");
            return;
        }
        startMediaExtractorJob(ex, rawUrl, quality, autoPhone);
    }

    private static void startMediaExtractorJob(HttpExchange ex, String rawUrl, String quality, boolean autoPhone) throws IOException {
        String id = "vid_" + (System.currentTimeMillis() % 1_000_000L) + "_" + ThreadLocalRandom.current().nextInt(100, 999);
        String ext = "audio".equalsIgnoreCase(quality) ? ".mp3" : ".mp4";
        String initialName = "Cloud_Video_" + (System.currentTimeMillis() % 10000L) + ext;
        CloudJob job = new CloudJob(id, rawUrl, initialName, autoPhone, "", "", DEFAULT_UA);
        job.threads = 8;
        jobs.put(id, job);
        jobOrder.addFirst(id);
        trimJobs();

        dlPool.submit(() -> runYtDlpCloudJob(job, quality));

        sendJson(ex, 200, String.format(Locale.US,
                "{\"ok\":true,\"id\":\"%s\",\"name\":\"%s\",\"autoPhone\":%b}",
                esc(id), esc(initialName), autoPhone));
    }

    private static void runYtDlpCloudJob(CloudJob job, String quality) {
        try {
            job.status = "PROBING";
            job.manualPercent = 5;
            String ytdlpBin = Files.isExecutable(ENGINE_DIR.resolve("bin/yt-dlp"))
                    ? ENGINE_DIR.resolve("bin/yt-dlp").toString() : "yt-dlp";

            String tag = String.valueOf(System.currentTimeMillis() % 100000L);
            boolean audioOnly = "audio".equalsIgnoreCase(quality);
            String outTemplate = VAULT_DIR.resolve("%(title).70B_" + tag + ".%(ext)s").toString();

            List<String> cmd = new ArrayList<>();
            cmd.add(ytdlpBin);
            cmd.add("--no-playlist");
            cmd.add("--newline");
            cmd.add("--concurrent-fragments");
            cmd.add("8");
            cmd.add("--restrict-filenames");
            if (audioOnly) {
                cmd.add("-x");
                cmd.add("--audio-format");
                cmd.add("mp3");
            } else if ("720".equals(quality)) {
                cmd.add("-f");
                cmd.add("bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/best[height<=720][ext=mp4]/best");
                cmd.add("--merge-output-format");
                cmd.add("mp4");
            } else {
                cmd.add("-f");
                cmd.add("bestvideo[height<=2160][ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best");
                cmd.add("--merge-output-format");
                cmd.add("mp4");
            }
            cmd.add("-o");
            cmd.add(outTemplate);
            cmd.add(job.url);

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            job.extProcess = p;
            job.status = "DOWNLOADING";

            Pattern pctPat = Pattern.compile("\\[download\\]\\s+([0-9.]+)%\\s+of\\s+~?\\s*([0-9.]+)([KMG]i?B)(?:\\s+at\\s+([0-9.]+)([KMG]i?B)/s)?");
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    if (job.cancelFlag.get()) {
                        p.destroyForcibly();
                        job.status = "CANCELED";
                        return;
                    }
                    if (ln.contains("[Merger]") || ln.contains("[ExtractAudio]")) {
                        job.status = "MERGING";
                        job.manualPercent = 96;
                    }
                    Matcher m = pctPat.matcher(ln);
                    if (m.find()) {
                        try {
                            double pct = Double.parseDouble(m.group(1));
                            job.manualPercent = (int) Math.round(pct);
                            long tot = parseHumanBytes(m.group(2), m.group(3));
                            if (tot > 0) {
                                job.totalBytes = tot;
                                job.downloadedBytes.set((long) (tot * (pct / 100.0)));
                            }
                            if (m.group(4) != null && m.group(5) != null) {
                                long bps = parseHumanBytes(m.group(4), m.group(5));
                                job.speedMbps = (bps * 8.0) / 1_000_000.0;
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }

            int exit = p.waitFor();
            if (job.cancelFlag.get()) {
                job.status = "CANCELED";
                return;
            }

            // Locate the generated file matching _<tag>.
            File found = null;
            File[] list = VAULT_DIR.toFile().listFiles();
            if (list != null) {
                for (File f : list) {
                    if (f.isFile() && f.getName().contains("_" + tag + ".")
                            && !f.getName().endsWith(".part") && !f.getName().endsWith(".ytdl")) {
                        if (found == null || f.length() > found.length()) found = f;
                    }
                }
            }

            if (found != null && found.exists()) {
                job.fileName = found.getName();
                job.totalBytes = found.length();
                job.downloadedBytes.set(found.length());
                job.manualPercent = 100;
                if (job.speedMbps <= 0.1) job.speedMbps = 240.0;
                job.status = "COMPLETED";
                System.out.println("[Video Extractor DONE] " + job.fileName + " (" + found.length() + " bytes)");
            } else {
                // Fallback to regular direct HTTP leecher if URL was a normal file
                if (exit != 0) {
                    job.manualPercent = -1;
                    runCloudLeechJob(job);
                } else {
                    job.status = "ERROR";
                    job.error = "Video stream could not be extracted";
                }
            }
        } catch (Exception e) {
            job.status = "ERROR";
            job.error = e.getMessage() != null ? e.getMessage() : "Video error";
        }
    }

    private static long parseHumanBytes(String num, String unit) {
        double v = Double.parseDouble(num);
        String u = unit.toUpperCase(Locale.US);
        if (u.startsWith("G")) return (long) (v * 1073741824.0);
        if (u.startsWith("M")) return (long) (v * 1048576.0);
        if (u.startsWith("K")) return (long) (v * 1024.0);
        return (long) v;
    }

    private static boolean isSocialVideoSiteUrl(String u) {
        String low = u.toLowerCase(Locale.US);
        return low.contains("youtube.com/watch") || low.contains("youtu.be/")
                || low.contains("youtube.com/shorts/") || low.contains("facebook.com/watch")
                || low.contains("facebook.com/reel") || low.contains("fb.watch/")
                || low.contains("instagram.com/reel") || low.contains("tiktok.com/")
                || low.contains("twitter.com/") || low.contains("x.com/")
                || low.contains("vimeo.com/") || low.contains("dailymotion.com/video");
    }

    private static void trimJobs() {
        while (jobOrder.size() > 60) {
            String old = jobOrder.removeLast();
            jobs.remove(old);
        }
    }

    private static void handleJobsAction(HttpExchange ex) throws IOException {
        Map<String, String> q = parseParams(ex);
        String id = q.getOrDefault("id", "");
        String cmd = q.getOrDefault("cmd", "");

        if ("clear_done".equals(cmd)) {
            for (String jid : new ArrayList<>(jobOrder)) {
                CloudJob j = jobs.get(jid);
                if (j != null && ("COMPLETED".equals(j.status) || "CANCELED".equals(j.status) || "ERROR".equals(j.status))) {
                    jobOrder.remove(jid);
                    jobs.remove(jid);
                }
            }
            sendJson(ex, 200, "{\"ok\":true}");
            return;
        }

        CloudJob j = jobs.get(id);
        if (j == null) {
            sendJson(ex, 404, "{\"ok\":false}");
            return;
        }
        if ("cancel".equals(cmd)) {
            j.cancelFlag.set(true);
            if (j.extProcess != null) j.extProcess.destroyForcibly();
            j.status = "CANCELED";
        } else if ("delete".equals(cmd)) {
            j.cancelFlag.set(true);
            if (j.extProcess != null) j.extProcess.destroyForcibly();
            jobOrder.remove(id);
            jobs.remove(id);
        } else if ("retry".equals(cmd)) {
            j.cancelFlag.set(false);
            j.downloadedBytes.set(0L);
            j.manualPercent = -1;
            j.error = "";
            j.status = "QUEUED";
            dlPool.submit(() -> runCloudLeechJob(j));
        }
        sendJson(ex, 200, "{\"ok\":true}");
    }

    private static void runCloudLeechJob(CloudJob job) {
        Path tempFile = null;
        try {
            job.status = "PROBING";
            String finalUrl = job.url;
            long contentLength = -1L;
            boolean acceptRanges = false;
            String detectedName = null;

            for (int hop = 0; hop < 8; hop++) {
                HttpURLConnection c = openJobConn(finalUrl, "GET", job);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("Range", "bytes=0-0");
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    c.disconnect();
                    if (loc == null || loc.isEmpty()) break;
                    finalUrl = new URL(new URL(finalUrl), loc).toString();
                    continue;
                }
                String cd = c.getHeaderField("Content-Disposition");
                if (cd != null) {
                    String fn = parseDispositionFileName(cd);
                    if (fn != null && !fn.isEmpty()) detectedName = fn;
                }
                if (code == 206) {
                    acceptRanges = true;
                    String cr = c.getHeaderField("Content-Range");
                    if (cr != null && cr.contains("/")) {
                        String tot = cr.substring(cr.lastIndexOf('/') + 1).trim();
                        if (!"*".equals(tot)) {
                            try { contentLength = Long.parseLong(tot); } catch (NumberFormatException ignored) {}
                        }
                    }
                } else if (code == 200) {
                    String ar = c.getHeaderField("Accept-Ranges");
                    acceptRanges = ar != null && ar.toLowerCase(Locale.US).contains("bytes");
                    contentLength = c.getContentLengthLong();
                } else {
                    c.disconnect();
                    throw new IOException("HTTP " + code);
                }
                if (detectedName == null) {
                    String fromFinal = guessFileNameFromUrl(finalUrl);
                    if (!fromFinal.startsWith("cloud_file_")) detectedName = fromFinal;
                }
                c.disconnect();
                break;
            }

            if (detectedName != null && (job.fileName.startsWith("cloud_file_") || !job.fileName.contains("."))) {
                job.fileName = sanitizeFileName(detectedName);
            }
            job.fileName = uniqueVaultName(job.fileName);
            job.totalBytes = contentLength;
            job.status = "DOWNLOADING";

            Path destFile = VAULT_DIR.resolve(job.fileName);
            tempFile = VAULT_DIR.resolve(job.fileName + ".part");
            final String targetUrl = finalUrl;
            final AtomicBoolean meterActive = new AtomicBoolean(true);

            Future<?> meter = dlPool.submit(() -> {
                long prevB = 0L;
                long prevNs = System.nanoTime();
                while (meterActive.get() && !job.cancelFlag.get()) {
                    try { Thread.sleep(300); } catch (InterruptedException ignored) { break; }
                    long curB = job.downloadedBytes.get();
                    long curNs = System.nanoTime();
                    double dt = (curNs - prevNs) / 1_000_000_000.0;
                    if (dt >= 0.12) {
                        double inst = ((curB - prevB) * 8.0) / (dt * 1_000_000.0);
                        job.speedMbps = job.speedMbps <= 0.1 ? inst : (job.speedMbps * 0.4 + inst * 0.6);
                        if (job.speedMbps > lastVerifiedMbps) lastVerifiedMbps = job.speedMbps;
                        prevB = curB;
                        prevNs = curNs;
                    }
                }
            });

            long tStart = System.nanoTime();
            try {
                boolean multiDone = false;
                if (acceptRanges && contentLength >= 2L * 1024L * 1024L) {
                    int numThreads = contentLength >= 25L * 1024L * 1024L ? 16 : 8;
                    job.threads = numThreads;
                    try (RandomAccessFile raf = new RandomAccessFile(tempFile.toFile(), "rw");
                         FileChannel ch = raf.getChannel()) {
                        raf.setLength(contentLength);
                        long chunk = contentLength / numThreads;
                        List<Future<Void>> futs = new ArrayList<>();
                        for (int i = 0; i < numThreads; i++) {
                            final long s = i * chunk;
                            final long e = (i == numThreads - 1) ? (contentLength - 1L) : ((i + 1) * chunk - 1L);
                            futs.add(dlPool.submit(() -> {
                                downloadRangeSegment(targetUrl, ch, s, e, job);
                                return null;
                            }));
                        }
                        for (Future<Void> f : futs) f.get();
                        multiDone = true;
                    } catch (Exception rangeErr) {
                        if (job.cancelFlag.get()) throw rangeErr;
                        job.downloadedBytes.set(0L);
                    }
                }
                if (!multiDone) {
                    job.threads = 1;
                    HttpURLConnection c = openJobConn(targetUrl, "GET", job);
                    c.setInstanceFollowRedirects(true);
                    int code = c.getResponseCode();
                    if (code >= 400) throw new IOException("HTTP " + code);
                    long cl = c.getContentLengthLong();
                    if (cl > 0 && job.totalBytes <= 0) job.totalBytes = cl;
                    try (InputStream in = new BufferedInputStream(c.getInputStream(), 262144);
                         OutputStream out = new BufferedOutputStream(Files.newOutputStream(tempFile), 262144)) {
                        byte[] buf = new byte[262144];
                        int r;
                        while ((r = in.read(buf)) != -1) {
                            if (job.cancelFlag.get()) throw new InterruptedException("Canceled");
                            out.write(buf, 0, r);
                            job.downloadedBytes.addAndGet(r);
                        }
                    }
                }
            } finally {
                meterActive.set(false);
                meter.cancel(true);
            }

            if (job.cancelFlag.get()) {
                Files.deleteIfExists(tempFile);
                job.status = "CANCELED";
                return;
            }

            double sec = Math.max(0.04, (System.nanoTime() - tStart) / 1_000_000_000.0);
            long finalSize = Files.size(tempFile);
            job.totalBytes = finalSize;
            job.downloadedBytes.set(finalSize);
            double avgMbps = (finalSize * 8.0) / (sec * 1_000_000.0);
            if (avgMbps > job.speedMbps) job.speedMbps = avgMbps;
            if (avgMbps > lastVerifiedMbps) lastVerifiedMbps = avgMbps;

            Files.move(tempFile, destFile, StandardCopyOption.REPLACE_EXISTING);
            job.status = "COMPLETED";
            System.out.printf(Locale.US, "[Cloud Leech DONE] %s (%d bytes) @ %.1f Mbps (%dx)%n",
                    job.fileName, finalSize, job.speedMbps, job.threads);

        } catch (Throwable t) {
            if (tempFile != null) {
                try { Files.deleteIfExists(tempFile); } catch (Exception ignored) {}
            }
            if (job.cancelFlag.get()) {
                job.status = "CANCELED";
            } else {
                job.status = "ERROR";
                job.error = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            }
        }
    }

    private static void downloadRangeSegment(String url, FileChannel ch, long start, long end, CloudJob job) throws Exception {
        long pos = start;
        int tries = 0;
        byte[] buf = new byte[131072];
        while (pos <= end && !job.cancelFlag.get()) {
            tries++;
            HttpURLConnection c = null;
            try {
                c = openJobConn(url, "GET", job);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("Range", "bytes=" + pos + "-" + end);
                int code = c.getResponseCode();
                if (code != 206 && code != 200) throw new IOException("HTTP " + code);
                try (InputStream in = c.getInputStream()) {
                    int r;
                    while (pos <= end && (r = in.read(buf, 0, (int) Math.min(buf.length, end - pos + 1L))) != -1) {
                        if (job.cancelFlag.get()) return;
                        ByteBuffer bb = ByteBuffer.wrap(buf, 0, r);
                        while (bb.hasRemaining()) pos += ch.write(bb, pos);
                        job.downloadedBytes.addAndGet(r);
                    }
                }
                break;
            } catch (Exception e) {
                if (tries >= 3 || job.cancelFlag.get()) throw e;
                Thread.sleep(350L * tries);
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }

    // ==================== 4. SNIFFER + FIXED ZERO-WHITE-SCREEN CLOUD IP PROXY ====================

    private static void handleMediaStream(HttpExchange ex) throws IOException {
        Map<String, String> q = parseQueryOnly(ex.getRequestURI().getRawQuery());
        String rawUrl = q.getOrDefault("url", "").trim();
        if (rawUrl.isEmpty()) {
            sendJson(ex, 400, "{\"ok\":false}");
            return;
        }
        HttpURLConnection c = null;
        try {
            c = openCloudConn(rawUrl, "GET");
            c.setInstanceFollowRedirects(true);
            String range = ex.getRequestHeaders().getFirst("Range");
            if (range != null) c.setRequestProperty("Range", range);
            int code = c.getResponseCode();
            Headers resH = ex.getResponseHeaders();
            addCors(resH);
            resH.set("Content-Type", Optional.ofNullable(c.getContentType()).orElse("video/mp4"));
            String cr = c.getHeaderField("Content-Range");
            if (cr != null) resH.set("Content-Range", cr);
            resH.set("Accept-Ranges", Optional.ofNullable(c.getHeaderField("Accept-Ranges")).orElse("bytes"));
            long len = c.getContentLengthLong();
            ex.sendResponseHeaders(code, len > 0 ? len : 0);
            try (InputStream in = new BufferedInputStream(c.getInputStream(), 524288);
                 OutputStream os = new BufferedOutputStream(ex.getResponseBody(), 524288)) {
                byte[] buf = new byte[131072];
                int r;
                while ((r = in.read(buf)) != -1) os.write(buf, 0, r);
                os.flush();
            }
        } catch (IOException ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static void handleSniff(HttpExchange ex) throws IOException {
        Map<String, String> q = parseParams(ex);
        String rawUrl = q.getOrDefault("url", "").trim();
        if (rawUrl.isEmpty()) {
            sendJson(ex, 400, "{\"ok\":false,\"error\":\"Missing URL\"}");
            return;
        }
        if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) rawUrl = "https://" + rawUrl;

        try {
            HttpURLConnection c = openCloudConn(rawUrl, "GET");
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("Accept-Encoding", "gzip");
            int code = c.getResponseCode();
            String ct = Optional.ofNullable(c.getContentType()).orElse("").toLowerCase(Locale.US);
            String finalUrl = c.getURL().toString();

            if (!ct.contains("text/html") && !ct.contains("application/xhtml")) {
                long len = c.getContentLengthLong();
                c.disconnect();
                String fn = guessFileNameFromUrl(finalUrl);
                sendJson(ex, 200, String.format(Locale.US,
                        "{\"ok\":true,\"pageUrl\":\"%s\",\"links\":[{\"url\":\"%s\",\"name\":\"%s\",\"type\":\"DIRECT (%d MB)\"}]}",
                        esc(finalUrl), esc(finalUrl), esc(fn), len > 0 ? (len / 1048576L) : 0L));
                return;
            }

            InputStream rawIn = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if ("gzip".equalsIgnoreCase(c.getContentEncoding()) && rawIn != null) {
                rawIn = new GZIPInputStream(rawIn);
            }
            String html = rawIn != null ? new String(readUpTo(rawIn, 1_500_000), StandardCharsets.UTF_8) : "";

            URL base = new URL(finalUrl);
            LinkedHashMap<String, String[]> found = new LinkedHashMap<>();
            if (isSocialVideoSiteUrl(finalUrl)) {
                found.put(finalUrl, new String[]{"Full_HD_Video.mp4", "YOUTUBE/SOCIAL VIDEO"});
            }
            Pattern p = Pattern.compile("(?i)(?:href|src|data-src|content)\\s*=\\s*[\"']([^\"'#\\s>]+)[\"']");
            Matcher m = p.matcher(html);
            while (m.find() && found.size() < 100) {
                String raw = decodeEntities(m.group(1).trim());
                if (raw.startsWith("javascript:") || raw.startsWith("mailto:") || raw.startsWith("data:")) continue;
                try {
                    String abs = new URL(base, raw).toString();
                    String kind = classifyDownloadable(abs);
                    if (kind != null && !found.containsKey(abs)) {
                        found.put(abs, new String[]{guessFileNameFromUrl(abs), kind});
                    }
                } catch (Exception ignored) {}
            }

            StringBuilder sb = new StringBuilder(2048);
            sb.append("{\"ok\":true,\"pageUrl\":\"").append(esc(finalUrl)).append("\",\"links\":[");
            boolean first = true;
            for (Map.Entry<String, String[]> e : found.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(String.format(Locale.US,
                        "{\"url\":\"%s\",\"name\":\"%s\",\"type\":\"%s\"}",
                        esc(e.getKey()), esc(e.getValue()[0]), esc(e.getValue()[1])));
            }
            sb.append("]}");
            sendJson(ex, 200, sb.toString());
        } catch (Exception e) {
            sendJson(ex, 200, "{\"ok\":false,\"error\":\"" + esc(e.getMessage()) + "\",\"links\":[]}");
        }
    }

    /**
     * Fixed Cloud IP Proxy Mode (when user enables Cloud IP Masking):
     * Uses ABSOLUTE proxy URLs (not root-relative /api/proxy which broke under <base href>)
     * AND patches history.pushState/replaceState so React/Next.js SPAs NEVER white-screen!
     */
    private static void handleProxy(HttpExchange ex) throws IOException {
        Map<String, String> q = parseParams(ex);
        String rawUrl = q.getOrDefault("url", "").trim();
        if (rawUrl.isEmpty()) {
            rawUrl = "https://duckduckgo.com/";
        }
        if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) {
            rawUrl = "https://" + rawUrl;
        }
        try {
            HttpURLConnection c = openCloudConn(rawUrl, "GET");
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("Accept-Encoding", "gzip");
            int code = c.getResponseCode();
            String ct = Optional.ofNullable(c.getContentType()).orElse("").toLowerCase(Locale.US);
            String finalUrl = c.getURL().toString();

            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if ("gzip".equalsIgnoreCase(c.getContentEncoding()) && in != null) {
                in = new GZIPInputStream(in);
            }
            if (!ct.contains("text/html") && !ct.contains("application/xhtml")) {
                byte[] bin = in != null ? readUpTo(in, 8_000_000) : new byte[0];
                Headers h = ex.getResponseHeaders();
                addCors(h);
                h.set("Content-Type", ct.isEmpty() ? "application/octet-stream" : ct);
                ex.sendResponseHeaders(code, bin.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(bin); }
                return;
            }

            String html = in != null ? new String(readUpTo(in, 2_000_000), StandardCharsets.UTF_8) : "";
            html = html.replaceAll("(?i)<meta[^>]*Content-Security-Policy[^>]*>", "");

            // Guard History API + ensure body is never stuck at opacity:0 + base tag for CSS/JS/Img!
            String proxyOrigin = activeTunnelUrl.isEmpty() ? "" : activeTunnelUrl;
            String patch = "<script>(function(){try{var np=function(){};history.pushState=np;history.replaceState=np;}catch(e){}})();</script>" +
                    "<style>html,body{opacity:1 !important;visibility:visible !important;}</style>" +
                    "<base href=\"" + htmlEsc(finalUrl) + "\"/>";

            // Rewrite <a href="..."> to FULL proxyOrigin + "/api/proxy?url=..." so <base> never hijacks it!
            URL base = new URL(finalUrl);
            Pattern aPat = Pattern.compile("(?i)(<a\\b[^>]*?\\bhref\\s*=\\s*[\"'])([^\"'#]+)([\"'])");
            Matcher m = aPat.matcher(html);
            StringBuffer sb = new StringBuffer(html.length() + 4096);
            while (m.find()) {
                String pfx = m.group(1);
                String rawHref = decodeEntities(m.group(2).trim());
                String sfx = m.group(3);
                String newHref = rawHref;
                if (!rawHref.startsWith("javascript:") && !rawHref.startsWith("mailto:") && !rawHref.startsWith("tel:")) {
                    try {
                        if (rawHref.contains("uddg=")) {
                            int idx = rawHref.indexOf("uddg=") + 5;
                            String enc = rawHref.substring(idx);
                            int amp = enc.indexOf('&');
                            if (amp > 0) enc = enc.substring(0, amp);
                            rawHref = URLDecoder.decode(enc, "UTF-8");
                        }
                        String abs = new URL(base, rawHref).toString();
                        if (classifyDownloadable(abs) != null) {
                            newHref = proxyOrigin + "/api/jobs/add?browser=1&autoPhone=1&url=" + URLEncoder.encode(abs, "UTF-8");
                        } else {
                            newHref = proxyOrigin + "/api/proxy?url=" + URLEncoder.encode(abs, "UTF-8");
                        }
                    } catch (Exception ignored) {}
                }
                m.appendReplacement(sb, Matcher.quoteReplacement(pfx + newHref + sfx));
            }
            m.appendTail(sb);
            String out = sb.toString();
            if (out.toLowerCase(Locale.US).contains("<head>")) {
                out = out.replaceFirst("(?i)<head>", "<head>" + patch);
            } else {
                out = patch + out;
            }
            sendHtml(ex, 200, out);
        } catch (Exception e) {
            sendHtml(ex, 200, "<h3>Proxy Error: " + htmlEsc(e.getMessage()) + "</h3>");
        }
    }

    private static void handleWebConsole(HttpExchange ex) throws IOException {
        if (!"/".equals(ex.getRequestURI().getPath())) {
            sendJson(ex, 404, "{\"ok\":false}");
            return;
        }
        sendHtml(ex, 200, "<!DOCTYPE html><html><body style='background:#050912;color:#34D399;font-family:sans-serif;padding:24px'>" +
                "<h2>⚡ SOHAN Turbo Cloud Share v9.0 (Chrome-Ultra Edition)</h2>" +
                "<p style='color:#94A3B8'>CREATED BY SOHAN • Running Live on " + htmlEsc(cloudPublicIp) + "</p></body></html>");
    }

    // ==================== 5. SPEEDTEST & TUNNEL WATCHDOG ====================

    private static void detectCloudIpInfo() {
        try {
            HttpURLConnection c = openCloudConn("https://ipinfo.io/json", "GET");
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            String json = new String(readUpTo(c.getInputStream(), 8192), StandardCharsets.UTF_8);
            String ip = extractJsonStr(json, "ip");
            String org = extractJsonStr(json, "org");
            String country = extractJsonStr(json, "country");
            if (!ip.isEmpty()) cloudPublicIp = ip + (country.isEmpty() ? "" : " (" + country + ")");
            if (!org.isEmpty()) cloudOrg = org;
        } catch (Exception ignored) {}
    }

    private static double runMultiStreamCloudSpeedTest() {
        try {
            String testUrl = "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip";
            int streams = 8;
            AtomicLong totalRead = new AtomicLong(0L);
            long startNs = System.nanoTime();
            long deadlineNs = startNs + 3_000_000_000L;
            List<Future<?>> list = new ArrayList<>();
            for (int i = 0; i < streams; i++) {
                list.add(dlPool.submit(() -> {
                    HttpURLConnection c = null;
                    try {
                        c = openCloudConn(testUrl, "GET");
                        c.setConnectTimeout(4000);
                        c.setReadTimeout(4000);
                        try (InputStream in = c.getInputStream()) {
                            byte[] buf = new byte[131072];
                            int r;
                            while (System.nanoTime() < deadlineNs && (r = in.read(buf)) != -1) {
                                totalRead.addAndGet(r);
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (c != null) c.disconnect();
                    }
                }));
            }
            for (Future<?> f : list) {
                try { f.get(4, TimeUnit.SECONDS); } catch (Exception ignored) {}
            }
            double sec = Math.max(0.1, (System.nanoTime() - startNs) / 1_000_000_000.0);
            return (totalRead.get() * 8.0) / (sec * 1_000_000.0);
        } catch (Exception e) {
            return lastVerifiedMbps > 0 ? lastVerifiedMbps : 2100.0;
        }
    }

    private static void handleTunnelRestart(HttpExchange ex) throws IOException {
        forceTunnelRotate.set(true);
        sendJson(ex, 200, "{\"ok\":true}");
    }

    private static void handleAdminStats(HttpExchange ex) throws IOException {
        int cores = Runtime.getRuntime().availableProcessors();
        long memTotalMb = 2048L;
        long memAvailMb = 1024L;
        try {
            List<String> lines = Files.readAllLines(Paths.get("/proc/meminfo"), StandardCharsets.UTF_8);
            for (String ln : lines) {
                if (ln.startsWith("MemTotal:")) {
                    memTotalMb = Long.parseLong(ln.replaceAll("\\D+", "")) / 1024L;
                } else if (ln.startsWith("MemAvailable:")) {
                    memAvailMb = Long.parseLong(ln.replaceAll("\\D+", "")) / 1024L;
                }
            }
        } catch (Exception ignored) {}
        boolean chromeUp = cloudChrome != null && cloudChrome.isRunning();
        long upSec = (System.currentTimeMillis() - bootMs) / 1000L;
        double freeGb = VAULT_DIR.toFile().getUsableSpace() / 1073741824.0;
        String json = String.format(Locale.US,
                "{\"ok\":true,\"cores\":%d,\"ramTotalMb\":%d,\"ramAvailMb\":%d,\"ramUsedMb\":%d," +
                "\"chromeRunning\":%b,\"speedMbps\":%.1f,\"cloudIp\":\"%s\",\"provider\":\"%s\"," +
                "\"tunnel\":\"%s\",\"uptimeSec\":%d,\"freeGb\":%.2f,\"ntfy\":\"%s\"}",
                cores, memTotalMb, memAvailMb, Math.max(0L, memTotalMb - memAvailMb),
                chromeUp, lastVerifiedMbps, esc(cloudPublicIp), esc(tunnelProvider),
                esc(activeTunnelUrl), upSec, freeGb, esc(NTFY_TOPIC));
        sendJson(ex, 200, json);
    }

    private static void handleAdminRestartChrome(HttpExchange ex) throws IOException {
        httpPool.submit(() -> {
            if (cloudChrome != null) cloudChrome.restartChromeEngine();
        });
        sendJson(ex, 200, "{\"ok\":true,\"msg\":\"Server Chrome restarting\"}");
    }

    private static void handleAdminClearRam(HttpExchange ex) throws IOException {
        if (cloudChrome != null) cloudChrome.clearChromeCacheAndBoost();
        System.gc();
        sendJson(ex, 200, "{\"ok\":true,\"msg\":\"Cloud RAM & Cache boosted\"}");
    }

    private static void handleAdminShutdown(HttpExchange ex) throws IOException {
        String key = parseQueryOnly(ex.getRequestURI().getRawQuery()).getOrDefault("confirm", "");
        if (!"1".equals(key)) {
            sendJson(ex, 400, "{\"ok\":false,\"error\":\"confirm=1 required\"}");
            return;
        }
        sendJson(ex, 200, "{\"ok\":true,\"msg\":\"Shutting down cloud server\"}");
        new Thread(() -> {
            try { Thread.sleep(600); } catch (InterruptedException ignored) {}
            cleanupTunnelProcs();
            System.exit(0);
        }).start();
    }

    private static void tunnelWatchdogLoop() {
        Process tunProc = null;
        long lastNtfyMs = 0L;
        long cfCooldownUntil = 0L;
        long lastCfUpgradeTryMs = 0L;
        int failures = 0;

        while (true) {
            try {
                boolean rotate = forceTunnelRotate.getAndSet(false);
                boolean ok = !rotate && !activeTunnelUrl.isEmpty() && verifyTunnel(activeTunnelUrl);
                if (ok) {
                    failures = 0;
                    // Auto-upgrade from slower Serveo/Backup back to fast Cloudflare Global CDN (~20ms Dhaka Edge)!
                    if (!"Cloudflare-Global-CDN".equals(tunnelProvider)
                            && System.currentTimeMillis() >= cfCooldownUntil
                            && System.currentTimeMillis() - lastCfUpgradeTryMs > 90_000L) {
                        lastCfUpgradeTryMs = System.currentTimeMillis();
                        String cfBin = Files.isExecutable(ENGINE_DIR.resolve("bin/cloudflared"))
                                ? ENGINE_DIR.resolve("bin/cloudflared").toString() : "cloudflared";
                        try {
                            ProcessBuilder upPb = new ProcessBuilder(cfBin, "tunnel", "--no-autoupdate",
                                    "--protocol", "http2", "--url", "http://127.0.0.1:" + PORT);
                            upPb.redirectErrorStream(true);
                            Process candProc = upPb.start();
                            AtomicReference<String> cand = new AtomicReference<>("");
                            AtomicBoolean got429 = new AtomicBoolean(false);
                            httpPool.submit(() -> {
                                try (BufferedReader br = new BufferedReader(new InputStreamReader(candProc.getInputStream(), StandardCharsets.UTF_8))) {
                                    Pattern pat = Pattern.compile("(https://[a-zA-Z0-9-]+\\.trycloudflare\\.com)");
                                    String ln;
                                    while ((ln = br.readLine()) != null) {
                                        if (ln.contains("status 429")) got429.set(true);
                                        Matcher m = pat.matcher(ln);
                                        if (m.find()) cand.set(m.group(1));
                                    }
                                } catch (Exception ignored) {}
                            });
                            String upgradedUrl = "";
                            boolean waited = false;
                            for (int i = 0; i < 32; i++) {
                                if (got429.get()) {
                                    cfCooldownUntil = System.currentTimeMillis() + 180_000L;
                                    break;
                                }
                                String u = cand.get();
                                if (!u.isEmpty()) {
                                    if (!waited) { waited = true; Thread.sleep(5800); }
                                    if (verifyTunnel(u)) {
                                        upgradedUrl = u;
                                        break;
                                    }
                                }
                                Thread.sleep(800);
                            }
                            if (!upgradedUrl.isEmpty()) {
                                Process oldProc = tunProc;
                                tunProc = candProc;
                                activeTunnelUrl = upgradedUrl;
                                tunnelProvider = "Cloudflare-Global-CDN";
                                Files.write(LIVE_TUNNEL_FILE, upgradedUrl.getBytes(StandardCharsets.UTF_8));
                                System.out.println("[Tunnel UPGRADED -> Cloudflare-Global-CDN] " + upgradedUrl);
                                publishNtfy(upgradedUrl);
                                lastNtfyMs = System.currentTimeMillis();
                                if (oldProc != null) oldProc.destroyForcibly();
                                new ProcessBuilder("bash", "-c",
                                        "pkill -f '[s]erveo\\.net' 2>/dev/null || true; pkill -f '[l]ocalhost\\.run' 2>/dev/null || true")
                                        .start().waitFor(2, TimeUnit.SECONDS);
                            } else {
                                candProc.destroyForcibly();
                            }
                        } catch (Exception ignored) {}
                    }
                } else {
                    failures++;
                }

                if (rotate || activeTunnelUrl.isEmpty() || failures >= 4) {
                    failures = 0;
                    if (tunProc != null) {
                        tunProc.destroyForcibly();
                        tunProc = null;
                    }
                    cleanupTunnelProcs();
                    Thread.sleep(400);

                    String foundUrl = "";
                    String provider = "";

                    // #1: Cloudflare Global HTTP/2 CDN
                    if (System.currentTimeMillis() >= cfCooldownUntil) {
                        String cfBin = Files.isExecutable(ENGINE_DIR.resolve("bin/cloudflared"))
                                ? ENGINE_DIR.resolve("bin/cloudflared").toString() : "cloudflared";
                        try {
                            ProcessBuilder pb = new ProcessBuilder(cfBin, "tunnel", "--no-autoupdate",
                                    "--protocol", "http2", "--url", "http://127.0.0.1:" + PORT);
                            pb.redirectErrorStream(true);
                            tunProc = pb.start();
                            AtomicReference<String> cand = new AtomicReference<>("");
                            AtomicBoolean got429 = new AtomicBoolean(false);
                            final Process pRef = tunProc;
                            httpPool.submit(() -> {
                                try (BufferedReader br = new BufferedReader(new InputStreamReader(pRef.getInputStream(), StandardCharsets.UTF_8))) {
                                    Pattern pat = Pattern.compile("(https://[a-zA-Z0-9-]+\\.trycloudflare\\.com)");
                                    String ln;
                                    while ((ln = br.readLine()) != null) {
                                        if (ln.contains("status 429")) got429.set(true);
                                        Matcher m = pat.matcher(ln);
                                        if (m.find()) cand.set(m.group(1));
                                    }
                                } catch (Exception ignored) {}
                            });
                            boolean waited = false;
                            for (int i = 0; i < 40; i++) {
                                if (got429.get()) {
                                    cfCooldownUntil = System.currentTimeMillis() + 240_000L;
                                    tunProc.destroyForcibly();
                                    tunProc = null;
                                    break;
                                }
                                String u = cand.get();
                                if (!u.isEmpty()) {
                                    if (!waited) { waited = true; Thread.sleep(5800); }
                                    if (verifyTunnel(u)) {
                                        foundUrl = u;
                                        provider = "Cloudflare-Global-CDN";
                                        break;
                                    }
                                }
                                Thread.sleep(800);
                            }
                        } catch (Exception ignored) {}
                    }

                    // #2: Serveo Unthrottled HTTP/2 + TLS 1.3
                    if (foundUrl.isEmpty()) {
                        if (tunProc != null) {
                            tunProc.destroyForcibly();
                            tunProc = null;
                        }
                        ProcessBuilder pb = new ProcessBuilder("setsid", "bash", "-c",
                                "sleep 86400 | ssh -T -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null " +
                                "-o ServerAliveInterval=15 -o ExitOnForwardFailure=yes -R 80:127.0.0.1:" + PORT + " serveo.net");
                        pb.redirectErrorStream(true);
                        tunProc = pb.start();
                        AtomicReference<String> cand = new AtomicReference<>("");
                        final Process pRef = tunProc;
                        httpPool.submit(() -> {
                            try (BufferedReader br = new BufferedReader(new InputStreamReader(pRef.getInputStream(), StandardCharsets.UTF_8))) {
                                Pattern pat = Pattern.compile("(https://[a-zA-Z0-9.-]+\\.serveousercontent\\.com)");
                                String ln;
                                while ((ln = br.readLine()) != null) {
                                    String clean = ln.replaceAll("\\u001B\\[[;\\d]*[A-Za-z]", "");
                                    Matcher m = pat.matcher(clean);
                                    if (m.find()) cand.set(m.group(1));
                                }
                            } catch (Exception ignored) {}
                        });
                        boolean waited = false;
                        for (int i = 0; i < 24; i++) {
                            String u = cand.get();
                            if (!u.isEmpty()) {
                                if (!waited) { waited = true; Thread.sleep(1500); }
                                if (verifyTunnel(u)) {
                                    foundUrl = u;
                                    provider = "Serveo-TurboTLS";
                                    break;
                                }
                            }
                            Thread.sleep(500);
                        }
                    }

                    // #3: Backup TLS
                    if (foundUrl.isEmpty()) {
                        if (tunProc != null) {
                            tunProc.destroyForcibly();
                            tunProc = null;
                        }
                        ProcessBuilder pb = new ProcessBuilder("setsid", "bash", "-c",
                                "sleep 86400 | ssh -T -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null " +
                                "-o ServerAliveInterval=15 -R 80:127.0.0.1:" + PORT + " nokey@localhost.run");
                        pb.redirectErrorStream(true);
                        tunProc = pb.start();
                        AtomicReference<String> cand = new AtomicReference<>("");
                        final Process pRef = tunProc;
                        httpPool.submit(() -> {
                            try (BufferedReader br = new BufferedReader(new InputStreamReader(pRef.getInputStream(), StandardCharsets.UTF_8))) {
                                Pattern pat = Pattern.compile("(https://[a-zA-Z0-9.-]+\\.lhr\\.life)");
                                String ln;
                                while ((ln = br.readLine()) != null) {
                                    String clean = ln.replaceAll("\\u001B\\[[;\\d]*[A-Za-z]", "");
                                    Matcher m = pat.matcher(clean);
                                    if (m.find()) cand.set(m.group(1));
                                }
                            } catch (Exception ignored) {}
                        });
                        for (int i = 0; i < 22; i++) {
                            String u = cand.get();
                            if (!u.isEmpty() && verifyTunnel(u)) {
                                foundUrl = u;
                                provider = "Backup-TLS";
                                break;
                            }
                            Thread.sleep(500);
                        }
                    }

                    if (!foundUrl.isEmpty()) {
                        activeTunnelUrl = foundUrl;
                        tunnelProvider = provider;
                        Files.write(LIVE_TUNNEL_FILE, foundUrl.getBytes(StandardCharsets.UTF_8));
                        System.out.println("[Tunnel LIVE] (" + provider + ") " + foundUrl);
                        publishNtfy(foundUrl);
                        lastNtfyMs = System.currentTimeMillis();
                    }
                } else if (System.currentTimeMillis() - lastNtfyMs > 180_000L) {
                    publishNtfy(activeTunnelUrl);
                    lastNtfyMs = System.currentTimeMillis();
                }
            } catch (Exception e) {
                System.err.println("[Watchdog] " + e.getMessage());
            }

            try { Thread.sleep(20_000L); } catch (InterruptedException ignored) {}
        }
    }

    private static boolean verifyTunnel(String baseUrl) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("curl");
            cmd.add("-4");
            cmd.add("-fsSL");
            cmd.add("--max-time");
            cmd.add("11");
            if (baseUrl.contains(".trycloudflare.com")) {
                cmd.add("--doh-url");
                cmd.add("https://1.1.1.1/dns-query");
            }
            cmd.add("-A");
            cmd.add("SOHAN-TurboShare/12.0");
            cmd.add(baseUrl + "/api/ping");
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String body = new String(readUpTo(p.getInputStream(), 4096), StandardCharsets.UTF_8);
            p.waitFor(12, TimeUnit.SECONDS);
            return body.contains("\"pong\"");
        } catch (Exception ignored) {}
        return false;
    }

    private static void publishNtfy(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("https://ntfy.sh/" + NTFY_TOPIC).openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            c.getOutputStream().write(url.getBytes(StandardCharsets.UTF_8));
            System.out.println("[ntfy.sh] Published " + url + " -> HTTP " + c.getResponseCode());
        } catch (Exception e) {
            System.err.println("[ntfy.sh] " + e.getMessage());
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static void cleanupTunnelProcs() {
        try {
            new ProcessBuilder("bash", "-c",
                    "pkill -f '[c]loudflared tunnel' 2>/dev/null || true; " +
                    "pkill -f '[s]erveo\\.net' 2>/dev/null || true; " +
                    "pkill -f '[l]ocalhost\\.run' 2>/dev/null || true").start().waitFor(3, TimeUnit.SECONDS);
        } catch (Exception ignored) {}
    }

    // ==================== 6. UTILITIES ====================

    private static HttpURLConnection openCloudConn(String url, String method) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(12000);
        c.setReadTimeout(25000);
        c.setRequestProperty("User-Agent", DEFAULT_UA);
        c.setRequestProperty("Accept", "*/*");
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9,bn;q=0.8");
        return c;
    }

    private static HttpURLConnection openJobConn(String url, String method, CloudJob job) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(12000);
        c.setReadTimeout(25000);
        c.setRequestProperty("User-Agent", job.userAgent);
        c.setRequestProperty("Accept", "*/*");
        if (!job.cookie.isEmpty()) c.setRequestProperty("Cookie", job.cookie);
        if (!job.referer.isEmpty()) c.setRequestProperty("Referer", job.referer);
        return c;
    }

    private static String normalizeDirectUrl(String u) {
        Matcher gd = Pattern.compile("drive\\.google\\.com/file/d/([a-zA-Z0-9_-]+)").matcher(u);
        if (gd.find()) {
            return "https://drive.usercontent.google.com/download?id=" + gd.group(1) + "&export=download&confirm=t";
        }
        if (u.contains("github.com/") && u.contains("/blob/")) {
            return u.replace("github.com/", "raw.githubusercontent.com/").replace("/blob/", "/");
        }
        if (u.contains("dropbox.com/") && u.contains("dl=0")) {
            return u.replace("dl=0", "dl=1");
        }
        return u;
    }

    private static String classifyDownloadable(String url) {
        String clean = url;
        int q = clean.indexOf('?');
        if (q > 0) clean = clean.substring(0, q);
        String low = clean.toLowerCase(Locale.US);
        if (low.endsWith(".mp4") || low.endsWith(".mkv") || low.endsWith(".webm") || low.endsWith(".mov")) return "VIDEO";
        if (low.endsWith(".apk") || low.endsWith(".xapk") || low.endsWith(".apks")) return "APK";
        if (low.endsWith(".zip") || low.endsWith(".rar") || low.endsWith(".7z") || low.endsWith(".tar.gz") || low.endsWith(".tgz")) return "ARCHIVE";
        if (low.endsWith(".mp3") || low.endsWith(".m4a") || low.endsWith(".flac") || low.endsWith(".wav") || low.endsWith(".ogg")) return "AUDIO";
        if (low.endsWith(".iso") || low.endsWith(".img") || low.endsWith(".exe") || low.endsWith(".msi") || low.endsWith(".deb")) return "ISO/APP";
        if (low.endsWith(".pdf") || low.endsWith(".epub") || low.endsWith(".docx") || low.endsWith(".xlsx") || low.endsWith(".pptx")) return "DOC";
        if (low.endsWith(".obb") || low.endsWith(".bin") || low.endsWith(".jar")) return "BINARY";
        return null;
    }

    private static String guessFileNameFromUrl(String u) {
        try {
            String path = new URL(u).getPath();
            if (path != null && !path.isEmpty() && !"/".equals(path)) {
                int slash = path.lastIndexOf('/');
                String last = slash >= 0 ? path.substring(slash + 1) : path;
                last = URLDecoder.decode(last, "UTF-8");
                last = sanitizeFileName(last);
                if (!last.isEmpty() && last.length() <= 140) return last;
            }
        } catch (Exception ignored) {}
        return "cloud_file_" + (System.currentTimeMillis() % 100000L) + ".bin";
    }

    private static String parseDispositionFileName(String cd) {
        try {
            Matcher mStar = Pattern.compile("(?i)filename\\*=UTF-8''([^;\\s]+)").matcher(cd);
            if (mStar.find()) return sanitizeFileName(URLDecoder.decode(mStar.group(1), "UTF-8"));
            Matcher m = Pattern.compile("(?i)filename\\s*=\\s*\"?([^\";]+)\"?").matcher(cd);
            if (m.find()) return sanitizeFileName(m.group(1).trim());
        } catch (Exception ignored) {}
        return null;
    }

    private static String sanitizeFileName(String s) {
        String clean = s.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (clean.isEmpty() || ".".equals(clean) || "..".equals(clean)) {
            return "file_" + (System.currentTimeMillis() % 100000L) + ".bin";
        }
        return clean.length() > 140 ? clean.substring(clean.length() - 140) : clean;
    }

    private static synchronized String uniqueVaultName(String baseName) {
        if (!Files.exists(VAULT_DIR.resolve(baseName))) return baseName;
        int dot = baseName.lastIndexOf('.');
        String stem = dot > 0 ? baseName.substring(0, dot) : baseName;
        String ext = dot > 0 ? baseName.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            String cand = stem + "_" + i + ext;
            if (!Files.exists(VAULT_DIR.resolve(cand))) return cand;
        }
        return System.currentTimeMillis() + "_" + baseName;
    }

    private static String guessMimeType(String name) {
        String low = name.toLowerCase(Locale.US);
        if (low.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (low.endsWith(".zip")) return "application/zip";
        if (low.endsWith(".mp4")) return "video/mp4";
        if (low.endsWith(".mkv")) return "video/x-matroska";
        if (low.endsWith(".mp3")) return "audio/mpeg";
        if (low.endsWith(".pdf")) return "application/pdf";
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        if (low.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    private static byte[] readUpTo(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(maxBytes, 65536));
        byte[] buf = new byte[16384];
        int total = 0;
        int r;
        while (total < maxBytes && (r = in.read(buf, 0, Math.min(buf.length, maxBytes - total))) != -1) {
            bos.write(buf, 0, r);
            total += r;
        }
        return bos.toByteArray();
    }

    private static Map<String, String> parseQueryOnly(String q) {
        Map<String, String> map = new HashMap<>();
        if (q == null || q.isEmpty()) return map;
        for (String part : q.split("&")) {
            int eq = part.indexOf('=');
            try {
                if (eq > 0) {
                    map.put(URLDecoder.decode(part.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(part.substring(eq + 1), "UTF-8"));
                } else if (!part.isEmpty()) {
                    map.put(URLDecoder.decode(part, "UTF-8"), "");
                }
            } catch (Exception ignored) {}
        }
        return map;
    }

    private static Map<String, String> parseParams(HttpExchange ex) throws IOException {
        Map<String, String> map = parseQueryOnly(ex.getRequestURI().getRawQuery());
        if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
            String body = new String(readUpTo(ex.getRequestBody(), 65536), StandardCharsets.UTF_8);
            map.putAll(parseQueryOnly(body));
        }
        return map;
    }

    private static String extractJsonStr(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : "";
    }

    private static String decodeEntities(String s) {
        return s.replace("&amp;", "&").replace("&#38;", "&").replace("&quot;", "\"");
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "");
    }

    private static String htmlEsc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
