package example.phantom;

import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.screen.slot.Slot;

/**
 * TURN-35: 1.21.1 screen handler for the bridged chest containers that need MORE than the vanilla
 * 6-row {@link net.minecraft.screen.GenericContainerScreenHandler} (gold 81-slot chest = 9 rows).
 * Vanilla only registers GENERIC_9X1..9X6, so a 9-row open with a 6-row type made the client build a
 * 6-row screen while the server handler had 117 slots -> slot-count mismatch -> "Index 90 out of
 * bounds for length 90" disconnect. This handler replicates the vanilla generic 9-wide layout for any
 * row count; the row count is baked into the registered per-row {@link ScreenHandlerType} so the
 * client factory reconstructs the same slot grid (and the client screen reads {@link #getRows()}).
 * <p>TURN-52 / GLOBAL FIX Phase 1: this is now a TESTMOD-ONLY class — the production proxy block no
 * longer opens ANY simulated screen (it FAIL-FASTs via {@link MtnUnsupported#failGui}). The dev
 * harness (MtnTeChecks / MtnGuiChecks) still exercises this handler + its per-row type registry
 * (moved here from {@link MtnProxyBlock}) to check the 1.21.1-side UI behaviour in isolation.
 */
public class MtnProxyScreenHandler extends ScreenHandler {
    public static final int NUM_COLUMNS = 9;

    // ---- per-row screen-handler type registry (moved from MtnProxyBlock, TESTMOD-ONLY now) --------
    public static net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler> GENERIC_9X7;
    public static net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler> GENERIC_9X8;
    public static net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler> GENERIC_9X9;
    private static final java.util.Map<Integer, ScreenHandlerType<MtnProxyScreenHandler>> BY_ROWS = new java.util.HashMap<>();
    public static final int MAX_ROWS = MtnProxyBlockEntity.MAX_SIZE / 9;

    public static void initScreenHandlerTypes() {
        if (!BY_ROWS.isEmpty()) return;
        for (int r = 7; r <= MAX_ROWS; r++) {
            BY_ROWS.put(r, registerType("generic_9x" + r, r));
        }
        GENERIC_9X7 = BY_ROWS.get(7);
        GENERIC_9X8 = BY_ROWS.get(8);
        GENERIC_9X9 = BY_ROWS.get(9);
    }

    public static java.util.List<ScreenHandlerType<MtnProxyScreenHandler>> proxyScreenHandlerTypes() {
        initScreenHandlerTypes();
        java.util.List<ScreenHandlerType<MtnProxyScreenHandler>> out = new java.util.ArrayList<>();
        for (int r = 7; r <= MAX_ROWS; r++) {
            ScreenHandlerType<MtnProxyScreenHandler> t = BY_ROWS.get(r);
            if (t != null) out.add(t);
        }
        return out;
    }

    private static ScreenHandlerType<MtnProxyScreenHandler> registerType(String id, int rows) {
        ScreenHandlerType<MtnProxyScreenHandler> t =
                net.minecraft.registry.Registry.register(net.minecraft.registry.Registries.SCREEN_HANDLER,
                        net.minecraft.util.Identifier.of("phantom", id),
                        new ScreenHandlerType<>((syncId, playerInventory) ->
                                new MtnProxyScreenHandler(syncId, playerInventory, rows),
                                net.minecraft.resource.featuretoggle.FeatureFlags.DEFAULT_ENABLED_FEATURES));
        BY_ROWS.put(rows, t);
        return t;
    }

    public static ScreenHandlerType<MtnProxyScreenHandler> typeForRows(int rows) {
        initScreenHandlerTypes();
        return BY_ROWS.get(rows);
    }

    /** Row count of an open proxy container handler (either the vanilla generic or the custom one). */
    public static int containerRowsOf(net.minecraft.screen.ScreenHandler h) {
        if (h instanceof MtnProxyScreenHandler mh) return mh.getRows();
        if (h instanceof net.minecraft.screen.GenericContainerScreenHandler gh) return gh.getRows();
        return -1;
    }

    private final Inventory inventory;
    private final int rows;

    // ---- client-side factory (called by the registered ScreenHandlerType factory) ----------------
    public MtnProxyScreenHandler(int syncId, PlayerInventory playerInventory, int rows) {
        this(typeForRows(rows), syncId, playerInventory, new SimpleInventory(rows * 9), rows);
    }

    // ---- server-side (called with the real proxy BE inventory) ----------------------------------
    public MtnProxyScreenHandler(ScreenHandlerType<MtnProxyScreenHandler> type, int syncId,
                                 PlayerInventory playerInventory, Inventory inventory, int rows) {
        super(type, syncId);
        this.inventory = inventory;
        this.rows = rows;
        checkSize(inventory, rows * NUM_COLUMNS);
        inventory.onOpen(playerInventory.player);

        // chest grid: rows x 9, top-left at (8, 18) like the vanilla generic container
        for (int r = 0; r < rows; ++r) {
            for (int c = 0; c < NUM_COLUMNS; ++c) {
                this.addSlot(new Slot(inventory, c + r * NUM_COLUMNS, 8 + c * 18, 18 + r * 18));
            }
        }
        int offsetY = (rows - 4) * 18;
        // main player inventory: 3 x 9
        for (int r = 0; r < 3; ++r) {
            for (int c = 0; c < 9; ++c) {
                this.addSlot(new Slot(playerInventory, c + (r + 1) * 9, 8 + c * 18, 103 + r * 18 + offsetY));
            }
        }
        // hotbar: 1 x 9
        for (int c = 0; c < 9; ++c) {
            this.addSlot(new Slot(playerInventory, c, 8 + c * 18, 161 + offsetY));
        }
    }

    public int getRows() { return rows; }
    public Inventory getInventory() { return inventory; }

    /** TURN-49 (#2): when the player closes this (custom, >6-row) container, always hand the close to the
     *  backing inventory ({@code MtnProxyBlockEntity.onClose} -> shadow closeInventory) exactly like the
     *  vanilla generic handler does — otherwise the 1.7.10 shadow chest would stay "open". */
    @Override
    public void onClosed(net.minecraft.entity.player.PlayerEntity player) {
        this.inventory.onClose(player);
        super.onClosed(player);
    }

    @Override
    public boolean canUse(PlayerEntity player) {
        return this.inventory.canPlayerUse(player);
    }

    @Override
    public ItemStack quickMove(PlayerEntity player, int slot) {
        // Standard moveStack: between chest grid (0..rows*9-1) and player/hotbar.
        ItemStack itemStack = ItemStack.EMPTY;
        Slot slot2 = this.slots.get(slot);
        if (slot2 != null && slot2.hasStack()) {
            ItemStack itemStack2 = slot2.getStack();
            itemStack = itemStack2.copy();
            int chestSlots = this.rows * NUM_COLUMNS;
            if (slot < chestSlots) {
                if (!this.insertItem(itemStack2, chestSlots, this.slots.size(), true)) {
                    return ItemStack.EMPTY;
                }
            } else if (!this.insertItem(itemStack2, 0, chestSlots, false)) {
                return ItemStack.EMPTY;
            }
            if (itemStack2.isEmpty()) {
                slot2.setStack(ItemStack.EMPTY);
            } else {
                slot2.markDirty();
            }
            if (itemStack2.getCount() == itemStack.getCount()) {
                return ItemStack.EMPTY;
            }
            slot2.onTakeItem(player, itemStack2);
        }
        return itemStack;
    }
}
