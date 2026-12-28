package studio.foxen.cctvlogger.block;

import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.RegistryWrapper;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import studio.foxen.cctvlogger.CctvLoggerMod;
import studio.foxen.cctvlogger.camera.CameraSettings;
import studio.foxen.cctvlogger.config.ModConfig;

import java.util.UUID;

/** Stores the stable camera ID and its settings in the world save. */
public class CctvCameraBlockEntity extends BlockEntity {
    private UUID cameraId;
    private CameraSettings settings;

    public CctvCameraBlockEntity(BlockPos pos, BlockState state) {
        super(ModBlocks.CCTV_CAMERA_ENTITY, pos, state);
        this.cameraId = UUID.randomUUID();

        Direction facing = Direction.NORTH;
        if (state.contains(Properties.HORIZONTAL_FACING)) {
            facing = state.get(Properties.HORIZONTAL_FACING);
        }
        ModConfig config = CctvLoggerMod.config();
        if (config == null) {
            config = new ModConfig();
        }
        this.settings = config.initialCameraSettings(facing, "Camera");
    }

    public UUID getCameraId() {
        return cameraId;
    }

    public CameraSettings getCameraSettings() {
        return settings;
    }

    public void setCameraSettings(CameraSettings newSettings) {
        this.settings = newSettings;
        markDirty();
    }

    @Override
    protected void readNbt(NbtCompound nbt, RegistryWrapper.WrapperLookup registries) {
        super.readNbt(nbt, registries);
        if (nbt.containsUuid("CameraId")) {
            cameraId = nbt.getUuid("CameraId");
        }
        String name = nbt.contains("Name") ? nbt.getString("Name") : "Camera";
        settings = new CameraSettings(
                name,
                nbt.contains("Yaw") ? nbt.getFloat("Yaw") : 0.0F,
                nbt.contains("Pitch") ? nbt.getFloat("Pitch") : 0.0F,
                nbt.contains("Fov") ? nbt.getInt("Fov") : 70,
                nbt.contains("Width") ? nbt.getInt("Width") : 320,
                nbt.contains("Height") ? nbt.getInt("Height") : 180,
                nbt.contains("Fps") ? nbt.getInt("Fps") : 2,
                nbt.contains("ViewDistance") ? nbt.getInt("ViewDistance") : 32,
                !nbt.contains("Enabled") || nbt.getBoolean("Enabled")
        );
    }

    @Override
    protected void writeNbt(NbtCompound nbt, RegistryWrapper.WrapperLookup registries) {
        super.writeNbt(nbt, registries);
        nbt.putUuid("CameraId", cameraId);
        nbt.putString("Name", settings.name());
        nbt.putFloat("Yaw", settings.yaw());
        nbt.putFloat("Pitch", settings.pitch());
        nbt.putInt("Fov", settings.fov());
        nbt.putInt("Width", settings.width());
        nbt.putInt("Height", settings.height());
        nbt.putInt("Fps", settings.fps());
        nbt.putInt("ViewDistance", settings.viewDistance());
        nbt.putBoolean("Enabled", settings.enabled());
    }
}
