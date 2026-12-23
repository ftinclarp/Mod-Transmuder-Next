package example.phantom;

import net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents;
import net.minecraft.item.ItemGroups;
import net.minecraft.item.ItemStack;

/**
 * MTN-TESTGAP-001: the ONE place in the bridge that touches fabric-api at runtime is creative-tab
 * population ({@code ItemGroupEvents}). It is isolated here so {@link PhantomBridge} can register
 * proxies even when fabric-api is absent (matrix cell A / launcher-parity degradation run): the
 * class is only loaded, and its method only called, after {@link
 * PhantomBridge#fabricApiCreativeTabsAvailable()} has confirmed the class is present.
 */
public final class CreativeTabsBridge {
    private CreativeTabsBridge() {
    }

    /** Add a bridged proxy item to the Building Blocks (blocks) or Ingredients (items) tab. */
    public static void addToGroup(ItemStack stack, boolean isBlock) {
        ItemGroupEvents.modifyEntriesEvent(isBlock ? ItemGroups.BUILDING_BLOCKS : ItemGroups.INGREDIENTS)
                .register(content -> content.add(stack));
    }
}
