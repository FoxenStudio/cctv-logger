package studio.foxen.cctvlogger.camera;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.server.world.ServerChunkManager;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Server-side CPU ray caster for one camera.
 *
 * <p>All world reads happen in {@link #tick}, which the camera manager calls on the server
 * thread with a time budget. JPEG encoding and HTTP waiting happen off the server thread.</p>
 */
public final class CameraRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("cctv_logger");
    private static final double DEMAND_GRACE_MS = 2500.0;
    private static final int MAX_PENDING_ENCODES = 2;

    public record Frame(long sequence, byte[] jpeg, int width, int height, long createdAtMs) {
    }

    public record Status(boolean rendering, boolean inDemand, long sequence, long lastFrameAtMs,
                         int lastFrameBytes, int lastWidth, int lastHeight) {
    }

    private static final double INF = Double.POSITIVE_INFINITY;

    private final BlockPos cameraPos;
    private final BlockPos.Mutable cursor = new BlockPos.Mutable();
    private final ExecutorService encoder;
    private final AtomicInteger pendingEncodes = new AtomicInteger();

    private volatile boolean closed;
    private long demandUntilMs;
    private long nextFrameAtMs;
    private long epoch;
    private long nextSequence = 1L;

    private boolean rendering;
    private Frame latest;

    private int frameWidth;
    private int frameHeight;
    private int[] pixels;
    private int nextRow;
    private long frameEpoch;

    private double forwardX;
    private double forwardY;
    private double forwardZ;
    private double rightX;
    private double rightY;
    private double rightZ;
    private double upX;
    private double upY;
    private double upZ;
    private double halfWidth;
    private double halfHeight;
    private double originX;
    private double originY;
    private double originZ;
    private int bottomY;
    private int topY;
    private int skyTopR;
    private int skyTopG;
    private int skyTopB;
    private int skyHorizonR;
    private int skyHorizonG;
    private int skyHorizonB;
    private int skyBelowR;
    private int skyBelowG;
    private int skyBelowB;
    private double blockLight;

    public CameraRenderer(BlockPos cameraPos) {
        this.cameraPos = cameraPos.toImmutable();
        this.encoder = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "CCTV-Logger-JPEG-" + shortId(cameraPos));
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Marks the camera as watched. The next ticks render frames until the grace time passes. */
    public synchronized void requestFrame() {
        if (closed) {
            return;
        }
        demandUntilMs = Math.max(demandUntilMs, System.currentTimeMillis() + (long) DEMAND_GRACE_MS);
    }

    /** Drops the latest frame and any frame in progress. Called when settings change. */
    public synchronized void reset() {
        epoch++;
        rendering = false;
        pixels = null;
        nextRow = 0;
        latest = null;
        nextFrameAtMs = 0L;
    }

    public synchronized void close() {
        closed = true;
        epoch++;
        rendering = false;
        pixels = null;
        latest = null;
        notifyAll();
        encoder.shutdownNow();
    }

    /**
     * Renders rows until the frame is done or the shared tick deadline is reached.
     * Must be called on the server thread.
     */
    public synchronized void tick(ServerWorld world, CameraSettings settings, long nowMs, long deadlineNanos) {
        if (closed) {
            return;
        }
        if (!settings.enabled()) {
            rendering = false;
            pixels = null;
            return;
        }

        if (!rendering) {
            if (nowMs < nextFrameAtMs || nowMs > demandUntilMs) {
                return;
            }
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
            if (!footprintLoaded(world, settings.viewDistance())) {
                return;
            }
            startFrame(world, settings);
            nextFrameAtMs = nowMs + Math.max(1L, Math.round(1000.0 / settings.fps()));
        }

        while (rendering) {
            renderRow(world, settings.viewDistance());
            if (nextRow >= frameHeight) {
                finishFrame();
                return;
            }
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
        }
    }

    /** Waits for a frame newer than {@code afterSequence}. Use -1 to accept the latest frame. */
    public synchronized Frame awaitFrame(long afterSequence, long timeoutMs) throws InterruptedException {
        long end = System.nanoTime() + timeoutMs * 1_000_000L;
        while (!closed) {
            if (latest != null && latest.sequence() > afterSequence) {
                return latest;
            }
            long remaining = end - System.nanoTime();
            if (remaining <= 0L) {
                return null;
            }
            wait(remaining / 1_000_000L, (int) (remaining % 1_000_000L));
        }
        return null;
    }

    public synchronized Status status() {
        return new Status(
                rendering,
                System.currentTimeMillis() <= demandUntilMs,
                latest != null ? latest.sequence() : 0L,
                latest != null ? latest.createdAtMs() : 0L,
                latest != null ? latest.jpeg().length : 0,
                latest != null ? latest.width() : 0,
                latest != null ? latest.height() : 0
        );
    }

    private boolean footprintLoaded(ServerWorld world, int viewDistance) {
        int radius = (viewDistance + 15) / 16;
        int centerX = cameraPos.getX() >> 4;
        int centerZ = cameraPos.getZ() >> 4;
        ServerChunkManager chunks = world.getChunkManager();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (!chunks.isChunkLoaded(centerX + dx, centerZ + dz)) {
                    return false;
                }
            }
        }
        return true;
    }

    private void startFrame(ServerWorld world, CameraSettings settings) {
        frameWidth = settings.width();
        frameHeight = settings.height();
        pixels = new int[frameWidth * frameHeight];
        nextRow = 0;
        frameEpoch = epoch;
        rendering = true;

        originX = cameraPos.getX() + 0.5;
        originY = cameraPos.getY() + 0.65;
        originZ = cameraPos.getZ() + 0.5;
        bottomY = world.getBottomY();
        topY = world.getTopY();

        double yaw = Math.toRadians(settings.yaw());
        double pitch = Math.toRadians(settings.pitch());
        double cosPitch = Math.cos(pitch);
        forwardX = -Math.sin(yaw) * cosPitch;
        forwardY = Math.sin(pitch);
        forwardZ = Math.cos(yaw) * cosPitch;

        double horizontal = Math.sqrt(forwardX * forwardX + forwardZ * forwardZ);
        if (horizontal < 1.0E-6) {
            rightX = 1.0;
            rightY = 0.0;
            rightZ = 0.0;
        } else {
            rightX = -forwardZ / horizontal;
            rightY = 0.0;
            rightZ = forwardX / horizontal;
        }
        upX = rightY * forwardZ - rightZ * forwardY;
        upY = rightZ * forwardX - rightX * forwardZ;
        upZ = rightX * forwardY - rightY * forwardX;

        double tanHalfFov = Math.tan(Math.toRadians(settings.fov()) * 0.5);
        halfHeight = tanHalfFov;
        halfWidth = tanHalfFov * ((double) frameWidth / (double) frameHeight);

        long timeOfDay = Math.floorMod(world.getTimeOfDay(), 24000L);
        double sun = Math.cos((timeOfDay - 6000.0) / 24000.0 * Math.PI * 2.0);
        double day = clamp((sun + 0.20) / 0.80, 0.10, 1.0);
        double twilight = clamp(1.0 - Math.abs(sun) / 0.40, 0.0, 1.0);

        skyTopR = lerp(7, 70, day) + (int) (twilight * 10);
        skyTopG = lerp(11, 135, day) + (int) (twilight * 2);
        skyTopB = lerp(26, 225, day);
        skyHorizonR = lerp(16, 160, day) + (int) (twilight * 55);
        skyHorizonG = lerp(22, 205, day) + (int) (twilight * 18);
        skyHorizonB = lerp(40, 245, day) - (int) (twilight * 25);
        skyBelowR = (int) (skyHorizonR * 0.62);
        skyBelowG = (int) (skyHorizonG * 0.62);
        skyBelowB = (int) (skyHorizonB * 0.66);
        blockLight = 0.40 + 0.60 * day;
    }

    private void renderRow(ServerWorld world, int maxDistance) {
        double screenY = 1.0 - 2.0 * (nextRow + 0.5) / frameHeight;
        double baseX = forwardX + upX * screenY;
        double baseY = forwardY + upY * screenY;
        double baseZ = forwardZ + upZ * screenY;

        int rowStart = nextRow * frameWidth;
        for (int x = 0; x < frameWidth; x++) {
            double screenX = (2.0 * (x + 0.5) / frameWidth - 1.0) * halfWidth;
            double rayX = baseX + rightX * screenX;
            double rayY = baseY + rightY * screenX;
            double rayZ = baseZ + rightZ * screenX;
            double inverseLength = 1.0 / Math.sqrt(rayX * rayX + rayY * rayY + rayZ * rayZ);
            pixels[rowStart + x] = traceRay(world, rayX * inverseLength, rayY * inverseLength, rayZ * inverseLength, maxDistance);
        }
        nextRow++;
    }

    private int traceRay(ServerWorld world, double dx, double dy, double dz, int maxDistance) {
        int blockX = (int) Math.floor(originX);
        int blockY = (int) Math.floor(originY);
        int blockZ = (int) Math.floor(originZ);

        int stepX = dx > 0.0 ? 1 : -1;
        int stepY = dy > 0.0 ? 1 : -1;
        int stepZ = dz > 0.0 ? 1 : -1;

        double tDeltaX = dx == 0.0 ? INF : Math.abs(1.0 / dx);
        double tDeltaY = dy == 0.0 ? INF : Math.abs(1.0 / dy);
        double tDeltaZ = dz == 0.0 ? INF : Math.abs(1.0 / dz);
        double tMaxX = dx == 0.0 ? INF : (dx > 0.0 ? (blockX + 1.0 - originX) : (originX - blockX)) * tDeltaX;
        double tMaxY = dy == 0.0 ? INF : (dy > 0.0 ? (blockY + 1.0 - originY) : (originY - blockY)) * tDeltaY;
        double tMaxZ = dz == 0.0 ? INF : (dz > 0.0 ? (blockZ + 1.0 - originZ) : (originZ - blockZ)) * tDeltaZ;

        double accR = 0.0;
        double accG = 0.0;
        double accB = 0.0;
        double remaining = 1.0;

        double distance = 0.0;
        int axis;
        int steps = maxDistance * 3 + 16;
        for (int i = 0; i < steps; i++) {
            if (tMaxX < tMaxY && tMaxX < tMaxZ) {
                blockX += stepX;
                distance = tMaxX;
                tMaxX += tDeltaX;
                axis = 0;
            } else if (tMaxY < tMaxZ) {
                blockY += stepY;
                distance = tMaxY;
                tMaxY += tDeltaY;
                axis = 1;
            } else {
                blockZ += stepZ;
                distance = tMaxZ;
                tMaxZ += tDeltaZ;
                axis = 2;
            }
            if (distance > maxDistance) {
                break;
            }
            if (blockY < bottomY || blockY >= topY) {
                break;
            }
            if (blockX == cameraPos.getX() && blockY == cameraPos.getY() && blockZ == cameraPos.getZ()) {
                continue;
            }

            cursor.set(blockX, blockY, blockZ);
            BlockState state = world.getBlockState(cursor);
            if (state.isAir()) {
                continue;
            }

            boolean leaves = state.isIn(BlockTags.LEAVES);
            boolean water = state.isOf(Blocks.WATER);
            boolean lava = state.isOf(Blocks.LAVA);
            boolean opaque = state.isOpaqueFullCube(world, cursor);
            if (!opaque && !leaves && !water && !lava) {
                continue;
            }

            int baseColor = state.getMapColor(world, cursor).color;
            double shade = faceShade(axis, stepX, stepY, stepZ);
            double texture = 0.93 + ((blockX * 31 + blockY * 17 + blockZ * 13 + axis * 7) & 15) * 0.006;
            double r = ((baseColor >> 16) & 0xFF) * shade * texture;
            double g = ((baseColor >> 8) & 0xFF) * shade * texture;
            double b = (baseColor & 0xFF) * shade * texture;

            if (water) {
                double alpha = 0.40;
                accR += remaining * alpha * r * blockLight;
                accG += remaining * alpha * g * blockLight;
                accB += remaining * alpha * b * blockLight;
                remaining *= 1.0 - alpha;
            } else if (leaves) {
                double alpha = 0.62;
                accR += remaining * alpha * r * blockLight;
                accG += remaining * alpha * g * blockLight;
                accB += remaining * alpha * b * blockLight;
                remaining *= 1.0 - alpha;
            } else {
                boolean emissive = lava || state.getLuminance() >= 10;
                double light = emissive ? 1.0 : blockLight;
                double fog = Math.pow(distance / maxDistance, 2.0) * 0.22;
                accR += remaining * ((r * light) * (1.0 - fog) + skyHorizonR * fog);
                accG += remaining * ((g * light) * (1.0 - fog) + skyHorizonG * fog);
                accB += remaining * ((b * light) * (1.0 - fog) + skyHorizonB * fog);
                return pack(accR, accG, accB);
            }

            if (remaining < 0.04) {
                break;
            }
        }

        double skyT = clamp(dy * 1.5 + 0.15, 0.0, 1.0);
        double skyR;
        double skyG;
        double skyB;
        if (dy >= 0.0) {
            skyR = skyHorizonR + (skyTopR - skyHorizonR) * skyT;
            skyG = skyHorizonG + (skyTopG - skyHorizonG) * skyT;
            skyB = skyHorizonB + (skyTopB - skyHorizonB) * skyT;
        } else {
            skyR = skyBelowR;
            skyG = skyBelowG;
            skyB = skyBelowB;
        }
        return pack(accR + remaining * skyR, accG + remaining * skyG, accB + remaining * skyB);
    }

    private static double faceShade(int axis, int stepX, int stepY, int stepZ) {
        if (axis == 1) {
            return stepY < 0 ? 1.0 : 0.56;
        }
        if (axis == 0) {
            return stepX > 0 ? 0.74 : 0.80;
        }
        return stepZ > 0 ? 0.82 : 0.88;
    }

    private void finishFrame() {
        final int[] framePixels = pixels;
        final int width = frameWidth;
        final int height = frameHeight;
        final long encodedEpoch = frameEpoch;
        rendering = false;
        pixels = null;

        if (pendingEncodes.getAndIncrement() >= MAX_PENDING_ENCODES) {
            pendingEncodes.decrementAndGet();
            return;
        }
        try {
            encoder.execute(() -> {
                try {
                    byte[] jpeg = encodeJpeg(framePixels, width, height);
                    onEncoded(jpeg, width, height, encodedEpoch);
                } catch (Throwable t) {
                    LOGGER.warn("Could not encode a CCTV frame: {}", t.toString());
                } finally {
                    pendingEncodes.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException e) {
            pendingEncodes.decrementAndGet();
        }
    }

    private synchronized void onEncoded(byte[] jpeg, int width, int height, long encodedEpoch) {
        if (closed || epoch != encodedEpoch) {
            return;
        }
        latest = new Frame(nextSequence++, jpeg, width, height, System.currentTimeMillis());
        notifyAll();
    }

    private static byte[] encodeJpeg(int[] argb, int width, int height) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, width, height, argb, 0, width);

        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            ByteArrayOutputStream fallback = new ByteArrayOutputStream();
            ImageIO.write(image, "jpeg", fallback);
            return fallback.toByteArray();
        }

        ImageWriter writer = writers.next();
        ByteArrayOutputStream output = new ByteArrayOutputStream(16 * 1024);
        try (ImageOutputStream stream = ImageIO.createImageOutputStream(output)) {
            writer.setOutput(stream);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(0.72F);
            }
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return output.toByteArray();
    }

    private static int pack(double r, double g, double b) {
        int ri = clampByte(r);
        int gi = clampByte(g);
        int bi = clampByte(b);
        return (ri << 16) | (gi << 8) | bi;
    }

    private static int clampByte(double value) {
        return (int) Math.max(0.0, Math.min(255.0, Math.round(value)));
    }

    private static int lerp(int from, int to, double t) {
        return (int) Math.round(from + (to - from) * t);
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String shortId(BlockPos pos) {
        return Integer.toHexString(pos.hashCode());
    }
}
