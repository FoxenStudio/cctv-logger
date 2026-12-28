package studio.foxen.cctvlogger.web;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import studio.foxen.cctvlogger.camera.CameraManager;
import studio.foxen.cctvlogger.camera.CameraRenderer;
import studio.foxen.cctvlogger.camera.CameraSettings;
import studio.foxen.cctvlogger.config.ModConfig;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Small HTTP server for the web viewer, JSON API and MJPEG streams.
 * Uses only the JDK HTTP server, so no extra runtime dependency is needed.
 */
public final class WebServer {
    private static final Logger LOGGER = LoggerFactory.getLogger("cctv_logger");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final String SESSION_COOKIE = "cctv_session";
    private static final long SESSION_TTL_MS = 12L * 60L * 60L * 1000L;
    private static final int MAX_BODY_BYTES = 16 * 1024;
    private static final long LOGIN_WINDOW_MS = 5L * 60L * 1000L;
    private static final int LOGIN_MAX_FAILURES = 5;
    private static final long LOGIN_LOCKOUT_MS = 60L * 1000L;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SECURITY_HEADERS = "default-src 'self'; img-src 'self' data:; style-src 'self'; "
            + "script-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";

    private final CameraManager manager;
    private final ModConfig config;
    private final byte[] indexHtml;
    private final byte[] appJs;
    private final byte[] styleCss;
    private final byte[] iconPng;
    private final Map<String, Long> sessions = new ConcurrentHashMap<>();
    // Failed attempts are counted globally. No client IP address is stored, logged or used.
    private final Object loginLock = new Object();
    private final Deque<Long> loginFailures = new ArrayDeque<>();
    private long loginLockedUntil;

    private HttpServer server;
    private ExecutorService executor;
    private int port;

    public WebServer(CameraManager manager, ModConfig config) {
        this.manager = manager;
        this.config = config;
        this.indexHtml = loadResource("/web/index.html");
        this.appJs = loadResource("/web/app.js");
        this.styleCss = loadResource("/web/style.css");
        this.iconPng = loadResource("/assets/cctv_logger/icon.png");
    }

    public void start() throws IOException {
        InetSocketAddress address = config.bindAddress.isBlank()
                ? new InetSocketAddress(config.port)
                : new InetSocketAddress(config.bindAddress, config.port);
        server = HttpServer.create(address, 64);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
        port = server.getAddress().getPort();
    }

    public int getPort() {
        return port;
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
        sessions.clear();
        synchronized (loginLock) {
            loginFailures.clear();
            loginLockedUntil = 0L;
        }
    }

    // ---------------------------------------------------------------------
    // Request routing
    // ---------------------------------------------------------------------

    private void handle(HttpExchange exchange) {
        try {
            addSecurityHeaders(exchange.getResponseHeaders());
            route(exchange);
        } catch (AuthException e) {
            sendError(exchange, 401, e.getMessage());
        } catch (ApiException e) {
            sendError(exchange, e.status, e.getMessage());
        } catch (Throwable t) {
            LOGGER.warn("Web request failed ({} {}): {}", exchange.getRequestMethod(), exchange.getRequestURI().getPath(), t.toString());
            if (exchange.getResponseCode() == -1) {
                sendError(exchange, 500, "Internal server error");
            }
        } finally {
            exchange.close();
        }
    }

