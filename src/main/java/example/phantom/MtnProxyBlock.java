package example.phantom;

import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.HorizontalFacingBlock;
import net.minecraft.block.ShapeContext;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityTicker;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.NamedScreenHandlerFactory;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.screen.SimpleNamedScreenHandlerFactory;
import net.minecraft.screen.ScreenHandlerFactory;
import net.minecraft.registry.Registry;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.DirectionProperty;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.HashMap;
import java.util.Map;

/**
 * MTN-TE-BRIDGE-001: 1.21.1 proxy block for a bridged 1.7.10 block that had a tile entity.
 * <p>Implements {@link BlockEntityProvider} so the chunk creates an {@link MtnProxyBlockEntity}
 * when the block is placed. Right-click opens a vanilla chest-like {@link GenericContainerScreenHandler}
 * backed by the proxy BE's inventory (rows chosen from the BE size: 9..54 slots -> 1..6 rows).
 * <p>Test hook: {@code -Dphantom.breakTeOpen=true} makes right-click a no-op (RED proof for the
 * container-open check).
 */
public class MtnProxyBlock extends Block implements BlockEntityProvider {
    // TURN-35: Registered extra screen-handler types for chest containers with more than the vanilla
    // 6 rows (gold 81-slot = 9 rows). Vanilla caps at GENERIC_9X6; opening a 9-row handler with a
    // 6-row type makes the client build a 6-row screen while the server has 117 slots -> slot-count
    // mismatch -> "Index 90 out of bounds" disconnect. Each per-row type lets the client reconstruct
    // the same slot grid (see MtnProxyScreenHandler/MtnProxyChestScreen). Lazy-registered at runtime
    // (initScreenHandlerTypes) because registry access at static-init time is unsafe.
    public static net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler> GENERIC_9X7;
    public static net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler> GENERIC_9X8;
    public static net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler> GENERIC_9X9;
    private static final java.util.Map<Integer, net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler>> BY_ROWS = new java.util.HashMap<>();
    /** TURN-49 (#C): fully generic row support — rows are derived from invSize/9 with NO cap at 9 (an 81 ->
     *  9-row or 108 -> 12-row chest must open at its real row count, never silently 9). The maximum mirrors
     *  {@link MtnProxyBlockEntity#MAX_SIZE} (243 slots -> 27 rows); below 7 rows the vanilla generic
     *  handlers are used. */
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

    /** All registered proxy container-handler types for rows 7..MAX_ROWS (client screen registration). */
    public static java.util.List<net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler>> proxyScreenHandlerTypes() {
        initScreenHandlerTypes();
        java.util.List<net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler>> out = new java.util.ArrayList<>();
        for (int r = 7; r <= MAX_ROWS; r++) {
            net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler> t = BY_ROWS.get(r);
            if (t != null) out.add(t);
        }
        return out;
    }

    private static net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler> registerType(String id, int rows) {
        net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler> t =
                net.minecraft.registry.Registry.register(net.minecraft.registry.Registries.SCREEN_HANDLER,
                net.minecraft.util.Identifier.of("phantom", id),
                new net.minecraft.screen.ScreenHandlerType<>((syncId, playerInventory) ->
                        new MtnProxyScreenHandler(syncId, playerInventory, rows),
                        net.minecraft.resource.featuretoggle.FeatureFlags.DEFAULT_ENABLED_FEATURES));
        BY_ROWS.put(rows, t);
        return t;
    }

    public static net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler> typeForRows(int rows) {
        initScreenHandlerTypes();
        return BY_ROWS.get(rows);
    }

    /** Row count of an open proxy container handler (either the vanilla generic or the custom one). */
    public static int containerRowsOf(net.minecraft.screen.ScreenHandler h) {
        if (h instanceof MtnProxyScreenHandler mh) return mh.getRows();
        if (h instanceof net.minecraft.screen.GenericContainerScreenHandler gh) return gh.getRows();
        return -1;
    }
    private static final Logger LOG = LoggerFactory.getLogger("phantom-te");

    /** MTN-RENDER-001: horizontal facing property, used by the BER and blockstate variants. */
    public static final DirectionProperty FACING = HorizontalFacingBlock.FACING;

    /** MTN-RENDER-002: RED-proof hook - forces captured bounds to full cube so hitbox checks fail. */
    public static final String BREAK_BOUNDS = "phantom.breakChestBounds";

