package example.phantom;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.MapColor;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;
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
            if (phase[0] > 3) return;
            long elapsed = System.currentTimeMillis() - startMs;
            if (elapsed > 180_000L) {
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
                        mc.createIntegratedServerLoader().start("New World", () ->
                                LOG.error("phantom.selftest: integrated server failed to load 'New World'"));
                    }
                    break;
                }
                case 1: {
                    if (mc.player != null && mc.world != null && mc.interactionManager != null
                            && mc.getServer() != null && mc.getServer().getOverworld() != null) {
                        LOG.info("phantom.selftest: world ready at tick " + tickInPhase[0] + " -> running assertions");
                        phase[0] = 2;
                        tickInPhase[0] = 0;
                    } else if (tickInPhase[0] == 200 || tickInPhase[0] == 600) {
                        LOG.info("phantom.selftest: still waiting for world (tick " + tickInPhase[0] + ")");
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

    static void check(String name, String wouldFailIf, boolean ok, String detail) {
        checks++;
        String status = ok ? "PASS" : "FAIL";
        LOG.info("phantom.selftest: [" + status + "] " + name + " — would fail if " + wouldFailIf + " — " + detail);
        if (!ok) failures.add(name + " : " + detail);
    }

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
        MtnTeChecks.persistence(mc, PhantomSelftest::checkE);

        // (te.4) NBT / ItemStack round-trip 1.7.10 <-> 1.21.1
        MtnTeChecks.nbtRoundTrip(mc, PhantomSelftest::checkE);

        // (te.5) real 1.7.10 IronChest TE import -> proxy BE (skips w/o a driven-world snapshot)
        MtnTeChecks.realTeImport(mc, PhantomSelftest::checkE);

        // (te.6) right-click the proxy block -> vanilla container handler opened + closed
        MtnTeChecks.container(mc, PhantomSelftest::checkE);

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
        checkE("visual.assets_pack_installed", "the MTN generated resource pack is not registered on the client "
                        + "(-Dphantom.breakAssets RED proof)",
                () -> mc.getResourcePackManager().hasProfile(MtnVisual.packName())
                        || mc.getResourcePackManager().getProfile(MtnVisual.packName()) != null);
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
        checkE("visual.texture_resolves", "the bridged item texture is not resolvable from the loaded "
                        + "runtime pack (missing checker / invalid (uppercase) pack path) "
                        + "(-Dphantom.breakAssets RED proof)",
                () -> mc.getResourceManager()
                        .getResource(Identifier.of("ironchest", "textures/item/irongoldupgrade.png")).isPresent());
        checkE("visual.models_resolve", "the generated item/block MODEL json does not resolve from the "
                        + "runtime pack (-Dphantom.breakAssets RED proof)",
                () -> mc.getResourceManager()
                        .getResource(Identifier.of("ironchest", "models/item/irongoldupgrade.json")).isPresent());

        // MTN-GUI-001: synchronous checks are done; the multi-tick 1.21.1 GUI phase is driven from
        // the tick handler's phase 3 (MtnGuiChecks.start/tick + finish()).
    }

    /** Report RESULT + failures, then exit 0 (clean) or 1 (RED). */
    static void finish(MinecraftClient mc) {
        LOG.info("phantom.selftest: ============ RESULT: " + checks + " checks, " + failures.size() + " FAILURES ============");
        if (!failures.isEmpty()) {
            for (String f : failures) LOG.error("phantom.selftest: FAILED CHECK -> " + f);
            LOG.error("phantom.selftest: overall FAIL -> System.exit(" + EXIT_FAIL + ") (runClient build FAILS)");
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