    private void route(HttpExchange exchange) throws Exception {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();

        if (path.equals("/") && method.equals("GET")) {
            sendBytes(exchange, 200, "text/html; charset=utf-8", indexHtml, true);
            return;
        }
        if (path.equals("/assets/app.js") && method.equals("GET")) {
            sendBytes(exchange, 200, "text/javascript; charset=utf-8", appJs, true);
            return;
        }
        if (path.equals("/assets/style.css") && method.equals("GET")) {
            sendBytes(exchange, 200, "text/css; charset=utf-8", styleCss, true);
            return;
        }
        if (path.equals("/favicon.ico") && method.equals("GET")) {
            sendBytes(exchange, 200, "image/png", iconPng, false);
            return;
        }

        if (path.equals("/api/login")) {
            requireMethod(method, "POST");
            handleLogin(exchange);
            return;
        }
        if (path.equals("/api/logout")) {
            requireMethod(method, "POST");
            handleLogout(exchange);
            return;
        }

        if (!path.startsWith("/api/")) {
            throw new ApiException(404, "Not found");
        }
        authorize(exchange);

        if (path.equals("/api/cameras")) {
            requireMethod(method, "GET");
            sendJson(exchange, 200, camerasPayload());
            return;
        }

        String[] parts = path.split("/");
        // Expected: "", "api", "cameras", "<id>", optional action
        if (parts.length < 4 || !parts[2].equals("cameras")) {
            throw new ApiException(404, "Not found");
        }
        UUID cameraId;
        try {
            cameraId = UUID.fromString(parts[3]);
        } catch (IllegalArgumentException e) {
            throw new ApiException(404, "Camera not found");
        }
        String action = parts.length >= 5 ? parts[4] : "";

        if (parts.length == 4 && method.equals("GET")) {
            CameraManager.Camera camera = manager.find(cameraId);
            if (camera == null) {
                throw new ApiException(404, "Camera not found");
            }
            sendJson(exchange, 200, cameraJson(camera));
            return;
        }
        if (parts.length == 5 && action.equals("config") && method.equals("POST")) {
            handleConfigUpdate(exchange, cameraId);
            return;
        }
        if (parts.length == 5 && action.equals("frame.jpg") && method.equals("GET")) {
            handleStillFrame(exchange, cameraId);
            return;
        }
        if (parts.length == 5 && action.equals("stream") && method.equals("GET")) {
            handleStream(exchange, cameraId);
            return;
        }
        throw new ApiException(404, "Not found");
    }

    // ---------------------------------------------------------------------
    // Authentication
    // ---------------------------------------------------------------------

    private void handleLogin(HttpExchange exchange) throws IOException {
        long now = System.currentTimeMillis();
        long retryAfterSeconds = loginBlockSeconds(now);
        if (retryAfterSeconds > 0L) {
            exchange.getResponseHeaders().set("Retry-After", Long.toString(retryAfterSeconds));
            sendJson(exchange, 429, Map.of("error", "Too many failed attempts. Try again in " + retryAfterSeconds + " seconds."));
            return;
        }
        JsonObject body = readJsonObject(exchange);
        JsonElement keyElement = body.get("key");
        String key = keyElement != null && keyElement.isJsonPrimitive() && keyElement.getAsJsonPrimitive().isString()
                ? keyElement.getAsString() : "";
        if (!constantTimeEquals(ModConfig.normalizeAccessKey(key), config.accessKey)) {
            recordLoginFailure(now);
            sendJson(exchange, 401, Map.of("error", "Invalid access key"));
            return;
        }

        clearLoginFailures();
        byte[] tokenBytes = new byte[32];
        RANDOM.nextBytes(tokenBytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);
        sessions.put(token, now + SESSION_TTL_MS);
        cleanupSessions(now);

        boolean secure = config.publicBaseUrl.startsWith("https://")
                || "https".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto"));
        String cookie = SESSION_COOKIE + "=" + token + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + (SESSION_TTL_MS / 1000L)
                + (secure ? "; Secure" : "");
        exchange.getResponseHeaders().add("Set-Cookie", cookie);
        sendEmpty(exchange, 204);
    }

