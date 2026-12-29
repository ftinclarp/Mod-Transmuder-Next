package example.phantom;

import net.minecraft.block.Block;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;

/**
 * MTN-GUI-001 (side A): windowed 1.21.1 proxy-container GUI check, driven across client ticks from
 * the {@link PhantomSelftest} phase 3 (the client must render a frame of the opened screen, which
 * only happens on real ticks). Proves: the right-click path opens a rendered
 * {@link GenericContainerScreen} (rows=6) on the client, the proxy-BE slot 0 content
 * (5 iron ingots) is visible/synced on the screen, item transfer container&lt;-&gt;player works via
 * {@code transferSlot} (round-trip), contents survive close+reopen, and screenshots are written to
 * {@code reports/GUI-1211-*.png}. RED proof: {@code -Dphantom.breakTeOpen=true} (onUse is a no-op,
 * the screen never opens).
 */
public final class MtnGuiChecks {
    private static final Logger LOG = LoggerFactory.getLogger("phantom-selftest");

    private static int step = 0;
    private static int ticksInStep = 0;
    private static int reopenAttempts = 0;   // bounded join-race re-opens (never loop forever)
    private static MinecraftServer server;
    private static ServerWorld world;
    private static Block proxyBlock;
    private static BlockPos at;
    private static MtnProxyBlockEntity be;
    private static ServerPlayerEntity sp;

    private MtnGuiChecks() { }

    public static void start(MinecraftClient mc) {
        step = 0; // join-wait first (fresh per-run world: client must finish joining before opening a screen)
        ticksInStep = 0;
        reopenAttempts = 0;
        server = mc.getServer();
        world = server.getOverworld();
        proxyBlock = Registries.BLOCK.get(Identifier.of("ironchest", "blockironchest"));
        log("===== (gui1211) windowed 1.21.1 proxy-container GUI phase armed =====");
    }

