package example.phantom;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendereregistry.v1.BlockEntityRendererRegistry;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.render.block.entity.ChestBlockEntityRenderer;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.item.Item;
import net.minecraft.item.ItemGroup;
import net.minecraft.item.ItemGroups;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.Collection;

/**
 * Fabric client hooks (TEST-ONLY, gated by -Dphantom.* properties).
 *
 * <p><b>-Dphantom.close_1211_secs=N</b> (N&gt;0): T-5.1 HOOK 3 — N seconds after client start,
 * call the 1.21.1 client's REAL window-close path (getWindow().close()) ONCE.
 *
 * <p><b>-Dphantom.touch=true</b>: TOUCH-001 — visual touch of the 1.21.1 proxy registry bridge.
 * Waits for the title screen, loads the existing "New World" save via the real integrated-server
 * loader, materialises the creative tabs (ItemGroups.updateDisplayContext, no GUI opened), places
 * mtn_example:myblock / mtn_example:mychest_block in front of the player, holds
 * mtn_example:myitem in the main hand, saves one screenshot (ScreenshotRecorder -&gt;
 * &lt;runDirectory&gt;/screenshots/TOUCH-world.png) and cleanly stops the client with
 * scheduleStop() (never getWindow().close()).
 *
 * <p>OFF by default: no property =&gt; no tick handler registered at all.
 */