    private void handleLogout(HttpExchange exchange) throws IOException {
        String token = readSessionToken(exchange);
        if (token != null) {
            sessions.remove(token);
        }
        exchange.getResponseHeaders().add("Set-Cookie",
                SESSION_COOKIE + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0");
        sendEmpty(exchange, 204);
    }

    private void authorize(HttpExchange exchange) {
        String token = readSessionToken(exchange);
        if (token != null) {
            Long expiresAt = sessions.get(token);
            if (expiresAt != null) {
                if (expiresAt > System.currentTimeMillis()) {
                    return;
                }
                sessions.remove(token);
            }
        }
        String headerKey = exchange.getRequestHeaders().getFirst("X-Access-Key");
        if (headerKey != null) {
            long now = System.currentTimeMillis();
            long retryAfterSeconds = loginBlockSeconds(now);
            if (retryAfterSeconds > 0L) {
                exchange.getResponseHeaders().set("Retry-After", Long.toString(retryAfterSeconds));
                throw new ApiException(429, "Too many failed attempts. Try again in " + retryAfterSeconds + " seconds.");
            }
            if (constantTimeEquals(ModConfig.normalizeAccessKey(headerKey), config.accessKey)) {
                return;
            }
            recordLoginFailure(now);
        }
        throw new AuthException("Sign in with the 16-digit CCTV Logger access key.");
    }

    private String readSessionToken(HttpExchange exchange) {
        List<String> cookieHeaders = exchange.getRequestHeaders().get("Cookie");
        if (cookieHeaders == null) {
            return null;
        }
        for (String header : cookieHeaders) {
            for (String part : header.split(";")) {
                String trimmed = part.strip();
                int equals = trimmed.indexOf('=');
                if (equals > 0 && trimmed.substring(0, equals).equals(SESSION_COOKIE)) {
                    return trimmed.substring(equals + 1);
                }
            }
        }
        return null;
    }

    /** Returns the remaining lockout time in whole seconds, or 0 when login is allowed. */
    private long loginBlockSeconds(long now) {
        synchronized (loginLock) {
            pruneFailures(loginFailures, now);
            if (loginLockedUntil > now) {
                return Math.max(1L, (loginLockedUntil - now + 999L) / 1000L);
            }
            loginLockedUntil = 0L;
            return 0L;
        }
    }

    private void recordLoginFailure(long now) {
        synchronized (loginLock) {
            pruneFailures(loginFailures, now);
            loginFailures.addLast(now);
            if (loginFailures.size() >= LOGIN_MAX_FAILURES) {
                loginFailures.clear();
                loginLockedUntil = now + LOGIN_LOCKOUT_MS;
            }
        }
    }

    private void clearLoginFailures() {
        synchronized (loginLock) {
            loginFailures.clear();
            loginLockedUntil = 0L;
        }
    }

    private static void pruneFailures(Deque<Long> failures, long now) {
        while (!failures.isEmpty() && now - failures.peekFirst() > LOGIN_WINDOW_MS) {
            failures.removeFirst();
        }
    }

    private void cleanupSessions(long now) {
        sessions.entrySet().removeIf(entry -> entry.getValue() <= now);
    }

    private static boolean constantTimeEquals(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    // ---------------------------------------------------------------------
    // Camera API
    // ---------------------------------------------------------------------

    private Map<String, Object> camerasPayload() {
        List<CameraManager.Camera> list = new ArrayList<>(manager.cameras());
        list.sort(Comparator.comparing((CameraManager.Camera camera) -> camera.settings().name().toLowerCase(Locale.ROOT))
                .thenComparing(camera -> camera.id().toString()));
        List<Map<String, Object>> cameras = new ArrayList<>();
        for (CameraManager.Camera camera : list) {
            cameras.add(cameraJson(camera));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("baseUrl", manager.baseUrl());
        payload.put("webAvailable", manager.webAvailable());
        payload.put("cameras", cameras);
        return payload;
    }

    private Map<String, Object> cameraJson(CameraManager.Camera camera) {
        CameraSettings settings = camera.settings();
        CameraRenderer.Status status = camera.renderer().status();
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", camera.id().toString());
        json.put("shortId", camera.shortId());
        json.put("name", settings.name());
        json.put("dimension", camera.dimensionId());
        json.put("x", camera.pos().getX());
        json.put("y", camera.pos().getY());
        json.put("z", camera.pos().getZ());
        json.put("yaw", settings.yaw());
        json.put("pitch", settings.pitch());
        json.put("fov", settings.fov());
        json.put("width", settings.width());
        json.put("height", settings.height());
        json.put("fps", settings.fps());
        json.put("viewDistance", settings.viewDistance());
        json.put("enabled", settings.enabled());
        json.put("url", manager.cameraUrl(camera.id()));
        json.put("streamUrl", "/api/cameras/" + camera.id() + "/stream");
        json.put("stillUrl", "/api/cameras/" + camera.id() + "/frame.jpg");
        json.put("rendering", status.rendering());
        json.put("inDemand", status.inDemand());
        json.put("frameSequence", status.sequence());
        json.put("lastFrameAt", status.lastFrameAtMs());
        json.put("lastFrameBytes", status.lastFrameBytes());
        json.put("lastWidth", status.lastWidth());
        json.put("lastHeight", status.lastHeight());
        return json;
    }

    private void handleConfigUpdate(HttpExchange exchange, UUID cameraId) throws Exception {
        CameraManager.Camera camera = manager.find(cameraId);
        if (camera == null) {
            throw new ApiException(404, "Camera not found");
        }
        requireJsonContentType(exchange);
        JsonObject body = readJsonObject(exchange);
        CameraSettings updated = parseSettingsUpdate(body, camera.settings());

        try {
            manager.callOnServer(() -> {
                manager.updateCamera(cameraId, updated);
                return null;
            }).get(4, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new ApiException(503, "Server did not answer in time");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(503, "Server is stopping");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IllegalStateException) {
                String message = cause.getMessage() == null ? "" : cause.getMessage();
                if (message.contains("not found")) {
                    throw new ApiException(404, "Camera not found");
                }
                throw new ApiException(409, "Camera is not loaded right now. Try again.");
            }
            throw new ApiException(500, "Could not update the camera");
        }

        CameraManager.Camera refreshed = manager.find(cameraId);
        if (refreshed == null) {
            throw new ApiException(404, "Camera not found");
        }
        sendJson(exchange, 200, cameraJson(refreshed));
    }

    private static CameraSettings parseSettingsUpdate(JsonObject body, CameraSettings old) {
        String name = old.name();
        if (body.has("name")) {
            JsonElement element = body.get("name");
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
                throw new ApiException(400, "Name must be text.");
            }
            name = element.getAsString().strip();
            if (name.isEmpty()) {
                throw new ApiException(400, "Name cannot be empty.");
            }
            if (name.length() > CameraSettings.MAX_NAME_LENGTH) {
                throw new ApiException(400, "Name cannot be longer than " + CameraSettings.MAX_NAME_LENGTH + " characters.");
            }
        }

        float yaw = old.yaw();
        if (body.has("yaw")) {
            yaw = CameraSettings.normalizeYaw((float) numberInRange(body, "yaw", -100000.0, 100000.0, "Yaw"));
        }
        float pitch = old.pitch();
        if (body.has("pitch")) {
            pitch = (float) numberInRange(body, "pitch", CameraSettings.MIN_PITCH, CameraSettings.MAX_PITCH, "Tilt");
        }
        int fov = old.fov();
        if (body.has("fov")) {
            fov = integerInRange(body, "fov", CameraSettings.MIN_FOV, CameraSettings.MAX_FOV, "Field of view");
        }
        int width = old.width();
        if (body.has("width")) {
            width = integerInRange(body, "width", CameraSettings.MIN_WIDTH, CameraSettings.MAX_WIDTH, "Width");
        }
        int height = old.height();
        if (body.has("height")) {
            height = integerInRange(body, "height", CameraSettings.MIN_HEIGHT, CameraSettings.MAX_HEIGHT, "Height");
        }
        int fps = old.fps();
        if (body.has("fps")) {
            fps = integerInRange(body, "fps", CameraSettings.MIN_FPS, CameraSettings.MAX_FPS, "Update rate");
        }
        int viewDistance = old.viewDistance();
        if (body.has("viewDistance")) {
            viewDistance = integerInRange(body, "viewDistance", CameraSettings.MIN_VIEW_DISTANCE, CameraSettings.MAX_VIEW_DISTANCE,
                    "View distance");
        }
        boolean enabled = old.enabled();
        if (body.has("enabled")) {
            JsonElement element = body.get("enabled");
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
                throw new ApiException(400, "Enabled must be true or false.");
            }
            enabled = element.getAsBoolean();
        }
        return new CameraSettings(name, yaw, pitch, fov, width, height, fps, viewDistance, enabled);
    }

    private static double numberInRange(JsonObject body, String field, double min, double max, String label) {
        JsonElement element = body.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new ApiException(400, label + " must be a number.");
        }
        double value;
        try {
            value = element.getAsDouble();
        } catch (NumberFormatException e) {
            throw new ApiException(400, label + " must be a number.");
        }
        if (!Double.isFinite(value) || value < min || value > max) {
            throw new ApiException(400, label + " must be between " + format(min) + " and " + format(max) + ".");
        }
        return value;
    }

