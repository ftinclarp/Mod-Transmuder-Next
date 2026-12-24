package example.phantom;

import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MTN-TE-BRIDGE-001 (D): import a captured real 1.7.10 TileEntity snapshot (its {@code Items} list)
 * into a host {@link MtnProxyBlockEntity} inventory.
 *
 * <p>Snapshot {@code Items} element shape (after {@link PhantomBridge#captureRealIronChestSnapshot}
 * normalisation): {@code Slot} (byte), {@code id} (registry-name string, e.g. {@code
 * minecraft:iron_ingot}), {@code Count} (byte), {@code Damage} (short), optional {@code tag}
 * (compound). The tag + damage metadata are carried into the 1.21.1 stack as
 * {@code minecraft:custom_data} ({@code MtnDmg}/{@code MtnSource} keys), mirroring
 * {@link MtnNbtBridge#stackTo1211}.
 *
 * <p>Test hook: {@code -Dphantom.breakTeImport=true} makes {@link #importInto} a no-op (RED proof).
 */
public final class MtnTeImport {
    private static final Logger LOG = LoggerFactory.getLogger("phantom-te-import");

    private MtnTeImport() { }

    /** Import every {@code Items} slot of a captured snapshot into the BE; returns slots imported. */
    public static int importInto(MtnProxyBlockEntity be, NbtCompound snapshot) {
        if (snapshot == null || be == null) return 0;
        if (Boolean.parseBoolean(System.getProperty("phantom.breakTeImport", "false"))) {
            LOG.info("phantom.te.import: BREAK-PROOF (-Dphantom.breakTeImport=true) — no slots imported into " + be.getPos());
            return 0;
        }
        NbtList items = snapshot.getList("Items", NbtElement.COMPOUND_TYPE);
        int imported = 0;
        for (int i = 0; i < items.size(); i++) {
            NbtCompound slot = items.getCompound(i);
            ItemStack stack = buildStack(slot);
            if (stack == null) {
                LOG.info("phantom.te.import: skipped unfixable slot item=" + slot);
                continue;
            }
            int slotIdx = slot.getByte("Slot") & 0xFF;
            be.setStack(slotIdx, stack);
            imported++;
            LOG.info("phantom.te.import: slot=" + slotIdx + " <- " + MtnTeChecks.describe(stack));
        }
        return imported;
    }

    /** Build a host 1.21.1 ItemStack from a snapshot {@code Items} element (id string, Count byte,
     *  Damage short, tag compound -> custom_data + MtnDmg/MtnSource). */
    public static ItemStack buildStack(NbtCompound slot) {
        Identifier itemId = Identifier.tryParse(slot.getString("id"));
        if (itemId == null) return null;
        Item item = Registries.ITEM.get(itemId);
        if (item == null) return null;
        int count = slot.getByte("Count") & 0xFF;
        if (count <= 0) count = 1;
        short damage = slot.getShort("Damage");
        ItemStack stack = new ItemStack(item, count);
        NbtCompound custom = new NbtCompound();
        if (slot.contains("tag", NbtElement.COMPOUND_TYPE)) {
            NbtCompound tag = slot.getCompound("tag");
            for (String k : tag.getKeys()) {
                NbtElement e = tag.get(k);
                if (e != null) custom.put(k, e);
            }
        }
        if (damage != 0) custom.putInt(MtnNbtBridge.KEY_DAMAGE, damage);
        custom.putString(MtnNbtBridge.KEY_SOURCE, slot.getString("id"));
        if (!custom.getKeys().isEmpty()) {
            stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(custom));
        }
        return stack;
    }
}
