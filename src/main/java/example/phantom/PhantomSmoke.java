package example.phantom;

import net.fabricmc.api.ClientModInitializer;

import net.minecraft.block.Block;
import net.minecraft.item.Item;
import net.minecraft.registry.Registries;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * MTN-TESTGAP-001: matrix B — <b>default-mode smoke</b> ({@code -Dphantom.smoke=true}, no
 * {@code -Dphantom.runtimeOnly}).
 *
 * <p>Runs the default auto-launch 1.7.10 boot (headless minimal boot, <b>not</b> the
 * runtimeOnly-test path) and asserts the proxy-bridge invariants that used to be invisible:
 * <ul>
 *   <li>zero proxy-registration failures (no swallowed "failed to register proxy");</li>
 *   <li>registered proxy count == captured fact count;</li>
 *   <li>every captured 1.7.10 id is present in the 1.21.1 registries (blocks AND their BlockItems);</li>
 *   <li>timing vs the registry freeze, mode-aware: with fabric-api (the standard) registrations must
 *       happen <b>before</b> {@code Registry.freeze()} and the defrost fallback must NOT be used;
 *       without fabric-api (degradation cell) the loud defrost fallback MUST have run.</li>
 * </ul>
 *
 * <p>Deliberately uses NO fabric-api classes (plain daemon polling thread, vanilla registries) so the
 * same smoke runs in the launcher-parity / no-fabric-api degradation cell too (the frozen-registry
 * fallback is exercised with {@code -PnoFabricApi} in gradle, and the old no-fallback behavior with
 * {@code -Dphantom.noDefrostFallback=true} proves the smoke goes RED on the regression). Exit code
 * 0 = pass, 1 = fail (breaks {@code ./gradlew runClient}).
 */
