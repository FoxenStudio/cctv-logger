package studio.foxen.cctvlogger.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import studio.foxen.cctvlogger.camera.CameraSettings;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;

/**
 * Server-wide configuration. Stored at {@code config/cctv-logger.json}.
 * The file is generated on first start, including a random 16-digit access key.
 */
public final class ModConfig {
    public static final String FILE_NAME = "cctv-logger.json";
    public static final int ACCESS_KEY_DIGITS = 16;
    private static final Logger LOGGER = LoggerFactory.getLogger("cctv_logger");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** TCP port for the local web interface. */
    public int port = 8080;

    /** Bind address. Use 0.0.0.0 for LAN access, or 127.0.0.1 for this machine only. */
    public String bindAddress = "0.0.0.0";

    /** Optional public URL, for example when a reverse proxy fronts the mod. No trailing slash. */
    public String publicBaseUrl = "";

    /** Shared 16-digit access key. Leave blank to generate a new one at startup. */
    public String accessKey = "";

    /** Default settings copied into newly placed cameras. Existing cameras keep their own values. */
    public int defaultWidth = 320;
    public int defaultHeight = 180;
    public int defaultFps = 2;
    public int defaultViewDistance = 32;
    public int defaultFov = 70;

    /** Total server-thread time for rendering, in milliseconds, per server tick. */
    public double renderBudgetMs = 2.0;

    private transient Path sourcePath;

    public static ModConfig load(Path configDir) {
        ModConfig config = new ModConfig();
        config.sourcePath = configDir.resolve(FILE_NAME);
        boolean changed = false;

        if (Files.isRegularFile(config.sourcePath)) {
            try {
                String json = Files.readString(config.sourcePath, StandardCharsets.UTF_8);
                ModConfig loaded = GSON.fromJson(json, ModConfig.class);
                if (loaded != null) {
                    config = loaded;
                    config.sourcePath = configDir.resolve(FILE_NAME);
                }
            } catch (IOException | JsonParseException e) {
                LOGGER.error("Could not read {}. Using defaults instead: {}", config.sourcePath, e.getMessage());
                changed = true;
            }
        } else {
            changed = true;
        }

        if (config.bindAddress == null || config.bindAddress.isBlank()) {
            config.bindAddress = "0.0.0.0";
            changed = true;
        }
        config.bindAddress = config.bindAddress.strip();
        if (config.port < 1024 || config.port > 65535) {
            LOGGER.warn("Invalid web port {}. Using 8080.", config.port);
            config.port = 8080;
            changed = true;
        }
        if (config.publicBaseUrl == null) {
            config.publicBaseUrl = "";
            changed = true;
        }
        config.publicBaseUrl = config.publicBaseUrl.strip();
        while (config.publicBaseUrl.endsWith("/")) {
            config.publicBaseUrl = config.publicBaseUrl.substring(0, config.publicBaseUrl.length() - 1);
        }

        int width = clamp(config.defaultWidth, CameraSettings.MIN_WIDTH, CameraSettings.MAX_WIDTH);
        int height = clamp(config.defaultHeight, CameraSettings.MIN_HEIGHT, CameraSettings.MAX_HEIGHT);
        int fps = clamp(config.defaultFps, CameraSettings.MIN_FPS, CameraSettings.MAX_FPS);
        int view = clamp(config.defaultViewDistance, CameraSettings.MIN_VIEW_DISTANCE, CameraSettings.MAX_VIEW_DISTANCE);
        int fov = clamp(config.defaultFov, CameraSettings.MIN_FOV, CameraSettings.MAX_FOV);
        if (width != config.defaultWidth || height != config.defaultHeight || fps != config.defaultFps
                || view != config.defaultViewDistance || fov != config.defaultFov) {
            changed = true;
        }
        config.defaultWidth = width;
        config.defaultHeight = height;
        config.defaultFps = fps;
        config.defaultViewDistance = view;
        config.defaultFov = fov;

        double budget = config.renderBudgetMs;
        if (!Double.isFinite(budget) || budget <= 0.0) {
            budget = 2.0;
        }
        budget = Math.max(0.25, Math.min(10.0, budget));
        if (budget != config.renderBudgetMs) {
            changed = true;
        }
        config.renderBudgetMs = budget;

        if (!isValidAccessKey(config.accessKey)) {
            config.accessKey = generateAccessKey();
            changed = true;
            LOGGER.info("Generated a new 16-digit CCTV Logger access key. It is stored in {}.", config.sourcePath);
        } else {
            String normalized = normalizeAccessKey(config.accessKey);
            if (!normalized.equals(config.accessKey)) {
                config.accessKey = normalized;
                changed = true;
            }
        }

        if (changed) {
            config.save();
        }
        return config;
    }

    public void save() {
        if (sourcePath == null) {
            return;
        }
        try {
            Files.createDirectories(sourcePath.getParent());
            Files.writeString(sourcePath, GSON.toJson(this) + System.lineSeparator(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.error("Could not save {}: {}", sourcePath, e.getMessage());
        }
    }

    public CameraSettings initialCameraSettings(net.minecraft.util.math.Direction facing, String name) {
        return CameraSettings.initial(facing, defaultFov, defaultWidth, defaultHeight, defaultFps, defaultViewDistance, name);
    }

    /** Removes spaces and dashes so a key can be typed in groups of digits. */
    public static String normalizeAccessKey(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder digits = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            }
        }
        return digits.toString();
    }

    /** A valid access key is exactly 16 ASCII digits after removing spaces and dashes. */
    public static boolean isValidAccessKey(String raw) {
        return normalizeAccessKey(raw).length() == ACCESS_KEY_DIGITS;
    }

    private static String generateAccessKey() {
        StringBuilder key = new StringBuilder(ACCESS_KEY_DIGITS);
        for (int i = 0; i < ACCESS_KEY_DIGITS; i++) {
            key.append((char) ('0' + RANDOM.nextInt(10)));
        }
        return key.toString();
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
