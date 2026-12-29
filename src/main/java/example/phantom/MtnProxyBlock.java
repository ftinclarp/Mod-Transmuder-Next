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
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.screen.SimpleNamedScreenHandlerFactory;
import net.minecraft.screen.ScreenHandlerFactory;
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

/**
 * MTN-TE-BRIDGE-001: 1.21.1 proxy block for a bridged 1.7.10 block that had a tile entity.
 * <p>Implements {@link BlockEntityProvider} so the chunk creates an {@link MtnProxyBlockEntity}
 * when the block is placed. Right-click opens a vanilla chest-like {@link GenericContainerScreenHandler}
 * backed by the proxy BE's inventory (rows chosen from the BE size: 9..54 slots -> 1..6 rows).
 * <p>Test hook: {@code -Dphantom.breakTeOpen=true} makes right-click a no-op (RED proof for the
 * container-open check).
 */
public class MtnProxyBlock extends Block implements BlockEntityProvider {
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

    public MtnProxyBlock(AbstractBlock.Settings settings, int invSize, String teSource) {
        this(settings, invSize, teSource, "", new float[]{ 0.0f, 1.0f, 0.0f, 1.0f, 0.0f, 1.0f });
    }

    public MtnProxyBlock(AbstractBlock.Settings settings, int invSize, String teSource, String chestTier) {
        this(settings, invSize, teSource, chestTier, new float[]{ 0.0f, 1.0f, 0.0f, 1.0f, 0.0f, 1.0f });
    }

    public MtnProxyBlock(AbstractBlock.Settings settings, int invSize, String teSource, String chestTier, float[] bounds) {
        super(settings);
        this.hasInventory = invSize > 0;   // keep raw before clamping: 0 (non-TE) -> no BE
        this.invSize = MtnProxyBlockEntity.clampSize(invSize);
        this.teSource = teSource == null ? "" : teSource;
        this.chestTier = chestTier == null ? "" : chestTier;
        this.bounds = bounds == null ? new float[]{ 0.0f, 1.0f, 0.0f, 1.0f, 0.0f, 1.0f } : bounds.clone();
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

    /** Server-side open: builds a vanilla generic container screen handler backed by the proxy BE. */
    public static boolean openContainer(PlayerEntity player, MtnProxyBlockEntity be) {
        if (player == null || be == null) return false;
        int size = be.size();
        int rows = Math.max(1, Math.min(6, size / 9));
        ScreenHandlerType<GenericContainerScreenHandler> type = rows == 1 ? ScreenHandlerType.GENERIC_9X1
                : rows == 2 ? ScreenHandlerType.GENERIC_9X2
                : rows == 3 ? ScreenHandlerType.GENERIC_9X3
                : rows == 4 ? ScreenHandlerType.GENERIC_9X4
                : rows == 5 ? ScreenHandlerType.GENERIC_9X5
                : ScreenHandlerType.GENERIC_9X6;
        String name = resolvedTitle(be.getTeSource());
        final int fRows = rows;
        try {
            ScreenHandlerFactory factory = (syncId, inv, p) ->
                    new GenericContainerScreenHandler(type, syncId, inv, (Inventory) be, fRows);
            // verify the row count matches the inventory before opening (checkSize in the handler)
            if (size < rows * 9) {
                LOG.error("phantom.te.open: inventory size " + size + " < rows*9 " + (rows * 9));
                return false;
            }
            player.openHandledScreen(new SimpleNamedScreenHandlerFactory(factory, Text.literal(name)));
            LOG.info("phantom.te.open: opened " + type + " rows=" + rows + " size=" + size
                    + " teSource=" + be.getTeSource() + " at " + be.getPos());
            return true;
        } catch (Throwable t) {
            LOG.error("phantom.te.open: openContainer failed for " + be.getPos() + ": " + t, t);
            return false;
        }
    }
}
