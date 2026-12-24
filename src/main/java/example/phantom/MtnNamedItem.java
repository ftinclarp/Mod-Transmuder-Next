package example.phantom;

import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;

/**
 * MTN-VISUAL-001: bridged 1.7.10 items show their resolved (localized / humanized) display name in
 * the inventory, hotbar, creative tabs and /give — never a raw class/id fallback.
 */
public final class MtnNamedItem extends Item {
    private final String displayName;

    public MtnNamedItem(Settings settings, String displayName) {
        super(settings);
        this.displayName = displayName == null || displayName.isEmpty() ? "Unknown" : displayName;
    }

    @Override
    public Text getName(ItemStack stack) {
        return Text.literal(displayName);
    }
}
