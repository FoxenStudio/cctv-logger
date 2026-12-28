package studio.foxen.cctvlogger.camera;

import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import studio.foxen.cctvlogger.block.CctvCameraBlock;
import studio.foxen.cctvlogger.block.CctvCameraBlockEntity;
import studio.foxen.cctvlogger.config.ModConfig;
import studio.foxen.cctvlogger.web.WebServer;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Owns the live camera list, forced-chunk bookkeeping and the render tick.
 * Public methods that change cameras or forced chunks run on the server thread.
 */
public final class CameraManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("cctv_logger");
    private static final int VALIDATE_EVERY_TICKS = 100;

    private final ModConfig config;
    private final Map<UUID, Camera> cameras = new ConcurrentHashMap<>();
    private final Map<RegistryKey<World>, Map<Long, Integer>> forcedChunks = new HashMap<>();

    private volatile MinecraftServer server;
    private WebServer webServer;
    private volatile boolean webAvailable;
    private volatile String baseUrl;
    private long ticks;
    private int tickCursor;

    public CameraManager(ModConfig config) {
        this.config = config;
    }

    public ModConfig config() {
        return config;
    }

    public MinecraftServer server() {
        return server;
    }

    public Camera find(UUID id) {
        return cameras.get(id);
    }

    public List<Camera> cameras() {
        return new ArrayList<>(cameras.values());
    }

    public boolean webAvailable() {
        return webAvailable;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public String cameraUrl(UUID id) {
        String base = baseUrl;
        return base == null ? null : base + "/?camera=" + id;
    }

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    public void onServerStarting(MinecraftServer startedServer) {
        this.server = startedServer;
    }

    public void onServerStarted(MinecraftServer startedServer) {
        this.server = startedServer;
        discoverCameras(startedServer);
        startWebServer(startedServer);
    }

    public void onServerStopping(MinecraftServer stoppingServer) {
        if (webServer != null) {
            webServer.stop();
            webServer = null;
        }
        webAvailable = false;
        for (Camera camera : cameras.values()) {
            camera.renderer.close();
        }
        cameras.clear();
        // Forced chunks intentionally stay in the world save. They are the reason cameras
        // load again on the next start, before any player joins.
        forcedChunks.clear();
        server = null;
    }

    private void startWebServer(MinecraftServer startedServer) {
        try {
            WebServer web = new WebServer(this, config);
            web.start();
            webServer = web;
            baseUrl = resolveBaseUrl(web.getPort());
            webAvailable = true;
            LOGGER.info("CCTV Logger web interface: {} (listening on {}:{})", baseUrl, config.bindAddress, web.getPort());
        } catch (Exception e) {
            webAvailable = false;
            baseUrl = null;
            LOGGER.error("Could not start the CCTV Logger web server on {}:{}: {}",
                    config.bindAddress, config.port, e.getMessage());
        }
    }

    private String resolveBaseUrl(int actualPort) {
        if (!config.publicBaseUrl.isBlank()) {
            return config.publicBaseUrl;
        }
        String bind = config.bindAddress;
        String host;
        if (bind.equals("0.0.0.0") || bind.equals("::") || bind.equals("[::]")) {
            host = detectLanAddress();
        } else if (bind.equalsIgnoreCase("localhost")) {
            host = "127.0.0.1";
        } else {
            host = bind;
        }
        if (host.contains(":") && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        return "http://" + host + ":" + actualPort;
    }

    private static String detectLanAddress() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nic = interfaces.nextElement();
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                String name = nic.getName().toLowerCase();
                if (name.startsWith("docker") || name.startsWith("veth") || name.startsWith("br-")
                        || name.startsWith("virbr") || name.startsWith("tun") || name.startsWith("tap")
                        || name.startsWith("tailscale") || name.startsWith("zt")) {
                    continue;
                }
                Enumeration<InetAddress> addresses = nic.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
                        if (!address.isLinkLocalAddress()) {
                            return address.getHostAddress();
                        }
                        fallback = address.getHostAddress();
                    }
                }
            }
            if (fallback != null) {
                return fallback;
            }
        } catch (Exception ignored) {
            // Fall through to loopback.
        }
        return "127.0.0.1";
    }

    // ---------------------------------------------------------------------
    // Camera registration and removal
    // ---------------------------------------------------------------------

    public void onCameraPlaced(ServerWorld world, BlockPos pos, CctvCameraBlockEntity entity, LivingEntity placer) {
        UUID id = entity.getCameraId();
        if (cameras.containsKey(id)) {
            return;
        }
        CameraSettings settings = entity.getCameraSettings();
        if ("Camera".equals(settings.name())) {
            settings = settings.withName("Camera " + shortId(id));
            entity.setCameraSettings(settings);
        }
        Camera camera = new Camera(id, world, pos.toImmutable(), settings);
        if (cameras.putIfAbsent(id, camera) != null) {
            return;
        }
        addFootprint(world, camera.pos, footprintRadius(settings.viewDistance()));
        LOGGER.info("Registered camera {} ({}) at {}, {}, {} in {}",
                settings.name(), shortId(id), pos.getX(), pos.getY(), pos.getZ(), world.getRegistryKey().getValue());
        if (placer instanceof ServerPlayerEntity player) {
            sendCameraInfo(player, camera);
        }
    }

    private void registerExisting(ServerWorld world, CctvCameraBlockEntity entity) {
        UUID id = entity.getCameraId();
        if (cameras.containsKey(id)) {
            return;
        }
        CameraSettings settings = entity.getCameraSettings();
        if ("Camera".equals(settings.name())) {
            settings = settings.withName("Camera " + shortId(id));
            entity.setCameraSettings(settings);
        }
        Camera camera = new Camera(id, world, entity.getPos().toImmutable(), settings);
        if (cameras.putIfAbsent(id, camera) != null) {
            return;
        }
        addFootprint(world, camera.pos, footprintRadius(settings.viewDistance()));
        LOGGER.info("Restored camera {} ({}) at {}, {}, {} in {}",
                settings.name(), shortId(id), camera.pos.getX(), camera.pos.getY(), camera.pos.getZ(),
                world.getRegistryKey().getValue());
    }

    private void discoverCameras(MinecraftServer startedServer) {
        for (ServerWorld world : startedServer.getWorlds()) {
            List<CctvCameraBlockEntity> found = new ArrayList<>();
            var iterator = world.getForcedChunks().longIterator();
            while (iterator.hasNext()) {
                ChunkPos chunkPos = new ChunkPos(iterator.nextLong());
                Chunk chunk = world.getChunkManager().getChunk(chunkPos.x, chunkPos.z, ChunkStatus.FULL, false);
                if (chunk instanceof WorldChunk worldChunk) {
                    for (BlockEntity blockEntity : worldChunk.getBlockEntities().values()) {
                        if (blockEntity instanceof CctvCameraBlockEntity cameraEntity) {
                            found.add(cameraEntity);
                        }
                    }
                }
            }
            for (CctvCameraBlockEntity cameraEntity : found) {
                registerExisting(world, cameraEntity);
            }
        }
        if (!cameras.isEmpty()) {
            LOGGER.info("CCTV Logger restored {} camera(s).", cameras.size());
        }
    }

    public void unregisterAt(ServerWorld world, BlockPos pos) {
        for (Camera camera : cameras.values()) {
            if (camera.world == world && camera.pos.equals(pos)) {
                unregister(camera);
                return;
            }
        }
    }

    private void unregister(Camera camera) {
        if (!cameras.remove(camera.id, camera)) {
            return;
        }
        releaseFootprint(camera.world, camera.pos, footprintRadius(camera.settings.viewDistance()));
        camera.renderer.close();
        LOGGER.info("Removed camera {} ({})", camera.settings.name(), shortId(camera.id));
    }

    /** Applies a validated settings change on the server thread. */
    public void updateCamera(UUID id, CameraSettings newSettings) {
        Camera camera = cameras.get(id);
        if (camera == null) {
            throw new IllegalStateException("Camera not found");
        }
        if (!(camera.world.getBlockEntity(camera.pos) instanceof CctvCameraBlockEntity entity)) {
            throw new IllegalStateException("Camera block entity is not loaded");
        }

        int oldRadius = footprintRadius(camera.settings.viewDistance());
        int newRadius = footprintRadius(newSettings.viewDistance());
        if (oldRadius != newRadius) {
            adjustFootprint(camera.world, camera.pos, oldRadius, newRadius);
        }
        camera.settings = newSettings;
        entity.setCameraSettings(newSettings);
        camera.renderer.reset();
    }

    public void sendCameraInfo(ServerPlayerEntity player, BlockPos pos) {
        ServerWorld world = player.getServerWorld();
        Camera camera = null;
        for (Camera candidate : cameras.values()) {
            if (candidate.world == world && candidate.pos.equals(pos)) {
                camera = candidate;
                break;
            }
        }
        if (camera == null && world.getBlockEntity(pos) instanceof CctvCameraBlockEntity entity) {
            onCameraPlaced(world, pos, entity, player);
            camera = cameras.get(entity.getCameraId());
        }
        if (camera == null) {
            player.sendMessage(Text.literal("[CCTV] This camera is not active. Break and place it again.")
                    .formatted(Formatting.RED), false);
            return;
        }
        sendCameraInfo(player, camera);
    }

    private void sendCameraInfo(ServerPlayerEntity player, Camera camera) {
        player.sendMessage(Text.literal("[CCTV] ").formatted(Formatting.GOLD)
                .append(Text.literal(camera.settings.name() + " is live. ID: " + camera.id).formatted(Formatting.WHITE)), false);
        String url = cameraUrl(camera.id);
        if (url != null) {
            player.sendMessage(Text.literal("Open: ").formatted(Formatting.GRAY)
                    .append(clickableUrl(url))
                    .append(Text.literal("  (16-digit access key in config/cctv-logger.json)").formatted(Formatting.GRAY)), false);
        } else {
            player.sendMessage(Text.literal("The web server is not running. Check the server log.")
                    .formatted(Formatting.RED), false);
        }
    }

    // ---------------------------------------------------------------------
    // Server tick
    // ---------------------------------------------------------------------

    public void onEndTick(MinecraftServer tickingServer) {
        ticks++;
        if (ticks % VALIDATE_EVERY_TICKS == 0) {
            validateCameras();
        }
        if (cameras.isEmpty()) {
            return;
        }

        Camera[] snapshot = cameras.values().toArray(new Camera[0]);
        long nowMs = System.currentTimeMillis();
        long deadlineNanos = System.nanoTime() + (long) (config.renderBudgetMs * 1_000_000.0);
        int start = tickCursor++ % snapshot.length;
        for (int i = 0; i < snapshot.length; i++) {
            if (System.nanoTime() >= deadlineNanos) {
                break;
            }
            Camera camera = snapshot[(start + i) % snapshot.length];
            camera.renderer.tick(camera.world, camera.settings, nowMs, deadlineNanos);
        }
    }

    private void validateCameras() {
        for (Camera camera : cameras.values()) {
            int chunkX = camera.pos.getX() >> 4;
            int chunkZ = camera.pos.getZ() >> 4;
            if (!camera.world.getChunkManager().isChunkLoaded(chunkX, chunkZ)) {
                continue;
            }
            BlockState state = camera.world.getBlockState(camera.pos);
            if (!(state.getBlock() instanceof CctvCameraBlock)) {
                unregister(camera);
                continue;
            }
            if (camera.world.getBlockEntity(camera.pos) instanceof CctvCameraBlockEntity entity
                    && !entity.getCameraId().equals(camera.id)) {
                unregister(camera);
            }
        }
    }

    // ---------------------------------------------------------------------
    // Forced chunks
    // ---------------------------------------------------------------------

    private static int footprintRadius(int viewDistance) {
        return Math.max(1, (viewDistance + 15) / 16);
    }

    private void addFootprint(ServerWorld world, BlockPos pos, int radius) {
        adjustFootprint(world, pos, 0, radius);
    }

    private void releaseFootprint(ServerWorld world, BlockPos pos, int radius) {
        adjustFootprint(world, pos, radius, 0);
    }

    /** Adds chunks that entered the square footprint and releases chunks that left it. */
    private void adjustFootprint(ServerWorld world, BlockPos pos, int oldRadius, int newRadius) {
        if (oldRadius == newRadius) {
            return;
        }
        int centerX = pos.getX() >> 4;
        int centerZ = pos.getZ() >> 4;
        int outer = Math.max(oldRadius, newRadius);
        for (int dx = -outer; dx <= outer; dx++) {
            for (int dz = -outer; dz <= outer; dz++) {
                boolean inOld = Math.abs(dx) <= oldRadius && Math.abs(dz) <= oldRadius;
                boolean inNew = Math.abs(dx) <= newRadius && Math.abs(dz) <= newRadius;
                if (inNew && !inOld) {
                    forceChunk(world, centerX + dx, centerZ + dz);
                } else if (inOld && !inNew) {
                    releaseChunk(world, centerX + dx, centerZ + dz);
                }
            }
        }
    }

    private void forceChunk(ServerWorld world, int chunkX, int chunkZ) {
        RegistryKey<World> dimension = world.getRegistryKey();
        Map<Long, Integer> counts = forcedChunks.computeIfAbsent(dimension, key -> new HashMap<>());
        long key = ChunkPos.toLong(chunkX, chunkZ);
        int previous = counts.getOrDefault(key, 0);
        counts.put(key, previous + 1);
        if (previous == 0) {
            world.setChunkForced(chunkX, chunkZ, true);
        }
    }

    private void releaseChunk(ServerWorld world, int chunkX, int chunkZ) {
        Map<Long, Integer> counts = forcedChunks.get(world.getRegistryKey());
        if (counts == null) {
            return;
        }
        long key = ChunkPos.toLong(chunkX, chunkZ);
        Integer previous = counts.get(key);
        if (previous == null) {
            return;
        }
        if (previous <= 1) {
            counts.remove(key);
            world.setChunkForced(chunkX, chunkZ, false);
        } else {
            counts.put(key, previous - 1);
        }
    }

    // ---------------------------------------------------------------------
    // Utilities for the web layer
    // ---------------------------------------------------------------------

    /** Runs an action on the server thread and completes the future with its result. */
    public <T> CompletableFuture<T> callOnServer(Supplier<T> action) {
        MinecraftServer currentServer = server;
        CompletableFuture<T> future = new CompletableFuture<>();
        if (currentServer == null || !currentServer.isRunning()) {
            future.completeExceptionally(new IllegalStateException("Server is not running"));
            return future;
        }
        try {
            currentServer.execute(() -> {
                try {
                    future.complete(action.get());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RuntimeException e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    public static String shortId(UUID id) {
        return id.toString().substring(0, 8);
    }

    /** A chat link that opens the camera page in the player's browser when clicked. */
    public static MutableText clickableUrl(String url) {
        return Text.literal(url).formatted(Formatting.AQUA, Formatting.UNDERLINE)
                .styled(style -> style.withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url)));
    }

    public static final class Camera {
        private final UUID id;
        private final ServerWorld world;
        private final BlockPos pos;
        private volatile CameraSettings settings;
        private final CameraRenderer renderer;

        private Camera(UUID id, ServerWorld world, BlockPos pos, CameraSettings settings) {
            this.id = id;
            this.world = world;
            this.pos = pos.toImmutable();
            this.settings = settings;
            this.renderer = new CameraRenderer(this.pos);
        }

        public UUID id() {
            return id;
        }

        public String shortId() {
            return CameraManager.shortId(id);
        }

        public ServerWorld world() {
            return world;
        }

        public BlockPos pos() {
            return pos;
        }

        public CameraSettings settings() {
            return settings;
        }

        public CameraRenderer renderer() {
            return renderer;
        }

        public String dimensionId() {
            return world.getRegistryKey().getValue().toString();
        }
    }
}