    private final int invSize;
    private final String teSource;
    private final String chestTier;
    private final boolean hasInventory;   // false for bridged non-TE blocks (no BE, drops still bridged)
    /** MTN-RENDER-002: captured 1.7.10 block bounds {minX,maxX,minY,maxY,minZ,maxZ} (1/16-scale,
     *  0..1 range; full cube when capture unavailable). */
    private final float[] bounds;
    /** TURN-51 (#3): explicit 1.7.10 registry full name for the legacy block this proxy bridges
     *  ("ironchest:blockironchest"). Empty -> derived from the 1.21.1 registry id (single-meta blocks).
     *  Subtype proxy blocks carry the SAME legacy name but different {@link #legacyMeta}; without it the
     *  reverse mapping (1.21.1 block -> 1.7.10 block) would fail for distinct subtype registry ids. */
    private final String legacyRegName;
    /** TURN-51 (#3): the 1.7.10 metadata of this subtype proxy block (0 = default/meta-0 variant). Used
     *  when materializing/dispatching the shadow so a gold/diamond chest places as the right tier. */
    private final int legacyMeta;

    public MtnProxyBlock(AbstractBlock.Settings settings, int invSize, String teSource) {
        this(settings, invSize, teSource, "", new float[]{ 0.0f, 1.0f, 0.0f, 1.0f, 0.0f, 1.0f }, "", 0);
    }

    public MtnProxyBlock(AbstractBlock.Settings settings, int invSize, String teSource, String chestTier) {
        this(settings, invSize, teSource, chestTier, new float[]{ 0.0f, 1.0f, 0.0f, 1.0f, 0.0f, 1.0f }, "", 0);
    }

    public MtnProxyBlock(AbstractBlock.Settings settings, int invSize, String teSource, String chestTier, float[] bounds) {
        this(settings, invSize, teSource, chestTier, bounds, "", 0);
    }

    public MtnProxyBlock(AbstractBlock.Settings settings, int invSize, String teSource, String chestTier, float[] bounds,
                         String legacyRegName, int legacyMeta) {
        super(settings);
        this.hasInventory = invSize > 0;   // keep raw before clamping: 0 (non-TE) -> no BE
        this.invSize = MtnProxyBlockEntity.clampSize(invSize);
        this.teSource = teSource == null ? "" : teSource;
        this.chestTier = chestTier == null ? "" : chestTier;
        this.bounds = bounds == null ? new float[]{ 0.0f, 1.0f, 0.0f, 1.0f, 0.0f, 1.0f } : bounds.clone();
        this.legacyRegName = legacyRegName == null ? "" : legacyRegName;
        this.legacyMeta = legacyMeta;
        setDefaultState(this.stateManager.getDefaultState().with(FACING, net.minecraft.util.math.Direction.NORTH));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(FACING);
    }

    @Override
    public BlockState getPlacementState(ItemPlacementContext ctx) {
        // MTN-RENDER-001: the chest front faces the placing player.
        return getDefaultState().with(FACING, ctx.getHorizontalPlayerFacing().getOpposite());
    }

    public String getChestTier() {
        return chestTier;
    }

    public int getInvSize() {
        return invSize;
    }


    /** MTN-RENDER-002: captured 1.7.10 block bounds (copy), full cube when capture unavailable. */
    public float[] getBounds() {
        if (Boolean.parseBoolean(System.getProperty(BREAK_BOUNDS, "false"))) {
            return new float[]{ 0.0f, 1.0f, 0.0f, 1.0f, 0.0f, 1.0f };
        }
        return bounds.clone();
    }

