package example.phantom;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.MapColor;
import net.minecraft.block.ShapeContext;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.item.Item;
import net.minecraft.item.ItemGroup;
import net.minecraft.item.ItemGroups;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * TESTS-REAL-001 PART B — functional tests of the 1.21.1 proxy-registry bridge. Gated by
 * {@code -Dphantom.selftest=true} and runs inside the real runClient (title screen -> integrated
 * server "New World" -> assertions) because the creative tabs, worlds and registries the bridge
 * feeds are genuine 1.21.1 client/server objects.
 *
 * <p>Each {@link #check} records PASS/FAIL with an explicit "would fail if" reason and NO swallowed
 * exceptions: if an assertion body throws, the exception is printed and the check FAILs. After all
 * checks the process exits 0 (all PASS, scheduleStop) or 1 (any FAIL) — a nonzero exit makes
 * {@code ./gradlew runClient} fail, so a broken bridge is a red build.
 *
 * <p>The NBT bridge (1.7.10 NBTTag <-> 1.21.1 NbtElement) is deliberately NOT tested: the bridge
 * does not implement/forward NBT, so there is nothing to assert (documented, see reports/TESTS.md).
 */
public final class PhantomSelftest implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("phantom-selftest");
    private static final int EXIT_FAIL = 1;

    @Override
    public void onInitializeClient() {
        if (!Boolean.parseBoolean(System.getProperty("phantom.selftest", "false"))) return;
        // MTN-COMPAT-002-A BREAK-PROOF: -Dphantom.breakproof=true flips the IronChest assertions so
        // a run WITHOUT ironchest-1.7.10.jar in mods/ verifies that removing the mod removes its
        // 1.21.1 ids (and mtnexample stays). The normal run (breakproof unset) asserts presence.
        brokenMode = Boolean.parseBoolean(System.getProperty("phantom.breakproof", "false"));
        register();
    }

    private static boolean brokenMode = false;
    private static boolean vsyncOff = false;

    private static void register() {
        final long startMs = System.currentTimeMillis();
        final int[] phase = { 0 };
        final int[] tickInPhase = { 0 };
        LOG.info("phantom.selftest: armed (-Dphantom.selftest=true); waiting for TitleScreen");

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (tickInPhase[0] <= 2) {
                LOG.info("phantom.selftest: user.dir=" + new java.io.File(".").getAbsolutePath()
                        + " runDirectory=" + (mc.runDirectory == null ? "null" : mc.runDirectory.getAbsolutePath())
                        + " fabricGameDir=" + net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().toAbsolutePath()
                        + " tick=" + tickInPhase[0]);
            }
            if (phase[0] > 3) return;
            long elapsed = System.currentTimeMillis() - startMs;
            if (elapsed > 300_000L) {
                LOG.error("phantom.selftest: TIMEOUT after " + elapsed + "ms in phase " + phase[0] + " -> FAIL (exit " + EXIT_FAIL + ")");
                System.exit(EXIT_FAIL);
                return;
            }
            // MTN-GUI-001: disable the GLFW swap interval so the headless Xvfb GLX swap does not
            // block waiting for a vblank that Xvfb never delivers (blocked glfwSwapBuffers ~10s in).
            if (!vsyncOff) {
                try {
                    org.lwjgl.glfw.GLFW.glfwSwapInterval(0);
                    LOG.info("phantom.selftest: glfwSwapInterval(0) applied");
                } catch (Throwable t) {
                    LOG.warn("phantom.selftest: glfwSwapInterval failed: " + t);
                }
                vsyncOff = true;
            }
            tickInPhase[0]++;
            switch (phase[0]) {
                case 0: {
                    if (mc.currentScreen instanceof TitleScreen && mc.getOverlay() == null) {
                        LOG.info("phantom.selftest: title screen ready -> start(\"New World\")");
                        phase[0] = 1;
                        tickInPhase[0] = 0;
                        // MTN-LOGIC-005: the world must be CREATED, not opened: IntegratedServerLoader.start()
                        // is the LOAD path and throws on a session without level.dat (RecoverWorldScreen).
                        // createAndStart() writes level.dat and starts the integrated-server thread, which is
                        // exactly what a fresh per-run world (runDirectory=<gameDir>) needs.
                        try {
                            LOG.info("phantom.selftest: invoking integratedServerLoader.createAndStart(\"New World\")");
                            net.minecraft.server.integrated.IntegratedServerLoader loader =
                                    mc.createIntegratedServerLoader();
                            net.minecraft.resource.DataConfiguration dataConf =
                                    new net.minecraft.resource.DataConfiguration(
                                            new net.minecraft.resource.DataPackSettings(
                                                    java.util.List.of(), java.util.List.of()),
                                            net.minecraft.resource.featuretoggle.FeatureFlags.DEFAULT_ENABLED_FEATURES);
                            loader.createAndStart(
                                    "New World",
                                    new net.minecraft.world.level.LevelInfo(
                                            "New World", net.minecraft.world.GameMode.SURVIVAL,
                                            false, net.minecraft.world.Difficulty.NORMAL,
                                            true, new net.minecraft.world.GameRules(), dataConf),
                                    new net.minecraft.world.gen.GeneratorOptions(12345L, true, false),
                                    // TURN-35 latency + fidelity: drive the selftest's 1.21.1 world as a
                                    // SUPERFLAT world (same as the user's natural Superflat scenario). A
                                    // default (overworld) world makes far-chunk generation take seconds on
                                    // the server thread each time the harness places a chest at x~90-130,
                                    // surfacing as "Can't keep up ... 15-25s behind"; superflat gen is
                                    // near-instant, so the harness maps 1:1 to the user's fresh-Superflat
                                    // verification (and its natural negative-Y placement).
                                    regs -> regs.get(net.minecraft.registry.RegistryKeys.WORLD_PRESET)
                                            .get(net.minecraft.world.gen.WorldPresets.FLAT)
                                            .createDimensionsRegistryHolder(),
                                    null);
                            LOG.info("phantom.selftest: createAndStart() returned normally (server spawned; level.dat should be written)");
                        } catch (Throwable t) {
                            LOG.error("phantom.selftest: createAndStart() THREW", t);
                        }
                    }
                    break;
                }
                case 1: {
                    if (mc.player != null && mc.world != null && mc.interactionManager != null
                            && mc.getServer() != null && mc.getServer().getOverworld() != null) {
                        LOG.info("phantom.selftest: world ready at tick " + tickInPhase[0] + " -> running assertions");
                        phase[0] = 2;
                        tickInPhase[0] = 0;
                    } else if (tickInPhase[0] == 100 || tickInPhase[0] == 200 || tickInPhase[0] == 400 || tickInPhase[0] == 600) {
                        LOG.info("phantom.selftest: still waiting for world (tick " + tickInPhase[0]
                                + "; screen=" + (mc.currentScreen == null ? "null" : mc.currentScreen.getClass().getSimpleName())
                                + "; overlay=" + (mc.getOverlay() == null ? "null" : mc.getOverlay().getClass().getSimpleName())
                                + "; server=" + (mc.getServer() == null ? "null" : "set")
                                + "; world=" + (mc.world == null ? "null" : "set"));
                    }
                    break;
                }
                case 2: {
                    if (tickInPhase[0] == 20) {
                        runAll(mc);
                        // MTN-GUI-001: the 1.21.1 container GUI phase is multi-tick (packet-opened
                        // screen + a rendered frame + screenshots), so hand over to phase 3.
                        MtnGuiChecks.start(mc);
                        phase[0] = 3;
                        tickInPhase[0] = 0;
                    }
                    break;
                }
                case 3: {
                    int r = MtnGuiChecks.tick(mc, tickInPhase[0]);
                    if (r >= 0) { // 1 = done-ok, 0 = done-fail
                        if (r != 1) {
                            LOG.error("phantom.selftest: gui1211 state machine failed -> FAIL");
                            failures.add("gui1211 : state machine failed");
                        }
                        finish(mc);
                    } else if (tickInPhase[0] > 400) {
                        LOG.error("phantom.selftest: gui1211 phase TIMEOUT -> FAIL");
                        failures.add("gui1211 : timeout");
                        finish(mc);
                    }
                    break;
                }
                default: break;
            }
        });
    }

    // ---- assertion helpers -------------------------------------------------

    static final List<String> failures = new ArrayList<>();
    static int checks = 0;
    static int skipped = 0;

    static void check(String name, String wouldFailIf, boolean ok, String detail) {
        checks++;
        String status = ok ? "PASS" : "FAIL";
        LOG.info("phantom.selftest: [" + status + "] " + name + " — would fail if " + wouldFailIf + " — " + detail);
        if (!ok) failures.add(name + " : " + detail);
    }

    /** An honest skip: logged {@code [SKIP]}, NOT counted as a check, and never rendered as PASS. */
    static void skip(String name, String why) {
        skipped++;
        LOG.info("phantom.selftest: [SKIP] " + name + " — " + why);
    }

    /** Checker sink used by all MtnTeChecks phases: forwards checkE/skip to the selftest helpers. */
    static final MtnTeChecks.Checker CHECKER = new MtnTeChecks.Checker() {
        @Override
        public void checkE(String name, String wouldFailIf, java.util.function.BooleanSupplier body) {
            PhantomSelftest.checkE(name, wouldFailIf, body);
        }

        @Override
        public void skip(String name, String why) {
            PhantomSelftest.skip(name, why);
        }
    };

    /** Run a boolean assertion; if the body throws, print the exception and FAIL (no swallowing). */
    static void checkE(String name, String wouldFailIf, java.util.function.BooleanSupplier body) {
        try {
            check(name, wouldFailIf, body.getAsBoolean(), "computed ok");
        } catch (Throwable t) {
            checks++;
            LOG.info("phantom.selftest: [FAIL] " + name + " — would fail if " + wouldFailIf + " — threw "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
            LOG.info("phantom.selftest: exception stack for " + name, t);
            failures.add(name + " : threw " + t);
        }
    }

    // ---- the checks --------------------------------------------------------

    private static void runAll(MinecraftClient mc) {
        LOG.info("phantom.selftest: ===== assert (a) registry round-trip + block properties =====");
        Identifier myblock = Identifier.of("mtnexample", "myblock");
        Identifier mychest = Identifier.of("mtnexample", "mychest_block");
        Identifier myitem = Identifier.of("mtnexample", "myitem");
        Identifier icBlock = Identifier.of("ironchest", "blockironchest");

        // (a) registry membership + id round-trip
        checkE("registry.block.myblock", "the bridge did not register the myblock proxy block",
                () -> Registries.BLOCK.containsId(myblock));
        checkE("registry.block.mychest_block", "the bridge did not register the mychest_block proxy block",
                () -> Registries.BLOCK.containsId(mychest));
        checkE("registry.item.myitem", "the bridge did not register the myitem proxy item",
                () -> Registries.ITEM.containsId(myitem));
        checkE("registry.block.myblock.roundtrip", "the getId()/get(pid) pair does not round-trip (wrong registry entry)",
                () -> myblock.equals(Registries.BLOCK.getId(Registries.BLOCK.get(myblock))));
        checkE("registry.item.myitem.roundtrip", "the getId()/get(pid) pair does not round-trip (wrong registry entry)",
                () -> myitem.equals(Registries.ITEM.getId(Registries.ITEM.get(myitem))));

        // (a.2) MTN-COMPAT-002-A generic auto-bridge: every loaded 1.7.10 mod's registry content is
        // bridged under its own modid — mtnexample:* still present, and IronChest appears too.
        boolean icBlockPresent = hasAnyInNamespace(Registries.BLOCK, "ironchest");
        boolean icItemPresent = hasAnyInNamespace(Registries.ITEM, "ironchest");
        if (brokenMode) {
            // BREAK-PROOF: this run has NO ironchest jar in mods/ — its ids must be gone in 1.21.1.
            check("breakproof.ironchest.block_absent", "removing ironchest-1.7.10.jar from mods/ did NOT "
                            + "remove its 1.21.1 block ids (the bridge must follow the 1.7.10 registry)",
                    !icBlockPresent, "ironchest-namespace BLOCK ids present=" + namespaceIds(Registries.BLOCK, "ironchest"));
            check("breakproof.ironchest.item_absent", "removing ironchest-1.7.10.jar from mods/ did NOT "
                            + "remove its 1.21.1 item ids",
                    !icItemPresent, "ironchest-namespace ITEM ids present=" + namespaceIds(Registries.ITEM, "ironchest"));
            checkE("breakproof.mtnexample.still_present", "mtnexample must still be bridged when ironchest is removed",
                    () -> Registries.BLOCK.containsId(myblock) && Registries.ITEM.containsId(myitem));
        } else {
            check("registry.block.ironchest.namespace", "the generic 1.7.10 registry scan did not capture "
                            + "IronChest's block (only ExampleMod was bridged before MTN-COMPAT-002)",
                    icBlockPresent, "ironchest-namespace BLOCK ids=" + namespaceIds(Registries.BLOCK, "ironchest"));
            checkE("registry.block.ironchest.blockironchest", "the bridge did not register the IronChest block proxy",
                    () -> Registries.BLOCK.containsId(icBlock));
            checkE("registry.item.ironchest.blockironchest", "the BlockItem for the IronChest block was not bridged",
                    () -> Registries.ITEM.containsId(icBlock));
            check("registry.item.ironchest.upgrade", "no IronChest upgrade item was bridged",
                    icItemPresent, "ironchest-namespace ITEM ids=" + namespaceIds(Registries.ITEM, "ironchest"));
            checkE("registry.block.ironchest.roundtrip", "the getId()/get(pid) pair does not round-trip for the IronChest block",
                    () -> icBlock.equals(Registries.BLOCK.getId(Registries.BLOCK.get(icBlock))));
        }

        // (a) block properties — hardness/resistance/mapColor crossing the 1.7.10 -> 1.21.1 bridge
        Block bMy = Registries.BLOCK.get(myblock);
        Block bChest = Registries.BLOCK.get(mychest);
        checkE("block.myblock.hardness", "the hardness value from the 1.7.10 phantom mod was mapped/bridged wrong (expect 1.5)",
                () -> Math.abs(bMy.getHardness() - 1.5f) < 1e-4f);
        checkE("block.myblock.resistance", "the explosion-resistance value was mapped/bridged wrong (expect 6.0)",
                () -> Math.abs(bMy.getBlastResistance() - 6.0f) < 1e-3f);
        checkE("block.myblock.mapColor", "the 1.7.10 material (rock) was mapped to the wrong 1.21.1 MapColor (expect STONE_GRAY)",
                () -> bMy.getDefaultMapColor() == MapColor.STONE_GRAY);
        checkE("block.mychest_block.hardness", "the hardness value from the 1.7.10 phantom mod was mapped/bridged wrong (expect 2.5)",
                () -> Math.abs(bChest.getHardness() - 2.5f) < 1e-4f);
        checkE("block.mychest_block.resistance", "the explosion-resistance value was mapped/bridged wrong (expect 1.5)",
                () -> Math.abs(bChest.getBlastResistance() - 1.5f) < 1e-3f);
        checkE("block.mychest_block.mapColor", "the 1.7.10 material (wood) was mapped to the wrong 1.21.1 MapColor (expect OAK_TAN)",
                () -> bChest.getDefaultMapColor() == MapColor.OAK_TAN);

        // (b) creative tab materialisation (vanilla ItemGroups, no GUI opened)
        LOG.info("phantom.selftest: ===== assert (b) creative tabs =====");
        boolean updated = ItemGroups.updateDisplayContext(mc.player.networkHandler.getEnabledFeatures(),
                true, mc.world.getRegistryManager());
        check("tabs.updateDisplayContext", "ItemGroups.updateDisplayContext refused to run (no registry manager / world)",
                updated, "updateDisplayContext()=" + updated);

        RegistryKey<ItemGroup> kBuilding = ItemGroups.BUILDING_BLOCKS;
        RegistryKey<ItemGroup> kIngredients = ItemGroups.INGREDIENTS;
        ItemGroup building = Registries.ITEM_GROUP.get(kBuilding);
        ItemGroup ingredients = Registries.ITEM_GROUP.get(kIngredients);
        ItemGroup search = ItemGroups.getSearchGroup();
        checkE("tabs.building.geometry", "the 1.21.1 Building Blocks tab is no longer at column 0 / row TOP (vanilla layout regression)",
                () -> building.getColumn() == 0 && building.getRow() == ItemGroup.Row.TOP);
        checkE("tabs.ingredients.geometry", "the 1.21.1 Ingredients tab is no longer at column 3 / row BOTTOM (vanilla layout regression)",
                () -> ingredients.getColumn() == 3 && ingredients.getRow() == ItemGroup.Row.BOTTOM);
        checkE("tabs.search.geometry", "the 1.21.1 Search tab is no longer at column 6 / row TOP (vanilla layout regression)",
                () -> search.getColumn() == 6 && search.getRow() == ItemGroup.Row.TOP);

        checkE("tabs.building.contains_myblock",
                "the bridge's Building Blocks ItemGroupEvents listener is broken or not registered (PhantomBridge registerFabricProxies)",
                () -> containsId(building, myblock));
        checkE("tabs.building.contains_mychest_block",
                "the bridge's Building Blocks ItemGroupEvents listener is broken or not registered",
                () -> containsId(building, mychest));
        checkE("tabs.ingredients.contains_myitem",
                "the bridge's Ingredients ItemGroupEvents listener is broken or not registered",
                () -> containsId(ingredients, myitem));
        checkE("tabs.search.contains_all",
                "registered items do not surface in the Search tab (registry-level problem)",
                () -> containsId(search, myblock) && containsId(search, mychest) && containsId(search, myitem)
                        && (!icBlockPresent || containsId(search, icBlock)));

        // (c) world placement readback == expected id — authoritative SERVER world (no chat/network race)
        LOG.info("phantom.selftest: ===== assert (c) world placement readback =====");
        ServerWorld serverWorld = mc.getServer().getOverworld();
        float yawRad = (float) Math.toRadians(mc.player.getYaw());
        int dsx = Math.round(-(float) Math.sin(yawRad));
        int dsz = Math.round((float) Math.cos(yawRad));
        if (dsx == 0 && dsz == 0) dsz = 1;
        BlockPos base = mc.player.getBlockPos();
        int[] fwd = { 3, 5, 7 };
        String[] ids = { "mtnexample:myblock", "mtnexample:mychest_block", "mtnexample:mychest_block" };
        for (int i = 0; i < 3; i++) {
            BlockPos p = base.add(dsx * fwd[i], 0, dsz * fwd[i]);
            int topY = serverWorld.getTopY(Heightmap.Type.MOTION_BLOCKING, p.getX(), p.getZ());
            BlockPos at = new BlockPos(p.getX(), topY, p.getZ());
            final Identifier want = Identifier.of(ids[i]);
            final BlockPos target = at;
            checkE("world.placement[" + i + "]." + ids[i],
                    "the registered block could not be placed in the real world, or the placed block reads back a different id",
                    () -> {
                        Block blk = Registries.BLOCK.get(want);
                        serverWorld.setBlockState(target, blk.getDefaultState());
                        Identifier got = Registries.BLOCK.getId(serverWorld.getBlockState(target).getBlock());
                        return want.equals(got);
                    });
            // MTN-GUI-001: remove the probe blocks so the client never renders/meshes bridged proxy
            // blocks after runAll (the render hangs on the first frame that meshes them under Xvfb).
            serverWorld.setBlockState(target, net.minecraft.block.Blocks.AIR.getDefaultState());
        }

        // (d) main hand
        LOG.info("phantom.selftest: ===== assert (d) main hand =====");
        Item item = Registries.ITEM.get(myitem);
        mc.player.setStackInHand(Hand.MAIN_HAND, new ItemStack(item));
        ItemStack hand = mc.player.getMainHandStack();
        check("hand.myitem.id", "the item in the main hand is not the bridged mtnexample:myitem",
                !hand.isEmpty() && myitem.equals(Registries.ITEM.getId(hand.getItem()))
                        && hand.getItem() == item,
                "hand=" + Registries.ITEM.getId(hand.getItem()) + " x" + hand.getCount() + " empty=" + hand.isEmpty());

        // (te.3) proxy BE persists across chunk save -> reload
        MtnTeChecks.persistence(mc, CHECKER);

        // (te.4) NBT / ItemStack round-trip 1.7.10 <-> 1.21.1
        MtnTeChecks.nbtRoundTrip(mc, CHECKER);

        // (te.5) real 1.7.10 IronChest TE import -> proxy BE (skips honestly w/o a driven-world snapshot)
        MtnTeChecks.realTeImport(mc, CHECKER);

        // (te.6) right-click the proxy block -> vanilla container handler opened + closed
        MtnTeChecks.container(mc, CHECKER);

        // (te.7) MTN-LOGIC-001: 1.7.10 logic dispatch bridge — test that dispatch + sync work
        //        via a 1.21.1 proxy block placed in the integrated server.
        MtnTeChecks.logicDispatch(mc, CHECKER);

        // (te.8) MTN-LOGIC-002: player inventory diff & TE state sync — test that dispatch
        //        changes inventory and TE state, and that RED proofs work.
        MtnTeChecks.logicSync(mc, CHECKER);

        // (te.9) SUBTASK 3: 1.7.10 break drops -> 1.21.1 (TE-bridged iron chest + non-TE myblock),
        //        proxy TE cleared, no ghost. RED: -Dphantom.breakDrops=true.
        MtnTeChecks.drops(mc, CHECKER);

        // (te.10) SUBTASK 4: one end-to-end world-driven logic chain composing subtasks 1-3
        //        (upgrade consume -> tier persist -> break drops TE/non-TE -> final coherence).
        //        RED: -Dphantom.breakLogicSync / breakTeStateSync / breakDrops -> the mapped e2e check FAILs.
        MtnTeChecks.e2e(mc, CHECKER);

        // (te.11) SUBTASK 5: REAL 1.21.1 right-click path (ServerPlayerInteractionManager.useItemOn)
        //        -> dispatchOnUse (item-first; container skipped when handled; empty-hand still opens).
        //        RED: -Dphantom.breakRealClick=true -> e2e2.real_click.upgrade FAILs.
        MtnTeChecks.realClick(mc, CHECKER);

        // (v.) MTN-VISUAL-001: bridged localization + generated runtime-pack assets are RESOLVED, not
        // raw class/ids, and the pack is registered. RED: -Dphantom.breakLang / -Dphantom.breakAssets.
        LOG.info("phantom.selftest: ===== assert (v) localized names + generated assets =====");
        checkE("visual.lang_item_name", "the bridged mtnexample:myitem name is not localized ('My Item') "
                        + "(-Dphantom.breakLang RED proof)",
                () -> "My Item".equals(Registries.ITEM.get(Identifier.of("mtnexample", "myitem"))
                        .getName(new net.minecraft.item.ItemStack(
                                Registries.ITEM.get(Identifier.of("mtnexample", "myitem")))).getString()));
        checkE("visual.lang_block_item_name", "the bridged mtnexample:myblock BlockItem name is not localized "
                        + "'My Block'-style (-Dphantom.breakLang RED proof)",
                () -> {
                    String n = Registries.ITEM.get(Identifier.of("mtnexample", "myblock"))
                            .getName(new net.minecraft.item.ItemStack(
                                    Registries.ITEM.get(Identifier.of("mtnexample", "myblock")))).getString();
                    return n != null && !n.contains("mtnexample") && !n.contains("tile.") && n.contains(" ");
                });
        checkE("visual.lang_upgrade_name", "the bridged IronChest upgrade name is not localized "
                        + "'Iron to Gold Chest Upgrade' (-Dphantom.breakLang RED proof)",
                () -> "Iron to Gold Chest Upgrade".equals(Registries.ITEM.get(Identifier.of("ironchest", "irongoldupgrade"))
                        .getName(new net.minecraft.item.ItemStack(
                                Registries.ITEM.get(Identifier.of("ironchest", "irongoldupgrade")))).getString()));
        checkE("visual.lang_container_title", "the proxy container title is not the localized 'Iron Chest' "
                        + "(raw 'MTN TE ...' fallback regression) (-Dphantom.breakLang RED proof)",
                () -> "Iron Chest".equals(MtnProxyBlock.resolvedTitle("IronChest.IRON|cpw.mods.ironchest.TileEntityIronChest")));
        checkE("visual.assets_pack_installed", "the MTN generated resource pack is not registered/enabled on the client "
                        + "(-Dphantom.breakAssets/-Dphantom.breakPack RED proof)",
                () -> MtnVisual.packInstalled
                        && mc.getResourcePackManager().getEnabledIds().contains(MtnVisual.packName()));
        checkE("visual.assets_models_generated", "the generated item/block models are absent "
                        + "(-Dphantom.breakAssets RED proof)",
                () -> {
                    java.io.File root = MtnVisual.generatedResourcesDir().toFile();
                    return new java.io.File(root, "assets/mtnexample/models/item/myitem.json").isFile()
                            && new java.io.File(root, "assets/mtnexample/models/item/myblock.json").isFile()
                            && new java.io.File(root, "assets/ironchest/models/item/irongoldupgrade.json").isFile()
                            && new java.io.File(root, "assets/ironchest/models/block/blockironchest.json").isFile()
                            && new java.io.File(root, "assets/mtnexample/textures/item/myitem.png").isFile();
                });
        checkE("visual.texture_resolves", "not all extracted item/block textures resolve as atlas sprites "
                        + "from the loaded runtime pack (-Dphantom.breakAssets RED proof)",
                () -> {
                    net.minecraft.client.texture.SpriteAtlasTexture atlas = mc.getBakedModelManager().getAtlas(
                            net.minecraft.client.texture.SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE);
                    if (atlas == null) return false;
                    for (String[] t : BRIDGED_TEXTURES) {
                        net.minecraft.util.Identifier sid = net.minecraft.util.Identifier.of(t[0], t[1]);
                        if (atlas.getSprite(sid).getContents().getId().equals(net.minecraft.client.texture.MissingSprite.getMissingSpriteId())) {
                            LOG.error("phantom.selftest: missing bridged texture sprite " + sid
                                    + " resourcePresent=" + mc.getResourceManager().getResource(
                                    net.minecraft.util.Identifier.of(t[0], "textures/" + t[1] + ".png")).isPresent());
                            return false;
                        }
                    }
                    return true;
                });
        checkE("visual.models_resolve", "not all bridged item/block MODELS resolve in BakedModelManager "
                        + "(no missing model) (-Dphantom.breakAssets/-Dphantom.breakPack RED proof)",
                () -> {
                    net.minecraft.client.render.model.BakedModelManager bmm = mc.getBakedModelManager();
                    net.minecraft.client.render.model.BakedModel missing = bmm.getMissingModel();
                    if (missing == null) return false;
                    int resolvedCount = 0;
                    for (String[] m : BRIDGED_MODELS) {
                        net.minecraft.util.Identifier id = net.minecraft.util.Identifier.of(m[0], m[1]);
                        // 1) the generated model JSON must be present in the loaded ResourceManager
                        if (mc.getResourceManager().getResource(net.minecraft.util.Identifier.of(
                                m[0], "models/item/" + m[1] + ".json")).isEmpty()) {
                            LOG.error("phantom.selftest: bridged model JSON absent from ResourceManager: " + id);
                            return false;
                        }
                        // 2) it must bake to a real (non-missing) model with geometry
                        net.minecraft.client.render.model.BakedModel resolved = bmm.getModel(
                                net.minecraft.client.util.ModelIdentifier.ofInventoryVariant(id));
                        if (resolved == null || resolved == missing || !hasAnyQuad(resolved)) {
                            LOG.error("phantom.selftest: missing/empty bridged item model " + id);
                            return false;
                        }
                        // 3) its baked quads must reference a real atlas sprite (not the missing sprite)
                        if (!hasRealSprite(resolved)) {
                            LOG.error("phantom.selftest: bridged item model has missing texture " + id);
                            return false;
                        }
                        resolvedCount++;
                    }
                    // the 3 bridged blockstates must also bake to real block models with real sprites
                    net.minecraft.client.render.block.BlockModels bms = bmm.getBlockModels();
                    for (String[] b : BRIDGED_BLOCKS) {
                        if (mc.getResourceManager().getResource(net.minecraft.util.Identifier.of(
                                b[0], "blockstates/" + b[1] + ".json")).isEmpty()) {
                            LOG.error("phantom.selftest: bridged blockstate absent from ResourceManager: " + b[0] + ":" + b[1]);
                            return false;
                        }
                        net.minecraft.block.Block blk = net.minecraft.registry.Registries.BLOCK.get(
                                net.minecraft.util.Identifier.of(b[0], b[1]));
                        net.minecraft.client.render.model.BakedModel bm = bms.getModel(blk.getDefaultState());
                        if (bm == null || bm == missing) {
                            LOG.error("phantom.selftest: missing/empty bridged blockstate model " + b[0] + ":" + b[1]);
                            return false;
                        }
                        // MTN-RENDER-001: a tiered chest proxy blockstate deliberately bakes to an
                        // EMPTY model (geometry comes from the MtnChestRenderer BER); require a real
                        // particle sprite there and a real-sprite quad model for everything else.
                        boolean emptyChestProxy = (blk instanceof MtnProxyBlock pb && !pb.getChestTier().isEmpty());
                        if (emptyChestProxy) {
                            if (hasAnyQuad(bm)) {
                                LOG.error("phantom.selftest: chest proxy blockstate still has cube geometry " + b[0] + ":" + b[1]);
                                return false;
                            }
                            net.minecraft.client.texture.Sprite ps = bm.getParticleSprite();
                            if (ps == null || ps.getContents() == null
                                    || ps.getContents().getId().equals(net.minecraft.client.texture.MissingSprite.getMissingSpriteId())) {
                                LOG.error("phantom.selftest: chest proxy empty model has missing particle sprite " + b[0] + ":" + b[1]);
                                return false;
                            }
                        } else if (!hasAnyQuad(bm) || !hasRealSprite(bm)) {
                            LOG.error("phantom.selftest: missing/empty bridged blockstate model " + b[0] + ":" + b[1]);
                            return false;
                        }
                    }
                    LOG.info("phantom.selftest: bridged models resolved " + resolvedCount + "/" + BRIDGED_MODELS.length
                            + " item models + " + BRIDGED_BLOCKS.length + "/" + BRIDGED_BLOCKS.length + " blockstate models");
                    return true;
                });
        checkE("visual.pack_format_1211", "pack.mcmeta is not the 1.21.1 client_resources pack (pack_format 34) "
                        + "(-Dphantom.breakAssets RED proof)",
                () -> {
                    try {
                        String meta = new String(java.nio.file.Files.readAllBytes(
                                MtnVisual.generatedResourcesDir().resolve("pack.mcmeta")), java.nio.charset.StandardCharsets.UTF_8);
                        return meta.contains("\"pack_format\":34") && meta.contains("client_resources");
                    } catch (Throwable t) { return false; }
                });

        // MTN-RENDER-001: real chest BER rendering checks (tier texture extraction, BER registration,
        // empty blockstate model, geometry scale, facing rotation, animated lid).
        runRenderChecks(mc);

        // MTN-GUI-001: synchronous checks are done; the multi-tick 1.21.1 GUI phase is driven from
        // the tick handler's phase 3 (MtnGuiChecks.start/tick + finish()).
    }

    // ===================== MTN-RENDER-001: chest BER rendering checks =====================

    /** Spy {@link net.minecraft.client.render.VertexConsumer} that records every transformed vertex position. */
    private static final class SpyVC implements net.minecraft.client.render.VertexConsumer {
        final List<float[]> positions = new ArrayList<>();
        net.minecraft.client.render.RenderLayer layer;
        int lightU = -1, lightV = -1, packed = -1;
        // The vanilla ModelPart path calls the full vertex(...) default, which delegates to vertex(float,float,float).
        @Override public net.minecraft.client.render.VertexConsumer vertex(float x, float y, float z) {
            positions.add(new float[]{x, y, z});
            return this;
        }
        @Override public net.minecraft.client.render.VertexConsumer color(int r, int g, int b, int a) { return this; }
        @Override public net.minecraft.client.render.VertexConsumer texture(float u, float v) { return this; }
        @Override public net.minecraft.client.render.VertexConsumer overlay(int u, int v) { return this; }
        @Override public net.minecraft.client.render.VertexConsumer light(int packed) {
            this.packed = packed;
            this.lightU = packed & 0xFFFF;
            this.lightV = (packed >>> 16) & 0xFFFF;
            return this;
        }
        @Override public net.minecraft.client.render.VertexConsumer light(int u, int v) {
            this.lightU = u;
            this.lightV = v;
            this.packed = ((v & 0xFFFF) << 16) | (u & 0xFFFF);
            return this;
        }
        /** Sky light is bits 4-7 of the high (v) light word. */
        int skyLight() { return (lightV >> 4) & 0xF; }
        /** Block light is bits 4-7 of the low (u) light word. */
        int blockLight() { return (lightU >> 4) & 0xF; }
        @Override public net.minecraft.client.render.VertexConsumer normal(float x, float y, float z) { return this; }
    }

    private static net.minecraft.client.render.VertexConsumerProvider spyProvider(SpyVC spy) {
        return layer -> { spy.layer = layer; return spy; };
    }

    private static boolean unitBounds(SpyVC spy, float lo, float hi) {
        if (spy.positions.size() < 48) return false;
        for (float[] p : spy.positions) {
            for (int i = 0; i < 3; i++) {
                if (p[i] < lo || p[i] > hi) return false;
            }
        }
        return true;
    }

    private static float[] bounds(SpyVC spy) {
        float[] b = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
        for (float[] p : spy.positions) {
            for (int i = 0; i < 3; i++) {
                if (p[i] < b[i]) b[i] = p[i];
                if (p[i] > b[3 + i]) b[3 + i] = p[i];
            }
        }
        return b;
    }

    private static boolean samePositions(SpyVC a, SpyVC b) {
        if (a.positions.size() != b.positions.size()) return false;
        for (int i = 0; i < a.positions.size(); i++) {
            float[] p = a.positions.get(i), q = b.positions.get(i);
            if (Math.abs(p[0] - q[0]) > 1e-4f || Math.abs(p[1] - q[1]) > 1e-4f || Math.abs(p[2] - q[2]) > 1e-4f) return false;
        }
        return true;
    }

    private static boolean maxDelta(SpyVC a, SpyVC b, double min) {
        if (a.positions.size() != b.positions.size() || a.positions.isEmpty()) return false;
        double m = 0.0;
        for (int i = 0; i < a.positions.size(); i++) {
            float[] p = a.positions.get(i), q = b.positions.get(i);
            for (int k = 0; k < 3; k++) m = Math.max(m, Math.abs(p[k] - q[k]));
        }
        return m > min;
    }

    private static MtnProxyBlockEntity renderTestBe(MtnProxyBlock chest, net.minecraft.util.math.Direction facing) {
        return renderTestBe(chest, facing, null, new BlockPos(0, 64, 0));
    }

    /** MTN-RENDER-003-FIX: BE placed in a real world (for real-lightmap checks: the BER must use
     *  WorldRenderer.getLightmapCoordinates at the BE's position, including a legitimate 0). */
    private static MtnProxyBlockEntity renderTestBe(MtnProxyBlock chest, net.minecraft.util.math.Direction facing,
                                                    net.minecraft.world.World world, BlockPos pos) {
        BlockState st = chest.getDefaultState().with(MtnProxyBlock.FACING, facing);
        MtnProxyBlockEntity be = new MtnProxyBlockEntity(PhantomBridge.teProxyBlockEntityType(), pos, st, 27,
                "IronChest.IRON|cpw.mods.ironchest.TileEntityIronChest");
        if (world != null) be.setWorld(world);
        return be;
    }

    /** Find a loaded world position whose real lightmap is non-zero (for world-lightmap checks). */
    private static BlockPos findLoadedLitPos(MinecraftClient mc) {
        if (mc == null || mc.player == null || mc.world == null) return null;
        net.minecraft.world.World w = mc.world;
        int px = mc.player.getBlockX(), py = mc.player.getBlockY(), pz = mc.player.getBlockZ();
        for (int dx = 0; dx <= 2; dx++) {
            for (int dz = 0; dz <= 2; dz++) {
                for (int dy = 0; dy <= 24; dy++) {
                    int x = px + dx, y = py + dy, z = pz + dz;
                    if (y < w.getBottomY() || y > w.getTopY()) continue;
                    BlockPos p = new BlockPos(x, y, z);
                    if (w.getChunkManager().getChunk(x >> 4, z >> 4,
                            net.minecraft.world.chunk.ChunkStatus.FULL, false) == null) continue;
                    int lm = net.minecraft.client.render.WorldRenderer.getLightmapCoordinates(w, p);
                    if (lm != 0) {
                        LOG.info("phantom.selftest: lit world pos=" + p + " chunkLoaded=true lightmap=0x"
                                + Integer.toHexString(lm) + " sky="
                                + w.getLightLevel(net.minecraft.world.LightType.SKY, p) + " block="
                                + w.getLightLevel(net.minecraft.world.LightType.BLOCK, p));
                        return p;
                    }
                }
            }
        }
        return null;
    }

    /** Find a loaded world position whose real lightmap is legitimately 0 (dark / unlit). */
    private static BlockPos findLoadedDarkPos(MinecraftClient mc) {
        if (mc == null || mc.player == null || mc.world == null) return null;
        net.minecraft.world.World w = mc.world;
        int px = mc.player.getBlockX(), pz = mc.player.getBlockZ();
        int bottom = w.getBottomY();
        for (int dx = 0; dx <= 4; dx++) {
            for (int dz = 0; dz <= 4; dz++) {
                for (int y = bottom + 1; y <= Math.min(bottom + 16, w.getTopY()); y++) {
                    int x = px + dx, z = pz + dz;
                    BlockPos p = new BlockPos(x, y, z);
                    if (w.getChunkManager().getChunk(x >> 4, z >> 4,
                            net.minecraft.world.chunk.ChunkStatus.FULL, false) == null) continue;
                    int sky = w.getLightLevel(net.minecraft.world.LightType.SKY, p);
                    int blk = w.getLightLevel(net.minecraft.world.LightType.BLOCK, p);
                    int lum = w.getBlockState(p).getLuminance();
                    int lm = net.minecraft.client.render.WorldRenderer.getLightmapCoordinates(w, p);
                    if (lm == 0 && sky == 0 && blk == 0 && lum == 0) {
                        LOG.info("phantom.selftest: dark world pos=" + p + " chunkLoaded=true sky=0 block=0 "
                                + "luminance=0 lightmap=0x0 (valid dark position)");
                        return p;
                    }
                }
            }
        }
        return null;
    }

    private static boolean isIronChestTexture(String path) {
        try {
            java.nio.file.Path gen = MtnVisual.generatedResourcesDir().resolve("assets/ironchest/textures/" + path);
            if (!java.nio.file.Files.isRegularFile(gen)) return false;
            byte[] genBytes = java.nio.file.Files.readAllBytes(gen);
            java.nio.file.Path[] jars = {
                    java.nio.file.Paths.get("mods/ironchest-1.7.10.jar"),
                    java.nio.file.Paths.get("run/mods/ironchest-1.7.10.jar"),
                    java.nio.file.Paths.get("../MTN-dist/mods/ironchest-1.7.10.jar"),
                    java.nio.file.Paths.get("../../MTN-dist/mods/ironchest-1.7.10.jar"),
            };
            for (java.nio.file.Path jp : jars) {
                if (!java.nio.file.Files.isRegularFile(jp)) continue;
                try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jp.toFile())) {
                    java.util.jar.JarEntry e = jf.getJarEntry("assets/ironchest/textures/model/ironchest.png");
                    if (e == null) continue;
                    try (java.io.InputStream in = jf.getInputStream(e)) {
                        byte[] src = in.readAllBytes();
                        if (java.util.Arrays.equals(src, genBytes)) return true;
                    }
                }
            }
            return false; // generated copy exists but no source jar was found to compare against
        } catch (Throwable t) {
            LOG.error("phantom.selftest: isIronChestTexture threw " + t);
            return false;
        }
    }

    private static void runRenderChecks(MinecraftClient mc) {
        final Block blk = Registries.BLOCK.get(Identifier.of("ironchest", "blockironchest"));
        final MtnProxyBlock chest = blk instanceof MtnProxyBlock ? (MtnProxyBlock) blk : null;
        checkE("render.chest_texture_extracted", "the IronChest tier texture model/ironchest.png was not copied to "
                        + "assets/ironchest/textures/model/ironchest.png byte-identically "
                        + "(-Dphantom.breakChestTexture=true RED proof)",
                () -> isIronChestTexture("model/ironchest.png"));
        // MTN-RENDER-003-FIX: the BER must resolve the REAL tier texture path (textures/model/
        // <tier>chest.png, NOT the vanilla-style textures/entity/chest/<tier>.png) and the resource
        // must be present in the loaded resource manager / texture manager.
        checkE("render.chest_texture_resolves", "the BER resolves a non-existent tier texture path "
                        + "(e.g. textures/entity/chest/iron.png instead of textures/model/ironchest.png) "
                        + "or the resolved resource is not present (-Dphantom.breakChestTexturePath=true RED proof)",
                () -> {
                    if (chest == null) return false;
                    BlockState st = chest.getDefaultState().with(MtnProxyBlock.FACING,
                            net.minecraft.util.math.Direction.NORTH);
                    MtnProxyBlockEntity be = renderTestBe(chest, net.minecraft.util.math.Direction.NORTH);
                    String tier = be.getChestTier();
                    Identifier tex = MtnChestRenderer.textureId(st, tier);
                    Identifier expected = Identifier.of("ironchest", "textures/model/ironchest.png");
                    boolean idOk = expected.equals(tex);
                    boolean resPresent = false;
                    boolean texLoaded = false;
                    try {
                        resPresent = tex != null && mc.getResourceManager().getResource(tex).isPresent();
                        if (tex != null) {
                            net.minecraft.client.texture.AbstractTexture t = mc.getTextureManager().getTexture(tex);
                            texLoaded = t != null
                                    && t != net.minecraft.client.texture.MissingSprite.getMissingSpriteTexture();
                        }
                    } catch (Throwable t) {
                        LOG.error("phantom.selftest: texture resolution lookup threw " + t);
                    }
                    java.nio.file.Path stale = MtnVisual.generatedResourcesDir()
                            .resolve("assets/ironchest/textures/entity/chest/iron.png");
                    boolean staleAbsent = !java.nio.file.Files.exists(stale);
                    LOG.info("phantom.selftest: BER tier='" + tier + "' texture=" + tex + " expected=" + expected
                            + " idOk=" + idOk + " resourcePresent=" + resPresent + " textureLoaded=" + texLoaded
                            + " staleEntityChestAbsent=" + staleAbsent);
                    return idOk && resPresent && texLoaded && staleAbsent;
                });
        checkE("render.chest_ber_registered", "the proxy BlockEntityType does not render through MtnChestRenderer "
                        + "(-Dphantom.breakChestRenderer=true RED proof)",
                () -> {
                    if (chest == null) return false;
                    MtnProxyBlockEntity be = renderTestBe(chest, net.minecraft.util.math.Direction.NORTH);
                    try {
                        return mc.getBlockEntityRenderDispatcher().get(be) instanceof MtnChestRenderer;
                    } catch (Throwable t) {
                        LOG.error("phantom.selftest: BER dispatcher lookup threw " + t);
                        return false;
                    }
                });
        checkE("render.chest_model_empty", "the chest proxy blockstate does not bake to an empty model "
                        + "with a real particle sprite (-Dphantom.breakChestScale=true RED proof)",
                () -> {
                    if (chest == null) return false;
                    BlockState st = chest.getDefaultState().with(MtnProxyBlock.FACING, net.minecraft.util.math.Direction.NORTH);
                    net.minecraft.client.render.model.BakedModel bm = mc.getBakedModelManager().getBlockModels().getModel(st);
                    if (bm == null || bm == mc.getBakedModelManager().getMissingModel()) return false;
                    if (hasAnyQuad(bm)) return false;
                    net.minecraft.client.texture.Sprite ps = bm.getParticleSprite();
                    return ps != null && ps.getContents() != null
                            && !ps.getContents().getId().equals(net.minecraft.client.texture.MissingSprite.getMissingSpriteId());
                });
        checkE("render.chest_geometry_scale", "the BER chest geometry is not a unit-sized chest model (bounds/spans) "
                        + "(-Dphantom.breakChestScale=true RED proof)",
                () -> {
                    if (chest == null) return false;
                    MtnProxyBlockEntity be = renderTestBe(chest, net.minecraft.util.math.Direction.NORTH);
                    try {
                        SpyVC spy = new SpyVC();
                        new MtnChestRenderer().render(be, 0.0f, new MatrixStack(), spyProvider(spy), 0xF000F0, 0);
                        if (spy.layer == null || !(spy.layer instanceof net.minecraft.client.render.RenderLayer.MultiPhase)) {
                            // still validate geometry even if layer introspection changes
                            LOG.warn("phantom.selftest: BER layer is not a MultiPhase RenderLayer: " + spy.layer);
                        }
                        if (spy.positions.size() < 48) return false;
                        float[] b = bounds(spy);
                        boolean ok = unitBounds(spy, -0.05f, 1.05f);
                        float ex = b[3] - b[0], ey = b[4] - b[1], ez = b[5] - b[2];
                        boolean spans = ex >= 0.4f && ex <= 1.05f && ey >= 0.3f && ey <= 1.05f && ez >= 0.4f && ez <= 1.05f;
                        if (!ok || !spans) {
                            LOG.error("phantom.selftest: BER chest bounds x[" + b[0] + "," + b[3] + "] y[" + b[1] + "," + b[4]
                                    + "] z[" + b[2] + "," + b[5] + "] verts=" + spy.positions.size());
                        }
                        return ok && spans;
                    } catch (Throwable t) {
                        LOG.error("phantom.selftest: BER geometry render threw " + t);
                        return false;
                    }
                });
        checkE("render.chest_facing", "the BER ignores the block FACING state (north and east renders are identical) "
                        + "(-Dphantom.breakChestFacing=true RED proof)",
                () -> {
                    if (chest == null) return false;
                    try {
                        MtnProxyBlockEntity n = renderTestBe(chest, net.minecraft.util.math.Direction.NORTH);
                        MtnProxyBlockEntity e = renderTestBe(chest, net.minecraft.util.math.Direction.EAST);
                        SpyVC sn = new SpyVC(), se = new SpyVC();
                        new MtnChestRenderer().render(n, 0.0f, new MatrixStack(), spyProvider(sn), 0xF000F0, 0);
                        new MtnChestRenderer().render(e, 0.0f, new MatrixStack(), spyProvider(se), 0xF000F0, 0);
                        if (!unitBounds(sn, -0.05f, 1.05f) || !unitBounds(se, -0.05f, 1.05f)) return false;
                        return !samePositions(sn, se) && maxDelta(sn, se, 0.05);
                    } catch (Throwable t) {
                        LOG.error("phantom.selftest: BER facing render threw " + t);
                        return false;
                    }
                });
        checkE("render.chest_lid", "the BER chest lid does not animate open/closed from the synced block event / "
                        + "LidOpenable progress (-Dphantom.breakChestLid=true RED proof)",
                () -> {
                    if (chest == null) return false;
                    try {
                        MtnProxyBlockEntity be = renderTestBe(chest, net.minecraft.util.math.Direction.NORTH);
                        SpyVC closed = new SpyVC();
                        new MtnChestRenderer().render(be, 0.0f, new MatrixStack(), spyProvider(closed), 0xF000F0, 0);
                        if (be.getAnimationProgress(0.0f) > 0.05f) {
                            LOG.error("phantom.selftest: fresh BE lid progress not closed: " + be.getAnimationProgress(0.0f));
                            return false;
                        }
                        if (!be.onSyncedBlockEvent(1, 1)) {
                            LOG.error("phantom.selftest: onSyncedBlockEvent(1,1) returned false");
                            return false;
                        }
                        for (int i = 0; i < 12; i++) be.stepLid();
                        float openProgress = be.getAnimationProgress(1.0f);
                        if (openProgress < 0.4f) {
                            LOG.error("phantom.selftest: lid progress after 12 ticks = " + openProgress);
                            return false;
                        }
                        SpyVC open = new SpyVC();
                        new MtnChestRenderer().render(be, 1.0f, new MatrixStack(), spyProvider(open), 0xF000F0, 0);
                        if (closed.positions.size() != open.positions.size()) {
                            LOG.error("phantom.selftest: lid vertex count changed " + closed.positions.size() + " -> " + open.positions.size());
                            return false;
                        }
                        // closed chest fills the unit block; an open lid legitimately swings above it
                        if (!unitBounds(closed, -0.05f, 1.05f)) {
                            float[] cb = bounds(closed);
                            LOG.error("phantom.selftest: closed bounds x[" + cb[0] + "," + cb[3] + "] y[" + cb[1] + "," + cb[4] + "] z[" + cb[2] + "," + cb[5] + "] verts=" + closed.positions.size());
                            return false;
                        }
                        float[] ob = bounds(open);
                        // the vanilla lid model is 5px tall + 1px overhang and pivots at the back,
                        // so its open-position bounds legitimately exceed the unit cube in y/z
                        if (ob[0] < -0.05f || ob[3] > 1.05f || ob[2] < -0.05f || ob[5] > 1.4f
                                || ob[1] < -0.05f || ob[4] > 1.65f) {
                            LOG.error("phantom.selftest: open lid bounds out of range x[" + ob[0] + "," + ob[3]
                                    + "] y[" + ob[1] + "," + ob[4] + "] z[" + ob[2] + "," + ob[5] + "]");
                            return false;
                        }
                        double lidDelta = 0.0;
                        for (int i = 0; i < open.positions.size(); i++) {
                            float[] p = closed.positions.get(i), q = open.positions.get(i);
                            if (q[1] > 0.55f) lidDelta = Math.max(lidDelta, Math.abs(q[2] - p[2]) + Math.abs(q[1] - p[1]));
                        }
                        if (lidDelta < 0.05) {
                            LOG.error("phantom.selftest: lid vertex delta too small: " + lidDelta);
                            return false;
                        }
                        if (!be.onSyncedBlockEvent(1, 0)) return false;
                        for (int i = 0; i < 12; i++) be.stepLid();
                        float closedProgress = be.getAnimationProgress(1.0f);
                        if (closedProgress > 0.1f) {
                            LOG.error("phantom.selftest: lid progress after close = " + closedProgress);
                            return false;
                        }
                        return true;
                    } catch (Throwable t) {
                        LOG.error("phantom.selftest: BER lid render threw " + t);
                        return false;
                    }
                });
        // MTN-RENDER-002: captured bounds + outline shape check (PASS normally, FAIL with break)
        checkE("render.chest_hitbox_bounds", "the proxy block outline shape does not match the captured "
                        + "1.7.10 bounds (full-cube fallback only when capture missing)",
                () -> {
                    if (chest == null) return false;
                    float[] b = chest.getBounds();
                    BlockState st = chest.getDefaultState().with(MtnProxyBlock.FACING, net.minecraft.util.math.Direction.NORTH);
                    VoxelShape shape = chest.getOutlineShape(st, null, new BlockPos(0, 0, 0), ShapeContext.absent());
                    net.minecraft.util.math.Box box = shape.getBoundingBox();
                    float minX = (float) box.minX, maxX = (float) box.maxX, minY = (float) box.minY,
                            maxY = (float) box.maxY, minZ = (float) box.minZ, maxZ = (float) box.maxZ;
                    float tol = 0.01f;
                    boolean ok = Math.abs(minX - b[0]) < tol && Math.abs(maxX - b[1]) < tol
                            && Math.abs(minY - b[2]) < tol && Math.abs(maxY - b[3]) < tol
                            && Math.abs(minZ - b[4]) < tol && Math.abs(maxZ - b[5]) < tol;
                    if (!ok) {
                        LOG.error("phantom.selftest: outline shape bounds "
                                + minX + "," + maxX + "," + minY + "," + maxY
                                + "," + minZ + "," + maxZ
                                + " do not match captured bounds " + java.util.Arrays.toString(b));
                        return false;
                    }
                    LOG.info("phantom.selftest: proxy hitbox from captured bounds "
                            + java.util.Arrays.toString(b) + " OK");
                    return true;
                });
        // MTN-RENDER-002/003-FIX: BER dispatcher-light check (no world -> preserves dispatcher light).
        // The old check compared only the low light word; now both words are captured as a packed value.
        checkE("render.chest_lighting", "the BER does not preserve the dispatcher lightmap for a detached BE "
                        + "(flat dark) (-Dphantom.breakChestLight=true RED proof)",
                () -> {
                    if (chest == null) return false;
                    MtnProxyBlockEntity be = renderTestBe(chest, net.minecraft.util.math.Direction.NORTH);
                    try {
                        SpyVC spy = new SpyVC();
                        new MtnChestRenderer().render(be, 0.0f, new MatrixStack(),
                                spyProvider(spy), 0xF000F0, 0);
                        LOG.info("phantom.selftest: BER detached light packed=0x" + Integer.toHexString(spy.packed)
                                + " u=0x" + Integer.toHexString(spy.lightU) + " v=0x" + Integer.toHexString(spy.lightV)
                                + " sky=" + spy.skyLight() + " block=" + spy.blockLight());
                        if (spy.packed != 0xF000F0) {
                            LOG.error("phantom.selftest: BER detached lightmap=0x" + Integer.toHexString(spy.packed)
                                    + " != dispatcher 0xF000F0");
                            return false;
                        }
                        if (spy.skyLight() != 15 || spy.blockLight() != 15) {
                            LOG.error("phantom.selftest: BER detached sky/block light = " + spy.skyLight() + "/"
                                    + spy.blockLight() + " (expected 15/15)");
                            return false;
                        }
                        return true;
                    } catch (Throwable t) {
                        LOG.error("phantom.selftest: BER lighting render threw " + t);
                        return false;
                    }
                });
        // MTN-RENDER-003-FIX: world-placed BE must use the real WorldRenderer lightmap at its pos.
        checkE("render.chest_world_lightmap", "the BER does not use the real world lightmap coordinates at the "
                        + "BE position (expected non-zero lightmap) (-Dphantom.breakChestLight=true RED proof)",
                () -> {
                    if (chest == null) return false;
                    BlockPos pos = findLoadedLitPos(mc);
                    if (pos == null) {
                        LOG.error("phantom.selftest: no loaded lit world position found");
                        return false;
                    }
                    int expected = net.minecraft.client.render.WorldRenderer.getLightmapCoordinates(mc.world, pos);
                    if (expected == 0) {
                        LOG.error("phantom.selftest: selected lit pos " + pos + " has lightmap 0");
                        return false;
                    }
                    MtnProxyBlockEntity be = renderTestBe(chest, net.minecraft.util.math.Direction.NORTH,
                            mc.world, pos);
                    int sky = mc.world.getLightLevel(net.minecraft.world.LightType.SKY, pos);
                    int blockLv = mc.world.getLightLevel(net.minecraft.world.LightType.BLOCK, pos);
                    SpyVC spy = new SpyVC();
                    new MtnChestRenderer().render(be, 0.0f, new MatrixStack(), spyProvider(spy), 0xF000F0, 0);
                    LOG.info("phantom.selftest: BER world lit pos=" + pos + " expected=0x"
                            + Integer.toHexString(expected) + " got=0x" + Integer.toHexString(spy.packed)
                            + " sky=" + sky + " block=" + blockLv + " spySky=" + spy.skyLight()
                            + " spyBlock=" + spy.blockLight());
                    if (spy.packed != expected) {
                        LOG.error("phantom.selftest: BER world lightmap mismatch expected=0x"
                                + Integer.toHexString(expected) + " got=0x" + Integer.toHexString(spy.packed));
                        return false;
                    }
                    return true;
                });
        // MTN-RENDER-003-FIX: a legitimately dark loaded position (lightmap 0) must stay 0; the old
        // 0xF00000 sky-light fallback fabricated lit rendering for genuinely dark chests.
        checkE("render.chest_dark_no_fallback", "the BER fabricates sky light (0xF00000) at a legitimately dark "
                        + "loaded position whose real lightmap is 0",
                () -> {
                    if (chest == null) return false;
                    BlockPos pos = findLoadedDarkPos(mc);
                    if (pos == null) {
                        LOG.error("phantom.selftest: no loaded dark world position found");
                        return false;
                    }
                    int expected = net.minecraft.client.render.WorldRenderer.getLightmapCoordinates(mc.world, pos);
                    MtnProxyBlockEntity be = renderTestBe(chest, net.minecraft.util.math.Direction.NORTH,
                            mc.world, pos);
                    SpyVC spy = new SpyVC();
                    new MtnChestRenderer().render(be, 0.0f, new MatrixStack(), spyProvider(spy), 0xF000F0, 0);
                    LOG.info("phantom.selftest: BER world dark pos=" + pos + " expected=0x"
                            + Integer.toHexString(expected) + " got=0x" + Integer.toHexString(spy.packed)
                            + " spySky=" + spy.skyLight() + " spyBlock=" + spy.blockLight()
                            + " (no-fallback check: old code would force 0xF00000 here)");
                    if (expected != 0) {
                        LOG.error("phantom.selftest: selected dark pos " + pos + " lightmap not 0: 0x"
                                + Integer.toHexString(expected));
                        return false;
                    }
                    if (spy.packed != 0) {
                        LOG.error("phantom.selftest: BER fabricated light at dark pos: got=0x"
                                + Integer.toHexString(spy.packed) + " expected=0");
                        return false;
                    }
                    return true;
                });
        // RED proof 1: set breakChestBounds → hitbox test FAILS, then restore → PASS
        checkE("render.chest_bounds_red", "RED proof: breakChestBounds did not force getBounds()→full-cube",
                () -> {
                    if (chest == null) return false;
                    String old = System.getProperty("phantom.breakChestBounds");
                    System.setProperty("phantom.breakChestBounds", "true");
                    try {
                        float[] b = chest.getBounds();
                        // Verify getBounds() returns full cube (the RED proof mechanism)
                        boolean forced = b[0] == 0.0f && b[1] == 1.0f && b[2] == 0.0f
                                && b[3] == 1.0f && b[4] == 0.0f && b[5] == 1.0f;
                        if (!forced) {
                            LOG.error("phantom.selftest: RED proof getBounds() not forced to full cube: "
                                    + java.util.Arrays.toString(b));
                            return false;
                        }
                        LOG.info("phantom.selftest: RED proof getBounds() forced to full cube PASS");
                    } finally {
                        System.clearProperty("phantom.breakChestBounds");  // always clear
                        if (old != null) System.setProperty("phantom.breakChestBounds", old);
                    }
                    return true;
                });
        // RED proof 2: set breakChestLight -> BER lightmap forced to 0 -> FAIL, then restore -> real
        // world lightmap -> PASS. Uses a world-placed BE so the restore leg proves the real world
        // lightmap is restored (works even when the harness itself was launched with break=true).
        checkE("render.chest_lighting_red", "RED proof: breakChestLight did not cause lighting FAIL then restore PASS",
                () -> {
                    if (chest == null) return false;
                    BlockPos pos = findLoadedLitPos(mc);
                    if (pos == null) {
                        LOG.error("phantom.selftest: no loaded lit world position found for RED proof");
                        return false;
                    }
                    int expected = net.minecraft.client.render.WorldRenderer.getLightmapCoordinates(mc.world, pos);
                    if (expected == 0) {
                        LOG.error("phantom.selftest: RED proof lit pos " + pos + " has lightmap 0");
                        return false;
                    }
                    MtnProxyBlockEntity be = renderTestBe(chest, net.minecraft.util.math.Direction.NORTH,
                            mc.world, pos);
                    String old = System.getProperty("phantom.breakChestLight");
                    try {
                        System.setProperty("phantom.breakChestLight", "true");
                        // Render with break=true -> lightmap forced to 0 -> FAIL
                        SpyVC spy = new SpyVC();
                        new MtnChestRenderer().render(be, 0.0f, new MatrixStack(),
                                spyProvider(spy), 0xF000F0, 0);
                        if (spy.packed != 0) {
                            LOG.error("phantom.selftest: RED proof lightmap NOT forced to 0: 0x"
                                    + Integer.toHexString(spy.packed));
                            return false;
                        }
                        LOG.info("phantom.selftest: RED proof lightmap=0 FAIL confirmed with breakChestLight=true");
                    } finally {
                        System.clearProperty("phantom.breakChestLight");
                        if (old != null) System.setProperty("phantom.breakChestLight", old);
                    }
                    // Render with break restored/cleared -> real world lightmap -> PASS
                    try {
                        SpyVC spy = new SpyVC();
                        new MtnChestRenderer().render(be, 0.0f, new MatrixStack(),
                                spyProvider(spy), 0xF000F0, 0);
                        LOG.info("phantom.selftest: RED proof restore got=0x" + Integer.toHexString(spy.packed)
                                + " expected=0x" + Integer.toHexString(expected));
                        if (spy.packed != expected) {
                            LOG.error("phantom.selftest: RED proof lightmap NOT restored expected=0x"
                                    + Integer.toHexString(expected) + " got=0x"
                                    + Integer.toHexString(spy.packed));
                            return false;
                        }
                        LOG.info("phantom.selftest: RED proof lightmap restored (real world lightmap) PASS");
                    } catch (Throwable t) {
                        LOG.error("phantom.selftest: RED proof restore threw " + t);
                        return false;
                    }
                    return true;
                });
    }

    /** A baked model is "resolved" only if it actually has geometry (missing models have none). */
    /** True if at least one baked quad of the model uses a real (non-missing) atlas sprite. */
    private static boolean hasRealSprite(net.minecraft.client.render.model.BakedModel m) {
        net.minecraft.util.math.random.Random r = net.minecraft.util.math.random.Random.create(0);
        java.util.List<net.minecraft.client.render.model.BakedQuad> all = new java.util.ArrayList<>();
        all.addAll(m.getQuads(null, null, r));
        for (net.minecraft.util.math.Direction d : net.minecraft.util.math.Direction.values()) {
            all.addAll(m.getQuads(null, d, r));
        }
        if (all.isEmpty()) return false;
        for (net.minecraft.client.render.model.BakedQuad q : all) {
            net.minecraft.client.texture.Sprite sp = q.getSprite();
            if (sp == null || sp.getContents() == null) continue;
            if (!sp.getContents().getId().equals(net.minecraft.client.texture.MissingSprite.getMissingSpriteId())) return true;
        }
        return false;
    }

    private static boolean hasAnyQuad(net.minecraft.client.render.model.BakedModel m) {
        net.minecraft.util.math.random.Random r = net.minecraft.util.math.random.Random.create(0);
        if (!m.getQuads(null, null, r).isEmpty()) return true;
        for (net.minecraft.util.math.Direction d : net.minecraft.util.math.Direction.values()) {
            if (!m.getQuads(null, d, r).isEmpty()) return true;
        }
        return false;
    }

    /** The 3 bridged blocks whose blockstate must bake to a real block model. */
    private static final String[][] BRIDGED_BLOCKS = {
            {"mtnexample", "myblock"}, {"mtnexample", "mychest_block"}, {"ironchest", "blockironchest"},
    };
    /** All 13 bridged models (10 items + 3 block items) resolved as inventory-variant models. */
    private static final String[][] BRIDGED_MODELS = {
            {"mtnexample", "myitem"}, {"mtnexample", "myblock"}, {"mtnexample", "mychest_block"},
            {"ironchest", "irongoldupgrade"}, {"ironchest", "woodcopperupgrade"},
            {"ironchest", "silvergoldupgrade"}, {"ironchest", "woodironupgrade"},
            {"ironchest", "coppersilverupgrade"}, {"ironchest", "diamondobsidianupgrade"},
            {"ironchest", "copperironupgrade"}, {"ironchest", "golddiamondupgrade"},
            {"ironchest", "diamondcrystalupgrade"}, {"ironchest", "blockironchest"},
    };
    /** Extracted bridged textures that must resolve as loaded atlas sprites. */
    private static final String[][] BRIDGED_TEXTURES = {
            {"mtnexample", "item/myitem"}, {"mtnexample", "block/myblock"}, {"mtnexample", "block/mychest_block"},
            {"ironchest", "item/irongoldupgrade"}, {"ironchest", "item/woodcopperupgrade"},
            {"ironchest", "item/silvergoldupgrade"}, {"ironchest", "item/woodironupgrade"},
            {"ironchest", "item/coppersilverupgrade"}, {"ironchest", "item/diamondobsidianupgrade"},
            {"ironchest", "item/copperironupgrade"}, {"ironchest", "item/golddiamondupgrade"},
            {"ironchest", "item/diamondcrystalupgrade"}, {"ironchest", "block/blockironchest"},
    };

    /** Report RESULT + failures, then exit 0 (clean) or 1 (RED / not-green). */
    static void finish(MinecraftClient mc) {
        LOG.info("phantom.selftest: ============ RESULT: " + checks + " checks, " + failures.size() + " FAILURES, "
                + skipped + " SKIPPED ============");
        if (!failures.isEmpty()) {
            for (String f : failures) LOG.error("phantom.selftest: FAILED CHECK -> " + f);
            LOG.error("phantom.selftest: overall FAIL -> System.exit(" + EXIT_FAIL + ") (runClient build FAILS)");
            System.exit(EXIT_FAIL);
        }
        if (skipped > 0) {
            // Honest skip semantics: a run with skips is NOT green (0 FAILURES but not all effects proven).
            LOG.error("phantom.selftest: overall NOT GREEN (skipped=" + skipped + "; not all effects proven) -> System.exit("
                    + EXIT_FAIL + ")");
            System.exit(EXIT_FAIL);
        }
        LOG.info("phantom.selftest: overall PASS -> scheduleStop() (clean, exit 0)");
        mc.scheduleStop();
    }

    private static boolean containsId(ItemGroup group, Identifier id) {
        Collection<ItemStack> stacks = group.getDisplayStacks();
        if (stacks == null) return false;
        for (ItemStack s : stacks) {
            if (id.equals(Registries.ITEM.getId(s.getItem()))) return true;
        }
        return false;
    }

    /** Any id registered under a given namespace (generic auto-bridge probe). */
    private static boolean hasAnyInNamespace(net.minecraft.registry.Registry<?> reg, String ns) {
        for (Identifier id : reg.getIds()) {
            if (ns.equals(id.getNamespace())) return true;
        }
        return false;
    }

    /** Comma-joined ids under a namespace (for the report / BREAK-PROOF evidence). */
    private static String namespaceIds(net.minecraft.registry.Registry<?> reg, String ns) {
        StringBuilder sb = new StringBuilder();
        for (Identifier id : reg.getIds()) {
            if (ns.equals(id.getNamespace())) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(id);
            }
        }
        return sb.toString();
    }
}
        // MTN-RENDER-002: synthetic double-chest test — construct a proxy block with
        // captured 1.7.10 bounds spanning 2 units wide (vanilla double chest), render it,
        // and verify the BER selects the double model (wider bounds from vertex positions).
