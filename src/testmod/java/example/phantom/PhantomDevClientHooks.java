package example.phantom;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.gui.screen.TitleScreen;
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
 * TURN-52 / GLOBAL FIX Phase 1: ALL development-only client hooks live HERE (TESTMOD).
 *
 * <p>Armed reflectively by {@link PhantomBridgeClient#onInitializeClient()} (one call); production lacks
 * this class so nothing below ever runs in a real session. Everything is gated behind explicit
 * {@code -Dphantom.*} flags and is NOT present in the production jar.
 *
 * <ul>
 *   <li><b>-Dphantom.selftest=true</b> — arm {@link PhantomSelftest} (self-test harness).</li>
 *   <li><b>-Dphantom.smoke=true</b> — arm {@link PhantomSmoke} (smoke matrix).</li>
 *   <li><b>-Dphantom.idle_secs=N</b> — tick quietly for N s then scheduleStop().</li>
 *   <li><b>-Dphantom.touch=true</b> — TOUCH-001 visual touch (world + screenshot).</li>
 *   <li><b>-Dphantom.close_1211_secs=N</b> — TEST-ONLY real window close after N s.</li>
 * </ul>
 */
public class PhantomDevClientHooks implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("phantom-dev");
    private static volatile boolean armed = false;

    @Override
    public void onInitializeClient() {
        if (!armed) { armed = true; armAll(); }
    }

    private static void armAll() {
        // selftest is its own explicit-dev harness.
        if ("true".equalsIgnoreCase(System.getProperty("phantom.selftest", "false"))) {
            try {
                Object dev = Class.forName("example.phantom.PhantomSelftest").getDeclaredConstructor().newInstance();
                dev.getClass().getMethod("onInitializeClient").invoke(dev);
                LOG.info("phantom.dev: selftest armed (-Dphantom.selftest=true, dev/testmod harness)");
            } catch (ClassNotFoundException e) {
                LOG.warn("phantom.dev: selftest requested but PhantomSelftest is NOT on the testmod classpath");
            } catch (Throwable t) {
                LOG.error("phantom.dev: selftest arm failed: " + t, t);
            }
        }
        if ("true".equalsIgnoreCase(System.getProperty("phantom.smoke", "false"))) {
            try {
                Object dev = Class.forName("example.phantom.PhantomSmoke").getDeclaredConstructor().newInstance();
                dev.getClass().getMethod("onInitializeClient").invoke(dev);
                LOG.info("phantom.dev: smoke armed (-Dphantom.smoke=true, dev/testmod harness)");
            } catch (ClassNotFoundException e) {
                LOG.warn("phantom.dev: smoke requested but PhantomSmoke is NOT on the testmod classpath");
            } catch (Throwable t) {
                LOG.error("phantom.dev: smoke arm failed: " + t, t);
            }
        }

        long idleSecs;
        try {
            idleSecs = Long.parseLong(System.getProperty("phantom.idle_secs", "0"));
        } catch (NumberFormatException e) {
            idleSecs = 0L;
        }
        final long idleSecsF = idleSecs;
        if (idleSecsF > 0) {
            final long targetMs = System.currentTimeMillis() + idleSecsF * 1000L;
            LOG.info("phantom.dev.idle: idle_secs=" + idleSecsF
                    + " (host ticks quietly then scheduleStop(); phantom 1.7.10 boots/renders meanwhile)");
            ClientTickEvents.END_CLIENT_TICK.register(mc -> {
                if (System.currentTimeMillis() >= targetMs && mc.getWindow() != null) {
                    PhantomBridge.cleanShutdownPhantomWorld();
                    LOG.info("phantom.dev.idle: scheduleStop() after " + idleSecsF + "s (clean exit)");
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
        if (closeSecs > 0) {
            final long targetMs = System.currentTimeMillis() + closeSecs * 1000L;
            final boolean[] fired = { false };
            LOG.info("phantom.dev.close: close_1211_secs=" + closeSecs + " (TEST gated; close after " + closeSecs + "s)");
            ClientTickEvents.END_CLIENT_TICK.register(mc -> {
                if (fired[0]) return;
                if (System.currentTimeMillis() >= targetMs && mc.getWindow() != null) {
                    fired[0] = true;
                    LOG.info("phantom.dev.close: TEST-ONLY firing real close path MinecraftClient.getWindow().close()");
                    mc.getWindow().close();
                }
            });
        }
    }

    private static void registerTouch() {
        final long startMs = System.currentTimeMillis();
        final int[] phase = { 0 }; // 0 title, 1 wait world, 2 settle+act, 3 wait screenshot, 4 done
        final int[] tickInPhase = { 0 };
        final BlockPos[] placed = { null, null, null };
        final String[] placedIds = { "mtn_example:myblock", "mtn_example:mychest_block", "mtn_example:mychest_block" };
        final String shotName = "TOUCH-world.png";
        final long[] pauseUntil = { 0L };
        LOG.info("phantom.dev.touch: hook armed (-Dphantom.touch=true); waiting for TitleScreen");

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (phase[0] >= 4) return;
            long elapsed = System.currentTimeMillis() - startMs;
            if (elapsed > 180_000L) {
                LOG.warn("phantom.dev.touch: timeout after " + elapsed + "ms in phase " + phase[0] + "; scheduleStop()");
                phase[0] = 4;
                mc.scheduleStop();
                return;
            }
            tickInPhase[0]++;
            switch (phase[0]) {
                case 0: {
                    if (mc.currentScreen instanceof TitleScreen && mc.getOverlay() == null) {
                        LOG.info("phantom.dev.touch: title screen ready at tick " + tickInPhase[0] + " -> IntegratedServerLoader.start(\"New World\")");
                        phase[0] = 1;
                        tickInPhase[0] = 0;
                        mc.createIntegratedServerLoader().start("New World", () -> {
                            LOG.error("phantom.dev.touch: integrated server failed to load 'New World'");
                        });
                    }
                    break;
                }
                case 1: {
                    if (mc.player != null && mc.world != null && mc.interactionManager != null) {
                        LOG.info("phantom.dev.touch: world ready at tick " + tickInPhase[0] + "; player pos=" + fmt(mc.player.getX()) + "," + fmt(mc.player.getY()) + "," + fmt(mc.player.getZ())
                                + " yaw=" + fmt(mc.player.getYaw()) + " pitch=" + fmt(mc.player.getPitch()) + " runDirectory=" + mc.runDirectory.getAbsolutePath());
                        phase[0] = 2;
                        tickInPhase[0] = 0;
                    } else if (tickInPhase[0] == 100 || tickInPhase[0] == 400) {
                        LOG.info("phantom.dev.touch: still waiting for world (tick " + tickInPhase[0] + "; screen=" + (mc.currentScreen == null ? "null" : mc.currentScreen.getClass().getSimpleName()) + ")");
                    }
                    break;
                }
                case 2: {
                    if (tickInPhase[0] == 40) act(mc, placed, placedIds);
                    if (tickInPhase[0] == 80) {
                        verifyPlaced(mc, placed, placedIds);
                        LOG.info("phantom.dev.touch: main hand=" + describe(mc.player.getMainHandStack()));
                        File shot = new File(new File(mc.runDirectory, "screenshots"), shotName);
                        LOG.info("phantom.dev.touch: ScreenshotRecorder.saveScreenshot(" + shot.getAbsolutePath() + ")");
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
                        LOG.info("phantom.dev.touch: screenshot written " + shot.getAbsolutePath() + " (" + shot.length() + " bytes) after " + tickInPhase[0] + " ticks");
                        phase[0] = 4;
                        LOG.info("phantom.dev.touch: scheduleStop() called (clean stop; no window.close)");
                        mc.scheduleStop();
                    } else if (System.currentTimeMillis() > pauseUntil[0]) {
                        LOG.warn("phantom.dev.touch: screenshot file not observed after 10s; scheduleStop()");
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
        LOG.info("phantom.dev.touch: --- creative tab materialisation (no GUI opened) ---");
        try {
            boolean updated = ItemGroups.updateDisplayContext(mc.player.networkHandler.getEnabledFeatures(), true, mc.world.getRegistryManager());
            LOG.info("phantom.dev.touch: ItemGroups.updateDisplayContext(features, hasPermissions=true, registryManager)=" + updated);
            for (ItemGroup group : ItemGroups.getGroups()) {
                Collection<ItemStack> stacks;
                try {
                    stacks = group.getDisplayStacks();
                } catch (Throwable t) {
                    continue;
                }
                if (stacks == null) continue;
                for (ItemStack stack : stacks) {
                    Identifier id = Registries.ITEM.getId(stack.getItem());
                    if ("mtn_example".equals(id.getNamespace())) {
                        LOG.info("phantom.dev.touch: tab '" + group.getDisplayName().getString() + "' (column=" + group.getColumn() + " row=" + group.getRow() + ") entry " + id + " count=" + stack.getCount());
                    }
                }
            }
        } catch (Throwable t) {
            LOG.warn("phantom.dev.touch: creative tab materialisation probe failed: " + t);
        }

        LOG.info("phantom.dev.touch: --- registry check ---");
        Identifier b1 = Identifier.of("mtn_example", "myblock");
        Identifier b2 = Identifier.of("mtn_example", "mychest_block");
        Identifier it = Identifier.of("mtn_example", "myitem");
        LOG.info("phantom.dev.touch: Registries.BLOCK containsId " + b1 + "=" + Registries.BLOCK.containsId(b1) + " " + b2 + "=" + Registries.BLOCK.containsId(b2)
                + "; Registries.ITEM containsId " + b1 + "=" + Registries.ITEM.containsId(b1) + " " + b2 + "=" + Registries.ITEM.containsId(b2) + " " + it + "=" + Registries.ITEM.containsId(it));

        LOG.info("phantom.dev.touch: --- placing blocks on the ground in front of the player ---");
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
            mc.player.networkHandler.sendChatCommand("setblock " + at.getX() + " " + at.getY() + " " + at.getZ() + " " + placedIds[i]);
        }
        LOG.info("phantom.dev.touch: --- putting myitem in the main hand ---");
        Item item = Registries.ITEM.get(it);
        ItemStack stack = new ItemStack(item);
        mc.player.setStackInHand(Hand.MAIN_HAND, stack);
        mc.player.getInventory().selectedSlot = 0;
        mc.player.setPitch(25.0f);
        LOG.info("phantom.dev.touch: held " + describe(mc.player.getMainHandStack()) + "; pitch set to 25.0 for the screenshot");
    }

    private static void verifyPlaced(net.minecraft.client.MinecraftClient mc, BlockPos[] placed, String[] placedIds) {
        for (int i = 0; i < placed.length; i++) {
            if (placed[i] == null) continue;
            Identifier got = Registries.BLOCK.getId(mc.world.getBlockState(placed[i]).getBlock());
            LOG.info("phantom.dev.touch: world block at " + placed[i].toShortString() + " = " + got + " (expected " + placedIds[i] + ", match=" + placedIds[i].equals(got.toString()) + ")");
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
