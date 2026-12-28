package example.phantom;

import net.minecraft.block.Block;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;

/**
 * MTN-VISUAL-001: bridged 1.7.10 items show their resolved (localized / humanized) display name in
 * the inventory, hotbar, creative tabs and /give — never a raw class/id fallback.
 * <p>MTN-LOGIC-005: a bridged item right-clicked on a bridged proxy block dispatches through the
 * real 1.7.10 {@code onItemUseFirst} first (item-first, before the block's container activation).
 */
public final class MtnNamedItem extends Item {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MtnNamedItem.class);
    private final String displayName;

    public MtnNamedItem(Settings settings, String displayName) {
        super(settings);
        this.displayName = displayName == null || displayName.isEmpty() ? "Unknown" : displayName;
    }

    @Override
    public Text getName(ItemStack stack) {
        return Text.literal(displayName);
    }

    @Override
    public ActionResult useOnBlock(ItemUsageContext context) {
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
                    LOG.info("phantom.item: item handled right-click on proxy block at " + pos);
                    return ActionResult.SUCCESS;
                }
            }
        }
        return super.useOnBlock(context);
    }
}
