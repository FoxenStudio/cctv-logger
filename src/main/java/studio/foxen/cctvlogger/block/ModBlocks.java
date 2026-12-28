package studio.foxen.cctvlogger.block;

import net.minecraft.block.AbstractBlock;
import net.minecraft.block.MapColor;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.sound.BlockSoundGroup;
import net.minecraft.util.Identifier;
import studio.foxen.cctvlogger.CctvLoggerMod;

public final class ModBlocks {
    public static final CctvCameraBlock CCTV_CAMERA = Registry.register(
            Registries.BLOCK,
            Identifier.of(CctvLoggerMod.MOD_ID, "cctv_camera"),
            new CctvCameraBlock(AbstractBlock.Settings.create()
                    .mapColor(MapColor.GRAY)
                    .strength(1.8F)
                    .sounds(BlockSoundGroup.METAL)
                    .nonOpaque())
    );

    public static final Item CCTV_CAMERA_ITEM = Registry.register(
            Registries.ITEM,
            Identifier.of(CctvLoggerMod.MOD_ID, "cctv_camera"),
            new BlockItem(CCTV_CAMERA, new Item.Settings())
    );

    public static final BlockEntityType<CctvCameraBlockEntity> CCTV_CAMERA_ENTITY = Registry.register(
            Registries.BLOCK_ENTITY_TYPE,
            Identifier.of(CctvLoggerMod.MOD_ID, "cctv_camera"),
            BlockEntityType.Builder.create(CctvCameraBlockEntity::new, CCTV_CAMERA).build(null)
    );

    private ModBlocks() {
    }

    /** Forces class loading and static registration. */
    public static void initialize() {
    }
}
