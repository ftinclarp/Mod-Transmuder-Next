package example.phantom;

import net.minecraft.block.Block;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;

/** MTN-VISUAL-001: BlockItem for bridged blocks with a resolved display name. */
public final class MtnNamedBlockItem extends BlockItem {
    private final String displayName;

    public MtnNamedBlockItem(Block block, Settings settings, String displayName) {
        super(block, settings);
        this.displayName = displayName == null || displayName.isEmpty() ? block.getTranslationKey() : displayName;
    }

    @Override
    public Text getName(ItemStack stack) {
        return Text.literal(displayName);
    }
}
