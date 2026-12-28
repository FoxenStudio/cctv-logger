package studio.foxen.cctvlogger.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.command.CommandRegistryAccess;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import studio.foxen.cctvlogger.CctvLoggerMod;
import studio.foxen.cctvlogger.camera.CameraManager;

import java.util.ArrayList;
import java.util.List;

/** In-game helper: {@code /cctv list} and {@code /cctv url <id>}. */
public final class CctvCommand {
    private CctvCommand() {
    }

    public static void register(CommandDispatcher<ServerCommandSource> dispatcher,
                                CommandRegistryAccess registryAccess,
                                CommandManager.RegistrationEnvironment environment) {
        dispatcher.register(CommandManager.literal("cctv")
                .then(CommandManager.literal("list").executes(context -> list(context.getSource())))
                .then(CommandManager.literal("url")
                        .then(CommandManager.argument("camera", StringArgumentType.word())
                                .executes(context -> url(context.getSource(), StringArgumentType.getString(context, "camera"))))));
    }

    private static int list(ServerCommandSource source) {
        CameraManager manager = CctvLoggerMod.cameraManager();
        List<CameraManager.Camera> cameras = manager.cameras();
        if (cameras.isEmpty()) {
            source.sendFeedback(() -> Text.literal("No CCTV cameras are registered. Place a CCTV Camera block first.")
                    .formatted(Formatting.YELLOW), false);
            return 0;
        }
        cameras.sort((a, b) -> a.settings().name().compareToIgnoreCase(b.settings().name()));
        source.sendFeedback(() -> Text.literal("CCTV cameras (" + cameras.size() + "):").formatted(Formatting.GOLD), false);
        for (CameraManager.Camera camera : cameras) {
            String url = manager.cameraUrl(camera.id());
            String prefix = camera.settings().name() + " [" + camera.shortId() + "] "
                    + camera.dimensionId() + " at " + camera.pos().getX() + ", " + camera.pos().getY() + ", " + camera.pos().getZ()
                    + " -> ";
            MutableText line = Text.literal(prefix).formatted(Formatting.WHITE);
            if (url == null) {
                line.append(Text.literal("(web server offline)").formatted(Formatting.GRAY));
            } else {
                line.append(CameraManager.clickableUrl(url));
            }
            source.sendFeedback(() -> line, false);
        }
        return cameras.size();
    }

    private static int url(ServerCommandSource source, String query) {
        CameraManager manager = CctvLoggerMod.cameraManager();
        List<CameraManager.Camera> matches = new ArrayList<>();
        for (CameraManager.Camera camera : manager.cameras()) {
            if (camera.id().toString().equalsIgnoreCase(query) || camera.shortId().equalsIgnoreCase(query)) {
                matches.add(camera);
            }
        }
        if (matches.isEmpty()) {
            source.sendError(Text.literal("No camera matches '" + query + "'. Run /cctv list."));
            return 0;
        }
        if (matches.size() > 1) {
            source.sendError(Text.literal("'" + query + "' matches more than one camera. Use a longer ID."));
            return 0;
        }
        CameraManager.Camera camera = matches.get(0);
        String url = manager.cameraUrl(camera.id());
        if (url == null) {
            source.sendError(Text.literal("The web server is not running. Check the server log."));
            return 0;
        }
        source.sendFeedback(() -> Text.literal(camera.settings().name() + ": ").formatted(Formatting.GREEN)
                .append(CameraManager.clickableUrl(url))
                .append(Text.literal(" (16-digit access key in config/cctv-logger.json)").formatted(Formatting.GRAY)), false);
        return 1;
    }
}
