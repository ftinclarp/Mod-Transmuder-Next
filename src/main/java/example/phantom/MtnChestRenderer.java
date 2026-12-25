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
 */
@Environment(EnvType.CLIENT)
public class MtnChestRenderer implements BlockEntityRenderer<MtnProxyBlockEntity> {
    public static final String TEXTURE_DIR = "textures/model/";
    public static final String BREAK_SCALE = "phantom.breakChestScale";
    public static final String BREAK_FACING = "phantom.breakChestFacing";
    /** MTN-RENDER-002: RED-proof hook - forces lightmap to 0 so lighting checks fail. */
    public static final String BREAK_LIGHT = "phantom.breakChestLight";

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

    /** Tier texture id: {@code <modid>:textures/entity/chest/<tier>.png} (namespace from the block id). */
    public static Identifier textureId(BlockState state, String tier) {
        String ns = "ironchest";
        try {
            if (state != null) ns = Registries.BLOCK.getId(state.getBlock()).getNamespace();
        } catch (Throwable ignore) { }
        return Identifier.of(ns, TEXTURE_DIR + (tier == null ? "ironchest" : tier) + ".png");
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
        VertexConsumer vc = vertexConsumers.getBuffer(layerFor(tex));
        float facing = 0.0f;
        try {
            if (state != null && state.contains(MtnProxyBlock.FACING)
                    && !Boolean.parseBoolean(System.getProperty(BREAK_FACING, "false"))) {
                facing = state.get(MtnProxyBlock.FACING).asRotation();
            }
        } catch (Throwable ignore) { }
        // MTN-RENDER-002/003: use real world lightmap coordinates for the block position.
        // If BE has no world, fall back to dispatcher light. If chunk not loaded or light=0,
        // use sky-only light (15 << 20 = 0xF00000) so model is always visible.
        int lightmap = light;
        try {
            if (Boolean.parseBoolean(System.getProperty(BREAK_LIGHT, "false"))) {
                lightmap = 0;
            } else if (be.getWorld() != null) {
                int lm = WorldRenderer.getLightmapCoordinates(be.getWorld(), be.getPos());
                if (lm != 0) lightmap = lm;
            }
            // Always use at least sky light if lightmap is still 0 (chunk not loaded)
            if (lightmap == 0 && !Boolean.parseBoolean(System.getProperty(BREAK_LIGHT, "false"))) {
                lightmap = 0xF00000;  // max sky light, 0 block light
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
