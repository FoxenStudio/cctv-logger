package studio.foxen.cctvlogger.camera;

import net.minecraft.util.math.Direction;

/** Immutable per-camera settings. All values are stored in the camera block entity. */
public record CameraSettings(
        String name,
        float yaw,
        float pitch,
        int fov,
        int width,
        int height,
        int fps,
        int viewDistance,
        boolean enabled
) {
    public static final int MIN_FOV = 30;
    public static final int MAX_FOV = 110;
    public static final int MIN_WIDTH = 64;
    public static final int MAX_WIDTH = 640;
    public static final int MIN_HEIGHT = 36;
    public static final int MAX_HEIGHT = 360;
    public static final int MIN_FPS = 1;
    public static final int MAX_FPS = 10;
    public static final int MIN_VIEW_DISTANCE = 8;
    public static final int MAX_VIEW_DISTANCE = 64;
    public static final float MIN_PITCH = -80.0F;
    public static final float MAX_PITCH = 80.0F;
    public static final int MAX_NAME_LENGTH = 48;

    public CameraSettings {
        name = sanitizeName(name);
        yaw = normalizeYaw(yaw);
        pitch = clamp(pitch, MIN_PITCH, MAX_PITCH);
        fov = clamp(fov, MIN_FOV, MAX_FOV);
        width = clamp(width, MIN_WIDTH, MAX_WIDTH);
        height = clamp(height, MIN_HEIGHT, MAX_HEIGHT);
        fps = clamp(fps, MIN_FPS, MAX_FPS);
        viewDistance = clamp(viewDistance, MIN_VIEW_DISTANCE, MAX_VIEW_DISTANCE);
    }

    public CameraSettings withName(String newName) {
        return new CameraSettings(newName, yaw, pitch, fov, width, height, fps, viewDistance, enabled);
    }

    public static String sanitizeName(String raw) {
        if (raw == null) {
            return "Camera";
        }
        String cleaned = raw.strip().replaceAll("\\p{Cntrl}", " ");
        if (cleaned.isEmpty()) {
            return "Camera";
        }
        return cleaned.length() > MAX_NAME_LENGTH ? cleaned.substring(0, MAX_NAME_LENGTH) : cleaned;
    }

    public static float normalizeYaw(float yaw) {
        float value = yaw % 360.0F;
        if (value <= -180.0F) {
            value += 360.0F;
        } else if (value > 180.0F) {
            value -= 360.0F;
        }
        return value == -0.0F ? 0.0F : value;
    }

    public static float yawForFacing(Direction facing) {
        return switch (facing) {
            case NORTH -> 180.0F;
            case EAST -> -90.0F;
            case SOUTH -> 0.0F;
            case WEST -> 90.0F;
            default -> 0.0F;
        };
    }

    public static CameraSettings initial(Direction facing, int fov, int width, int height, int fps, int viewDistance, String name) {
        return new CameraSettings(name, yawForFacing(facing), 0.0F, fov, width, height, fps, viewDistance, true);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