    /** Returns 1 = done (ok/fail decided by recorded checks), 0 = done-fail, -1 = still running. */
    public static int tick(MinecraftClient mc, int tickInPhase) {
        ticksInStep++;
        switch (step) {
            case 0: { // MTN-LOGIC-005 join-wait: wait until the client is fully in-game (player +
                // live network connection) and a few ticks have passed since, so openHandledScreen
                // packets are not dropped/closed by a still-joining client (per-run fresh world).
                boolean inGame = mc.player != null && mc.getNetworkHandler() != null
                        && mc.getNetworkHandler().getConnection().isOpen();
                if (inGame && ticksInStep >= 15) {
                    step = 1;
                    ticksInStep = 0;
                }
                return -1;
            }
            case 1: { // place proxy block + stage iron in slot0 + a bridged IronChest upgrade in slot1
                step = 2;
                ticksInStep = 0;
                boolean ok = MtnTeChecks.onServer(server, () -> {
                    sp = server.getPlayerManager().getPlayerList().get(0);
                    if (sp == null) return false;
                    BlockPos p = MtnTeChecks.pickSurfacePos(world, mc.player.getBlockPos(),
                            (float) Math.toRadians(mc.player.getYaw()), 9, 16);
                    // MTN-RENDER-001: face the placed chest toward the player's view.
                    world.setBlockState(p, proxyBlock.getDefaultState().with(MtnProxyBlock.FACING,
                            sp.getHorizontalFacing().getOpposite()), 3);
                    BlockEntity be0 = world.getBlockEntity(p);
                    if (!(be0 instanceof MtnProxyBlockEntity)) return false;
                    MtnProxyBlockEntity b = (MtnProxyBlockEntity) be0;
                    ItemStack s = new ItemStack(Items.IRON_INGOT, 5);
                    s.set(DataComponentTypes.CUSTOM_DATA,
                            net.minecraft.component.type.NbtComponent.of(new net.minecraft.nbt.NbtCompound()));
                    b.setStack(0, s);
                    // MTN-VISUAL-001: a bridged IronChest upgrade item in slot 1 so the container
                    // screenshot proves the generated item models render (no missing checker).
                    ItemStack up = new ItemStack(Registries.ITEM.get(
                            Identifier.of("ironchest", "irongoldupgrade")));
                    if (!up.isEmpty()) b.setStack(1, up);
                    b.markDirty();
                    at = p;
                    be = b;
                    log("gui1211: placed " + p + " slot0=5 iron + slot1="
                            + (up.isEmpty() ? "(none)" : "irongoldupgrade"));
                    return true;
                });
                PhantomSelftest.checkE("gui1211.place_and_stage", "could not place the proxy TE block + stage items",
                        () -> ok);
                return -1;
            }
            case 2: { // let the client render the placed chest (BER), then screenshot the WORLD view
                if (ticksInStep == 8) {
                    log("gui1211: world view of placed chest -> screenshot");
                    captureScreenshot(mc, "VISUAL-1211-chest-world");
                }
                if (ticksInStep >= 10) {
                    step = 5;
                    ticksInStep = 0;
                    boolean opened = MtnTeChecks.onServer(server, () -> {
                        ActionResult r = ((MtnProxyBlock) proxyBlock).onUse(world.getBlockState(at), world, at, sp, null);
                        boolean rowsOk = sp.currentScreenHandler instanceof GenericContainerScreenHandler
                                && ((GenericContainerScreenHandler) sp.currentScreenHandler).getRows() == 6;
                        log("gui1211: onUse -> " + r
                                + " serverHandler=" + sp.currentScreenHandler.getClass().getSimpleName() + " rows=6?" + rowsOk);
                        return r != ActionResult.PASS && rowsOk;
                    });
                    PhantomSelftest.checkE("gui1211.open_handler",
                            "right-click (MtnProxyBlock.onUse) did not open a rows=6 GenericContainerScreenHandler on the server player (breakTeOpen RED proof)",
                            () -> opened);
                }
                return -1;
            }
            case 5: { // wait for the client to render the GenericContainerScreen (packet-opened)
                boolean is = mc.currentScreen instanceof GenericContainerScreen;
                if (!is && ticksInStep >= 25 && reopenAttempts < 3) { // MTN-LOGIC-005 join-race retry: after the initial
                    // PlayerScreenHandler sync, close + re-open once so the already-joined client
                    // picks up the screen (fresh per-run world joins asynchronously).
                    MtnTeChecks.onServer(server, () -> { sp.closeHandledScreen(); return true; });
                    MtnTeChecks.onServer(server, () -> {
                        ActionResult r = ((MtnProxyBlock) proxyBlock).onUse(world.getBlockState(at), world, at, sp, null);
                        boolean rowsOk = sp.currentScreenHandler instanceof GenericContainerScreenHandler
                                && ((GenericContainerScreenHandler) sp.currentScreenHandler).getRows() == 6;
                        log("gui1211: REOPEN(join-race) -> " + r
                                + " serverHandler=" + sp.currentScreenHandler.getClass().getSimpleName() + " rows=6?" + rowsOk);
                        return r != ActionResult.PASS && rowsOk;
                    });
                    reopenAttempts++;
                    ticksInStep = 0;
                }
                if (is || ticksInStep > 40 || reopenAttempts >= 3) {
                    GenericContainerScreen scr = mc.currentScreen instanceof GenericContainerScreen
                            ? (GenericContainerScreen) mc.currentScreen : null;
                    boolean rowsOk = scr != null && scr.getScreenHandler().getRows() == 6;
                    boolean slotOk = scr != null && !scr.getScreenHandler().getStacks().isEmpty()
                            && scr.getScreenHandler().getStacks().get(0) != null
                            && scr.getScreenHandler().getStacks().get(0).getCount() == 5
                            && scr.getScreenHandler().getStacks().get(0).getItem() == Items.IRON_INGOT;
                    log("gui1211: client currentScreen=" + (mc.currentScreen == null ? "null" : mc.currentScreen.getClass().getSimpleName())
                            + " rows=" + (scr == null ? -1 : scr.getScreenHandler().getRows())
                            + " clientSlot0=" + (scr == null ? "-" : MtnTeChecks.describe(scr.getScreenHandler().getStacks().get(0)))
                            + " (waited " + ticksInStep + " ticks)");
                    PhantomSelftest.checkE("gui1211.screen_opens",
                            "the client did not render a GenericContainerScreen (rows=6) after right-click (GUI open broken / breakTeOpen RED proof)",
                            () -> is && rowsOk);
                    PhantomSelftest.checkE("gui1211.screen_slot_visible",
                            "the rendered 1.21.1 container screen does not show the 5 iron ingots in slot 0 (BE content not visible / not synced)",
                            () -> slotOk);
                    captureScreenshot(mc, "GUI-1211-open");
                    step = 6;
                    ticksInStep = 0;
                }
                return -1;
            }
            case 6: { // let the screenshot file land, then transfer (server handler)
                if (ticksInStep > 3) {
                    step = 7;
                    ticksInStep = 0;
                }
                return -1;
            }
            case 7: { // item transfer container -> player, then player -> container (round-trip)
                step = 8;
                ticksInStep = 0;
                // MTN-LOGIC-005 join-race: the server handler may have reverted to PlayerScreenHandler
                // even though the client holds the screen; open-fresh and quickMove in ONE server-thread
                // execution so a client close-packet cannot interleave between open and transfer.
                boolean out = MtnTeChecks.onServer(server, () -> {
                    if (!(sp.currentScreenHandler instanceof GenericContainerScreenHandler)) {
                        sp.closeHandledScreen();
                        ((MtnProxyBlock) proxyBlock).onUse(world.getBlockState(at), world, at, sp, null);
                    }
                    if (!(sp.currentScreenHandler instanceof GenericContainerScreenHandler)) {
                        log("gui1211: transfer OUT open failed (handler="
                                + (sp.currentScreenHandler == null ? "null" : sp.currentScreenHandler.getClass().getSimpleName()) + ")");
                        return false;
                    }
                    GenericContainerScreenHandler h = (GenericContainerScreenHandler) sp.currentScreenHandler;
                    h.quickMove(sp, 0); // BE slot 0 (5 iron) -> player inventory
                    int found = findIronInPlayerSlots(h);
                    boolean beEmpty = be.getStack(0).isEmpty();
                    log("gui1211: transfer OUT slot0 -> player slot " + found + " (be0 empty=" + beEmpty + ")");
                    return beEmpty && found >= 0;
                });
                PhantomSelftest.checkE("gui1211.transfer_out",
                        "transferSlot from the proxy-BE slot 0 did not move the 5 iron ingots to the player inventory (container->player broken)",
                        () -> out);
                boolean back = MtnTeChecks.onServer(server, () -> {
                    // Join-race: the server handler may have reverted to PlayerScreenHandler between the
                    // atomic OUT and this BACK (client close-packet); re-open once (sanctioned test-only).
                    for (int attempt = 0; attempt < 2; attempt++) {
                        if (!(sp.currentScreenHandler instanceof GenericContainerScreenHandler)) {
                            sp.closeHandledScreen();
                            ((MtnProxyBlock) proxyBlock).onUse(world.getBlockState(at), world, at, sp, null);
                        }
                        if (sp.currentScreenHandler instanceof GenericContainerScreenHandler h2) {
                            int found = findIronInPlayerSlots(h2);
                            if (found >= 0) {
                                h2.quickMove(sp, found); // player -> container
                                ItemStack s0 = be.getStack(0);
                                if (!s0.isEmpty() && s0.getCount() == 5 && s0.getItem() == Items.IRON_INGOT) {
                                    log("gui1211: transfer BACK ok (attempt=" + attempt + ") -> BE0 "
                                            + MtnTeChecks.describe(s0));
                                    return true;
                                }
                            }
                        }
                        log("gui1211: transfer BACK attempt " + attempt + " retry (handler="
                                + (sp.currentScreenHandler == null ? "null" : sp.currentScreenHandler.getClass().getSimpleName())
                                + ")");
                    }
                    return false;
                });
                PhantomSelftest.checkE("gui1211.transfer_roundtrip",
                        "transferSlot back did not restore the 5 iron ingots in the proxy-BE slot 0 (player->container broken)",
                        () -> back);
                return -1;
            }
            case 8: { // close the screen on both sides
                step = 9;
                ticksInStep = 0;
                MtnTeChecks.onServer(server, () -> {
                    if (sp != null) sp.closeHandledScreen();
                    return true;
                });
                mc.setScreen(null);
                log("gui1211: closed screen (currentScreen=" + (mc.currentScreen == null ? "null" : mc.currentScreen.getClass().getSimpleName()) + ")");
                return -1;
            }
            case 9: { // reopen via right-click; assert BE contents persisted
                step = 10;
                ticksInStep = 0;
                boolean reopened = MtnTeChecks.onServer(server, () -> ((MtnProxyBlock) proxyBlock).onUse(
                        world.getBlockState(at), world, at, sp, null) != ActionResult.PASS
                        && sp.currentScreenHandler instanceof GenericContainerScreenHandler);
                boolean persisted = MtnTeChecks.onServer(server, () ->
                        be.getStack(0).getCount() == 5 && be.getStack(0).getItem() == Items.IRON_INGOT
                                && be.getPos().equals(at));
                log("gui1211: reopen serverHandler=" + (sp.currentScreenHandler == null ? "null" : sp.currentScreenHandler.getClass().getSimpleName())
                        + " reopened=" + reopened + " persisted=" + persisted + " slot0=" + MtnTeChecks.describe(be.getStack(0)));
                PhantomSelftest.checkE("gui1211.persist_reopen",
                        "after close+reopen the proxy BE did not retain 5 iron ingots in slot 0 (state not persistent across close/reopen)",
                        () -> reopened && persisted);
                return -1;
            }
            case 10: { // wait for client screen to re-open, screenshot again
                boolean is = mc.currentScreen instanceof GenericContainerScreen;
                if (!is && ticksInStep >= 25 && reopenAttempts < 3) { // MTN-LOGIC-005 join-race retry (reopen window)
                    MtnTeChecks.onServer(server, () -> { sp.closeHandledScreen(); return true; });
                    MtnTeChecks.onServer(server, () -> {
                        ActionResult r = ((MtnProxyBlock) proxyBlock).onUse(world.getBlockState(at), world, at, sp, null);
                        log("gui1211: REOPEN-2(join-race) -> " + r + " handler="
                                + (sp.currentScreenHandler == null ? "null" : sp.currentScreenHandler.getClass().getSimpleName()));
                        return r != ActionResult.PASS && sp.currentScreenHandler instanceof GenericContainerScreenHandler;
                    });
                    reopenAttempts++;
                    ticksInStep = 0;
                }
                if (is || ticksInStep > 40 || reopenAttempts >= 3) {
                    log("gui1211: reopen client currentScreen=" + (mc.currentScreen == null ? "null" : mc.currentScreen.getClass().getSimpleName()));
                    PhantomSelftest.checkE("gui1211.reopen_screen",
                            "the client did not render the GenericContainerScreen again after close+reopen",
                            () -> is);
                    captureScreenshot(mc, "GUI-1211-reopen");
                    step = 11;
                    ticksInStep = 0;
                }
                return -1;
            }
            case 11: {
                if (ticksInStep > 3 || ticksInStep > 60) {
                    step = 12;
                    ticksInStep = 0;
                }
                return -1;
            }
            case 12: { // cleanup + done
                MtnTeChecks.onServer(server, () -> {
                    if (sp != null) sp.closeHandledScreen();
                    return true;
                });
                mc.setScreen(null);
                MtnTeChecks.onServer(server, () -> {
                    if (at != null) world.setBlockState(at, net.minecraft.block.Blocks.AIR.getDefaultState(), 3);
                    return true;
                });
                PhantomSelftest.checkE("gui1211.cleanup",
                        "the test proxy block could not be removed after the GUI phase",
                        () -> at == null || world.getBlockState(at).isAir());
                log("===== (gui1211) DONE =====");
                return 1;
            }
            default:
                return 1;
        }
    }

