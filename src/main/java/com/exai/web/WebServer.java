package com.exai.web;

import com.exai.ExAI;
import com.exai.config.Config;
import com.exai.data.DataContainer;
import com.exai.entity.LogEntry;
import com.exai.entity.PlayerQuestion;
import com.exai.entity.KnowledgeEntry;
import com.exai.entity.PluginDescriptionEntry;
import com.exai.evaluation.EvaluationAnnotationService;
import com.exai.evaluation.EvaluationCase;
import com.exai.evaluation.EvaluationTestStore;
import com.exai.evaluation.ExpectedBehavior;
import com.exai.generators.AnswerGenerator;
import com.exai.i18n.Lang;
import com.exai.manager.KnowledgeIdService;
import com.exai.manager.KnowledgeFileManager;
import com.exai.manager.KnowledgeIdService;
import com.exai.manager.PluginDescriptionManager;
import com.exai.manager.PluginHelpProbe;
import com.exai.service.LLMService;
import com.exai.service.QuestionClassifier;
import com.exai.service.QuestionTrace;
import com.exai.service.TokenUsageStore;
import com.exai.evaluation.RagEvaluationService;
import com.exai.utils.HttpJsonClient;
import com.exai.web.tool.ToolContext;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.lang.reflect.Type;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Base64;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * 内嵌的网页管理服务（仅绑定本机 127.0.0.1，无鉴权）。
 * v1 仅提供 config.yml 的可视化编辑：读取当前配置、保存并热重载。
 */
public class WebServer {

    private static final Gson GSON = new Gson();

    private static HttpServer server;
    private static ExecutorService executor;
    private static String boundHost;
    private static int boundPort = -1;
    private static String boundTlsFingerprint;

    // ====== 字段类型常量 ======
    private static final String T_STRING = "string";
    private static final String T_PASSWORD = "password";
    private static final String T_TEXT = "text";
    private static final String T_INT = "int";
    private static final String T_DOUBLE = "double";
    private static final String T_BOOLEAN = "boolean";
    private static final String T_ENUM = "enum";

    private static final String REWARD_ITEMS_PATH = "knowledge.knowledgeReview.rewards.items";
    private static final SecureRandom TLS_RANDOM = new SecureRandom();

    /**
     * 按当前配置对账 Web 服务状态：该开未开则启动，该关未关则停止，绑定地址或端口变化则重启。
     * 在 onEnable 与每次 {@code Config.loadAll()}（含 /exai reload、网页保存）后调用。
     */
    public static synchronized void apply() {
        boolean shouldRun = Config.webuiEnabled;
        boolean running = server != null;
        if (running && (!shouldRun || boundPort != Config.webuiPort || !Config.webuiHost.equals(boundHost)
                || !tlsFingerprint().equals(boundTlsFingerprint))) {
            stop();
            running = false;
        }
        if (shouldRun && !running) {
            start();
        }
    }

    public static synchronized void start() {
        if (server != null) {
            return;
        }
        try {
            ensureKeyStore();
            validateSecurityConfig();
            HttpsServer https = HttpsServer.create(new InetSocketAddress(Config.webuiHost, Config.webuiPort), 0);
            https.setHttpsConfigurator(new HttpsConfigurator(createSslContext()));
            server = https;
            executor = Executors.newFixedThreadPool(8);
            server.setExecutor(executor);
            server.createContext("/api/auth/login", WebServer::handleLogin);
            server.createContext("/api/auth/logout", WebServer::handleLogout);
            server.createContext("/api/auth/session", WebServer::handleSession);
            createProtectedContext("/api/config", WebServer::handleConfig);
            createProtectedContext("/api/config/model-context", WebServer::handleModelContext);
            createProtectedContext("/api/usage/daily", WebServer::handleDailyUsage);
            createProtectedContext("/api/files/list", WebServer::handleFileList);
            createProtectedContext("/api/files/rag-agent", WebServer::handleRagAgentPath);
            createProtectedContext("/api/files/player-question-test", WebServer::handlePlayerQuestionTest);
            createProtectedContext("/api/files/read", WebServer::handleFileRead);
            createProtectedContext("/api/files/write", WebServer::handleFileWrite);
            createProtectedContext("/api/cli/confirm-all", WebServer::handleCliConfirmAll);
            createProtectedContext("/api/cli/sessions", WebServer::handleCliSessions);
            createProtectedContext("/api/cli/session/delete", WebServer::handleCliSessionDelete);
            createProtectedContext("/api/cli/session", WebServer::handleCliSession);
            createProtectedContext("/api/cli/stream", WebServer::handleCliStream);
            createProtectedContext("/api/cli", WebServer::handleCli);
            createProtectedContext("/api/tools/execute", WebServer::handleToolExecute);
            createProtectedContext("/api/tools/confirm", WebServer::handleToolConfirm);
            createProtectedContext("/api/tools/cancel", WebServer::handleToolCancel);
            createProtectedContext("/api/tools", WebServer::handleTools);
            createProtectedContext("/api/plugins/scan", WebServer::handlePluginsScan);
            createProtectedContext("/api/plugins/gen-desc-all", WebServer::handlePluginGenDescAll);
            createProtectedContext("/api/plugins/gen-desc", WebServer::handlePluginGenDesc);
            createProtectedContext("/api/plugins", WebServer::handlePlugins);
            createProtectedContext("/api/knowledge/add", WebServer::handleKnowledgeAdd);
            createProtectedContext("/api/knowledge/update", WebServer::handleKnowledgeUpdate);
            createProtectedContext("/api/knowledge/delete", WebServer::handleKnowledgeDelete);
            createProtectedContext("/api/knowledge/migrate-db", WebServer::handleKnowledgeMigrateDb);
            createProtectedContext("/api/knowledge", WebServer::handleKnowledgeList);
            createProtectedContext("/api/rag-dataset", WebServer::handleRagDataset);
            createProtectedContext("/api/rag-dataset/logs", WebServer::handleRagDatasetLogs);
            createProtectedContext("/api/rag-dataset/migrate", WebServer::handleRagDatasetMigrate);
            createProtectedContext("/api/rag-dataset/knowledge", WebServer::handleRagDatasetKnowledge);
            server.createContext("/assets/markdown-it.js", WebServer::handleMarkdownScript);
            server.createContext("/", WebServer::handleRoot);
            server.start();
            boundHost = Config.webuiHost;
            boundPort = Config.webuiPort;
            boundTlsFingerprint = tlsFingerprint();
            ExAI.getInstance().getLogger().info(
                    Lang.text("网页管理服务已启动: https://", "Web console listening at https://") + Config.webuiHost + ":" + Config.webuiPort);
        } catch (Exception e) {
            ExAI.getInstance().getLogger().warning(
                    Lang.text("网页管理服务启动失败(", "Web console failed to start (") + Config.webuiHost + ":" + Config.webuiPort
                            + Lang.text(" 可能不可用或已被占用): ", " may be unavailable or in use): ") + e.getMessage());
            server = null;
            if (executor != null) {
                executor.shutdownNow();
                executor = null;
            }
        }
    }

    public static synchronized void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
            boundHost = null;
            boundPort = -1;
            boundTlsFingerprint = null;
            WebAuth.invalidateAll();
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    public static void invalidateWebSessions() {
        WebAuth.invalidateAll();
    }

    private static String tlsFingerprint() {
        return Config.webuiTlsEnabled + "|" + Config.webuiTlsKeyStore + "|" + Config.webuiTlsPassword
                + "|" + Config.webuiAuthUsername + "|" + Config.webuiAuthPasswordHash;
    }

    private static void validateSecurityConfig() {
        if (!Config.webuiTlsEnabled) {
            throw new IllegalStateException("webui.tls.enabled must be true; HTTP admin access is disabled");
        }
        if (Config.webuiAuthUsername.isEmpty() || Config.webuiAuthPasswordHash.isEmpty()) {
            throw new IllegalStateException("webui.auth.username and passwordHash must be configured; run /exai webpasswd <username> <password>");
        }
        if (Config.webuiTlsKeyStore.isEmpty() || Config.webuiTlsPassword.isEmpty()) {
            throw new IllegalStateException("webui.tls.keyStore and password must be configured");
        }
    }

