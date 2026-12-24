package example.phantom;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.BlockState;
import net.minecraft.client.model.ModelPart;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.render.block.entity.BlockEntityRendererFactory;
import net.minecraft.client.render.block.entity.ChestBlockEntityRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.RotationAxis;

/**
 * MTN-RENDER-001: real chest BlockEntityRenderer for {:link MtnProxyBlockEntity} (bridged 1.7.10
 * chest-like tile entities). Uses the vanilla single-chest model ({@link ChestBlockEntityRenderer}
 * geometry) with the 1.7.10 tier texture copied to {:code assets/<mod>/textures/entity/chest/<tier>.png}
 * (e.g. ironchest: {@code ironchest.png -> iron.png}), horizontal FACING rotation and an animated lid
 * ({@link MtnProxyBlockEntity#getAnimationProgress(float)}).
 * <p>Test hooks: {:code -Dphantom.breakChestScale=true} renders the model at 2x (RED proof for the
 * geometry scale check); {:code -Dphantom.breakChestFacing=true} ignores FACING (RED proof for the
 * facing check); {:code -Dphantom.breakChestLid=true} freezes the lid (handled in the BE).
 */
@Environment(EnvType.CLIENT)
public class MtnChestRenderer implements BlockEntityRenderer<MtnProxyBlockEntity> {
    public static final String TEXTURE_DIR = "textures/entity/chest/";
    public static final String BREAK_SCALE = "phantom.breakChestScale";
    public static final String BREAK_FACING = "phantom.breakChestFacing";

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

    /** Tier texture id: {:code <modid>:textures/entity/chest/<tier>.png} (namespace from the block id). */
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
            lid.pitch = pitch;
            latch.pitch = pitch;
            base.render(matrices, vc, light, overlay);
            lid.render(matrices, vc, light, overlay);
            latch.render(matrices, vc, light, overlay);
        } finally {
            matrices.pop();
        }
    }
}
