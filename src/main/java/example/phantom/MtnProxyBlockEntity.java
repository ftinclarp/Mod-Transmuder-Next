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
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.BlockEntityUpdateS2CPacket;
import net.minecraft.registry.RegistryWrapper;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.List;
import java.lang.reflect.Method;
import java.lang.reflect.Field;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
    private static final Logger LOG = LoggerFactory.getLogger("phantom-te");
    public static final int MIN_SIZE = 9;
    /** Largest 1.7.10 IronChest inventory is 81 (gold/copper); allow that + headroom. */
    public static final int MAX_SIZE = 243;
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
    /** Throttle for the per-tick shadow dispatch/sync (heavy reflection): run every N ticks. */
    private int dispatchCounter = 0;

    // MTN-LOGIC-007/TURN-35: server-visible record of the last explicit block render refresh so the
    // selftest can assert (without a relog) that the tier change ALSO refreshed the 1.21.1 render
    // path (updateListeners + client BE re-sync), not just the TE/NBT fields. Set on tier/size change.
    private static volatile String lastRenderRefreshTier = null;
    private static volatile int lastRenderRefreshInvSize = -1;
    private static volatile net.minecraft.util.math.BlockPos.Mutable lastRenderRefreshPos = null;
    private static volatile boolean lastRenderRefreshBlocked = false;   // breakVisualRefresh hook

    public static String lastRenderRefreshTier() { return lastRenderRefreshTier; }
    public static int lastRenderRefreshInvSize() { return lastRenderRefreshInvSize; }
    public static String lastRenderRefreshPosString() {
        return lastRenderRefreshPos == null ? "none" : lastRenderRefreshPos.toImmutable().toString();
    }
    public static boolean lastRenderRefreshBlocked() { return lastRenderRefreshBlocked; }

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


    public static int clampSize(int size) {
        if (size <= 0) return DEFAULT_SIZE;
        if (size < MIN_SIZE) return MIN_SIZE;
        if (size > MAX_SIZE) return MAX_SIZE;
        return size;
    }

    public int getInvSize() {
        return invSize;
    }

    /** TURN-49 (#1/#2): the 1.21.1 container GUI was closed — propagate to the 1.7.10 shadow TE so its
     *  open state ({@code numUsingPlayers}) is decremented. The 1.7.10 IronChest rejects upgrades while a
     *  chest is "open" (applyUpgradeItem -> null when numUsingPlayers>0), so an unclosed shadow open
     *  broke every upgrade after the first GUI open/close. Server-only (shadow writes). The open side is
     *  mirrored by {@link #onOpen} (1.21.1 owns BOTH transitions; the headless shadow contributes ~0 — see
     *  the -7 drift note there), so a full open/close cycle is 0->1->0. */
    @Override
    public void onClose(net.minecraft.entity.player.PlayerEntity player) {
        try {
            if (world == null || world.isClient()) return;
            MtnLogicBridge.dispatchShadowOpenClose(pos.getX(), pos.getY(), pos.getZ(), false);
        } catch (Throwable t) {
            LOG.warn("phantom.te: onClose shadow dispatch failed at " + pos + ": " + t.getMessage());
        }
    }

    /** TURN-51 (#2): the 1.21.1 container GUI was opened — mirror the open onto the shadow TE (+1) so the
     *  counter is BALANCED 0->1->0 with {@link #onClose}. Observed drift (numUsingPlayers = -7) proves the
     *  headless 1.7.10 side contributes ~0 increments, so the 1.21.1 side must own BOTH transitions. */
    @Override
    public void onOpen(net.minecraft.entity.player.PlayerEntity player) {
        try {
            if (world == null || world.isClient()) return;
            MtnLogicBridge.dispatchShadowOpenClose(pos.getX(), pos.getY(), pos.getZ(), true);
        } catch (Throwable t) {
            LOG.warn("phantom.te: onOpen shadow dispatch failed at " + pos + ": " + t.getMessage());
        }
    }

    /** MTN-LOGIC-005: apply a resolved 1.7.10 TE state (tier + inventory size) to this proxy BE
     *  without re-reading the shadow world (used by the real right-click dispatch). Resize clears
     *  contents, mirroring the chest resize semantics. Returns true if anything changed. */
    public boolean applyShadowState(String tier, int invSize) {
        boolean changed = false;
        if (invSize > 0 && invSize != this.invSize) {
            this.invSize = clampSize(invSize);
            this.items = DefaultedList.ofSize(this.invSize, ItemStack.EMPTY);
            changed = true;
        }
        String effectiveTier = this.chestTier;
        if (tier != null && !tier.isEmpty() && !tier.equals(this.chestTier)) {
            this.chestTier = tier;
            effectiveTier = tier;
            changed = true;
        }
        if (changed) markDirty();
        // MTN-LOGIC-007/TURN-35: tiers can also change with NO size change (and vice versa); the
        // client's chest texture + container rows follow BOTH. Do an explicit block render refresh so
        // the 1.21.1 presentation updates in the CURRENT session (no relog): updateListeners forces a
        // client re-render and the BE update packet re-syncs chestTier/invSize to the client BE.
        if (changed) {
            boolean breakVisual = Boolean.parseBoolean(System.getProperty("phantom.breakVisualRefresh", "false"));
            lastRenderRefreshBlocked = breakVisual;
            lastRenderRefreshTier = effectiveTier;
            lastRenderRefreshInvSize = this.invSize;
            lastRenderRefreshPos = this.pos.mutableCopy();
            if (!breakVisual && this.world != null) {
                BlockState st = getCachedState();
                this.world.updateListeners(this.pos, st, st, 3);   // 1 | 2 = block update + client rerender
                LOG.info("phantom.visual: proxy block render refresh (tier=" + effectiveTier
                        + ", invSize=" + this.invSize + ") at " + this.pos);
            } else if (breakVisual) {
                LOG.warn("phantom.visual: proxy block render refresh SKIPPED (-Dphantom.breakVisualRefresh=true) at " + this.pos);
            }
        }
        LOG.info("phantom.te: applyShadowState -> invSize=" + invSize + " tier=" + tier + " changed=" + changed);
        return changed;
    }

    /** Send the full BE state (incl. chestTier/invSize) to the client on markDirty — the reason a
     *  tier change can render gold in the CURRENT session without a relog. */
    @Override
    public Packet<net.minecraft.network.listener.ClientPlayPacketListener> toUpdatePacket() {
        return BlockEntityUpdateS2CPacket.create(this);
    }

    @Override
    public NbtCompound toInitialChunkDataNbt(RegistryWrapper.WrapperLookup registries) {
        // TURN-35: ONLY the render-relevant fields, NOT the 81-slot item inventory. Sending the full
        // inventory NBT with every BE update (markDirty from each tick/screen change) serialized
        // ~81 ItemStacks on the server main thread repeatedly -> multi-second "Can't keep up". The
        // items reach the client container via the screen-handler sync; the BE only needs the tier/
        // size for the BER texture + row count (and readNbt tolerates the missing Items list).
        NbtCompound nbt = new NbtCompound();
        nbt.putInt(NBT_INV_SIZE, invSize);
        nbt.putString(NBT_TE_SOURCE, teSource == null ? "" : teSource);
        nbt.putString(NBT_CHEST_TIER, chestTier == null ? "" : chestTier);
        return nbt;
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
     *  backed by this BE's inventory keeps the lid open; on a change, send synced block event 1.
     *  MTN-LOGIC-001: also dispatches 1.7.10 TE updateEntity() if shadow world is available. */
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
        // MTN-LOGIC-001/002 + TURN-35 latency: dispatch the 1.7.10 TE updateEntity() and re-sync the
        // shadow TE state to the proxy BE at most once per second per BE (every 20 ticks), not every
        // tick. The old per-tick reflection (getTileEntity + updateEntity + getBlockMetadata + tier
        // resolve) on every proxy BE was ~20+/sec each and contributed to server lag / the delayed
        // container open ("Can't keep up ... ticks behind") + the log spam.
        if ((be.dispatchCounter++ % 20) == 1) {
            try {
                MtnLogicBridge.dispatchTickUpdate(state.getBlock(), pos.getX(), pos.getY(), pos.getZ());
            } catch (Throwable t) {
                // Non-fatal; shadow world may not be available yet
            }
            try {
                if (be.checkAndSyncShadowState()) {
                    world.addSyncedBlockEvent(pos, state.getBlock(), 2, be.invSize);
                }
            } catch (Throwable t) {
                // Non-fatal; shadow world may not be available yet
            }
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
   /**
     * MTN-LOGIC-002: Update proxy state from 1.7.10 shadow TE state.
     * Called after dispatch to sync tier/invSize/meta from shadow world.
     * Generic: reads shadow TE fields via reflection, no hardcoded names.
     * 
     * @param shadowTE the 1.7.10 TE object (reflection-based access)
     * @param shadowBlockMetadata the current block metadata at the position
     */
    public void updateFromShadowTE(Object shadowTE, int shadowBlockMetadata) {
        if (shadowTE == null) return;
        try {
            Class<?> teCl = shadowTE.getClass();
            
            // Read invSize via IInventory.getSizeInventory()
            try {
                ClassLoader cl = MtnLogicBridge.getPhantomCL();
                if (cl != null) {
                    Class<?> invCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.IInventory");
                    if (invCl.isAssignableFrom(teCl)) {
                        Method getSize = invCl.getMethod("getSizeInventory");
                        int newInvSize = ((Number) getSize.invoke(shadowTE)).intValue();
                        // Only update if size changed
                        if (newInvSize != invSize) {
                            invSize = newInvSize;
                            DefaultedList<ItemStack> newItems = DefaultedList.ofSize(newInvSize, ItemStack.EMPTY);
                            // Preserve existing items
                            for (int i = 0; i < Math.min(items.size(), newInvSize); i++) {
                                newItems.set(i, items.get(i));
                            }
                            items = newItems;
                            markDirty();
                            LOG.info("phantom.te: updateFromShadowTE invSize changed: " + invSize);
                        }
                    }
                }
            } catch (Exception ignore) { }

            // Read tier via shared resolver (IronChestType.getModelTexture -> chestTier -> getTier -> metadata)
            try {
                String newTier = MtnLogicBridge.resolveShadowTier(shadowTE, shadowBlockMetadata, MtnLogicBridge.getPhantomCL());
                if (newTier != null && !newTier.isEmpty() && !newTier.equals(chestTier)) {
                    chestTier = newTier;
                    markDirty();
                    LOG.info("phantom.te: updateFromShadowTE tier changed: " + chestTier);
                }
            } catch (Exception ignore) { }
        } catch (Throwable t) {
            LOG.warn("phantom.te: updateFromShadowTE failed: " + t.getMessage());
        }
    }

    /**
     * MTN-LOGIC-002: Called periodically to sync shadow TE state to proxy.
     * Used in tick() to pick up changes over time.
     * Generic: reads shadow TE fields via reflection, no hardcoded names.
     * 
     * @return true if state changed
     */
    public boolean checkAndSyncShadowState() {
        // MTN-LOGIC-002: respect -Dphantom.breakTeStateSync=true so a RED proof genuinely
        // disables TE state sync (the proxy tier/invSize must NOT be updated in RED mode).
        if (Boolean.parseBoolean(System.getProperty("phantom.breakTeStateSync", "false"))) {
            return false;
        }
        try {
            ClassLoader cl = MtnLogicBridge.getPhantomCL();
            if (cl == null || MtnLogicBridge.getPhantomWorldServer() == null) return false;

            Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
            Object shadowWorld = MtnLogicBridge.getPhantomWorldServer();
            int sy = MtnLogicBridge.mapY1710(pos.getY());
            Object te = worldCl.getMethod("getTileEntity", int.class, int.class, int.class)
                    .invoke(shadowWorld, pos.getX(), sy, pos.getZ());
            if (te == null) return false;

            // Read invSize
            int newInvSize = -1;
            try {
                Class<?> invCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.IInventory");
                if (invCl.isAssignableFrom(te.getClass())) {
                    Method getSize = invCl.getMethod("getSizeInventory");
                    newInvSize = ((Number) getSize.invoke(te)).intValue();
                }
            } catch (Exception ignore) { }

            // Read tier via shared resolver (IronChestType.getModelTexture -> chestTier -> getTier -> metadata)
            String newTier = null;
            try {
                Method getMeta = worldCl.getMethod("getBlockMetadata", int.class, int.class, int.class);
                int meta = ((Number) getMeta.invoke(shadowWorld, pos.getX(), sy, pos.getZ())).intValue();
                newTier = MtnLogicBridge.resolveShadowTier(te, meta, cl);
            } catch (Exception ignore) { }

            boolean changed = false;
            if (newInvSize > 0 && newInvSize != invSize) {
                changed = true;
            }
            if (newTier != null && !newTier.isEmpty() && !newTier.equals(chestTier)) {
                changed = true;
            }
            if (changed) {
                // TURN-35: mutate through applyShadowState so the tier/size change ALSO triggers the
                // explicit render refresh + client BE re-sync (gold renders in-session, no relog).
                applyShadowState(newTier, newInvSize);
                LOG.info("phantom.te: checkAndSyncShadowState changed via applyShadowState: invSize=" + invSize + " tier=" + chestTier);
                return true;
            }
            return false;
        } catch (Throwable t) {
            LOG.warn("phantom.te: checkAndSyncShadowState failed: " + t.getMessage());
            return false;
        }
    }
}