    /** MTN-RENDER-002: outline + collision shape from captured 1.7.10 bounds (generic, full-cube
     *  fallback). No per-mod/per-block constants. Uses raw bounds field (NOT getBounds()) so
     *  that the BREAK_BOUNDS flag forces getBounds() to full cube while outline shape stays
     *  correct — the hitbox test then FAILS when breakChestBounds is set (RED proof). */
    @Override
    protected VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return shapeFromBounds(bounds);
    }

    @Override
    protected VoxelShape getCollisionShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return shapeFromBounds(bounds);
    }

    private static VoxelShape shapeFromBounds(float[] b) {
        return VoxelShapes.cuboid(b[0], b[2], b[4], b[1], b[3], b[5]);
    }

    /** TURN-51 (#3): explicit 1.7.10 registry full name this proxy bridges ("" = derive from id). */
    public String getLegacyRegName() {
        return legacyRegName;
    }

    /** TURN-51 (#3): the 1.7.10 metadata subtype this proxy block represents (0 = default). */
    public int getLegacyMeta() {
        return legacyMeta;
    }

    public String getTeSource() {
        return teSource;
    }

    @Override
    public BlockEntity createBlockEntity(BlockPos pos, BlockState state) {
        if (!hasInventory) return null;   // non-TE bridged blocks: no proxy BE, drops handled in onStateReplaced
        BlockEntityType<?> type = PhantomBridge.teProxyBlockEntityType();
        if (type == null) {
            LOG.error("phantom.te: createBlockEntity called before te_proxy BlockEntityType was registered at " + pos);
            return null;
        }
        return new MtnProxyBlockEntity(type, pos, state, invSize, teSource, chestTier);
    }

    /** MTN-RENDER-001: ticks the BE lid animation + server-side viewer detection. */
    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(World world, BlockState state, BlockEntityType<T> type) {
        return type == PhantomBridge.teProxyBlockEntityType()
                ? (w, p, st, be) -> MtnProxyBlockEntity.tick(w, p, st, (MtnProxyBlockEntity) be)
                : null;
    }

    /** MTN-RENDER-001: synced block event (type 1 = chest open/close) -> BE lid animator. */
    @Override
    protected boolean onSyncedBlockEvent(BlockState state, World world, BlockPos pos, int type, int data) {
        BlockEntity be = world.getBlockEntity(pos);
        if (be instanceof MtnProxyBlockEntity proxy) return proxy.onSyncedBlockEvent(type, data);
        return super.onSyncedBlockEvent(state, world, pos, type, data);
    }

    /** SUBTASK 3 (drops): when the proxy block is actually removed (not a moved/state swap),
     *  spawn the 1.7.10-faithful drops and clear the proxy TE. Generic; RED: -Dphantom.breakDrops. */
    @Override
    protected void onStateReplaced(BlockState state, World world, BlockPos pos, BlockState newState, boolean moved) {
        if (!moved && !world.isClient() && !state.isAir() && !state.isOf(newState.getBlock())) {
            try {
                MtnLogicBridge.handleProxyBreak(this, world, pos);
            } catch (Throwable t) {
                LOG.warn("phantom.drops: onStateReplaced handler failed (swallowed): " + t.getMessage());
            }
        }
        super.onStateReplaced(state, world, pos, newState, moved);
    }

    /** MTN-LOGIC-006 (natural placement): when a bridged TE proxy block is placed, immediately
     *  materialize the corresponding 1.7.10 shadow block + TileEntity at the same raw coords and sync
     *  the proxy BE (tier/invSize) from it — NO lazy creation at activation time. Idempotent; generic
     *  (1.7.10 counterpart resolved from the 1.21.1 registry id); RED: -Dphantom.breakPlacementHook.
     *  Server-only; non-TE bridged blocks (hasInventory=false) have no shadow TE to materialize. */
    @Override
    protected void onBlockAdded(BlockState state, World world, BlockPos pos, BlockState oldState, boolean notify) {
        LOG.info("phantom.logic: PLACEMENT-HOOK blockAdded " + pos + " client=" + world.isClient()
                + " hasInv=" + hasInventory);
        if (!world.isClient() && hasInventory) {
            try {
                MtnLogicBridge.materializeShadowAt(pos.getX(), pos.getY(), pos.getZ(), this, world);
            } catch (Throwable t) {
                LOG.warn("phantom.logic: placement hook failed (swallowed): " + t.getMessage());
            }
        }
        super.onBlockAdded(state, world, pos, oldState, notify);
    }

    /** No vanilla default block drop: the bridged drops are spawned by {@link MtnLogicBridge#handleProxyBreak}
     *  (avoids duplicates between the 1.7.10 list and 1.21.1 self-drop). */
    @Override
    public List<ItemStack> getDroppedStacks(net.minecraft.block.BlockState state,
                                            net.minecraft.loot.context.LootContextParameterSet.Builder builder) {
        return List.of();
    }

    @Override
    protected ActionResult onUse(BlockState state, World world, BlockPos pos, PlayerEntity player, BlockHitResult hit) {
        // TURN-46 (#5): the open/click entry timestamp — openLatency is measured from HERE (the actual
        // click), not from the last dispatch/placement bookkeeping.
        MtnLogicBridge.markClickEntry();
        if (Boolean.parseBoolean(System.getProperty("phantom.breakTeOpen", "false"))) {
            LOG.info("phantom.te.open: BREAK-PROOF (-Dphantom.breakTeOpen=true) — right-click ignored at " + pos);
            return ActionResult.SUCCESS;
        }
        if (world.isClient()) {
            return ActionResult.SUCCESS;
        }
        BlockEntity be = world.getBlockEntity(pos);
        if (!(be instanceof MtnProxyBlockEntity)) {
            LOG.warn("phantom.te.open: no MtnProxyBlockEntity at " + pos + " (found " + be + ")");
            return ActionResult.PASS;
        }
        // 1.7.10 semantics: the held item's onItemUseFirst runs BEFORE the block's onBlockActivated;
        // if the item handled the interaction (e.g. a chest upgrade), the container must NOT open.
        boolean dispatchRes = false;
        try {
            if (MtnLogicBridge.isRealClickEnabled()) {
                MtnLogicBridge.ensureShadowWorld(example.phantom.PhantomBridge.phantomCL);
                float hitX = (float) hit.getPos().x - pos.getX();
                float hitY = (float) hit.getPos().y - pos.getY();
                float hitZ = (float) hit.getPos().z - pos.getZ();
                int side = hit.getSide().ordinal();
                // Main hand item drives the dispatch (upgrade items like irongoldupgrade); empty hand -> block activation only.
                ItemStack mainHand = ((PlayerEntity) player).getMainHandStack();
                dispatchRes = MtnLogicBridge.dispatchRealClick(this, player, pos.getX(), pos.getY(), pos.getZ(),
                        side, hitX, hitY, hitZ, mainHand.isEmpty() ? null : mainHand);
            }
        } catch (Throwable t) {
            LOG.warn("phantom.te.open: logic bridge dispatch failed (non-fatal): " + t.getMessage());
        }
        // Turn-38 (#3): when dispatch DEFERRED because the shadow Overworld was not ready, do NOT open the
        // wrong container (iron/54) and do NOT mutate anything — swallow the click and let the player retry
        // once the background warm-up has registered the Overworld. Never fall through to a wrong UI.
        if (MtnLogicBridge.wasDispatchDeferred()) {
            LOG.info("phantom.te.open: shadow not ready yet — interaction deferred (container NOT opened) at " + pos);
            return ActionResult.SUCCESS;
        }
        // "item handled" ONLY when the 1.7.10 onItemUseFirst path itself returned true; the
        // Block.onBlockActivated fallback carrying the click is NOT item-handled (the container must
        // then open). -Dphantom.breakPlacementHook therefore also fails the natural-upgrade path.
        boolean itemHandled = dispatchRes && MtnLogicBridge.lastItemOnUseFirstHandled();
        if (itemHandled) {
            LOG.info("phantom.te.open: item handled the activation (1.7.10 onItemUseFirst) — container NOT opened at " + pos);
            return ActionResult.SUCCESS;
        }
        openContainer(player, (MtnProxyBlockEntity) be);
        return ActionResult.SUCCESS;
    }

    /** MTN-VISUAL-001: resolved container title from the teSource ("teId|teClass") — localised name
     *  captured from the 1.7.10 TE (e.g. "Iron Chest"), humanized fallback, never a raw source string. */
    public static String resolvedTitle(String teSource) {
        if (teSource == null || teSource.isEmpty()) return "Container";
        String teId = teSource;
        int pipe = teSource.indexOf('|');
        if (pipe > 0) teId = teSource.substring(0, pipe);
        String t = MtnVisual.CONTAINER_TITLES.get(teId);
        if (t != null && !t.isEmpty()) return t;
        return MtnVisual.humanize(teId);
    }

    /** TURN-35: title reflecting the CURRENT synced tier (e.g. "Gold Chest"); teSource stays the static
     *  1.7.10 TE class/type identity (it is NOT a tier, so it must not drive a tier-dependent title). */
    public static String resolvedTitle(String teSource, String chestTier) {
        if (chestTier != null && !chestTier.isEmpty()) {
            String tier = MtnVisual.humanize(chestTier);
            if (!tier.equals("Container")) return tier + " Chest";
        }
        return resolvedTitle(teSource);
    }

    /** Server-side open: builds a vanilla generic container screen handler backed by the proxy BE. */
    public static boolean openContainer(PlayerEntity player, MtnProxyBlockEntity be) {
        if (player == null || be == null) return false;
        int size = be.size();
        // TURN-35 + TURN-49 (#C): rows are ALWAYS derived from the ACTUAL synced inventory size (iron 54 ->
        // 6 rows, gold 81 -> 9 rows, diamond 108 -> 12 rows), with NO silent cap at 9. Vanilla only registers
        // GENERIC_9X1..9X6, so rows 7..MAX_ROWS open via the registered proxy handlers (MtnProxyScreenHandler
        // + MtnProxyChestScreen, both fully generic); a shortened type would make the client build the wrong
        // row count while the server had more slots -> "Index ... out of bounds" disconnect.
        // -Dphantom.breakContainerRows=true restores the old 6-row cap (RED proof).
        int rows = size / 9;
        if (Boolean.parseBoolean(System.getProperty("phantom.breakContainerRows", "false"))) {
            rows = Math.max(1, Math.min(6, rows));
        } else if (rows < 1) {
            rows = 1;
        } else if (rows > MAX_ROWS) {
            // NEVER silent: a size that maps above the registered maximum must log, not quietly truncate.
            LOG.error("phantom.te.open: size=" + size + " -> rows=" + rows + " exceeds MAX_ROWS="
                    + MAX_ROWS + " (no scan above the registered {1.." + MAX_ROWS + "} row handlers)");
            rows = MAX_ROWS;
        }
        // teSource = the 1.7.10 TE class/type identity captured at placement (NOT the current tier; it is
        // intentionally static). Show the CURRENT tier in the title, e.g. "Gold Chest", so the UI matches
        // the actual synced tier even mid-session.
        String name = resolvedTitle(be.getTeSource(), be.getChestTier());
        final int fRows = rows;
        if (rows >= 7) {
            net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler> mtype = typeForRows(fRows);
            if (mtype == null) {
                LOG.error("phantom.te.open: no registered screen-handler type for rows=" + fRows);
                return false;
            }
            try {
                ScreenHandlerFactory factory = (syncId, inv, p) ->
                        new MtnProxyScreenHandler(mtype, syncId, inv, (Inventory) be, fRows);
                if (size < rows * 9) return false;
                player.openHandledScreen(new SimpleNamedScreenHandlerFactory(factory, Text.literal(name)));
                long lastClick = MtnLogicBridge.lastClickWallMs();
                long latency = lastClick > 0 ? System.currentTimeMillis() - lastClick : -1L;
                LOG.info("phantom.te.open: opened " + mtype + " rows=" + rows + " size=" + size
                        + " tier=" + be.getChestTier() + " teSource=" + be.getTeSource()
                        + " openLatency=" + latency + "ms at " + be.getPos());
                return true;
            } catch (Throwable t) {
                LOG.error("phantom.te.open: openContainer (rows>=7) failed for " + be.getPos() + ": " + t, t);
                return false;
            }
        }
        ScreenHandlerType<GenericContainerScreenHandler> type = rows == 1 ? ScreenHandlerType.GENERIC_9X1
                : rows == 2 ? ScreenHandlerType.GENERIC_9X2
                : rows == 3 ? ScreenHandlerType.GENERIC_9X3
                : rows == 4 ? ScreenHandlerType.GENERIC_9X4
                : rows == 5 ? ScreenHandlerType.GENERIC_9X5
                : ScreenHandlerType.GENERIC_9X6;
        try {
            ScreenHandlerFactory factory = (syncId, inv, p) ->
                    new GenericContainerScreenHandler(type, syncId, inv, (Inventory) be, fRows);
            // verify the row count matches the inventory before opening (checkSize in the handler)
            if (size < rows * 9) {
                LOG.error("phantom.te.open: inventory size " + size + " < rows*9 " + (rows * 9));
                return false;
            }
            player.openHandledScreen(new SimpleNamedScreenHandlerFactory(factory, Text.literal(name)));
            long lastClick = MtnLogicBridge.lastClickWallMs();
            long latency = lastClick > 0 ? System.currentTimeMillis() - lastClick : -1L;
            LOG.info("phantom.te.open: opened " + type + " rows=" + rows + " size=" + size
                    + " tier=" + be.getChestTier() + " teSource=" + be.getTeSource()
                    + " openLatency=" + latency + "ms at " + be.getPos());
            return true;
        } catch (Throwable t) {
            LOG.error("phantom.te.open: openContainer failed for " + be.getPos() + ": " + t, t);
            return false;
        }
    }
}
