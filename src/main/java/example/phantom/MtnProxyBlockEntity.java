package example.phantom;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.block.entity.LidOpenable;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.inventory.Inventories;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.RegistryWrapper;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

/**
 * MTN-TE-BRIDGE-001: 1.21.1 proxy BlockEntity standing in for a bridged 1.7.10 tile entity.
 * <p>Holds a plain item inventory (size taken from the 1.7.10 TE's {@code getSizeInventory()} when
 * it was obtainable at capture time, else the 27-slot default). The inventory is persisted in the
 * 1.21.1 chunk save: {@link #writeNbt} writes {@code Items} via {@link Inventories} and
 * {@link #readNbt} restores it on load, so the contents survive save/reload.
 * <p>Test hooks: {@code -Dphantom.breakTePersist=true} skips writing/reading {@code Items}
 * (RED proof for the persistence test).
 */
public class MtnProxyBlockEntity extends BlockEntity implements Inventory, LidOpenable {
    public static final int MIN_SIZE = 9;
    public static final int MAX_SIZE = 54;
    public static final int DEFAULT_SIZE = 27;
    public static final String NBT_INV_SIZE = "MtnInvSize";
    public static final String NBT_TE_SOURCE = "MtnTeSource";

    private DefaultedList<ItemStack> items;
    private int invSize;
    private String teSource;

    public MtnProxyBlockEntity(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        this(type, pos, state, 0, "");
    }

    public MtnProxyBlockEntity(BlockEntityType<?> type, BlockPos pos, BlockState state, int invSize, String teSource) {
        super(type, pos, state);
        if (invSize <= 0) {
            // recover from the block if possible (e.g. created through the no-arg-ish ctor)
            if (state != null && state.getBlock() instanceof MtnProxyBlock) {
                invSize = ((MtnProxyBlock) state.getBlock()).getInvSize();
                if (teSource == null || teSource.isEmpty()) {
                    teSource = ((MtnProxyBlock) state.getBlock()).getTeSource();
                }
            }
        }
        this.invSize = clampSize(invSize);
        this.teSource = teSource == null ? "" : teSource;
        this.items = DefaultedList.ofSize(this.invSize, ItemStack.EMPTY);
    }

    public static int clampSize(int size) {
        if (size <= 0) return DEFAULT_SIZE;
        if (size < MIN_SIZE) return MIN_SIZE;
        if (size > MAX_SIZE) return MAX_SIZE;
        return size;
    }

    public int getInvSize() {
        return invSize;
    }

    public String getTeSource() {
        return teSource;
    }

    /** MTN-VISUAL-001: LidOpenable — the vanilla ChestBlockEntityRenderer (registered for the proxy
     *  BlockEntityType on the client) renders each proxy-TE block as a real chest (not a plain cube). */
    @Override
    public float getAnimationProgress(float tickDelta) {
        return 0.0f; // closed chest
    }

    @Override
    public int size() {
        return items.size();
    }

    @Override
    public boolean isEmpty() {
        for (ItemStack s : items) {
            if (!s.isEmpty()) return false;
        }
        return true;
    }

    @Override
    public ItemStack getStack(int slot) {
        if (slot < 0 || slot >= items.size()) return ItemStack.EMPTY;
        return items.get(slot);
    }

    @Override
    public ItemStack removeStack(int slot, int amount) {
        if (slot < 0 || slot >= items.size() || amount <= 0) return ItemStack.EMPTY;
        ItemStack cur = items.get(slot);
        if (cur.isEmpty()) return ItemStack.EMPTY;
        if (cur.getCount() <= amount) {
            items.set(slot, ItemStack.EMPTY);
            markDirty();
            return cur;
        }
        ItemStack out = cur.split(amount);
        items.set(slot, cur);
        markDirty();
        return out;
    }

    @Override
    public ItemStack removeStack(int slot) {
        if (slot < 0 || slot >= items.size()) return ItemStack.EMPTY;
        ItemStack cur = items.get(slot);
        items.set(slot, ItemStack.EMPTY);
        if (!cur.isEmpty()) markDirty();
        return cur;
    }

    @Override
    public void setStack(int slot, ItemStack stack) {
        if (slot < 0 || slot >= items.size()) return;
        items.set(slot, stack == null ? ItemStack.EMPTY : stack);
        markDirty();
    }

    @Override
    public boolean canPlayerUse(PlayerEntity player) {
        return Inventory.canPlayerUse(this, player);
    }

    @Override
    public void clear() {
        for (int i = 0; i < items.size(); i++) items.set(i, ItemStack.EMPTY);
        markDirty();
    }

    @Override
    protected void writeNbt(NbtCompound nbt, RegistryWrapper.WrapperLookup registries) {
        super.writeNbt(nbt, registries);
        nbt.putInt(NBT_INV_SIZE, invSize);
        nbt.putString(NBT_TE_SOURCE, teSource);
        if (!Boolean.parseBoolean(System.getProperty("phantom.breakTePersist", "false"))) {
            Inventories.writeNbt(nbt, items, registries);
        }
    }

    @Override
    protected void readNbt(NbtCompound nbt, RegistryWrapper.WrapperLookup registries) {
        super.readNbt(nbt, registries);
        if (nbt.contains(NBT_INV_SIZE)) {
            int savedSize = clampSize(nbt.getInt(NBT_INV_SIZE));
            if (savedSize != invSize) {
                invSize = savedSize;
                items = DefaultedList.ofSize(invSize, ItemStack.EMPTY);
            }
        }
        if (nbt.contains(NBT_TE_SOURCE)) {
            teSource = nbt.getString(NBT_TE_SOURCE);
        }
        if (!Boolean.parseBoolean(System.getProperty("phantom.breakTePersist", "false"))) {
            Inventories.readNbt(nbt, items, registries);
        }
    }

    /** Hook for the container: true if the proxy block still exists at the BE position. */
    public boolean stillValid(PlayerEntity player) {
        World w = getWorld();
        if (w == null || player == null) return false;
        return w.getBlockEntity(getPos()) == this && player.squaredDistanceTo(getPos().getX() + 0.5, getPos().getY() + 0.5, getPos().getZ() + 0.5) <= 64.0;
    }
}
