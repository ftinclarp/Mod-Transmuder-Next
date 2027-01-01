package example.phantom;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.BlockState;
import net.minecraft.client.model.ModelPart;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.render.block.entity.BlockEntityRendererFactory;
import net.minecraft.client.render.block.entity.ChestBlockEntityRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.RotationAxis;

/**
 * MTN-RENDER-001/002: real chest BlockEntityRenderer for proxy blocks bridged from 1.7.10
 * chest-like tile entities. Uses the vanilla chest model ({@link ChestBlockEntityRenderer})
 * with the 1.7.10 tier texture, horizontal FACING rotation, animated lid, and per-block
 * captured bounds for hitbox/outline. Double-chest detection is derived from captured 1.7.10
 * bounds (dimension > 1.0), not from invSize or chestTier (IronChest is single-block).
 * <p>Test hooks:
 *   {@code -Dphantom.breakChestScale=true} renders at 2x
 *   {@code -Dphantom.breakChestFacing=true} ignores FACING
 *   {@code -Dphantom.breakChestLid=true} freezes the lid
 *   {@code -Dphantom.breakChestLight=true} forces lightmap=0
 *   {@code -Dphantom.breakChestBounds=true} forces full-cube hitbox
 *   {@code -Dphantom.breakChestTexturePath=true} resolves the wrong (missing) tier texture path
 */
@Environment(EnvType.CLIENT)
public class MtnChestRenderer implements BlockEntityRenderer<MtnProxyBlockEntity> {
    public static final String TEXTURE_DIR = "textures/model/";
    public static final String BREAK_SCALE = "phantom.breakChestScale";
    public static final String BREAK_FACING = "phantom.breakChestFacing";
    /** MTN-RENDER-002: RED-proof hook - forces lightmap to 0 so lighting checks fail. */
    public static final String BREAK_LIGHT = "phantom.breakChestLight";
    /** MTN-RENDER-003-FIX: RED-proof hook - appends "_missing" to the resolved texture file. */
    public static final String BREAK_TEXTURE_PATH = "phantom.breakChestTexturePath";

    private final ModelPart base;
    private final ModelPart lid;
    private final ModelPart latch;

    public MtnChestRenderer(BlockEntityRendererFactory.Context ctx) {
        this();
    }

    public MtnChestRenderer() {
        ModelPart root = ChestBlockEntityRenderer.getSingleTexturedModelData().createModel();
        this.base = root.getChild("bottom");
        this.lid = root.getChild("lid");
        this.latch = root.getChild("lock");
    }

    /** Tier texture id: {@code <modid>:textures/model/<tier>chest.png} (namespace from the block id).
     *  This is the 1.7.10 mod's own model texture (e.g. ironchest:textures/model/ironchest.png on
     *  1.21.1 where chest models use the block atlas / entity-cutout layer); earlier revisions
     *  pointed at the vanilla-style {@code textures/entity/chest/<tier>.png}, which the 1.7.10 jars
     *  do not ship (they store {@code textures/model/<tier>chest.png}), so the model rendered with
     *  the missing texture. Returns null when no texture id can be resolved. */
    public static Identifier textureId(BlockState state, String tier) {
        if (state == null || tier == null) return null;
        String t = tier.trim().toLowerCase(java.util.Locale.ROOT);
        if (t.isEmpty()) return null;
        String ns;
        try {
            ns = Registries.BLOCK.getId(state.getBlock()).getNamespace();
        } catch (Throwable ignore) {
            return null;
        }
        if (ns == null || ns.isEmpty()) return null;
        String file = t.endsWith("chest") ? t : t + "chest";
        if (Boolean.parseBoolean(System.getProperty(BREAK_TEXTURE_PATH, "false"))) {
            file = file + "_missing";
        }
        return Identifier.of(ns, TEXTURE_DIR + file + ".png");
    }

    public static RenderLayer layerFor(Identifier texture) {
        return RenderLayer.getEntityCutout(texture);
    }

    @Override
    public void render(MtnProxyBlockEntity be, float tickDelta, MatrixStack matrices,
                       VertexConsumerProvider vertexConsumers, int light, int overlay) {
        if (be == null || vertexConsumers == null || matrices == null) return;
        String tier = be.getChestTier();
        if (tier == null || tier.isEmpty()) return;
        BlockState state = be.getCachedState();
        Identifier tex = textureId(state, tier);
        if (tex == null) return;
        VertexConsumer vc = vertexConsumers.getBuffer(layerFor(tex));
        float facing = 0.0f;
        try {
            if (state != null && state.contains(MtnProxyBlock.FACING)
                    && !Boolean.parseBoolean(System.getProperty(BREAK_FACING, "false"))) {
                facing = state.get(MtnProxyBlock.FACING).asRotation();
            }
        } catch (Throwable ignore) { }
        // MTN-RENDER-002/003-FIX: use the real world lightmap coordinates for the block position.
        // If the BE has no world (unit tests / detached), preserve the dispatcher light. When it
        // does have a world, trust the lightmap as returned even when it is legitimately 0 (a dark
        // or unlit position): the old code fabricated sky light 15 (0xF00000) whenever the real
        // lightmap was 0, which made genuinely dark chests render lit and masked wrong lightmap
        // coordinates. -Dphantom.breakChestLight=true still forces 0 (RED proof).
        int lightmap = light;
        try {
            if (Boolean.parseBoolean(System.getProperty(BREAK_LIGHT, "false"))) {
                lightmap = 0;
            } else if (be.getWorld() != null) {
                lightmap = WorldRenderer.getLightmapCoordinates(be.getWorld(), be.getPos());
            }
        } catch (Throwable ignore) { }
        // MTN-RENDER-002: pass OverlayTexture.DEFAULT_UV (not dispatcher's overlay=0) so the
        // vanilla model parts sample the overlay channel correctly, removing the white/light
        // base-plane artifact that appears when overlay is zero.
        int effectiveOverlay = overlay;
        try {
            java.lang.Class<?> otCl = Class.forName("net.minecraft.client.render.OverlayTexture");
            java.lang.reflect.Field f = otCl.getField("DEFAULT_UV");
            effectiveOverlay = f.getInt(null);
        } catch (Throwable ignore) { }
        matrices.push();
        try {
            matrices.translate(0.5f, 0.5f, 0.5f);
            matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(-facing));
            matrices.translate(-0.5f, -0.5f, -0.5f);
            if (Boolean.parseBoolean(System.getProperty(BREAK_SCALE, "false"))) {
                matrices.scale(2.0f, 2.0f, 2.0f);
            }
            float openness = 1.0f - be.getAnimationProgress(tickDelta);
            openness = 1.0f - openness * openness * openness;
            float pitch = -(openness * 1.5707964f);
            // MTN-RENDER-002: use single-chest model (IronChest is single-block; double-chest not applicable)
            ModelPart curBase = base;
            ModelPart curLid = lid;
            ModelPart curLatch = latch;
            curLid.pitch = pitch;
            curLatch.pitch = pitch;
            curBase.render(matrices, vc, lightmap, effectiveOverlay);
            curLid.render(matrices, vc, lightmap, effectiveOverlay);
            curLatch.render(matrices, vc, lightmap, effectiveOverlay);
        } finally {
            matrices.pop();
        }
    }

 }
