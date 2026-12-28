package studio.foxen.cctvlogger;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import studio.foxen.cctvlogger.block.ModBlocks;
import studio.foxen.cctvlogger.camera.CameraManager;
import studio.foxen.cctvlogger.command.CctvCommand;
import studio.foxen.cctvlogger.config.ModConfig;

public final class CctvLoggerMod implements ModInitializer {
    public static final String MOD_ID = "cctv_logger";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static ModConfig config;
    private static CameraManager cameraManager;

    @Override
    public void onInitialize() {
        config = ModConfig.load(FabricLoader.getInstance().getConfigDir());
        ModBlocks.initialize();

        cameraManager = new CameraManager(config);
        ServerLifecycleEvents.SERVER_STARTING.register(cameraManager::onServerStarting);
        ServerLifecycleEvents.SERVER_STARTED.register(cameraManager::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(cameraManager::onServerStopping);
        ServerTickEvents.END_SERVER_TICK.register(cameraManager::onEndTick);
        CommandRegistrationCallback.EVENT.register(CctvCommand::register);

        LOGGER.info("CCTV Logger {} ready. Web port: {}. The 16-digit access key is in config/{}.",
                FabricLoader.getInstance().getModContainer(MOD_ID)
                        .map(mod -> mod.getMetadata().getVersion().getFriendlyString())
                        .orElse("dev"),
                config.port, ModConfig.FILE_NAME);
    }

    public static ModConfig config() {
        return config;
    }

    public static CameraManager cameraManager() {
        return cameraManager;
    }
}