    private static int integerInRange(JsonObject body, String field, int min, int max, String label) {
        double value = numberInRange(body, field, min, max, label);
        if (value != Math.rint(value)) {
            throw new ApiException(400, label + " must be a whole number.");
        }
        return (int) value;
    }

    private static String format(double value) {
        return value == Math.rint(value) ? Integer.toString((int) value) : Double.toString(value);
    }

    // ---------------------------------------------------------------------
    // Frame and MJPEG handlers
    // ---------------------------------------------------------------------

    private void handleStillFrame(HttpExchange exchange, UUID cameraId) throws Exception {
        CameraManager.Camera camera = manager.find(cameraId);
        if (camera == null) {
            throw new ApiException(404, "Camera not found");
        }
        if (!camera.settings().enabled()) {
            throw new ApiException(409, "Camera is disabled");
        }
        camera.renderer().requestFrame();
        CameraRenderer.Frame frame = camera.renderer().awaitFrame(-1L, 6000L);
        if (frame == null) {
            throw new ApiException(504, "No frame available yet");
        }
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        sendBytes(exchange, 200, "image/jpeg", frame.jpeg(), false);
    }

    private void handleStream(HttpExchange exchange, UUID cameraId) throws Exception {
        CameraManager.Camera camera = manager.find(cameraId);
        if (camera == null) {
            throw new ApiException(404, "Camera not found");
        }
        if (!camera.settings().enabled()) {
            throw new ApiException(409, "Camera is disabled");
        }

        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "multipart/x-mixed-replace; boundary=frame");
        headers.set("Cache-Control", "no-store, no-cache, must-revalidate");
        headers.set("Pragma", "no-cache");
        exchange.sendResponseHeaders(200, 0);

