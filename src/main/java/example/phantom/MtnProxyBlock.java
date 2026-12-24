package example.phantom;

import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.NamedScreenHandlerFactory;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.screen.SimpleNamedScreenHandlerFactory;
import net.minecraft.screen.ScreenHandlerFactory;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private final int invSize;
    private final String teSource;

    public MtnProxyBlock(AbstractBlock.Settings settings, int invSize, String teSource) {
        super(settings);
        this.invSize = MtnProxyBlockEntity.clampSize(invSize);
        this.teSource = teSource == null ? "" : teSource;
    }

    public int getInvSize() {
        return invSize;
    }

    public String getTeSource() {
        return teSource;
    }

    @Override
    public BlockEntity createBlockEntity(BlockPos pos, BlockState state) {
        BlockEntityType<?> type = PhantomBridge.teProxyBlockEntityType();
        if (type == null) {
            LOG.error("phantom.te: createBlockEntity called before te_proxy BlockEntityType was registered at " + pos);
            return null;
        }
        return new MtnProxyBlockEntity(type, pos, state, invSize, teSource);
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