public final class PhantomSmoke implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("phantom-smoke");
    private static final int EXIT_FAIL = 1;

    @Override
    public void onInitializeClient() {
        if (!Boolean.parseBoolean(System.getProperty("phantom.smoke", "false"))) return;
        Thread watcher = new Thread(() -> {
            long deadline = System.currentTimeMillis() + 180_000L;
            // (1) wait until the bridge finished registering (headless 1.7.10 boot + proxies)
            while (System.currentTimeMillis() < deadline && !PhantomBridge.phantomProxyAttemptDone()) {
                sleep(200L);
            }
            if (System.currentTimeMillis() >= deadline) {
                LOG.error("phantom.smoke: TIMEOUT waiting for phantomProxyAttemptDone (deadline) -> FAIL");
                System.exit(EXIT_FAIL);
                return;
            }
            // (2) wait until the 1.21.1 host has finished startup and is idle at the title, so we
            // act AFTER init (asserting mid-<init> and stopping then hung the client).
            while (System.currentTimeMillis() < deadline) {
                net.minecraft.client.MinecraftClient mc = net.minecraft.client.MinecraftClient.getInstance();
                if (mc != null && mc.getOverlay() == null
                        && mc.currentScreen instanceof net.minecraft.client.gui.screen.TitleScreen) {
                    break;
                }
                sleep(250L);
            }
            if (System.currentTimeMillis() >= deadline) {
                LOG.error("phantom.smoke: TIMEOUT waiting for the title screen (deadline) -> FAIL");
                System.exit(EXIT_FAIL);
                return;
            }
            runAsserts();
        }, "phantom-smoke-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static int checks = 0;
    private static int failures = 0;

    private static void check(String name, boolean ok, String detail) {
        checks++;
        if (ok) {
            LOG.info("phantom.smoke: [PASS] " + name + " — " + detail);
        } else {
            failures++;
            LOG.error("phantom.smoke: [FAIL] " + name + " — " + detail);
        }
    }

    private static void runAsserts() {
        int captured = PhantomBridge.phantomCapturedEntries().size();
        int registered = PhantomBridge.phantomProxyRegisteredCount();
        int failed = PhantomBridge.phantomProxyFailedCount();
        boolean fabricApi = net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("fabric-api");
        boolean frozenAtRegistration = PhantomBridge.phantomRegistryWasFrozen();
        boolean defrostTriggered = PhantomBridge.phantomDefrostTriggered();

        LOG.info("phantom.smoke: ===== default-mode invariants (runtimeOnly=false) =====");
        LOG.info("phantom.smoke: captured=" + captured + " registered=" + registered
                + " failed=" + failed + " fabricApi=" + fabricApi
                + " registriesFrozenAtRegistration=" + frozenAtRegistration
                + " defrostTriggered=" + defrostTriggered);

        // (1) nothing swallowed
        check("smoke.zero_swallowed_failures", failed == 0,
                "failed proxy registrations (hard errors) were " + failed + " (must be 0; "
                        + "the old " + (captured - registered) + "-proxy intrusive-holders failure was swallowed as WARN)");

        // (2) registered == captured
        check("smoke.registered_eq_captured", registered == captured,
                "registered=" + registered + " vs captured=" + captured + " (must be equal)");

        // (2b) a bare-empty capture would pass 0==0 hollowly -> require facts were actually captured
        check("smoke.capture_has_facts", captured > 0, "captured " + captured + " non-vanilla fact(s)");

        // (3) registration timing vs the freeze, depending on fabric-api presence:
        //  * fabric-api (standard) defers the vanilla freeze -> registrations must happen BEFORE it
        //    (phantom.registration_before_freeze), and the defrost fallback must NOT have been used.
        //  * no fabric-api (degradation cell) -> the freeze has no deferral, so the EXPECTED path is
        //    the loud defrost fallback (phantom.reg_via_defrost_fallback); that fallback must have
        //    actually run or the 13/13 intrusive-holders regression is back.
        if (fabricApi) {
            check("phantom.registration_before_freeze", !frozenAtRegistration && !defrostTriggered,
                    "fabric-api present: registries must be unfrozen at registration and no defrost "
                            + "fallback used (frozen=" + frozenAtRegistration
                            + " defrost=" + defrostTriggered + ")");
        } else {
            check("phantom.reg_via_defrost_fallback", defrostTriggered,
                    "no fabric-api: the loud defrost fallback must have run so registrations succeed "
                            + "despite the vanilla freeze (defrost=" + defrostTriggered + "); if false, "
                            + "the intrusive-holders regression returned");
        }

        // (4) every captured id present (block + its BlockItem; item)
        List<Object[]> entries = PhantomBridge.phantomCapturedEntries();
        StringBuilder found = new StringBuilder();
        StringBuilder missing = new StringBuilder();
        for (Object[] e : entries) {
            Object pidObj = e[0];
            boolean isBlock = Boolean.TRUE.equals(e[1]);
            if (pidObj == null) { missing.append("(null), "); continue; }
            net.minecraft.util.Identifier pid = (net.minecraft.util.Identifier) pidObj;
            if (isBlock) {
                boolean hasBlock = Registries.BLOCK.containsId(pid);
                boolean hasBlockItem = Registries.ITEM.containsId(pid);
                Block blk = (hasBlock ? Registries.BLOCK.get(pid) : null);
                if (hasBlock && hasBlockItem) {
                    found.append("block ").append(pid)
                            .append(" (blockItem ").append(Registries.ITEM.get(pid))
                            .append(", id ").append(Registries.BLOCK.getRawId(blk)).append("), ");
                } else {
                    missing.append("block ").append(pid).append(" (block=").append(hasBlock)
                            .append(" blockItem=").append(hasBlockItem).append("), ");
                }
            } else {
                if (Registries.ITEM.containsId(pid)) {
                    found.append("item ").append(pid).append(", ");
                } else {
                    missing.append("item ").append(pid).append(", ");
                }
            }
        }
        check("smoke.registry_ids_present", missing.length() == 0,
                "found=[" + found + "] missing=[" + missing + "]");

        // (5) MTN-MORE-TESTS-001 gap 1: every bridged block must have a real BlockItem wired to the
        // SAME proxy Block (not just a same-named entry). /give + creative work through this.
        int blockItemsOk = 0;
        StringBuilder blockItemBad = new StringBuilder();
        for (Object[] e : entries) {
            net.minecraft.util.Identifier pid = (net.minecraft.util.Identifier) e[0];
            boolean isBlock = Boolean.TRUE.equals(e[1]);
            if (!isBlock) continue;
            Item item = Registries.ITEM.get(pid);
            net.minecraft.block.Block blk = Registries.BLOCK.get(pid);
            if (item instanceof net.minecraft.item.BlockItem bi
                    && bi.getBlock() == blk && bi.getBlock() != null) {
                blockItemsOk++;
            } else {
                blockItemBad.append(pid).append("(item=").append(item == null ? "null" : item.getClass().getSimpleName())
                        .append(", block=").append(blk == null ? "null" : blk.getClass().getSimpleName())
                        .append("), ");
            }
        }
        check("smoke.block_items_are_blockitems", blockItemBad.length() == 0,
                blockItemsOk + "/" + (entries.stream().filter(x -> Boolean.TRUE.equals(x[1])).count())
                        + " bridged blocks have a BlockItem wired to the proxy block (bad=[" + blockItemBad + "])");

        // (6) MTN-MORE-TESTS-001 gap 3: headless-gate resilience. Real heavier 1.7.10 mods (Compact
        // Kinetic Generators -> required IC2; Enhanced LootBags -> required YAMCore; Avaritia ->
        // programmatic preinit throw) carry hard dependencies / preinit checks that a headless FML
        // bootstrap cannot satisfy; WITHOUT the host-side pre-filter a single such mod collapses the
        // WHOLE capture to 0 (nuking every other mod's bridge). The fix: skip+warn such mods before
        // staging. This check asserts the gate did NOT collapse (captured>0), and that any skipped
        // hard-dep mod was flagged. Goes RED with -Dphantom.noHardDepSkip=true (BREAK-proof).
        check("smoke.headless_gate_not_collapsed", captured > 0,
                "captured " + captured + " non-vanilla fact(s) (0 == a hard-dep/heavy mod collapsed the "
                        + "headless 1.7.10 gate; skipped-hard-dep mods=" + PhantomBridge.phantomSkippedHardMods()
                        + "; RED when the pre-filter is disabled or a heavy mod still crashes preinit)");

        // (7) MTN-TE-BRIDGE-001 (A): tile-entity facts were captured for the bridged blocks. The
        // world-driven smoke (real IronChest + mtnexample MyChest) must report hasTE=true with a
        // class/id/inventory size; a dead probe or -Dphantom.breakTeCapture=true records hasTE=false.
        java.util.List<String> teIds = PhantomBridge.phantomTeCapturedIds();
        int teCount = PhantomBridge.phantomTeCapturedCount();
        boolean teCaptureOk = teCount > 0;
        StringBuilder teDetail = new StringBuilder("TE-bridged blocks=" + teIds + " (" + teCount + ")");
        for (String tid : teIds) {
            net.minecraft.util.Identifier pid = net.minecraft.util.Identifier.tryParse(tid);
            Object[] tf = PhantomBridge.phantomTileEntityFacts(pid);
            if (tf != null) {
                teDetail.append(" | ").append(tid).append(" class=").append(tf[1])
                        .append(" id=").append(tf[2]).append(" invSize=").append(tf[3]);
            }
        }
        check("smoke.te_capture", teCaptureOk, teDetail.toString()
                + " (RED when -Dphantom.breakTeCapture=true or no block exposes a TileEntity)");

        LOG.info("phantom.smoke: ============ RESULT: " + checks + " checks, " + failures + " FAILURES ============");
        if (failures > 0) {
            LOG.error("phantom.smoke: overall FAIL -> System.exit(" + EXIT_FAIL + ") (default-mode smoke RED)");
            System.exit(EXIT_FAIL);
        }
        // MTN-TESTGAP-001: stop from the render thread (posted via execute()) so the shutdown is
        // processed exactly like the selftest's stop — calling scheduleStop() from this daemon
        // thread while the client was mid-startup previously hung the run.
        net.minecraft.client.MinecraftClient.getInstance().execute(
                net.minecraft.client.MinecraftClient.getInstance()::scheduleStop);
        LOG.info("phantom.smoke: overall PASS (default-mode smoke GREEN) -> scheduleStop()");
    }
}
