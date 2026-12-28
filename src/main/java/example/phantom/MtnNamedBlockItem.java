package example.phantom;

import net.minecraft.block.Block;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;

/** MTN-VISUAL-001: BlockItem for bridged blocks with a resolved display name. */
public final class MtnNamedBlockItem extends BlockItem {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MtnNamedBlockItem.class);
    private final String displayName;

    public MtnNamedBlockItem(Block block, Settings settings, String displayName) {
        super(block, settings);
        this.displayName = displayName == null || displayName.isEmpty() ? block.getTranslationKey() : displayName;
    }

    @Override
    public Text getName(ItemStack stack) {
        return Text.literal(displayName);
    }

    @Override
    public ActionResult useOnBlock(ItemUsageContext context) {
        // Item-first dispatch when used on a bridged proxy block (e.g. a tiered chest on the proxy).
        PlayerEntity player = context.getPlayer();
        if (player != null && context.getHand() == Hand.MAIN_HAND && !context.getStack().isEmpty()) {
            BlockPos pos = context.getBlockPos();
            Block block = context.getWorld().getBlockState(pos).getBlock();
            if (block instanceof MtnProxyBlock) {
                if (context.getWorld().isClient()) {
                    return net.minecraft.util.ActionResult.SUCCESS;
                }
                boolean handled = MtnLogicBridge.dispatchRealClick(block, player, pos.getX(), pos.getY(), pos.getZ(),
                        context.getSide().ordinal(), 0.5f, 0.5f, 0.5f, context.getStack());
                if (handled) {
                    LOG.info("phantom.item: block-item handled right-click on proxy block at " + pos);
                    return ActionResult.SUCCESS;
                }
            }
        }
        return super.useOnBlock(context);
    }
}