public class PhantomBridgeClient implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("phantom-bridge");

    @Override
    public void onInitializeClient() {
        // TURN-37/TURN-38 (safety split): the in-game AUTOMATION harness (selftest, world-driver, gui1211
        // windowed checks, synthetic stubs, /give / setBlock / onUse clicks) must NEVER auto-run in a
        // normal player session — it is manually armed HERE only when -Dphantom.selftest=true (explicit
        // dev flag). The world-join SHADOW WARM-UP is BOOTSTRAP, not automation (see below), so it is
        // enabled BY DEFAULT with NO flags. Everything else in this initializer is bridge/proxy logic
        // (screens + BER) or lightweight logs.
        // Turn-38 (B): the dev harness (selftest/smoke/world-driver/MtnTeChecks/MtnGuiChecks/MtnTeImport)
        // lives in the loom TESTMOD source set and is NOT part of the production jar. It is armed here
        // reflectively (dev run-classpath only): with the explicit dev flag it runs, in a plain
        // production launch the class is absent and the arm is skipped. No production dependency on it.
        boolean selftest = "true".equalsIgnoreCase(System.getProperty("phantom.selftest", "false"));
        if (selftest) {
            try {
                Object dev = Class.forName("example.phantom.PhantomSelftest").getDeclaredConstructor().newInstance();
                dev.getClass().getMethod("onInitializeClient").invoke(dev);
                LOG.info("phantom.bridge: selftest armed (-Dphantom.selftest=true, dev/testmod harness)");
            } catch (ClassNotFoundException e) {
                LOG.warn("phantom.bridge: selftest requested but PhantomSelftest is NOT on the classpath "
                        + "(production jar) — arm requires the dev/mod-transmuder-next-dev testmod jar");
            } catch (Throwable t) {
                LOG.error("phantom.bridge: selftest arm failed: " + t, t);
            }
        }
        // smoke is its own opt-in harness (-Dphantom.smoke=true), independent of selftest (matrix use).
        if ("true".equalsIgnoreCase(System.getProperty("phantom.smoke", "false"))) {
            try {
                Object dev = Class.forName("example.phantom.PhantomSmoke").getDeclaredConstructor().newInstance();
                dev.getClass().getMethod("onInitializeClient").invoke(dev);
                LOG.info("phantom.bridge: smoke armed (-Dphantom.smoke=true, dev/testmod harness)");
            } catch (ClassNotFoundException e) {
                LOG.warn("phantom.bridge: smoke requested but PhantomSmoke is NOT on the classpath (production jar)");
            } catch (Throwable t) {
                LOG.error("phantom.bridge: smoke arm failed: " + t, t);
            }
        }
        // TURN-35: 9-row chest screens for the >6-row proxy containers (gold 81). The 9x7/9x8/9x9
        // screen-handler types are registered on the common initializer; here they get a real screen so
        // the client renders the full 9-row grid instead of crashing on the vanilla 6-row type.
        try {
            MtnProxyBlock.initScreenHandlerTypes();
            // TURN-49 (#C): register the fully-generic chest screen for EVERY rows 7..MAX_ROWS handler type
            // (9-row and 12-row chests both open at their measured row count — no silent 9-row cap).
            for (net.minecraft.screen.ScreenHandlerType<MtnProxyScreenHandler> t : MtnProxyBlock.proxyScreenHandlerTypes()) {
                net.minecraft.client.gui.screen.ingame.HandledScreens.register(t, MtnProxyChestScreen::new);
            }
            LOG.info("phantom.visual: registered MtnProxyChestScreen for generic_9x7..9x"
                    + MtnProxyBlock.MAX_ROWS);
        } catch (Throwable t) {
            LOG.warn("phantom.visual: MtnProxyChestScreen registration failed: " + t.getMessage());
        }
        // MTN-LOGIC-006 / TURN-38 (#1): world-join SHADOW WARM-UP is BOOTSTRAP — enabled by default with
        // NO -D flags, exactly like the bootstrap dim/registry setup. It pre-creates the single 1.7.10
        // shadow world / stub IN THE BACKGROUND at world join so the first naturally-placed chest never
        // stalls on lazy shadow bootstrap. It does NOT /give, does NOT setBlock, does NOT click/open a
        // world, does NOT create a synthetic player, and does NOT mutate world/inventory. Real automation
        // (selftest, world-driver, /give, place/click/break, synthetic stub, gui1211) stays behind
        // -Dphantom.selftest=true.
        try {
            ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
                try {
                    MtnLogicBridge.warmUpShadowWorld();
                } catch (Throwable t) {
                    LOG.warn("phantom.logic: world-join shadow warm-up failed (swallowed): " + t.getMessage());
                }
            });
            LOG.info("phantom.bridge: world-join shadow warm-up armed (bootstrap, ON by default, async)");
        } catch (Throwable t) {
            LOG.warn("phantom.bridge: world-join shadow warm-up arm failed: " + t.getMessage());
        }
        // MTN-VISUAL-002: register the generated pack as an ALWAYS_ENABLED builtin pack at client
        // init, i.e. BEFORE the first resource reload/bake (not from CLIENT_STARTED).
        MtnVisual.installPack();
        // MTN-VISUAL-001: chest-like rendering for proxy-TE blocks (vanilla ChestBlockEntityRenderer /
        // LidOpenable), and the generated runtime resource pack is installed once the client has
        // finished its initial resource reload (so the bridged textures/models are actually reloaded).
        try {
            if (PhantomBridge.phantomTeProxyBeTypeRegistered()) {
                // MTN-RENDER-001: real IronChest BER for the proxy chest blocks (tier texture, facing,
                // animated lid). -Dphantom.breakChestRenderer=true restores the old vanilla renderer
                // (RED proof for the BER registration check).
                boolean breakBer = Boolean.parseBoolean(System.getProperty("phantom.breakChestRenderer", "false"));
                if (breakBer) {
                    BlockEntityRendererRegistry.INSTANCE.register(PhantomBridge.teProxyBlockEntityType(),
                            ctx -> new ChestBlockEntityRenderer<>(ctx));
                    LOG.warn("phantom.visual: BREAK-PROOF (-Dphantom.breakChestRenderer=true) -> registered old "
                            + "vanilla ChestBlockEntityRenderer instead of MtnChestRenderer for phantom:te_proxy");
                } else {
                    BlockEntityRendererRegistry.INSTANCE.register(PhantomBridge.teProxyBlockEntityType(),
                            ctx -> new MtnChestRenderer(ctx));
                    LOG.info("phantom.visual: registered MtnChestRenderer (BER) for phantom:te_proxy "
                            + "(tier texture textures/model/<tier>chest.png, facing + lid animation)");
                }
            }
        } catch (Throwable t) {
            LOG.error("phantom.visual: BER registration failed: " + t);
        }

        // MTN-COVERAGE-EXPAND-001: -Dphantom.idle_secs=N -> the 1.21.1 host does nothing for N
        // seconds then scheduleStop()s, giving the phantom 1.7.10 client (non-runtimeOnly boot)
        // time to reach the main menu and render frames before the JVM exits cleanly.
        long idleSecs;
        try {
            idleSecs = Long.parseLong(System.getProperty("phantom.idle_secs", "0"));
        } catch (NumberFormatException e) {
            idleSecs = 0L;
        }
        final long idleSecsF = idleSecs;
        if (idleSecsF > 0) {
            final long targetMs = System.currentTimeMillis() + idleSecsF * 1000L;
            LOG.info("phantom.idle: idle_secs=" + idleSecsF
                    + " (host ticks quietly then scheduleStop(); phantom 1.7.10 boots/renders meanwhile)");
            ClientTickEvents.END_CLIENT_TICK.register(mc -> {
                if (System.currentTimeMillis() >= targetMs && mc.getWindow() != null) {
                    // MTN-WORKING-COVERAGE-002: if a shadow/phantom integrated server is live, save+stop it
                    // (stopServer -> NBT/RegionFile) before the host exits. cleanShutdownPhantomWorld is
                    // fully null-guarded (no server / no client -> safe no-op), so it runs unconditionally —
                    // the prod jar carries no "worldDriven" dev-harness key.
                    PhantomBridge.cleanShutdownPhantomWorld();
                    LOG.info("phantom.idle: scheduleStop() after " + idleSecsF + "s (clean exit)");
                    mc.scheduleStop();
                }
            });
            return;
        }

        if (Boolean.parseBoolean(System.getProperty("phantom.touch", "false"))) {
            registerTouch();
            return;
        }

        long closeSecs;
        try {
            closeSecs = Long.parseLong(System.getProperty("phantom.close_1211_secs", "0"));
        } catch (NumberFormatException e) {
            closeSecs = 0L;
        }
        if (closeSecs <= 0) {
            LOG.info("phantom.lifecycle: close_1211_secs=0 (OFF); no 1.21.1-close test trigger");
            return;
        }

        final long targetMs = System.currentTimeMillis() + closeSecs * 1000L;
        final boolean[] fired = { false };
        LOG.info("phantom.lifecycle: close_1211_secs=" + closeSecs + " (TEST gated; will close 1.21.1 window after " + closeSecs + "s)");
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (fired[0]) return;
            if (System.currentTimeMillis() >= targetMs && mc.getWindow() != null) {
                fired[0] = true;
                LOG.info("phantom.close_1211: TEST-ONLY firing real close path MinecraftClient.getWindow().close()");
                mc.getWindow().close();
            }
        });
    }

    private static void registerTouch() {
        final long startMs = System.currentTimeMillis();
        final int[] phase = { 0 }; // 0 title, 1 wait world, 2 settle+act, 3 wait screenshot, 4 done
        final int[] tickInPhase = { 0 };
        final BlockPos[] placed = { null, null, null };
        final String[] placedIds = { "mtn_example:myblock", "mtn_example:mychest_block", "mtn_example:mychest_block" };
        final String shotName = "TOUCH-world.png";
        final long[] pauseUntil = { 0L };
        LOG.info("phantom.touch: hook armed (-Dphantom.touch=true); waiting for TitleScreen");

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (phase[0] >= 4) return;
            long elapsed = System.currentTimeMillis() - startMs;
            if (elapsed > 180_000L) {
                LOG.warn("phantom.touch: timeout after " + elapsed + "ms in phase " + phase[0] + "; scheduleStop()");
                phase[0] = 4;
                mc.scheduleStop();
                return;
            }
            tickInPhase[0]++;
            switch (phase[0]) {
                case 0: {
                    if (mc.currentScreen instanceof TitleScreen && mc.getOverlay() == null) {
                        LOG.info("phantom.touch: title screen ready at tick " + tickInPhase[0] + " -> IntegratedServerLoader.start(\"New World\")");
                        phase[0] = 1;
                        tickInPhase[0] = 0;
                        mc.createIntegratedServerLoader().start("New World", () -> {
                            LOG.error("phantom.touch: integrated server failed to load 'New World'");
                        });
                    }
                    break;
                }
                case 1: {
                    if (mc.player != null && mc.world != null && mc.interactionManager != null) {
                        LOG.info("phantom.touch: world ready at tick " + tickInPhase[0] + "; player pos=" + fmt(mc.player.getX()) + "," + fmt(mc.player.getY()) + "," + fmt(mc.player.getZ())
                                + " yaw=" + fmt(mc.player.getYaw()) + " pitch=" + fmt(mc.player.getPitch()) + " runDirectory=" + mc.runDirectory.getAbsolutePath());
                        phase[0] = 2;
                        tickInPhase[0] = 0;
                    } else if (tickInPhase[0] == 100 || tickInPhase[0] == 400) {
                        LOG.info("phantom.touch: still waiting for world (tick " + tickInPhase[0] + "; screen=" + (mc.currentScreen == null ? "null" : mc.currentScreen.getClass().getSimpleName()) + ")");
                    }
                    break;
                }
                case 2: {
                    if (tickInPhase[0] == 40) act(mc, placed, placedIds);
                    if (tickInPhase[0] == 80) {
                        verifyPlaced(mc, placed, placedIds);
                        LOG.info("phantom.touch: main hand=" + describe(mc.player.getMainHandStack()));
                        File shot = new File(new File(mc.runDirectory, "screenshots"), shotName);
                        LOG.info("phantom.touch: ScreenshotRecorder.saveScreenshot(" + shot.getAbsolutePath() + ")");
                        ScreenshotRecorder.saveScreenshot(mc.runDirectory, shotName, mc.getFramebuffer(), text -> {});
                        phase[0] = 3;
                        tickInPhase[0] = 0;
                        pauseUntil[0] = System.currentTimeMillis() + 10_000L;
                    }
                    break;
                }
                case 3: {
                    File shot = new File(new File(mc.runDirectory, "screenshots"), shotName);
                    if (shot.isFile() && shot.length() > 0) {
                        LOG.info("phantom.touch: screenshot written " + shot.getAbsolutePath() + " (" + shot.length() + " bytes) after " + tickInPhase[0] + " ticks");
                        phase[0] = 4;
                        LOG.info("phantom.touch: scheduleStop() called (clean stop; no window.close)");
                        mc.scheduleStop();
                    } else if (System.currentTimeMillis() > pauseUntil[0]) {
                        LOG.warn("phantom.touch: screenshot file not observed after 10s; scheduleStop()");
                        phase[0] = 4;
                        mc.scheduleStop();
                    }
                    break;
                }
                default: break;
            }
        });
    }

    private static void act(net.minecraft.client.MinecraftClient mc, BlockPos[] placed, String[] placedIds) {
        LOG.info("phantom.touch: --- creative tab materialisation (no GUI opened) ---");
        try {
            boolean updated = ItemGroups.updateDisplayContext(mc.player.networkHandler.getEnabledFeatures(), true, mc.world.getRegistryManager());
            LOG.info("phantom.touch: ItemGroups.updateDisplayContext(features, hasPermissions=true, registryManager)=" + updated);
            int foundGroups = 0;
            for (ItemGroup group : ItemGroups.getGroups()) {
                Collection<ItemStack> stacks;
                try {
                    stacks = group.getDisplayStacks();
                } catch (Throwable t) {
                    continue;
                }
                if (stacks == null) continue;
                int hits = 0;
                for (ItemStack stack : stacks) {
                    Identifier id = Registries.ITEM.getId(stack.getItem());
                    if ("mtn_example".equals(id.getNamespace())) {
                        hits++;
                        LOG.info("phantom.touch: tab '" + group.getDisplayName().getString() + "' (column=" + group.getColumn() + " row=" + group.getRow() + ") entry " + id + " count=" + stack.getCount());
                    }
                }
                if (hits > 0) foundGroups++;
            }
            LOG.info("phantom.touch: creative tab materialisation: " + foundGroups + " tabs contain mtn_example:* entries");
        } catch (Throwable t) {
            LOG.warn("phantom.touch: creative tab materialisation probe failed: " + t);
        }

        LOG.info("phantom.touch: --- registry check ---");
        Identifier b1 = Identifier.of("mtn_example", "myblock");
        Identifier b2 = Identifier.of("mtn_example", "mychest_block");
        Identifier it = Identifier.of("mtn_example", "myitem");
        LOG.info("phantom.touch: Registries.BLOCK containsId " + b1 + "=" + Registries.BLOCK.containsId(b1) + " " + b2 + "=" + Registries.BLOCK.containsId(b2)
                + "; Registries.ITEM containsId " + b1 + "=" + Registries.ITEM.containsId(b1) + " " + b2 + "=" + Registries.ITEM.containsId(b2) + " " + it + "=" + Registries.ITEM.containsId(it));
        LOG.info("phantom.touch: resolved block ids: " + b1 + " -> " + Registries.BLOCK.getId(Registries.BLOCK.get(b1)) + ", " + b2 + " -> " + Registries.BLOCK.getId(Registries.BLOCK.get(b2)));
        LOG.info("phantom.touch: resolved item ids: " + it + " -> " + Registries.ITEM.getId(Registries.ITEM.get(it)));

        LOG.info("phantom.touch: --- placing blocks on the ground in front of the player ---");
        float yawRad = (float) Math.toRadians(mc.player.getYaw());
        int dx = Math.round(-(float) Math.sin(yawRad));
        int dz = Math.round((float) Math.cos(yawRad));
        if (dx == 0 && dz == 0) dz = 1;
        BlockPos base = mc.player.getBlockPos();
        int[] fwd = { 3, 5, 7 };
        for (int i = 0; i < fwd.length; i++) {
            BlockPos p = base.add(dx * fwd[i], 0, dz * fwd[i]);
            int topY = mc.world.getTopY(Heightmap.Type.MOTION_BLOCKING, p.getX(), p.getZ());
            BlockPos at = new BlockPos(p.getX(), topY, p.getZ());
            placed[i] = at;
            LOG.info("phantom.touch: /setblock " + at.getX() + " " + at.getY() + " " + at.getZ() + " " + placedIds[i] + " (forward=" + fwd[i] + ", dx=" + dx + ", dz=" + dz + ", topY=" + topY + ")");
            mc.player.networkHandler.sendChatCommand("setblock " + at.getX() + " " + at.getY() + " " + at.getZ() + " " + placedIds[i]);
        }
        LOG.info("phantom.touch: --- putting myitem in the main hand ---");
        Item item = Registries.ITEM.get(it);
        ItemStack stack = new ItemStack(item);
        mc.player.setStackInHand(Hand.MAIN_HAND, stack);
        mc.player.getInventory().selectedSlot = 0;
        mc.player.setPitch(25.0f);
        LOG.info("phantom.touch: held " + describe(mc.player.getMainHandStack()) + "; pitch set to 25.0 for the screenshot");
    }

    private static void verifyPlaced(net.minecraft.client.MinecraftClient mc, BlockPos[] placed, String[] placedIds) {
        for (int i = 0; i < placed.length; i++) {
            if (placed[i] == null) continue;
            Identifier got = Registries.BLOCK.getId(mc.world.getBlockState(placed[i]).getBlock());
            LOG.info("phantom.touch: world block at " + placed[i].toShortString() + " = " + got + " (expected " + placedIds[i] + ", match=" + placedIds[i].equals(got.toString()) + ")");
        }
    }

    private static String describe(ItemStack stack) {
        if (stack == null) return "null";
        Identifier id = Registries.ITEM.getId(stack.getItem());
        return id + " x" + stack.getCount() + " (empty=" + stack.isEmpty() + ")";
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }
}