        OutputStream output = exchange.getResponseBody();
        long seenSequence = -1L;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                CameraManager.Camera current = manager.find(cameraId);
                if (current == null || !current.settings().enabled()) {
                    break;
                }
                current.renderer().requestFrame();
                CameraRenderer.Frame frame = current.renderer().awaitFrame(seenSequence, 700L);
                if (frame == null) {
                    continue;
                }
                seenSequence = frame.sequence();
                byte[] header = ("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + frame.jpeg().length
                        + "\r\nCache-Control: no-store\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                output.write(header);
                output.write(frame.jpeg());
                output.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                output.flush();
            }
        } catch (IOException | InterruptedException e) {
            // Viewer closed the tab or the server is stopping.
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ---------------------------------------------------------------------
    // HTTP helpers
    // ---------------------------------------------------------------------

    private void addSecurityHeaders(Headers headers) {
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Content-Security-Policy", SECURITY_HEADERS);
    }

    private static void requireMethod(String actual, String expected) {
        if (!actual.equals(expected)) {
            throw new ApiException(405, "Method not allowed");
        }
    }

    private static void requireJsonContentType(HttpExchange exchange) {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("application/json")) {
            throw new ApiException(415, "Use Content-Type: application/json");
        }
    }

    private static JsonObject readJsonObject(HttpExchange exchange) throws IOException {
        requireJsonContentType(exchange);
        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            throw new ApiException(413, "Request body is too large");
        }
        if (bytes.length == 0) {
            throw new ApiException(400, "Request body is empty");
        }
        try {
            JsonElement parsed = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) {
                throw new ApiException(400, "Request body must be a JSON object");
            }
            return parsed.getAsJsonObject();
        } catch (JsonParseException e) {
            throw new ApiException(400, "Invalid JSON");
        }
    }

    private static void sendJson(HttpExchange exchange, int status, Object payload) {
        byte[] bytes = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        try {
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        } catch (IOException ignored) {
            // The client went away.
        }
    }

    private void sendError(HttpExchange exchange, int status, String message) {
        if (exchange.getResponseCode() != -1) {
            return;
        }
        sendJson(exchange, status, Map.of("error", message == null ? "Request failed" : message));
    }

    private static void sendEmpty(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
    }

    private static void sendBytes(HttpExchange exchange, int status, String contentType, byte[] bytes, boolean noCache) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        if (noCache) {
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static byte[] loadResource(String path) {
        try (InputStream stream = WebServer.class.getResourceAsStream(path)) {
            if (stream == null) {
                throw new IllegalStateException("Missing web resource: " + path);
            }
            return stream.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Could not read web resource: " + path, e);
        }
    }

    private static final class AuthException extends RuntimeException {
        private AuthException(String message) {
            super(message);
        }
    }

    private static final class ApiException extends RuntimeException {
        private final int status;

        private ApiException(int status, String message) {
            super(message);
            this.status = status;
        }
    }
}
