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
 *   {@code -Dphantom.breakChestDouble=true} forces single model regardless of bounds
 */
@Environment(EnvType.CLIENT)
public class MtnChestRenderer implements BlockEntityRenderer<MtnProxyBlockEntity> {
    public static final String TEXTURE_DIR = "textures/entity/chest/";
    public static final String BREAK_SCALE = "phantom.breakChestScale";
    public static final String BREAK_FACING = "phantom.breakChestFacing";
    /** MTN-RENDER-002: RED-proof hook - forces lightmap to 0 so lighting checks fail. */
    public static final String BREAK_LIGHT = "phantom.breakChestLight";
    /** MTN-RENDER-002: RED-proof hook - forces single-chest model regardless of captured bounds. */
    public static final String BREAK_DOUBLE = "phantom.breakChestDouble";

    private final ModelPart base;
    private final ModelPart lid;
    private final ModelPart latch;
    /** MTN-RENDER-002: cached double-chest model parts. Reflection used only as fallback;
     *  logged once via a volatile guard so it never repeats. */
    private volatile boolean doubleChestModelLogOnce = true;
    private ModelPart doubleBase;
    private ModelPart doubleLid;
    private ModelPart doubleLatch;

    public MtnChestRenderer(BlockEntityRendererFactory.Context ctx) {
        this();
    }

    public MtnChestRenderer() {
        ModelPart root = ChestBlockEntityRenderer.getSingleTexturedModelData().createModel();
        this.base = root.getChild("bottom");
        this.lid = root.getChild("lid");
        this.latch = root.getChild("lock");
        // MTN-RENDER-002: try to cache double-chest model parts via reflection (fallback only).
        // Falls back to single if the method is absent (some MC versions). Logs once.
        if (doubleChestModelLogOnce) {
            try {
                java.lang.reflect.Method big = ChestBlockEntityRenderer.class
                        .getMethod("getBigTexturedModelData");
                java.lang.Object bigData = big.invoke(null);
                java.lang.reflect.Method create = bigData.getClass().getMethod("createModel");
                ModelPart bigRoot = (ModelPart) create.invoke(bigData);
                this.doubleBase = bigRoot.getChild("bottom");
                this.doubleLid = bigRoot.getChild("lid");
                this.doubleLatch = bigRoot.getChild("lock");
                LOG.info("phantom.render: cached double-chest model parts via reflection");
            } catch (Throwable ignore) {
                this.doubleBase = this.base;
                this.doubleLid = this.lid;
                this.doubleLatch = this.latch;
                LOG.warn("phantom.render: could not cache double-chest model parts (fallback to single)");
            }
            doubleChestModelLogOnce = false;
        }
    }

    /** Tier texture id: {@code <modid>:textures/entity/chest/<tier>.png} (namespace from the block id). */
    public static Identifier textureId(BlockState state, String tier) {
        String ns = "ironchest";
        try {
            if (state != null) ns = Registries.BLOCK.getId(state.getBlock()).getNamespace();
        } catch (Throwable ignore) { }
        return Identifier.of(ns, TEXTURE_DIR + (tier == null ? "" : tier) + ".png");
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
        // MTN-RENDER-002: use real world lightmap coordinates for the block position so every
        // proxy TE is lit in-world (not flat dark). Fall back to the dispatcher-supplied light
        // when the BE has no world.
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
            // MTN-RENDER-002: select single or double chest model based on captured 1.7.10 bounds
            // (not invSize or chestTier). Double-chest detection: any captured dimension > 1.0.
            // -Dphantom.breakChestDouble=true forces single model for RED proof.
            boolean isDouble = !Boolean.parseBoolean(System.getProperty(BREAK_DOUBLE, "false"))
                    && be.isDoubleChest();
            ModelPart curBase = isDouble ? doubleBase : base;
            ModelPart curLid = isDouble ? doubleLid : lid;
            ModelPart curLatch = isDouble ? doubleLatch : latch;
            curLid.pitch = pitch;
            curLatch.pitch = pitch;
            curBase.render(matrices, vc, lightmap, effectiveOverlay);
            curLid.render(matrices, vc, lightmap, effectiveOverlay);
            curLatch.render(matrices, vc, lightmap, effectiveOverlay);
        } finally {
            matrices.pop();
        }
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("phantom-render");
}