    private static int findIronInPlayerSlots(GenericContainerScreenHandler h) {
        for (int i = be.size(); i < h.getStacks().size(); i++) {
            ItemStack s = h.getStacks().get(i);
            if (s != null && s.getItem() == Items.IRON_INGOT && s.getCount() == 5) return i;
        }
        return -1;
    }

    /** Synchronously read the current framebuffer and encode it to reports/<name>.png (ImageIO). */
    private static void captureScreenshot(MinecraftClient mc, String name) {
        try {
            File repo = new File(System.getProperty("user.dir"));
            // The Fabric runClient game dir is <repo>/run (or a temp dir); walk up to the repo root.
            while (repo != null && !new File(repo, "src").isDirectory()) repo = repo.getParentFile();
            if (repo == null) repo = new File(System.getProperty("user.dir"));
            File reports = new File(repo, "reports");
            File flat = new File(reports, name + ".png");
            if (reports != null && !reports.isDirectory() && !reports.mkdirs()) {
                LOG.warn("gui1211: could not create reports directory " + reports);
            }
            net.minecraft.client.texture.NativeImage img =
                    net.minecraft.client.util.ScreenshotRecorder.takeScreenshot(mc.getFramebuffer());
            try {
                java.awt.image.BufferedImage bi = new java.awt.image.BufferedImage(
                        img.getWidth(), img.getHeight(), java.awt.image.BufferedImage.TYPE_INT_ARGB);
                for (int y = 0; y < img.getHeight(); y++) {
                    for (int x = 0; x < img.getWidth(); x++) bi.setRGB(x, y, img.getColor(x, y));
                }
                javax.imageio.ImageIO.write(bi, "png", flat);
            } finally {
                img.close();
            }
            log("gui1211: screenshot '" + name + "' -> " + flat + " (exists=" + flat.isFile() + ", size=" + (flat.isFile() ? flat.length() : -1) + ")");
        } catch (Throwable t) {
            LOG.warn("gui1211: captureScreenshot failed: " + t);
        }
    }

    private static void log(String s) {
        LOG.info("phantom.selftest: " + s);
    }
}
