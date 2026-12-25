package example.phantom;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.block.entity.ChestLidAnimator;
import net.minecraft.block.entity.LidOpenable;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.inventory.Inventories;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.RegistryWrapper;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.List;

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
    public static final String NBT_CHEST_TIER = "MtnChestTier";

    private DefaultedList<ItemStack> items;
    private int invSize;
    private String teSource;
    /** MTN-RENDER-001: chest texture tier (e.g. "iron"); empty for non-chest TEs. */
    private String chestTier;
    /** MTN-RENDER-001: vanilla chest lid open/close animator (stepped in {@link #tick}). */
    private final ChestLidAnimator lidAnimator = new ChestLidAnimator();
    private boolean lastViewerOpen = false;

    public MtnProxyBlockEntity(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        this(type, pos, state, 0, "");
    }

    public MtnProxyBlockEntity(BlockEntityType<?> type, BlockPos pos, BlockState state, int invSize, String teSource) {
        this(type, pos, state, invSize, teSource, "");
    }

    public MtnProxyBlockEntity(BlockEntityType<?> type, BlockPos pos, BlockState state, int invSize, String teSource, String chestTier) {
        super(type, pos, state);
        if (state != null && state.getBlock() instanceof MtnProxyBlock) {
            MtnProxyBlock b = (MtnProxyBlock) state.getBlock();
            if (invSize <= 0) {
                invSize = b.getInvSize();
                if (teSource == null || teSource.isEmpty()) teSource = b.getTeSource();
            }
            if (chestTier == null || chestTier.isEmpty()) chestTier = b.getChestTier();
        }
        this.invSize = clampSize(invSize);
        this.teSource = teSource == null ? "" : teSource;
        this.chestTier = chestTier == null ? "" : chestTier;
        this.items = DefaultedList.ofSize(this.invSize, ItemStack.EMPTY);
    }

    public String getChestTier() {
        return chestTier;
    }

    /** MTN-RENDER-002: true if the captured 1.7.10 block had bounds spanning >1.0 on any axis
     *  (indicating a vanilla double chest). Returns false when bounds are unavailable
     *  (safe single-chest fallback). */
    public boolean isDoubleChest() {
        BlockState st = getCachedState();
        if (st == null || !(st.getBlock() instanceof MtnProxyBlock)) return false;
        MtnProxyBlock pb = (MtnProxyBlock) st.getBlock();
        return pb.isDoubleChest();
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

    /** MTN-RENDER-001: LidOpenable — MtnChestRenderer renders each chest-tier proxy TE with the
     *  vanilla chest model + tier texture; this is the lid-open progress (0 closed .. 1 open).
     *  -Dphantom.breakChestLid=true forces 0.0f (RED proof for the lid animation checks). */
    @Override
    public float getAnimationProgress(float tickDelta) {
        if (Boolean.parseBoolean(System.getProperty("phantom.breakChestLid", "false"))) return 0.0f;
        return lidAnimator.getProgress(tickDelta);
    }

    /** MTN-RENDER-001: synced block event type 1 = chest open (data>0) / close. */
    @Override
    public boolean onSyncedBlockEvent(int type, int data) {
        if (type == 1) {
            if (Boolean.parseBoolean(System.getProperty("phantom.breakChestLid", "false"))) return true;
            lidAnimator.setOpen(data > 0);
            return true;
        }
        return super.onSyncedBlockEvent(type, data);
    }

    /** MTN-RENDER-001: steps the lid animator by one tick (public for the selftest). */
    public void stepLid() {
        lidAnimator.step();
    }

    /** MTN-RENDER-001: server-side viewer detection — any player whose open screen handler is
     *  backed by this BE's inventory keeps the lid open; on a change, send synced block event 1. */
    public static void tick(World world, BlockPos pos, BlockState state, MtnProxyBlockEntity be) {
        be.lidAnimator.step();
        if (world == null || world.isClient()) return;
        boolean open = false;
        if (world instanceof ServerWorld sw) {
            List<net.minecraft.server.network.ServerPlayerEntity> players = sw.getPlayers();
            for (int i = 0; i < players.size(); i++) {
                net.minecraft.server.network.ServerPlayerEntity p = players.get(i);
                if (p.currentScreenHandler instanceof net.minecraft.screen.GenericContainerScreenHandler h
                        && h.getInventory() == be) {
                    open = true;
                    break;
                }
            }
        }
        if (open != be.lastViewerOpen) {
            be.lastViewerOpen = open;
            world.addSyncedBlockEvent(pos, state.getBlock(), 1, open ? 1 : 0);
        }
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
        nbt.putString(NBT_CHEST_TIER, chestTier);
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
        if (nbt.contains(NBT_CHEST_TIER)) {
            String savedTier = nbt.getString(NBT_CHEST_TIER);
            if (savedTier != null && !savedTier.isEmpty()) chestTier = savedTier;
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