    /** Creates a self-signed PKCS#12 store only when the configured store is absent. */
    private static void ensureKeyStore() throws Exception {
        if (!Config.webuiTlsEnabled || Config.webuiTlsKeyStore.isEmpty()) {
            return;
        }
        File dataFolder = ExAI.getInstance().getDataFolder().getCanonicalFile();
        File keyStore = new File(dataFolder, Config.webuiTlsKeyStore).getCanonicalFile();
        if (!keyStore.getPath().startsWith(dataFolder.getPath() + File.separator)) {
            throw new IllegalStateException("webui.tls.keyStore must be inside the plugin data folder");
        }
        if (keyStore.isFile()) {
            return;
        }
        File parent = keyStore.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Unable to create key store directory: " + parent);
        }
        String password = Config.webuiTlsPassword;
        if (password == null || password.isEmpty()) {
            byte[] random = new byte[24];
            TLS_RANDOM.nextBytes(random);
            password = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            Config.webuiTlsPassword = password;
            Config.config.set("webui.tls.password", password);
            ExAI.getInstance().saveConfig();
        }
        String host = Config.webuiHost;
        if (host == null || host.isEmpty() || "0.0.0.0".equals(host) || "::".equals(host)) {
            host = "localhost";
        }
        String san = host.matches("[0-9.]+") || host.indexOf(':') >= 0 ? "ip:" + host : "dns:" + host;
        List<String> command = new ArrayList<>();
        command.add(keyToolPath());
        command.add("-genkeypair");
        command.add("-alias"); command.add("exai");
        command.add("-keyalg"); command.add("RSA");
        command.add("-keysize"); command.add("2048");
        command.add("-sigalg"); command.add("SHA256withRSA");
        command.add("-validity"); command.add("825");
        command.add("-storetype"); command.add("PKCS12");
        command.add("-keystore"); command.add(keyStore.getPath());
        command.add("-storepass"); command.add(password);
        command.add("-keypass"); command.add(password);
        command.add("-dname"); command.add("CN=" + host);
        command.add("-ext"); command.add("SAN=" + san);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output;
        try (InputStream in = process.getInputStream()) {
            output = new String(readAll(in), StandardCharsets.UTF_8);
        }
        if (process.waitFor() != 0 || !keyStore.isFile()) {
            throw new IOException("keytool could not create PKCS#12 store: " + output.trim());
        }
        ExAI.getInstance().getLogger().warning("Web HTTPS created a self-signed certificate: "
                + keyStore.getName() + ". Browsers will show a certificate warning until a trusted certificate is installed.");
    }

    private static String keyToolPath() {
        String exe = File.separatorChar == '\\' ? "keytool.exe" : "keytool";
        File bundled = new File(new File(System.getProperty("java.home"), "bin"), exe);
        return bundled.isFile() ? bundled.getPath() : exe;
    }

    private static SSLContext createSslContext() throws Exception {
        File dataFolder = ExAI.getInstance().getDataFolder().getCanonicalFile();
        File keyStore = new File(dataFolder, Config.webuiTlsKeyStore).getCanonicalFile();
        if (!keyStore.getPath().startsWith(dataFolder.getPath() + File.separator) || !keyStore.isFile()) {
            throw new IllegalStateException("PKCS#12 key store not found inside the plugin data folder: " + Config.webuiTlsKeyStore);
        }
        KeyStore store = KeyStore.getInstance("PKCS12");
        char[] password = Config.webuiTlsPassword.toCharArray();
        try (InputStream in = new FileInputStream(keyStore)) {
            store.load(in, password);
        }
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(store, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        return context;
    }

    private static void createProtectedContext(String path, HttpHandler handler) {
        server.createContext(path, protectedHandler(handler));
    }

    static HttpHandler protectedHandler(HttpHandler handler) {
        return ex -> {
            if (!authorize(ex)) {
                return;
            }
            handler.handle(ex);
        };
    }

    private static boolean authorize(HttpExchange ex) throws IOException {
        if (!WebAuth.valid(cookie(ex, "EXAI_SESSION"))) {
            sendError(ex, 401, "Authentication required");
            ex.close();
            return false;
        }
        String method = ex.getRequestMethod();
        if ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method) || "DELETE".equalsIgnoreCase(method)) {
            String origin = ex.getRequestHeaders().getFirst("Origin");
            String expected = "https://" + ex.getRequestHeaders().getFirst("Host");
            if (origin != null && !origin.equalsIgnoreCase(expected)) {
                sendError(ex, 403, "Invalid request origin");
                ex.close();
                return false;
            }
        }
        return true;
    }

    private static String cookie(HttpExchange ex, String name) {
        String raw = ex.getRequestHeaders().getFirst("Cookie");
        if (raw == null) return null;
        for (String part : raw.split(";")) {
            String value = part.trim();
            int pos = value.indexOf('=');
            if (pos > 0 && name.equals(value.substring(0, pos))) return value.substring(pos + 1);
        }
        return null;
    }

    // ====== Authentication handlers ======

    private static void handleLogin(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Map<String, Object> req = GSON.fromJson(readBody(ex), new TypeToken<Map<String, Object>>() {}.getType());
            String username = req == null || req.get("username") == null ? "" : String.valueOf(req.get("username"));
            String password = req == null || req.get("password") == null ? "" : String.valueOf(req.get("password"));
            String token = WebAuth.login(username, password, Config.webuiAuthUsername,
                    Config.webuiAuthPasswordHash, ex.getRemoteAddress().getAddress());
            if (token == null) {
                sendError(ex, 401, "Invalid username or password");
                return;
            }
            ex.getResponseHeaders().add("Set-Cookie", "EXAI_SESSION=" + token
                    + "; Path=/; Max-Age=86400; HttpOnly; Secure; SameSite=Strict");
            sendOk(ex);
        } finally {
            ex.close();
        }
    }

    private static void handleLogout(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            WebAuth.logout(cookie(ex, "EXAI_SESSION"));
            ex.getResponseHeaders().add("Set-Cookie", "EXAI_SESSION=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=Strict");
            sendOk(ex);
        } finally {
            ex.close();
        }
    }

    private static void handleSession(HttpExchange ex) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            if (!WebAuth.valid(cookie(ex, "EXAI_SESSION"))) {
                sendError(ex, 401, "Authentication required");
                return;
            }
            sendOk(ex);
        } finally {
            ex.close();
        }
    }

    // ====== Handlers ======

    private static void handleRoot(HttpExchange ex) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            byte[] page = readResource("web/admin.html");
            if (page == null) {
                sendText(ex, 404, "admin.html not found");
                return;
            }
            if (Lang.isEnglish()) {
                page = new String(page, StandardCharsets.UTF_8)
                        .replace("<html lang=\"zh-CN\">", "<html lang=\"en\">").getBytes(StandardCharsets.UTF_8);
            }
            ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; "
                            + "img-src 'self' https:; base-uri 'none'; frame-ancestors 'none'");
            ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            ex.getResponseHeaders().set("Referrer-Policy", "no-referrer");
            ex.sendResponseHeaders(200, page.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(page);
            }
        } finally {
            ex.close();
        }
    }

    private static void handleMarkdownScript(HttpExchange ex) throws IOException {
        try {
            if (!"/assets/markdown-it.js".equals(ex.getRequestURI().getPath())) {
                sendText(ex, 404, "Not Found");
                return;
            }
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "GET");
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            byte[] script = readResource("web/vendor/markdown-it/markdown-it.umd.min.js");
            if (script == null) {
                sendText(ex, 404, "Markdown renderer not found");
                return;
            }
            ex.getResponseHeaders().set("Content-Type", "application/javascript; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            ex.sendResponseHeaders(200, script.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(script);
            }
        } finally {
            ex.close();
        }
    }

    private static void handleConfig(HttpExchange ex) throws IOException {
        try {
            String method = ex.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                sendJson(ex, 200, buildConfigPayload());
            } else if ("POST".equalsIgnoreCase(method)) {
                String body = readBody(ex);
                synchronized (Config.class) { applyConfig(body); }
                Map<String, Object> ok = new LinkedHashMap<>();
                ok.put("ok", true);
                sendJson(ex, 200, ok);
            } else {
                sendText(ex, 405, "Method Not Allowed");
            }
        } catch (Exception e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("ok", false);
            err.put("error", String.valueOf(e.getMessage()));
            sendJson(ex, 500, err);
            ExAI.getInstance().getLogger().warning(Lang.text("网页管理服务处理 /api/config 出错: ", "Web console error at /api/config: ") + e.getMessage());
        } finally {
            ex.close();
        }
    }

    private static void handleModelContext(HttpExchange ex) throws IOException {
        try {
            if (!"/api/config/model-context".equals(ex.getRequestURI().getPath())) {
                sendError(ex, 404, "Not Found");
                return;
            }
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            LLMService llm = Config.llm;
            if (llm == null || !llm.isConfigured()) {
                sendError(ex, 409, "not_configured");
                return;
            }
            JsonObject result;
            try {
                result = llm.lookupContextWindow();
            } catch (HttpJsonClient.HttpStatusException e) {
                JsonObject error = new JsonObject();
                error.addProperty("error", "provider_unavailable");
                error.addProperty("providerStatus", e.getStatus());
                sendJson(ex, 502, error);
                return;
            } catch (IOException e) {
                sendError(ex, 502, "provider_unavailable");
                return;
            }
            sendJson(ex, 200, result);
        } finally {
            ex.close();
        }
    }

    private static void handleDailyUsage(HttpExchange ex) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("days", TokenUsageStore.recent(30));
            sendJson(ex, 200, result);
        } finally { ex.close(); }
    }

    // ====== 文件管理（根目录限定在 plugins/ 下，含路径越界防护） ======

    private static final long MAX_READ_BYTES = 2_000_000L; // 单文件读取上限 ~2MB

    /** plugins/ 目录的规范化绝对路径，作为允许访问的根。 */
    static File pluginsRoot() throws IOException {
        return ExAI.getInstance().getDataFolder().getParentFile().getCanonicalFile();
    }

    /** 把相对路径解析到根目录内，越界(../)则抛 SecurityException。 */
    static File resolveSafe(String rel) throws IOException {
        File base = pluginsRoot();
        File target = new File(base, rel == null ? "" : rel).getCanonicalFile();
        ConfigPaths.requireInsideRoot(base.toPath(), target.toPath());
        return target;
    }

    /** 文件相对根目录的路径（统一用 '/' 分隔）。 */
    static String relPath(File base, File f) {
        String bp = base.getPath();
        String p = f.getPath();
        if (p.equals(bp)) {
            return "";
        }
        String r = p.substring(bp.length());
        if (r.startsWith(File.separator)) {
            r = r.substring(1);
        }
        return r.replace(File.separatorChar, '/');
    }

    private static void handleFileList(HttpExchange ex) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            File base = pluginsRoot();
            File dir = resolveSafe(query(ex).get("path"));
            if (!dir.isDirectory()) {
                sendError(ex, 404, Lang.text("目录不存在", "Directory not found"));
                return;
            }
            List<Map<String, Object>> entries = new ArrayList<>();
            RagAgentConfigFiles ragFiles = RagAgentConfigFiles.current();
            java.util.Set<String> ragPaths = RagAgentConfigFiles.normalizedPaths(Config.ragAgentPaths);
            File[] files = dir.listFiles();
            if (files != null) {
                Arrays.sort(files, (a, b) -> {
                    if (a.isDirectory() != b.isDirectory()) {
                        return a.isDirectory() ? -1 : 1;
                    }
                    return a.getName().compareToIgnoreCase(b.getName());
                });
                for (File f : files) {
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("name", f.getName());
                    e.put("dir", f.isDirectory());
                    e.put("size", f.isDirectory() ? 0L : f.length());
                    String path = relPath(base, f);
                    e.put("path", path);
                    if (f.isDirectory()) {
                        try {
                            java.util.Set<String> eligible = ragFiles.eligibleFilesIn(path);
                            long allowed = eligible.stream().filter(ragPaths::contains).count();
                            e.put("agentEligible", !eligible.isEmpty());
                            e.put("agentAllowed", !eligible.isEmpty() && allowed == eligible.size());
                            e.put("agentPartial", allowed > 0 && allowed < eligible.size());
                        } catch (IOException | SecurityException error) {
                            e.put("agentEligible", false);
                        }
                    } else {
                        boolean agentAllowed = ragPaths.contains(path);
                        e.put("agentAllowed", agentAllowed);
                        e.put("agentEligible", agentAllowed || ragFiles.eligible(path));
                    }
                    entries.add(e);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("path", relPath(base, dir));
            out.put("entries", entries);
            out.put("agentAllowedPaths", ragPaths);
            sendJson(ex, 200, out);
        } catch (SecurityException se) {
            sendError(ex, 403, se.getMessage());
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    static void handleRagAgentPath(HttpExchange ex) throws IOException {
        handleToolRequest(ex, "/api/files/rag-agent", "POST", request -> {
            String requestedPath = requiredToolString(request, "path");
            JsonElement directory = request.get("directory");
            if (directory != null && (!directory.isJsonPrimitive() || !directory.getAsJsonPrimitive().isBoolean())) {
                throw new ToolRequestException(Lang.text("directory 必须为布尔值", "directory must be a boolean"));
            }
            boolean folder = directory != null && directory.getAsBoolean();
            String path = folder ? RagAgentConfigFiles.normalizeRelativePath(requestedPath)
                    : RagAgentConfigFiles.normalize(requestedPath);
            JsonElement allowed = request.get("allowed");
            if (request.size() != (directory == null ? 2 : 3) || path == null || allowed == null || !allowed.isJsonPrimitive()
                    || !allowed.getAsJsonPrimitive().isBoolean()) {
                throw new ToolRequestException(Lang.text("请选择有效的路径和白名单状态。config.yml、config.yaml 不可加入白名单。", "Choose a valid path and allowlist state. config.yml and config.yaml cannot be added."));
            }
            try {
                if (allowed.getAsBoolean()) {
                    RagAgentConfigFiles files = RagAgentConfigFiles.current();
                    java.util.Set<String> additions = folder ? files.eligibleFilesIn(path)
                            : files.eligible(path) ? java.util.Collections.singleton(path) : java.util.Collections.emptySet();
                    if (additions.isEmpty()) throw new ToolRequestException(Lang.text("此路径下没有可加入 Agent 白名单的 YAML 文件", "No eligible YAML files under this path"));
                    Config.updateRagAgentPaths(additions, value -> false);
                } else {
                    Config.updateRagAgentPaths(java.util.Collections.emptyList(),
                            value -> folder ? value.startsWith(path + "/") : value.equals(path));
                }
            } catch (java.nio.file.NoSuchFileException error) {
                throw new ToolRequestException(Lang.text("此路径不存在", "Path not found"));
            } catch (IOException error) {
                throw new IllegalStateException("Unable to save RAG Agent allowlist", error);
            }
            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.add("agentAllowedPaths", GSON.toJsonTree(RagAgentConfigFiles.normalizedPaths(Config.ragAgentPaths)));
            return result;
        });
    }

    private static void handleFileRead(HttpExchange ex) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            File base = pluginsRoot();
            File f = resolveSafe(query(ex).get("path"));
            if (!f.isFile()) {
                sendError(ex, 404, Lang.text("文件不存在", "File not found"));
                return;
            }
            if (f.length() > MAX_READ_BYTES) {
                sendError(ex, 413, Lang.text("文件过大(>2MB)，请用其它工具编辑", "File exceeds 2 MB. Use another editor."));
                return;
            }
            byte[] bytes;
            try (InputStream is = new FileInputStream(f)) {
                bytes = readAll(is);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("path", relPath(base, f));
            out.put("content", new String(bytes, StandardCharsets.UTF_8));
            sendJson(ex, 200, out);
        } catch (SecurityException se) {
            sendError(ex, 403, se.getMessage());
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static void handleFileWrite(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Type type = new TypeToken<Map<String, Object>>() {}.getType();
            Map<String, Object> req = GSON.fromJson(readBody(ex), type);
            if (req == null || req.get("path") == null) {
                sendError(ex, 400, Lang.text("缺少 path", "Missing path"));
                return;
            }
            File f = resolveSafe(String.valueOf(req.get("path")));
            if (f.isDirectory()) {
                sendError(ex, 400, Lang.text("目标是目录", "The target is a directory"));
                return;
            }
            String content = req.get("content") == null ? "" : String.valueOf(req.get("content"));
            synchronized (Config.class) {
                // 覆盖前留一个 .bak 备份
                if (f.exists()) {
                    Files.copy(f.toPath(), new File(f.getPath() + ".bak").toPath(),
                            StandardCopyOption.REPLACE_EXISTING);
                }
                Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
                SafeYamlSource.invalidate(f);
            }
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("ok", true);
            sendJson(ex, 200, ok);
        } catch (SecurityException se) {
            sendError(ex, 403, se.getMessage());
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    /** 网页终端 CLI：接收 {ids:[...]}，一次确认当前前端展示的全部待确认修改。 */
    private static void handleCliConfirmAll(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Type type = new TypeToken<Map<String, Object>>() {}.getType();
            Map<String, Object> req = GSON.fromJson(readBody(ex), type);
            List<String> ids = new ArrayList<>();
            if (req != null && req.get("ids") instanceof List) {
                for (Object o : (List<?>) req.get("ids")) {
                    if (o != null) {
                        ids.add(String.valueOf(o));
                    }
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("output", PluginConfigTool.confirmPendingAll(ids));
            sendJson(ex, 200, out);
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    /** Lists saved AI conversations for the Web CLI sidebar. */
    private static void handleCliSessions(HttpExchange ex) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("sessions", WebAiSessionStore.listSessions());
            sendJson(ex, 200, out);
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    /** Returns the full retained transcript for a selected Web CLI conversation. */
    private static void handleCliSession(HttpExchange ex) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            String id = query(ex).get("id");
            if (id == null || id.trim().isEmpty()) {
                sendError(ex, 400, Lang.text("缺少会话 ID", "Missing session ID"));
                return;
            }
            sendJson(ex, 200, WebAiSessionStore.transcript(id));
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    static void handleCliSessionDelete(HttpExchange ex) throws IOException {
        try {
            if (!"/api/cli/session/delete".equals(ex.getRequestURI().getPath())) {
                sendError(ex, 404, "Not Found");
                return;
            }
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "POST");
                sendError(ex, 405, "Method Not Allowed");
                return;
            }
            String id = requiredToolString(parseToolRequest(readBody(ex)), "id");
            WebAiSessionStore.DeleteStatus status = WebCli.deleteSession(id);
            if (status == WebAiSessionStore.DeleteStatus.BUSY) {
                sendError(ex, 409, Lang.text("会话正在执行，请等待当前请求结束后再删除", "Wait for the current request to finish before deleting this conversation."));
            } else if (status == WebAiSessionStore.DeleteStatus.NOT_FOUND) {
                sendError(ex, 404, Lang.text("会话不存在", "Conversation not found"));
            } else {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("id", id);
                out.put("deleted", true);
                sendJson(ex, 200, out);
            }
        } catch (IllegalArgumentException error) {
            sendError(ex, 400, Lang.text("会话 ID 或请求格式无效", "Invalid session ID or request"));
        } catch (RuntimeException error) {
            java.util.logging.Logger.getLogger(WebServer.class.getName())
                    .log(java.util.logging.Level.WARNING, "Unable to delete Web AI conversation", error);
            sendError(ex, 500, Lang.text("会话删除失败，记录未从内存移除，请修复后重试", "Could not delete conversation. It remains in memory. Fix storage and retry."));
        } finally {
            ex.close();
        }
    }

    /** 网页终端 CLI：接收 {cmd, cwd, aiSessionId}，交给 WebCli 执行。 */
    private static void handleCliStream(HttpExchange ex) throws IOException {
        boolean streaming = false;
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Type type = new TypeToken<Map<String, Object>>() {}.getType();
            Map<String, Object> req = GSON.fromJson(readBody(ex), type);
            String cmd = req == null || req.get("cmd") == null ? "" : String.valueOf(req.get("cmd"));
            String cwd = req == null || req.get("cwd") == null ? "" : String.valueOf(req.get("cwd"));
            String aiSessionId = req == null || req.get("aiSessionId") == null ? null : String.valueOf(req.get("aiSessionId"));

            ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.getResponseHeaders().set("Connection", "keep-alive");
            ex.sendResponseHeaders(200, 0);
            streaming = true;
            final OutputStream os = ex.getResponseBody();
            WebCli.execStream(cmd, cwd, aiSessionId, new WebCli.StreamSink() {
                @Override
                public void meta(Map<String, Object> data) throws IOException { sendSse(os, "meta", data); }
                @Override
                public void toolError(String message) throws IOException {
                    sendSse(os, "tool_error", java.util.Collections.singletonMap("message", message));
                }
                @Override
                public void status(String message) throws IOException {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("message", message);
                    sendSse(os, "status", data);
                }
                @Override
                public void delta(String text) throws IOException {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("text", text);
                    sendSse(os, "delta", data);
                }
                @Override
                public void done(Map<String, Object> data) throws IOException { sendSse(os, "done", data); }
                @Override
                public void error(Map<String, Object> data) throws IOException { sendSse(os, "error", data); }
            });
        } catch (Exception e) {
            if (streaming) {
                try {
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("ok", false);
                    err.put("error", String.valueOf(e.getMessage()));
                    sendSse(ex.getResponseBody(), "error", err);
                } catch (Exception ignored) {
                }
            } else {
                sendError(ex, 500, String.valueOf(e.getMessage()));
            }
        } finally {
            ex.close();
        }
    }

    private static void sendSse(OutputStream os, String event, Object data) throws IOException {
        os.write(("event: " + event + "\n").getBytes(StandardCharsets.UTF_8));
        os.write(("data: " + GSON.toJson(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    static void handlePlayerQuestionTest(HttpExchange ex) throws IOException {
        boolean streaming = false;
        try {
            if (!"/api/files/player-question-test".equals(ex.getRequestURI().getPath())) {
                sendError(ex, 404, "Not Found");
                return;
            }
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "POST");
                sendError(ex, 405, "Method Not Allowed");
                return;
            }
            JsonObject request = parseToolRequest(readBody(ex));
            String question = requiredToolString(request, "question").trim();
            if (request.size() != 1 || question.length() > 1000) {
                throw new ToolRequestException(Lang.text("请输入不超过 1000 字符的问题", "Enter a question of at most 1000 characters"));
            }
            AnswerGenerator generator = Config.generator;
            ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(200, 0);
            streaming = true;
            OutputStream output = ex.getResponseBody();
            AtomicBoolean finished = new AtomicBoolean();
            QuestionTrace trace = (stage, details) -> {
                synchronized (output) {
                    if (finished.get()) return;
                    Map<String, Object> event = new LinkedHashMap<>();
                    event.put("stage", stage);
                    event.put("details", new LinkedHashMap<>(details));
                    try { sendSse(output, "trace", event); }
                    catch (IOException error) { throw new UncheckedIOException(error); }
                }
            };
            trace.event("classification_started");
            QuestionClassifier.Result classification = generator == null ? QuestionClassifier.Result.UNAVAILABLE
                    : new QuestionClassifier(Config.llm).classify(question);
            trace.event("classification_finished", "status", classification.name());
            String answer;
            if (classification == QuestionClassifier.Result.NOT_QUESTION) {
                answer = Lang.get("chat.not-a-question-empty");
            } else if (classification == QuestionClassifier.Result.UNAVAILABLE) {
                answer = Lang.get("chat.question-classifier-unavailable");
            } else {
                answer = generator.generateTracedAnswer(new PlayerQuestion(question), false, trace).getAnswer();
            }
            synchronized (output) {
                finished.set(true);
                sendPlayerTestMessage(output, "answer", answer);
            }
        } catch (ToolRequestException error) {
            sendError(ex, 400, error.getMessage());
        } catch (RuntimeException error) {
            if (streaming) sendSse(ex.getResponseBody(), "error", new JsonObject());
            else sendError(ex, 500, Lang.text("玩家问答测试失败", "Player question test failed"));
        } finally {
            ex.close();
        }
    }

    private static void sendPlayerTestMessage(OutputStream output, String event, String text) throws IOException {
        String message = Lang.get("chat.response", Config.assistantName, text);
        sendSse(output, event, Collections.singletonMap("text", ChatColor.stripColor(message)));
    }

    private static void handleCli(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Type type = new TypeToken<Map<String, Object>>() {}.getType();
            Map<String, Object> req = GSON.fromJson(readBody(ex), type);
            String cmd = req == null || req.get("cmd") == null ? "" : String.valueOf(req.get("cmd"));
            String cwd = req == null || req.get("cwd") == null ? "" : String.valueOf(req.get("cwd"));
            String aiSessionId = req == null || req.get("aiSessionId") == null ? null : String.valueOf(req.get("aiSessionId"));
            sendJson(ex, 200, WebCli.exec(cmd, cwd, aiSessionId));
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    // ====== Internal tools exposed through the existing authenticated transport ======

    static void handleTools(HttpExchange ex) throws IOException {
        handleToolRequest(ex, "/api/tools", "GET", request -> {
            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.add("tools", PluginConfigTool.toolSchemas());
            return result;
        });
    }

    static void handleToolExecute(HttpExchange ex) throws IOException {
        handleToolRequest(ex, "/api/tools/execute", "POST", request -> {
            String name = requiredToolString(request, "name");
            JsonObject arguments = optionalToolObject(request, "arguments");
            ToolContext context = externalToolContext(request);
            return PluginConfigTool.executeTool(context, name, arguments);
        });
    }

    static void handleToolConfirm(HttpExchange ex) throws IOException {
        handleToolRequest(ex, "/api/tools/confirm", "POST", request ->
                PluginConfigTool.confirmPendingResult(requiredToolString(request, "confirmation_id")));
    }

    static void handleToolCancel(HttpExchange ex) throws IOException {
        handleToolRequest(ex, "/api/tools/cancel", "POST", request ->
                PluginConfigTool.cancelPendingResult(requiredToolString(request, "confirmation_id")));
    }

    private static void handleToolRequest(HttpExchange ex, String path, String method,
                                          Function<JsonObject, JsonObject> action) throws IOException {
        try {
            // JDK contexts match prefixes; reject suffixes rather than executing a tool on another URL.
            if (!path.equals(ex.getRequestURI().getPath())) {
                sendError(ex, 404, "Not Found");
                return;
            }
            if (!method.equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", method);
                sendError(ex, 405, "Method Not Allowed");
                return;
            }
            JsonObject request = "GET".equals(method) ? new JsonObject() : parseToolRequest(readBody(ex));
            sendJson(ex, 200, action.apply(request));
        } catch (ToolRequestException e) {
            sendError(ex, 400, e.getMessage());
        } catch (RuntimeException e) {
            java.util.logging.Logger.getLogger(WebServer.class.getName())
                    .log(java.util.logging.Level.WARNING, "Tool API request failed", e);
            sendError(ex, 500, "Tool API request failed");
        } finally {
            ex.close();
        }
    }

    private static JsonObject parseToolRequest(String body) {
        try (JsonReader reader = new JsonReader(new StringReader(body))) {
            reader.setLenient(false);
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                throw new ToolRequestException("Request must be a JSON object");
            }
            JsonElement parsed = GSON.getAdapter(JsonElement.class).read(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) throw new ToolRequestException("Invalid JSON request");
            return parsed.getAsJsonObject();
        } catch (JsonParseException | IOException e) {
            throw new ToolRequestException("Invalid JSON request");
        }
    }

    private static JsonObject optionalToolObject(JsonObject request, String field) {
        if (!request.has(field)) return new JsonObject();
        JsonElement value = request.get(field);
        if (!value.isJsonObject()) throw new ToolRequestException(field + " must be an object");
        return value.getAsJsonObject();
    }

    private static String requiredToolString(JsonObject request, String field) {
        JsonElement value = request.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
                || value.getAsString().trim().isEmpty()) {
            throw new ToolRequestException(field + " must be a non-empty string");
        }
        return value.getAsString();
    }

    static ToolContext externalToolContext(JsonObject request) {
        JsonObject context = optionalToolObject(request, "context");
        String cwd = "";
        if (context.has("cwd")) {
            JsonElement value = context.get("cwd");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                throw new ToolRequestException("context.cwd must be a string");
            }
            cwd = value.getAsString();
        }
        // HTTP callers cannot attach changes to a Web CLI session or rollback turn.
        return new ToolContext(cwd, "", 0L);
    }

    private static final class ToolRequestException extends IllegalArgumentException {
        ToolRequestException(String message) {
            super(message);
        }
    }

    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> m = new LinkedHashMap<>();
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) {
            return m;
        }
        for (String pair : q.split("&")) {
            int i = pair.indexOf('=');
            if (i < 0) {
                continue;
            }
            m.put(urlDecode(pair.substring(0, i)), urlDecode(pair.substring(i + 1)));
        }
        return m;
    }

    private static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    // ====== RAG evaluation dataset ======

    private static void handleRagDataset(HttpExchange ex) throws IOException {
        try {
            String method = ex.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                List<Map<String, Object>> cases = new ArrayList<>();
                for (EvaluationCase item : EvaluationTestStore.readAll()) {
                    cases.add(evaluationCaseMap(item));
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("cases", cases);
                sendJson(ex, 200, out);
                return;
            }
            if ("POST".equalsIgnoreCase(method)) {
                Map<String, Object> req = GSON.fromJson(readBody(ex), new TypeToken<Map<String, Object>>() {}.getType());
                EvaluationCase item = parseEvaluationCase(req);
                if (!EvaluationAnnotationService.isValid(item)) {
                    sendError(ex, 400, Lang.text("用例无效：ANSWER 需要答案和有效知识 ID，REFUSE 必须清空答案与 ID", "Invalid case. ANSWER requires an answer and valid knowledge IDs. REFUSE requires both to be empty."));
                    return;
                }
                String fingerprint = stringValue(req.get("sourceLogFingerprint"));
                if (fingerprint.trim().isEmpty()) fingerprint = "manual_" + java.util.UUID.randomUUID().toString().replace("-", "");
                EvaluationCase saved = EvaluationTestStore.upsert(fingerprint, item);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("case", evaluationCaseMap(saved));
                sendJson(ex, 200, out);
                return;
            }
            if ("DELETE".equalsIgnoreCase(method)) {
                Map<String, String> params = query(ex);
                String id = params.get("id");
                if (id == null || id.trim().isEmpty()) {
                    sendError(ex, 400, Lang.text("缺少用例 ID", "Missing case ID"));
                    return;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", EvaluationTestStore.delete(id));
                sendJson(ex, 200, out);
                return;
            }
            ex.getResponseHeaders().set("Allow", "GET, POST, DELETE");
            sendText(ex, 405, "Method Not Allowed");
        } catch (Exception e) {
            sendError(ex, 400, safeMessage(e));
        } finally { ex.close(); }
    }

    private static void handleRagDatasetLogs(HttpExchange ex) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "GET");
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> params = query(ex);
            int page = Math.max(0, parseInt(params.get("page"), 0));
            int size = Math.max(1, Math.min(100, parseInt(params.get("size"), 20)));
            int total = DataContainer.storage == null ? 0 : DataContainer.storage.getLogTotalCount();
            List<Map<String, Object>> logs = new ArrayList<>();
            if (DataContainer.storage != null) {
                for (LogEntry log : DataContainer.storage.getLogPage(page, size)) {
                    String fingerprint = EvaluationAnnotationService.logFingerprint(log);
                    EvaluationCase draft = EvaluationAnnotationService.createDraft(log);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("logId", log.getId());
                    row.put("playerName", log.getPlayerName());
                    row.put("createTime", log.getCreateTime());
                    row.put("source", log.getSource());
                    row.put("status", log.getRagStatus().name());
                    row.put("answerMethod", log.getAnswerMethod().name());
                    String retrievalQuestion = log.getRetrievalQuestion() == null
                            ? "" : log.getRetrievalQuestion().trim();
                    row.put("playerInput", log.getPlayerInput());
                    row.put("retrievalQuestion", retrievalQuestion);
                    row.put("question", retrievalQuestion.isEmpty()
                            ? draft.getQuestion() : retrievalQuestion);
                    row.put("behavior", draft.getExpectedBehavior() == null ? "" : draft.getExpectedBehavior().name());
                    row.put("answer", draft.getReferenceAnswer());
                    row.put("knowledgeIds", draft.getExpectedKnowledgeIds());
                    row.put("fingerprint", fingerprint);
                    row.put("migrated", EvaluationTestStore.findByLogFingerprint(fingerprint) != null);
                    logs.add(row);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("page", page);
            out.put("size", size);
            out.put("total", total);
            out.put("logs", logs);
            sendJson(ex, 200, out);
        } catch (Exception e) {
            sendError(ex, 500, safeMessage(e));
        } finally { ex.close(); }
    }

    private static void handleRagDatasetMigrate(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "POST");
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Map<String, Object> req = GSON.fromJson(readBody(ex), new TypeToken<Map<String, Object>>() {}.getType());
            Object rawItems = req == null ? null : req.get("items");
            if (!(rawItems instanceof List) || ((List<?>) rawItems).isEmpty()) {
                sendError(ex, 400, Lang.text("请选择至少一条日志", "Select at least one log entry"));
                return;
            }
            List<Map<String, Object>> results = new ArrayList<>();
            int savedCount = 0;
            for (Object raw : (List<?>) rawItems) {
                Map<String, Object> result = new LinkedHashMap<>();
                try {
                    if (!(raw instanceof Map)) throw new IllegalArgumentException(Lang.text("日志条目格式无效", "Invalid log entry format"));
                    @SuppressWarnings("unchecked") Map<String, Object> entry = (Map<String, Object>) raw;
                    result.put("sourceLogFingerprint", stringValue(entry.get("sourceLogFingerprint")));
                    EvaluationCase item = parseEvaluationCase(entry);
                    if (!EvaluationAnnotationService.isValid(item)) {
                        throw new IllegalArgumentException(Lang.text("ANSWER 需要答案和有效知识 ID；REFUSE 必须清空答案与 ID", "ANSWER requires an answer and valid knowledge IDs. Clear both for REFUSE."));
                    }
                    String fingerprint = stringValue(entry.get("sourceLogFingerprint"));
                    if (fingerprint.trim().isEmpty()) throw new IllegalArgumentException(Lang.text("日志指纹缺失", "Missing log fingerprint"));
                    EvaluationCase saved = EvaluationTestStore.upsert(fingerprint, item);
                    result.put("ok", true);
                    result.put("case", evaluationCaseMap(saved));
                    savedCount++;
                } catch (Exception itemError) {
                    result.put("ok", false);
                    result.put("error", safeMessage(itemError));
                }
                results.add(result);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", savedCount > 0);
            out.put("savedCount", savedCount);
            out.put("results", results);
            sendJson(ex, 200, out);
        } catch (Exception e) {
            sendError(ex, 400, safeMessage(e));
        } finally { ex.close(); }
    }

    private static void handleRagDatasetKnowledge(HttpExchange ex) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "GET");
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            String id = query(ex).get("id");
            if (id == null || id.trim().isEmpty()) {
                sendError(ex, 400, Lang.text("缺少知识 ID", "Missing knowledge ID"));
                return;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            if (id.startsWith("plugin_")) {
                String name = id.substring("plugin_".length());
                for (PluginDescriptionEntry plugin : PluginDescriptionManager.readAll()) {
                    if (name.equals(plugin.getName()) && plugin.isEnabled()
                            && plugin.getDescription() != null && !plugin.getDescription().trim().isEmpty()) {
                        out.put("id", id);
                        out.put("question", plugin.getName() + Lang.text(" 插件描述", " plugin description"));
                        out.put("content", plugin.getDescription());
                        sendJson(ex, 200, out);
                        return;
                    }
                }
            } else {
                for (KnowledgeEntry entry : KnowledgeFileManager.readAll()) {
                    String entryId = entry.getKnowledgeId();
                    if (entryId == null || entryId.trim().isEmpty()) entryId = KnowledgeIdService.documentId(entry);
                    if (id.equals(entryId)) {
                        out.put("id", entryId);
                        out.put("question", entry.getQuestion());
                        out.put("content", entry.getAnswer());
                        sendJson(ex, 200, out);
                        return;
                    }
                }
            }
            sendError(ex, 404, Lang.text("未找到该知识 ID 对应的知识块", "No knowledge entry matches this ID"));
        } catch (Exception e) {
            sendError(ex, 500, safeMessage(e));
        } finally { ex.close(); }
    }

    private static EvaluationCase parseEvaluationCase(Map<String, Object> req) {
        if (req == null) throw new IllegalArgumentException(Lang.text("请求内容无效", "Invalid request body"));
        EvaluationCase item = new EvaluationCase();
        item.setId(stringValue(req.get("id")));
        item.setEnabled(!Boolean.FALSE.equals(req.get("enabled"))
                && !"false".equalsIgnoreCase(stringValue(req.get("enabled"))));
        item.setQuestion(stringValue(req.get("question")).trim());
        try {
            item.setExpectedBehavior(ExpectedBehavior.valueOf(
                    stringValue(req.get("behavior")).trim().toUpperCase(java.util.Locale.ROOT)));
        } catch (Exception e) {
            throw new IllegalArgumentException(Lang.text("预期行为必须是 ANSWER 或 REFUSE", "Expected behavior must be ANSWER or REFUSE"));
        }
        item.setReferenceAnswer(stringValue(req.get("answer")).trim());
        Object rawIds = req.get("knowledgeIds");
        if (rawIds instanceof List) {
            List<String> ids = new ArrayList<>();
            for (Object value : (List<?>) rawIds) ids.add(stringValue(value));
            item.setExpectedKnowledgeIds(EvaluationAnnotationService.parseKnowledgeIds(String.join(",", ids)));
        } else {
            item.setExpectedKnowledgeIds(EvaluationAnnotationService.parseKnowledgeIds(stringValue(rawIds)));
        }
        return item;
    }

    private static Map<String, Object> evaluationCaseMap(EvaluationCase item) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", item.getId());
        row.put("enabled", item.isEnabled());
        row.put("sourceLogFingerprint", item.getSourceLogFingerprint());
        row.put("question", item.getQuestion());
        row.put("behavior", item.getExpectedBehavior().name());
        row.put("answer", item.getReferenceAnswer());
        row.put("knowledgeIds", item.getExpectedKnowledgeIds());
        row.put("updatedAt", item.getUpdatedAt());
        return row;
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String safeMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.trim().isEmpty() ? Lang.text("请求处理失败", "Request failed") : message;
    }

    private static void sendError(HttpExchange ex, int code, String msg) throws IOException {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("ok", false);
        err.put("error", msg);
        sendJson(ex, code, err);
    }

    // ====== 插件描述 ======

    private static void handlePlugins(HttpExchange ex) throws IOException {
        try {
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("plugins", PluginDescriptionManager.readAll());
                sendJson(ex, 200, out);
            } else if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                savePlugins(readBody(ex));
                Map<String, Object> ok = new LinkedHashMap<>();
                ok.put("ok", true);
                sendJson(ex, 200, ok);
            } else {
                sendText(ex, 405, "Method Not Allowed");
            }
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static void savePlugins(String body) {
        List<Map<String, Object>> incoming = GSON.fromJson(body, new TypeToken<List<Map<String, Object>>>() {}.getType());
        if (incoming == null) {
            return;
        }
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        for (Map<String, Object> m : incoming) {
            Object name = m.get("name");
            if (name != null) {
                byName.put(name.toString(), m);
            }
        }
        // 合并进现有条目，仅覆盖 enabled / description，保留 version / installed
        List<PluginDescriptionEntry> all = PluginDescriptionManager.readAll();
        for (PluginDescriptionEntry e : all) {
            Map<String, Object> m = byName.get(e.getName());
            if (m != null) {
                if (m.get("enabled") != null) {
                    e.setEnabled(Boolean.parseBoolean(String.valueOf(m.get("enabled"))));
                }
                if (m.get("description") != null) {
                    e.setDescription(String.valueOf(m.get("description")));
                }
            }
        }
        PluginDescriptionManager.writeAll(all);
        // 让新描述进入向量库
        Config.reloadKnowledgeBaseOnly();
    }

    private static void handlePluginsScan(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            // 扫描需在主线程执行（Bukkit API）
            List<PluginDescriptionEntry> list = Bukkit.getScheduler()
                    .callSyncMethod(ExAI.getInstance(), PluginDescriptionManager::scanAndMerge)
                    .get();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("plugins", list);
            sendJson(ex, 200, out);
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    /** 用虚拟玩家执行插件 help 并交大模型概括，为单个插件生成描述。 */
    private static void handlePluginGenDesc(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Map<String, Object> req = GSON.fromJson(readBody(ex), new TypeToken<Map<String, Object>>() {}.getType());
            String name = req == null || req.get("name") == null ? "" : String.valueOf(req.get("name")).trim();
            if (name.isEmpty()) {
                sendError(ex, 400, Lang.text("name 不能为空", "Name is required"));
                return;
            }
            org.bukkit.plugin.Plugin p = Bukkit.getPluginManager().getPlugin(name);
            if (p == null) {
                sendError(ex, 400, Lang.text("插件未安装或未在线: ", "Plugin missing or disabled: ") + name);
                return;
            }
            String version = p.getDescription().getVersion();
            // 在 Web 线程上抓取：captureHelp 内部只把每次命令分发短暂切到主线程，等待与清洗都在本线程
            String raw = PluginHelpProbe.captureHelp(p);
            if (raw == null || raw.trim().isEmpty()) {
                sendError(ex, 400, Lang.text("未能抓取到 ", "Could not capture help for ") + name + Lang.text(" 的 help 输出，请手动填写", ". Enter the description manually."));
                return;
            }
            String desc = PluginDescriptionManager.summarizeHelp(name, version, raw);
            if (desc == null) {
                sendError(ex, 502, Lang.text("大模型未返回描述（请检查 LLM 配置）", "The model returned no description. Check LLM settings."));
                return;
            }
            PluginDescriptionManager.setDescription(name, desc);
            Config.reloadKnowledgeBaseOnly();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("name", name);
            out.put("description", desc);
            sendJson(ex, 200, out);
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    /** 对所有「已安装且启用」的插件批量生成描述（同步阻塞返回，可能耗时）。 */
    private static void handlePluginGenDescAll(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            // 在 Web 线程上逐个抓取：每个插件的命令分发各自短暂切到主线程，分摊到多个 tick，避免一次性卡主线程
            Map<String, String[]> captured = captureAllHelp();
            List<Map<String, Object>> results = new ArrayList<>();
            int okCount = 0;
            for (Map.Entry<String, String[]> entry : captured.entrySet()) {
                String name = entry.getKey();
                String version = entry.getValue()[0];
                String raw = entry.getValue()[1];
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("name", name);
                if (raw == null || raw.trim().isEmpty()) {
                    r.put("ok", false);
                    r.put("error", Lang.text("未抓取到 help 输出", "No help output captured"));
                    results.add(r);
                    continue;
                }
                String desc = PluginDescriptionManager.summarizeHelp(name, version, raw);
                if (desc == null) {
                    r.put("ok", false);
                    r.put("error", Lang.text("大模型未返回", "No model response"));
                    results.add(r);
                    continue;
                }
                PluginDescriptionManager.setDescription(name, desc);
                r.put("ok", true);
                r.put("description", desc);
                results.add(r);
                okCount++;
            }
            if (okCount > 0) {
                Config.reloadKnowledgeBaseOnly();
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("count", okCount);
            out.put("results", results);
            sendJson(ex, 200, out);
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    /** Web 线程执行：枚举「已安装且启用」的插件，逐个抓取 help 原文（内部按需切主线程）。返回 name -> [version, rawHelp]。 */
    private static Map<String, String[]> captureAllHelp() {
        Map<String, String[]> out = new LinkedHashMap<>();
        List<PluginDescriptionEntry> entries = PluginDescriptionManager.readAll();
        for (PluginDescriptionEntry e : entries) {
            if (!e.isEnabled()) {
                continue;
            }
            org.bukkit.plugin.Plugin p = Bukkit.getPluginManager().getPlugin(e.getName());
            if (p == null) {
                continue;
            }
            String version = p.getDescription().getVersion();
            String raw = PluginHelpProbe.captureHelp(p);
            out.put(e.getName(), new String[]{version, raw});
        }
        return out;
    }

    // ====== 知识库 CRUD ======

    private static void handleKnowledgeList(HttpExchange ex) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> q = query(ex);
            int page = parseInt(q.get("page"), 0);
            int size = parseInt(q.get("size"), 20);
            if (size <= 0) {
                size = 20;
            }
            List<KnowledgeEntry> all = KnowledgeFileManager.readAll();
            int total = all.size();
            int start = Math.max(0, page * size);
            int end = Math.min(start + size, total);
            List<Map<String, Object>> entries = new ArrayList<>();
            for (int i = start; i < end; i++) {
                KnowledgeEntry e = all.get(i);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("index", i);
                m.put("id", e.getKnowledgeId());
                m.put("question", e.getQuestion());
                m.put("answer", e.getAnswer());
                entries.add(m);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("total", total);
            out.put("page", page);
            out.put("size", size);
            out.put("entries", entries);
            sendJson(ex, 200, out);
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static void handleKnowledgeAdd(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Map<String, Object> req = GSON.fromJson(readBody(ex), new TypeToken<Map<String, Object>>() {}.getType());
            String question = req == null || req.get("question") == null ? "" : String.valueOf(req.get("question")).trim();
            String answer = req == null || req.get("answer") == null ? "" : String.valueOf(req.get("answer")).trim();
            if (question.isEmpty() || answer.isEmpty()) {
                sendError(ex, 400, Lang.text("问题和答案都不能为空", "Both question and answer are required"));
                return;
            }
            KnowledgeFileManager.append(new KnowledgeEntry(question, answer, "", System.currentTimeMillis()));
            Config.reloadKnowledgeBaseOnly();
            sendOk(ex);
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static void handleKnowledgeUpdate(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Map<String, Object> req = GSON.fromJson(readBody(ex), new TypeToken<Map<String, Object>>() {}.getType());
            int index = toInt(req == null ? null : req.get("index"), -1);
            String question = req == null || req.get("question") == null ? "" : String.valueOf(req.get("question")).trim();
            String answer = req == null || req.get("answer") == null ? "" : String.valueOf(req.get("answer")).trim();
            if (index < 0 || question.isEmpty() || answer.isEmpty()) {
                sendError(ex, 400, Lang.text("参数无效", "Invalid arguments"));
                return;
            }
            KnowledgeFileManager.updateByIndex(index, new KnowledgeEntry(question, answer, "", System.currentTimeMillis()));
            Config.reloadKnowledgeBaseOnly();
            sendOk(ex);
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static void handleKnowledgeDelete(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            Map<String, Object> req = GSON.fromJson(readBody(ex), new TypeToken<Map<String, Object>>() {}.getType());
            int index = toInt(req == null ? null : req.get("index"), -1);
            if (index < 0) {
                sendError(ex, 400, Lang.text("index 无效", "Invalid index"));
                return;
            }
            KnowledgeFileManager.deleteByIndex(index);
            Config.reloadKnowledgeBaseOnly();
            sendOk(ex);
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    private static void handleKnowledgeMigrateDb(HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            if (!"mysql".equalsIgnoreCase(Config.storageType)) {
                sendError(ex, 400, Lang.text("请先在配置中把存储切到 mysql 再迁移", "Switch storage to MySQL before migrating"));
                return;
            }
            if (DataContainer.storage == null) {
                sendError(ex, 500, Lang.text("存储未就绪", "Storage is not ready"));
                return;
            }
            List<KnowledgeEntry> knowledge = KnowledgeFileManager.readAllFromFile();
            List<PluginDescriptionEntry> plugins = PluginDescriptionManager.readAll();
            DataContainer.storage.exportKnowledge(knowledge);
            DataContainer.storage.exportPluginDescriptions(plugins);
            // 导出直接写了 DB，绕过了缓存；失效后重建向量库让 RAG 读到刚导入的数据
            KnowledgeFileManager.invalidateCache();
            Config.reloadKnowledgeBaseOnly();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("knowledgeCount", knowledge.size());
            out.put("pluginCount", plugins.size());
            sendJson(ex, 200, out);
        } catch (Exception e) {
            sendError(ex, 500, String.valueOf(e.getMessage()));
        } finally {
            ex.close();
        }
    }

    private static void sendOk(HttpExchange ex) throws IOException {
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("ok", true);
        sendJson(ex, 200, ok);
    }

    private static int parseInt(String s, int def) {
        if (s == null) {
            return def;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    // ====== 配置 schema 与读写 ======

    /** 中英双语文本 {zh_CN, en_US}。 */
    private static Map<String, Object> i18n(String zh, String en) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("zh_CN", zh);
        m.put("en_US", en);
        return m;
    }

    /** 单个可编辑字段（label 双语）。 */
    private static Map<String, Object> field(String path, String labelZh, String labelEn, String type, String... options) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("path", path);
        f.put("label", i18n(labelZh, labelEn));
        f.put("type", type);
        if (options.length > 0) {
            List<String> opts = new ArrayList<>();
            for (String o : options) {
                opts.add(o);
            }
            f.put("options", opts);
        }
        return f;
    }

    private static Map<String, Object> group(String titleZh, String titleEn, Map<String, Object>... fields) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("title", i18n(titleZh, titleEn));
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> f : fields) {
            list.add(f);
        }
        g.put("fields", list);
        return g;
    }

    /** 返回有序的分组 schema（每组若干字段）。 */
    private static List<Map<String, Object>> buildGroups() {
        List<Map<String, Object>> groups = new ArrayList<>();
        groups.add(group("通用", "General",
                field("language", "语言", "Language", T_ENUM, "zh_CN", "en_US"),
                field("assistant.name", "助手名称", "Assistant name", T_STRING),
                field("gui.title", "GUI 标题", "GUI title", T_STRING),
                field("gui.charNumPerLine", "GUI 每行字符数", "GUI chars per line", T_INT)));
        groups.add(group("存储", "Storage",
                field("storage.type", "存储模式", "Storage mode", T_ENUM, "yml", "mysql"),
                field("storage-data.address", "数据库地址 (仅 mysql)", "DB address (mysql only)", T_STRING),
                field("storage-data.database", "数据库名 (仅 mysql)", "DB name (mysql only)", T_STRING),
                field("storage-data.username", "数据库用户名 (仅 mysql)", "DB username (mysql only)", T_STRING),
                field("storage-data.password", "数据库密码 (仅 mysql)", "DB password (mysql only)", T_PASSWORD)));
        groups.add(group("大模型 (LLM)", "LLM",
                field("llm.baseUrl", "Base URL", "Base URL", T_STRING),
                field("llm.model", "模型名", "Model", T_STRING),
                field("llm.apiKey", "API Key", "API Key", T_PASSWORD),
                field("llm.temperature", "回答温度 (0~1)", "Answer temperature (0~1)", T_DOUBLE),
                field("llm.chatKeywords", "公屏触发关键词 (英文逗号分隔)", "Chat trigger keywords (comma-separated)", T_TEXT),
                field("llm.chatResponseCD", "公屏回应冷却(秒)", "Chat response cooldown (s)", T_INT),
                field("llm.chatResponseEnabled", "启用公屏回应", "Enable chat response", T_BOOLEAN),
                field("llm.chatResponseSuffix", "公屏回应后缀", "Chat response suffix", T_TEXT)));
        groups.add(group("向量模型(Embedding)", "Embedding",
                field("embedding.baseUrl", "Embedding Base URL", "Embedding Base URL", T_STRING),
                field("embedding.apiKey", "Embedding API Key（留空复用 LLM）", "Embedding API Key (empty = LLM key)", T_PASSWORD),
                field("embedding.model", "Embedding 模型", "Embedding model", T_STRING),
                field("embedding.dimensions", "向量维度", "Vector dimensions", T_INT)));
        groups.add(group("知识匹配", "Knowledge matching",
                field("knowledge.minSimilarity", "最低相似度", "Min similarity", T_DOUBLE),
                field("knowledge.maxDocs", "单次最多注入文档数", "Max docs per answer", T_INT),
                field("knowledge.hybrid.embeddingWeight", "Embedding RRF 权重", "Embedding RRF weight", T_DOUBLE),
                field("knowledge.hybrid.bm25Weight", "BM25 RRF 权重", "BM25 RRF weight", T_DOUBLE),
                field("knowledge.hybrid.rrfK", "RRF 常数", "RRF constant", T_INT),
                field("knowledge.hybrid.candidatePoolSize", "每路候选数", "Candidates per retrieval branch", T_INT),
                field("knowledge.maxPendingKnowledgePerPlayer", "每玩家最多待审核数", "Max pending per player", T_INT),
                field("knowledge.playerSubmitReview.enabled", "玩家提交 AI 初审", "AI pre-review on player submit", T_BOOLEAN)));
        groups.add(group("RAG 评估", "RAG evaluation",
                field("evaluation.judge.passScore", "裁判通过分数 (0~5)", "Judge pass score (0-5)", T_INT),
                field("evaluation.resultRetention", "保留报告数量", "Reports to retain", T_INT)));
        groups.add(group("公屏自动采集", "Auto-collect from chat",
                field("knowledge.autoCollect.enabled", "启用自动采集", "Enable auto-collect", T_BOOLEAN),
                field("knowledge.autoCollect.answerWindowSeconds", "回答时间窗(秒)", "Answer window (s)", T_INT),
                field("knowledge.autoCollect.thanksWindowSeconds", "感谢时间窗(秒)", "Thanks window (s)", T_INT),
                field("knowledge.autoCollect.minAnswerLength", "最短回答字符数", "Min answer length", T_INT),
                field("knowledge.autoCollect.notifyReviewers", "提示在线审核员", "Notify online reviewers", T_BOOLEAN),
                field("knowledge.autoCollect.thanksKeywords", "感谢关键词 (英文逗号分隔)", "Thanks keywords (comma-separated)", T_TEXT)));
        groups.add(group("文档导入", "Document import",
                field("knowledge.documentImport.chunkSize", "分片字符数", "Chunk size (chars)", T_INT),
                field("knowledge.documentImport.maxTokens", "单次最大输出 token", "Max output tokens", T_INT),
                field("knowledge.documentImport.temperature", "抽取温度 (0~1)", "Extraction temperature (0~1)", T_DOUBLE),
                field("knowledge.documentImport.visionModel", "视觉模型 (留空不支持图片)", "Vision model (empty = no image)", T_STRING)));
        groups.add(group("审核与奖励", "Review & rewards",
                field("knowledge.knowledgeReview.opPermission", "审核员权限节点", "Reviewer permission node", T_STRING),
                field("knowledge.knowledgeReview.rewards.vault.enabled", "启用 Vault 金币奖励", "Enable Vault money reward", T_BOOLEAN),
                field("knowledge.knowledgeReview.rewards.vault.amount", "金币数量", "Money amount", T_INT),
                field("knowledge.knowledgeReview.rewards.vault.currencyName", "货币名称", "Currency name", T_STRING)));
        groups.add(group("网页管理服务", "Web admin service",
                field("webui.enabled", "启用", "Enabled", T_BOOLEAN),
                field("webui.host", "绑定地址", "Bind host", T_STRING),
                field("webui.port", "端口", "Port", T_INT)));
        return groups;
    }

    private static Map<String, Object> buildConfigPayload() {
        List<Map<String, Object>> groups = buildGroups();
        Map<String, Object> values = new LinkedHashMap<>();
        for (Map<String, Object> g : groups) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> fields = (List<Map<String, Object>>) g.get("fields");
            for (Map<String, Object> f : fields) {
                String path = (String) f.get("path");
                values.put(path, Config.config.get(path));
            }
        }
        // 奖励物品列表
        List<Map<String, Object>> rewardItems = new ArrayList<>();
        for (Map<?, ?> raw : Config.config.getMapList(REWARD_ITEMS_PATH)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("material", String.valueOf(raw.get("material")));
            Object amt = raw.get("amount");
            item.put("amount", amt instanceof Number ? ((Number) amt).intValue() : 1);
            rewardItems.add(item);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("lang", Config.language);
        payload.put("groups", groups);
        payload.put("values", values);
        payload.put("rewardItems", rewardItems);
        return payload;
    }

    @SuppressWarnings("unchecked")
    private static void applyConfig(String body) {
        if (KnowledgeIdService.isRunning() || RagEvaluationService.isRunning()) {
            throw new IllegalStateException(Lang.text("知识 ID 或 RAG 评估任务运行期间不能重载配置", "Wait for knowledge ID generation or RAG evaluation to finish before reloading"));
        }
        Type type = new TypeToken<Map<String, Object>>() {}.getType();
        Map<String, Object> req = GSON.fromJson(body, type);
        if (req == null) {
            throw new IllegalArgumentException(Lang.text("空请求体", "Empty request body"));
        }

        // 按 schema 已知字段，按类型写回
        Map<String, String> typeByPath = new LinkedHashMap<>();
        for (Map<String, Object> g : buildGroups()) {
            for (Map<String, Object> f : (List<Map<String, Object>>) g.get("fields")) {
                typeByPath.put((String) f.get("path"), (String) f.get("type"));
            }
        }

        Map<String, Object> values = (Map<String, Object>) req.get("values");
        if (values != null) {
            for (Map.Entry<String, Object> e : values.entrySet()) {
                String path = e.getKey();
                String t = typeByPath.get(path);
                if (t == null) {
                    continue; // 仅接受 schema 内的已知字段
                }
                Config.config.set(path, coerce(t, e.getValue()));
            }
        }

        // 奖励物品列表整体替换
        Object itemsObj = req.get("rewardItems");
        if (itemsObj instanceof List) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : (List<Object>) itemsObj) {
                if (!(o instanceof Map)) {
                    continue;
                }
                Map<String, Object> raw = (Map<String, Object>) o;
                String material = String.valueOf(raw.get("material")).trim();
                if (material.isEmpty()) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("material", material);
                item.put("amount", toInt(raw.get("amount"), 1));
                out.add(item);
            }
            Config.config.set(REWARD_ITEMS_PATH, out);
        }

        // 落盘后复用 /exai reload 的异步重载路径
        ExAI.getInstance().saveConfig();
        Bukkit.getScheduler().runTaskAsynchronously(ExAI.getInstance(), Config::loadAll);
    }

    private static Object coerce(String type, Object value) {
        switch (type) {
            case T_BOOLEAN:
                if (value instanceof Boolean) {
                    return value;
                }
                return Boolean.parseBoolean(String.valueOf(value));
            case T_INT:
                return toInt(value, 0);
            case T_DOUBLE:
                return value instanceof Number
                        ? ((Number) value).doubleValue()
                        : Double.parseDouble(String.valueOf(value));
            default:
                return value == null ? "" : String.valueOf(value);
        }
    }

    private static int toInt(Object value, int def) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        try {
            return (int) Math.round(Double.parseDouble(String.valueOf(value)));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    // ====== HTTP 工具 ======

    private static void sendJson(HttpExchange ex, int code, Object body) throws IOException {
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendText(HttpExchange ex, int code, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String readBody(HttpExchange ex) throws IOException {
        try (InputStream is = ex.getRequestBody()) {
            return new String(readAll(is), StandardCharsets.UTF_8);
        }
    }

    private static byte[] readResource(String name) throws IOException {
        try (InputStream is = ExAI.getInstance().getResource(name)) {
            if (is == null) {
                return null;
            }
            return readAll(is);
        }
    }

    private static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
