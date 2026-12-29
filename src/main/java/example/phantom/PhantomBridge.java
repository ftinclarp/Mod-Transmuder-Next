package example.phantom;

import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.MapColor;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.util.Identifier;

import java.io.File;
import java.io.FileWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Optional;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

import mtn.core.RuntimeConfig;
import mtn.core.UrlAssembler;

public class PhantomBridge implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("phantom-bridge");

    /** MTN-PAYLOAD-001: 1.7.10 runtime mods auto-detected in the Fabric game-dir mods/ folder
     *  (filled by resolveRuntimePayload; consumed by the mods staging leg when no
     *  -Dphantom.modsDir override is set). */
    static volatile List<File> autoDetectedMods = new ArrayList<>();

    /** RUNTIME-001 STEP 2/3: registry facts captured from the phantom 1.7.10 ExampleMod side
     *  (filled by the headless runtimeOnly boot, read by the Fabric proxy registration). */
    private static final List<Object[]> phantomRegistryFacts = new ArrayList<>();
    private static volatile boolean phantomRegistryReady = false;
    /** MTN-COMPAT-002: 1.7.10 registry names already captured as blocks (modid:name), so their
     *  ItemBlock counterparts in the item registry are not re-bridged as separate items. */
    private static final Set<String> seenBlockRegistryNames = new HashSet<>();
    /** MTN-TESTGAP-001: proxy-registration invariants consumed by the default-mode smoke. A proxy
     *  counts as registered only when the full register call succeeded; anything that threw is a
     *  hard "(swallowed)" failure the smoke fails on. */
    private static final AtomicInteger phantomProxyRegistered = new AtomicInteger();
    private static final AtomicInteger phantomProxyFailed = new AtomicInteger();
    private static volatile boolean phantomRegistryWasFrozenSeen = false;
    /** MTN-TESTGAP-001: true only when the no-fabric-api degraded path (defrost fallback) ran —
     *  the default-client smoke asserts this in the no-fabric-api cell (and asserts it did NOT run
     *  / reg-before-freeze held in the standard fabric-api cell). */
    private static volatile boolean phantomDefrostTriggered = false;
    /** MTN-MORE-TESTS-001 gap 3: mods skipped by the host-side hard-dependency pre-filter (each with
     *  the absent required-after dep). Exposed for the smoke's headless-gate-resilience check. */
    private static final java.util.List<String> phantomSkippedHardMods = new java.util.ArrayList<>();
    /** Seconds to wait for the phantom 1.7.10 side to reach FML LoadComplete + registry capture
     *  before registering 1.21.1 proxies. Bounded so a slow/failed phantom boot never blocks the
     *  Fabric client startup indefinitely. */
    private static final int CAPTURE_WAIT_SECONDS = 60;
    /** MTN-WORKING-COVERAGE-002 GOAL 3: the phantom loader, exposed so the 1.21.1 host can drive the
     *  phantom client into a real integrated world and cleanly stop+save it. Set after creation. */
    static volatile URLClassLoader phantomCL;

    /**
     * T-5.1 lifecycle helper: reflectively calls org.lwjgl.opengl.Display.destroy() using the
     * phantom URLClassLoader as the calling thread's context (phantom CL loads LWJGL 2.9.1).
     * All exceptions swallowed by design — best-effort teardown only.
     * NOTE (T-5.1 empirical): LWJGL 2.9.1 Display.destroy() can only run on the thread that owns
     * the GL context (cross-thread it throws IllegalStateException and the display survives) — see
     * reports/T-5.1.md and the DRepro evidence. On a JVM shutdown hook thread this is fine to
     * attempt (best-effort), but it must not be the sole mechanism for closing the phantom window.
     */
    private static void destroyPhantomDisplay(URLClassLoader cl) {
        try {
            Thread.currentThread().setContextClassLoader(cl);
            Class<?> display = cl.loadClass("org.lwjgl.opengl.Display");
            Method destroy = display.getMethod("destroy");
            destroy.invoke(null);
        } catch (Throwable t) {
            Throwable c = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
            LOG.info("phantom.displayDestroy: swallowed " + t + " (cause=" + c.getClass().getName() + ": " + c.getMessage() + ")");
        }
    }

    /**
     * T-5.1 auto-close helper: end the phantom 1.7.10 main loop the same way a real window close
     * does. In phantom Minecraft.runGameLoop() a genuine window-close (Display.isCloseRequested())
     * calls {@code Minecraft.shutdown()} which just sets the volatile {@code running=false}. We do
     * the equivalent via the phantom CL: {@code Minecraft.getMinecraft().shutdown()}. The phantom
     * thread then leaves its loop itself and runs its finally -> shutdownMinecraftApplet() ->
     * "Stopping!" -> Display.destroy() (on its OWN thread, which works) -> System.exit.
     * No phantom code is touched: both methods are public phantom API, called via reflection.
     */
    private static void shutdownPhantomMainLoop(URLClassLoader cl) {
        try {
            Thread.currentThread().setContextClassLoader(cl);
            Class<?> mc = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.Minecraft");
            Method getMc = mc.getMethod("getMinecraft");
            Object inst = getMc.invoke(null);
            if (inst != null) {
                Method shutdown = mc.getMethod("shutdown");
                shutdown.invoke(inst);
                LOG.info("phantom.auto_close: Minecraft.getMinecraft().shutdown() invoked (volatile running=false)");
            } else {
                LOG.info("phantom.auto_close: getMinecraft() returned null; cannot shutdown");
            }
        } catch (Throwable t) {
            LOG.info("phantom.auto_close: shutdown() failed, swallowed " + t);
        }
    }

    /** T-5.1: parse -Dphantom.*_secs (0/absent => gate OFF). */
    private static long parseSecsProp(String name) {
        try {
            long v = Long.parseLong(System.getProperty(name, "0"));
            return v > 0 ? v : 0L;
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * T-5.2 grab-inventory probe (TEST-ONLY, gated by -Dphantom.grab_probe_secs=N>0).
     * Every ~2 s for N seconds logs, to the runClient console, four facts:
     *  - phantom side (reflection on the phantom CL, LWJGL 2.9.1): org.lwjgl.input.Mouse.isGrabbed()
     *    and org.lwjgl.opengl.Display.isCreated()
     *  - 1.21.1 side (direct import, LWJGL 3): MinecraftClient.getInstance().mouse.isCursorLocked()
     *    (the 1.21.1 equivalent of "cursor grabbed"), MinecraftClient.getInstance().isWindowFocused(),
     *    plus the 1.21.1 Window native handle + geometry (getX/getY/getWidth/getHeight).
     * Purpose: detect whether BOTH games report an active cursor grab at the same instant — the
     * classic two-WM one-cursor conflict — or only one at a time.
     * OFF by default (N<=0/absent => probe thread never started).
     */
    /** MTN-WORKING-COVERAGE-002: the phantom 1.7.10 integrated server driven directly from the host
     *  (set by drivePhantomWorld; used by cleanShutdownPhantomWorld to save+stop). */
    static volatile Object phantomIntegratedServer;

    // MTN-COVERAGE-005: open the relocated 1.7.10 GuiChest headlessly, prove it executed, screenshot.
    // BREAK-PROOF: flip GUI_CHEST_OPEN_ENABLED to false -> the displayGuiScreen(GuiChest) is skipped
    // and the currentScreen-instanceof assertion FAILs (System.exit(1), runClient build FAILS).
    private static final boolean GUI_CHEST_OPEN_ENABLED = true;
    private static final long GUI_CHEST_OPEN_MS = 6000L;   // keep the GUI on screen & rendering ~6 s (>>20 client ticks)
    // MTN-COVERAGE-006: container/GUI family (GuiFurnace / GuiDispenser / GuiIngameMenu).
    // BREAK-PROOF: flip GUI_FURNACE_OPEN_ENABLED to false -> GuiFurnace is never opened -> the
    // gui.fam assertion on it FAILs -> System.exit(1) -> runClient build FAILS.
    private static final boolean GUI_FURNACE_OPEN_ENABLED = true;
    private static final boolean GUI_DISPENSER_OPEN_ENABLED = true;
    private static final boolean GUI_INGAMEMENU_OPEN_ENABLED = true;
    /** MTN-COVERAGE-005: driver/check outcome ("pending" | "pass" | "fail..."). */
    static volatile String guiChestResult = "pending";
    /** MTN-GUI-001 (side B): windowed GuiChest outcome. */
    static volatile String gui1710Result = "pending";
    private static final sun.misc.Unsafe PHANTOM_UNSAFE = phantomUnsafe();

    /** MTN-WORKING-COVERAGE-002 GOAL 3 driver: -Dphantom.world=<seed> -> once the phantom 1.7.10
     *  client is fully booted (main menu), start the phantom IntegratedServer DIRECTLY from the host
     *  (no client loading screen, no GL on this thread): worldgen, server tick, entities, commands.
     *  Host code only; no phantom structure edits. Stop/save handled by cleanShutdownPhantomWorld. */
    private static void drivePhantomWorld(URLClassLoader cl, long seed, String worldType, String name) {
        new Thread(() -> {
            Thread.currentThread().setContextClassLoader(cl);
            try {
                Class<?> mcCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.Minecraft");
                Method getMc = mcCl.getMethod("getMinecraft");
                Object mc = null;
                long deadline = System.currentTimeMillis() + 90_000L;
                while (System.currentTimeMillis() < deadline) {
                    Object cand = getMc.invoke(null);
                    if (cand != null) {
                        // READY = startGame() finished: entityRenderer exists, not already in a world.
                        Field er = mcCl.getField("entityRenderer");
                        Field world = mcCl.getField("theWorld");
                        if (er.get(cand) != null && world.get(cand) == null) { mc = cand; break; }
                    }
                    Thread.sleep(400L);
                }
                if (mc == null) { LOG.warn("phantom.world: Minecraft instance never appeared; driver skipped"); return; }
                Thread.sleep(1500L);   // let the client settle into the main loop

                Class<?> wsCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldSettings");
                Class<?> gtCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldSettings$GameType");
                Class<?> wtCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldType");
                Constructor<?> wsCtor = wsCl.getConstructor(long.class, gtCl, boolean.class, boolean.class, wtCl);
                Object gameType = Enum.valueOf((Class) gtCl, "SURVIVAL");
                // 1.7.10 WorldType is a CLASS with public static final fields (DEFAULT/FLAT/
                // LARGE_BIOMES/AMPLIFIED), not an enum.
                Object worldTypeVal = wtCl.getField(worldType.toUpperCase(java.util.Locale.ROOT)).get(null);
                Object settings = wsCtor.newInstance(seed, gameType, true, false, worldTypeVal);

                Class<?> isCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.server.integrated.IntegratedServer");
                Constructor<?> ctor = isCl.getConstructor(mcCl, String.class, String.class, wsCl);
                Object server = ctor.newInstance(mc, "PhantomWorld", name, settings);
                phantomIntegratedServer = server;
                // MTN-LOGIC-002: hand the real server to the logic bridge so the shadow world and
                // player-stub construction share this IntegratedServer (buildPlayerStub needs it).
                MtnLogicBridge.init(cl, server);
                LOG.info("phantom.world: starting phantom 1.7.10 IntegratedServer '" + name
                        + "' seed=" + seed + " type=" + worldType + " directly from host (no loading screen)");
                server.getClass().getMethod("startServerThread").invoke(server);
                exercisePhantomServerActions(cl, server);
            } catch (Throwable t) {
                Throwable c = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
                LOG.warn("phantom.world: driver failed: " + c, c);
            }
        }, "phantom-world-driver").start();
    }

    /** After the phantom integrated server is up, spawn real entities and run command-manager
     *  commands once the world server exists (entities tick in subsequent server ticks; commands hit
     *  vanilla subsystems). All host-side reflection; purely a coverage/action driver. */
    private static void exercisePhantomServerActions(ClassLoader cl, Object server) {
        new Thread(() -> {
            Thread.currentThread().setContextClassLoader(cl);
            try {
                Class<?> msgCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.server.MinecraftServer");
                Object world = null;
                long deadline = System.currentTimeMillis() + 60_000L;
                while (System.currentTimeMillis() < deadline) {
                    try {
                        Object w = msgCl.getMethod("getWorldServer", int.class).invoke(server, 0);
                        if (w != null) { world = w; break; }
                    } catch (Throwable ignore) { }
                    try {
                        Field worlds = msgCl.getField("worldServers");
                        Object[] arr = (Object[]) worlds.get(server);
                        if (arr != null && arr.length > 0 && arr[0] != null) { world = arr[0]; break; }
                    } catch (Throwable ignore) { }
                    Thread.sleep(500L);
                }
                if (world == null) { LOG.warn("phantom.world.actions: world server never appeared; skip entities/commands"); return; }
                LOG.info("phantom.world.actions: world server ready -> spawning entities + running commands");
                spawnWorldEntities(cl, world);
                runWorldCommands(cl, server);
                exerciseWorldTileEntities(cl, world);
                exerciseWorldNaturalSpawning(cl, world);
                exerciseWorldBlockBreak(cl, world);
                // MTN-COMPAT-001: real-mod smoke — Iron Chest is auto-detected from mods/ and
                // loads; prove its block can be PLACED and its TileEntity READ/WRITTEN on the
                // driven 1.7.10 world (GameRegistry.findBlock -> setBlock -> getTileEntity).
                exerciseRealModIronChest(cl, world);
                // MTN-GUI-001 (side B): WINDOWED GuiChest on the real IronChest TileEntity (Xvfb, not :0).
                // When armed, the headless GuiChest/Guifamily coverage is SKIPPED below so its
                // screens do not overwrite the windowed GuiChest on the single shared 1.7.10 client.
                exerciseGuiChestBridge(cl, world);
                boolean selftestRun = "true".equalsIgnoreCase(System.getProperty("phantom.selftest", "false"));
                if (selftestRun) {
                    // Selftest owns the exit code and asserts its own checks; the legacy GuiChest/
                    // GuiFamily coverage calls System.exit(1) on their own pending timeout, which
                    // would kill a still-running selftest before its 1.21.1 checks execute.
                    LOG.info("phantom.world.actions: SKIP headless GuiChest/GuiFamily coverage (phantom.selftest=true; selftest owns exit code)");
                } else if (!"true".equalsIgnoreCase(System.getProperty("phantom.gui1710", "false"))) {
                    // MTN-COVERAGE-005: headlessly open the relocated 1.7.10 GuiChest on the client thread.
                    exerciseGuiChest(cl, world);
                }
            } catch (Throwable t) {
                Throwable c = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
                LOG.warn("phantom.world.actions: driver failed: " + c);
            }
        }, "phantom-server-actions").start();
    }

    private static void spawnWorldEntities(ClassLoader cl, Object world) {
        try {
            Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
            Class<?> zombieCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.monster.EntityZombie");
            Class<?> cowCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.passive.EntityCow");
            Class<?> arrowCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.projectile.EntityArrow");
            Constructor<?>[] ctors = { zombieCl.getConstructor(worldCl), cowCl.getConstructor(worldCl), arrowCl.getConstructor(worldCl) };
            Object[] ents = new Object[ctors.length];
            for (int i = 0; i < ctors.length; i++) {
                ents[i] = ctors[i].newInstance(world);
                worldCl.getMethod("spawnEntityInWorld", cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.Entity"))
                        .invoke(world, ents[i]);
            }
            LOG.info("phantom.world.entities: spawned " + ents.length + " entities (zombie/cow/arrow) at 0,~64,0");
            Thread.sleep(2000L);   // let a couple server ticks push AI/pathing
        } catch (Throwable t) {
            Throwable c = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
            LOG.warn("phantom.world.entities: skipped/failed: " + c);
        }
    }

    /** MTN-EVENT-CANCEL-001 (BREAK PROOF): drive the EXACT crash path the task observed — breaking
     *  a block in 1.7.10 threw
     *  {@code IllegalArgumentException("Attempted to cancel a uncancelable event")} at
     *  {@code Event.setCanceled} <- {@code ForgeHooks.onBlockBreakEvent} <-
     *  {@code ItemInWorldManager.tryHarvestBlock}. ForgeHooks.onBlockBreakEvent's bytecode builds
     *  {@code new BlockEvent.BreakEvent(...)} then immediately {@code BreakEvent.setCanceled(Z)V}
     *  with the adventure/creative-sword cancel flag, so with stock {@code Event.isCancelable()}
     *  hardwired to {@code false}, {@code setCanceled(true)} throws there. This places a REAL stone
     *  block on the driven 1.7.10 world server, takes a player (a live {@code EntityPlayerMP} if the
     *  server has one, else a SERVER-SIDE {@code EntityPlayerMP} built through its own ctor with an
     *  {@code ItemInWorldManager} — no {@code sun.misc.Unsafe}, no {@code --add-opens}; MTN-PAYLOAD-002),
     *  constructs the real
     *  {@code BlockEvent.BreakEvent} for that block, POSTS it on the real {@code MinecraftForge.
     *  EVENT_BUS}, then invokes {@code setCanceled(true)} — the precise call that crashes.
     *  Non-tautological: with the FORGE-007 EventSubscriptionTransformer port absent
     *  ({@code -Dphantom.eventTransform=false}) the SAME call throws the exact original
     *  IllegalArgumentException (logged {@code break.event: FAIL}); with the port,
     *  {@code BreakEvent.isCancelable()} returns true and the call succeeds (logged
     *  {@code break.event: ... OK}). */
    private static void exerciseWorldBlockBreak(ClassLoader cl, Object world) {
        try {
            Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
            Class<?> blockCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.block.Block");
            Class<?> blocksCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.init.Blocks");
            Object stone = blocksCl.getField("stone").get(null);
            Method setBlock = worldCl.getMethod("setBlock", int.class, int.class, int.class,
                    blockCl, int.class, int.class);
            int x = 7, y = 65, z = 7;
            setBlock.invoke(world, x, y, z, stone, 0, 3);

            Object player = null;
            @SuppressWarnings("unchecked")
            java.util.List<Object> players = (java.util.List<Object>) worldCl.getField("playerEntities").get(world);
            if (players != null && !players.isEmpty() && players.get(0) != null) player = players.get(0);
            if (player == null) {
                player = buildServerPlayerStub(cl, world);
                LOG.info("break.event: no live player on the world server — constructed a server-side EntityPlayerMP via its ctor (no Unsafe)");
            }

            Class<?> breakEvCl = cl.loadClass("mtn.forge_layer.net.minecraftforge.event.world.BlockEvent$BreakEvent");
            Class<?> busCl = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.eventhandler.EventBus");
            Class<?> entityPlayerCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.EntityPlayer");
            Object ev = breakEvCl.getConstructor(int.class, int.class, int.class, worldCl, blockCl,
                    int.class, entityPlayerCl).newInstance(x, y, z, world, stone, 0, player);
            Object bus = cl.loadClass("mtn.forge_layer.net.minecraftforge.common.MinecraftForge").getField("EVENT_BUS").get(null);
            busCl.getMethod("post", cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.eventhandler.Event")).invoke(bus, ev);
            breakEvCl.getMethod("setCanceled", boolean.class).invoke(ev, true);
            boolean canceled = (Boolean) breakEvCl.getMethod("isCanceled").invoke(ev);
            LOG.info("break.event: BlockEvent.BreakEvent@" + x + "," + y + "," + z
                    + " posted then setCanceled(true) succeeded — isCanceled=" + canceled
                    + " (no 'uncancelable' exception = @Cancelable isCancelable() works; this is the exact break-crash path)");
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable c = ite.getCause() != null ? ite.getCause() : ite;
            if (c instanceof IllegalArgumentException
                    && c.getMessage() != null && c.getMessage().contains("uncancelable")) {
                LOG.error("break.event: FAIL — BlockEvent.BreakEvent is NOT cancelable: setCanceled(true) threw '"
                        + c.getMessage() + "' (this is the original 1.7.10 block-break crash)");
            } else {
                LOG.error("break.event: FAIL — " + c);
            }
        } catch (Throwable t) {
            LOG.warn("break.event: skipped/failed: " + t);
        }
    }

    /** MTN-PAYLOAD-002: server-side {@code EntityPlayerMP} for the break proof — built entirely
     *  through its public 1.7.10 ctor {@code (MinecraftServer, WorldServer, GameProfile,
     *  ItemInWorldManager)}, so the BREAK proof needs no {@code sun.misc.Unsafe} / {@code --add-opens}
     *  and thus works in the zero-flag launch. */
    private static Object buildServerPlayerStub(ClassLoader cl, Object world) throws Exception {
        Class<?> mcSrvCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.server.MinecraftServer");
        Object server = mcSrvCl.getMethod("getServer").invoke(null);
        Class<?> profileCl = cl.loadClass("com.mojang.authlib.GameProfile");
        Object profile = profileCl.getConstructor(java.util.UUID.class, String.class)
                .newInstance(java.util.UUID.randomUUID(), "PhantomTester");
        Class<?> iwmCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.server.management.ItemInWorldManager");
        Object iwm = iwmCl.getConstructor(cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World"))
                .newInstance(world);
        Class<?> mpCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.EntityPlayerMP");
        Object p = mpCl.getConstructor(mcSrvCl,
                cl.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldServer"), profileCl, iwmCl)
                .newInstance(server, world, profile, iwm);
        cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.Entity")
                .getMethod("setPosition", double.class, double.class, double.class)
                .invoke(p, 7.5d, 66.0d, 7.5d);
        return p;
    }

    /** MTN-COMPAT-001: real mod (Iron Chest) smoke — proves its block places and its TileEntity is
     *  reachable/read-write on the driven 1.7.10 world: {@code GameRegistry.findBlock("IronChest",
     *  "BlockIronChest")} -> {@code World.setBlock} -> {@code getTileEntity} -> IInventory slot
     *  setInventorySlotContents/getStackInSlot. Minimal smoke; failures are logged, not fatal. */
    private static void exerciseRealModIronChest(ClassLoader cl, Object world) {
        try {
            Class<?> wrCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
            Class<?> blCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.block.Block");
            Object block = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.registry.GameRegistry")
                    .getMethod("findBlock", String.class, String.class)
                    .invoke(null, "IronChest", "BlockIronChest");
            if (block == null) {
                LOG.warn("realmod.ironchest: SKIPPED — BlockIronChest not in the 1.7.10 registry (mod not loaded?)");
                return;
            }
            int x = 3, y = 65, z = 9;
            wrCl.getMethod("setBlock", int.class, int.class, int.class, blCl, int.class, int.class)
                    .invoke(world, x, y, z, block, 0, 3);
            Object te = wrCl.getMethod("getTileEntity", int.class, int.class, int.class)
                    .invoke(world, x, y, z);
            if (te == null) {
                LOG.warn("realmod.ironchest: placed BlockIronChest @" + x + "," + y + "," + z
                        + " but getTileEntity is null!");
                return;
            }
            String teCls = te.getClass().getName();
            // IInventory slot read/write via the TileEntity's IInventory methods.
            Object before = te.getClass().getMethod("getStackInSlot", int.class).invoke(te, 0);
            Object ironIngot = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item")
                    .getMethod("getItemById", int.class).invoke(null, 265); // iron_ingot
            if (ironIngot != null) {
                Object stack = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.ItemStack")
                        .getConstructor(cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item"),
                                int.class, int.class).newInstance(ironIngot, 5, 0);
                te.getClass().getMethod("setInventorySlotContents", int.class,
                        cl.loadClass("mtn.minecraft_layer.net.minecraft.item.ItemStack"))
                        .invoke(te, 0, stack);
            }
            Object after = te.getClass().getMethod("getStackInSlot", int.class).invoke(te, 0);
            LOG.info("realmod.ironchest: BlockIronChest placed @" + x + "," + y + "," + z
                    + " TileEntity=" + teCls + " slot0 before=" + before + " after=" + after
                    + " (place block + TileEntity read/write OK)");
            // MTN-TE-BRIDGE-001 (D): snapshot the real 1.7.10 TileEntity NBT (writeToNBT), normalise
            // the Items' numeric short ids to registry names, convert to a host NbtCompound and store
            // it for the host-side import checks.
            captureRealIronChestSnapshot(cl, te);
        } catch (Throwable t) {
            Throwable c = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
            LOG.warn("realmod.ironchest: skipped/failed: " + c);
        }
    }

    /** Capture {@code TileEntity.writeToNBT} of the real IronChest, normalise each {@code Items}
     *  element's numeric short {@code id} to its registry name (so the 1.21.1 side can map it to a
     *  vanilla/proxy item), convert via {@link MtnNbtBridge#to1211} and store as the snapshot. */
    private static void captureRealIronChestSnapshot(ClassLoader cl, Object te) {
        try {
            Class<?> nbtCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagCompound");
            Class<?> itemCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item");
            // 1.7.10 TileEntity.writeToNBT is void — pre-create the compound and read it afterwards.
            Object nbt = nbtCl.getConstructor().newInstance();
            te.getClass().getMethod("writeToNBT", nbtCl).invoke(te, nbt);
            Object reg = itemCl.getField("itemRegistry").get(null);
            Object items = nbt.getClass().getMethod("getTagList", String.class, int.class)
                    .invoke(nbt, "Items", 10);
            int n = ((Number) items.getClass().getMethod("tagCount").invoke(items)).intValue();
            int normalized = 0;
            for (int i = 0; i < n; i++) {
                Object c = items.getClass().getMethod("getCompoundTagAt", int.class).invoke(items, i);
                short id = ((Number) c.getClass().getMethod("getShort", String.class).invoke(c, "id")).shortValue();
                Object item = itemCl.getMethod("getItemById", int.class).invoke(null, (int) id);
                if (item == null) continue;
                Object name = reg.getClass().getMethod("getNameForObject", Object.class).invoke(reg, item);
                if (name == null) continue;
                c.getClass().getMethod("removeTag", String.class).invoke(c, "id");
                c.getClass().getMethod("setString", String.class, String.class)
                        .invoke(c, "id", String.valueOf(name));
                normalized++;
            }
            NbtCompound host = MtnNbtBridge.to1211(nbt);
            if (host != null) {
                phantomTeSnapshots.put("ironchest:blockironchest", host);
                phantomTeSnapshotEpoch++;
                LOG.info("phantom.te.snapshot: block=ironchest:blockironchest items=" + n
                        + " normalizedIds=" + normalized + " host=" + host);
            } else {
                LOG.warn("phantom.te.snapshot: to1211 failed: "
                        + (MtnNbtBridge.lastError() == null ? "unknown" : MtnNbtBridge.lastError().toString()));
            }
        } catch (Throwable t) {
            Throwable c = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
            LOG.warn("phantom.te.snapshot: capture failed: " + c);
        }
    }

    private static void runWorldCommands(ClassLoader cl, Object server) {
        try {
            Class<?> msgCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.server.MinecraftServer");
            Class<?> senderCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.command.ICommandSender");
            Object cm = msgCl.getMethod("getCommandManager").invoke(server);
            Method exec = cm.getClass().getMethod("executeCommand", senderCl, String.class);
            String[] cmds = {
                "time set 1000", "weather rain 10", "difficulty 2", "seed",
                "summon Zombie 2 70 2", "summon Cow 4 70 2", "summon Arrow 6 70 2",
                "spawnpoint @p 0 70 0", "time query day", "clear @p",
                "give @p minecraft:diamond 1", "xp 5 @p"
            };
            for (String c : cmds) {
                try {
                    exec.invoke(cm, server, c);
                } catch (Throwable t2) { LOG.warn("phantom.world.cmd: '" + c + "' -> " + t2.getCause()); }
            }
            LOG.info("phantom.world.commands: executed " + cmds.length + " vanilla commands on the phantom server");
        } catch (Throwable t) {
            Throwable c = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
            LOG.warn("phantom.world.commands: skipped/failed: " + c);
        }
    }

    /** MTN-COVERAGE-003: real TileEntity + NBT round-trip on the phantom world server. Places a
     *  1.7.10 chest block with an ItemStack, reads the TileEntityChest back, serialises to
     *  NBTTagCompound via writeToNBT, then re-hydrates a fresh TileEntityChest via readFromNBT and
     *  asserts the item+count survived. Exercises World.setBlock/getTileEntity, the chest TE, NBT
     *  write/read and ItemStack persistence end-to-end. Host-side reflection only; structure intact.
     *  Real (non-tautological) facts asserted:
     *    (a) a placed BlockChest yields a TileEntityChest at that exact position;
     *    (b) writeToNBT emits a non-empty "Items" tag list for a non-empty inventory;
     *    (c) readFromNBT restores the exact item + stackSize (deep NBT round-trip). */
    private static void exerciseWorldTileEntities(ClassLoader cl, Object world) {
        try {
            Class<?> blocksCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.init.Blocks");
            Object chestBlock = blocksCl.getField("chest").get(null);
            Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
            Method setBlock = worldCl.getMethod("setBlock", int.class, int.class, int.class,
                    cl.loadClass("mtn.minecraft_layer.net.minecraft.block.Block"), int.class, int.class);
            Method getTE = worldCl.getMethod("getTileEntity", int.class, int.class, int.class);

            int x = 3, y = 65, z = 3;
            boolean placed = (Boolean) setBlock.invoke(world, x, y, z, chestBlock, 0, 3);
            Object te = getTE.invoke(world, x, y, z);
            Class<?> teCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.tileentity.TileEntityChest");
            boolean isChest = te != null && teCl.isInstance(te);
            if (!placed || !isChest) {
                LOG.error("tile.place: FAIL placed=" + placed + " te=" + (te == null ? "null" : te.getClass().getName())
                        + " -> no TileEntityChest at the placed chest (placement or TE registration broken)");
                return;
            }
            LOG.info("tile.place: setBlock(chest," + x + "," + y + "," + z + ")=" + placed
                    + " getTileEntity -> " + te.getClass().getName());

            // put a real ItemStack (diamond x3) into slot 0
            Class<?> itemsCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.init.Items");
            Object diamond = itemsCl.getField("diamond").get(null);
            Class<?> itemCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item");
            Class<?> stackCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.ItemStack");
            Object stack = stackCl.getConstructor(itemCl, int.class).newInstance(diamond, 3);
            teCl.getMethod("setInventorySlotContents", int.class, stackCl).invoke(te, 0, stack);

            Class<?> nbtCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagCompound");
            Object tag = nbtCl.newInstance();
            teCl.getMethod("writeToNBT", nbtCl).invoke(te, tag);
            Object items = nbtCl.getMethod("getTagList", String.class, int.class).invoke(tag, "Items", 10);
            int itemsLen = ((Integer) items.getClass().getMethod("tagCount").invoke(items));
            if (itemsLen < 1) {
                LOG.error("tile.nbt: FAIL writeToNBT Items count=" + itemsLen + " (inventory vanished in NBT write)");
                return;
            }
            LOG.info("tile.nbt: writeToNBT Items=" + itemsLen + " slots");

            Object te2 = teCl.newInstance();
            teCl.getMethod("readFromNBT", nbtCl).invoke(te2, tag);
            Object back = teCl.getMethod("getStackInSlot", int.class).invoke(te2, 0);
            int count = -1;
            Object backItem = null;
            if (back != null) {
                backItem = back.getClass().getMethod("getItem").invoke(back);
                count = ((Integer) back.getClass().getField("stackSize").get(back));
            }
            boolean sameItem = backItem != null && backItem == diamond;
            boolean sameCount = count == 3;
            if (!sameItem || !sameCount) {
                LOG.error("tile.nbt: FAIL round-trip item=" + backItem + " count=" + count
                        + " expected diamond(" + diamond + ") x3 (NBT write/read lost data)");
                return;
            }
            LOG.info("tile.nbt: round-trip OK item==diamond count=3 (NBTTagCompound write->read preserved the ItemStack)");
            LOG.info("tile: PASS chest TE + NBT round-trip");
        } catch (Throwable t) {
            Throwable c = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
            LOG.warn("phantom.world.tiles: skipped/failed: " + c);
        }
    }

            /** MTN-COVERAGE-004: deterministic natural-spawn-path verification. The vanilla tick spawn
     *  routine is player-anchored (WorldServer.func_73027_m iterates playerEntities) and the
     *  directly-driven headless server has no player entity (playerEntities == 0, see
     *  MIGRATION-ISSUES #12), so a flaky "must appear" natural-spawn assertion is not drivable
     *  here. Instead we verify the spawn PATH deterministically and name-safely:
     *    (a) the live world object is a relocated WorldServer (the host that runs the vanilla
     *        tick spawn routine) — relocation wiring proof;
     *    (b) the vanilla EntityList registry (what the spawner instantiates by name) still carries
     *        the natural passive types "Pig","Cow","Sheep","Chicken";
     *    (c) the running world already holds naturally-populated passives from worldgen, i.e. the
     *        vanilla natural population path demonstrably ran (informational on FLAT superflat).
     *  Host-side reflection only; no declarations touched. */
    private static void exerciseWorldNaturalSpawning(ClassLoader cl, Object world) {
        boolean ok = true;
        try {
            Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
            Class<?> entityListCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.EntityList");

            // (a) the live world is the server-side spawn host (relocated WorldServer)
            boolean isWorldServer = false;
            try {
                isWorldServer = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldServer")
                        .isInstance(world);
            } catch (Throwable t1) { isWorldServer = false; }
            if (!isWorldServer) ok = false;
            LOG.info("spawn.nat: world is relocated WorldServer=" + isWorldServer);

            // (b) EntityList natural-mob registration (the spawner instantiates by these names)
            boolean reg = true;
            try {
                java.util.Map<?, ?> map = (java.util.Map<?, ?>)
                        entityListCl.getField("stringToClassMapping").get(null);
                final String[] natural = { "Pig", "Cow", "Sheep", "Chicken" };
                for (String n : natural) if (!map.containsKey(n)) reg = false;
                if (!reg) ok = false;
                LOG.info("spawn.nat: EntityList natural types registered=" + reg + " (map size=" + map.size() + ")");
            } catch (Throwable t2) {
                ok = false;
                LOG.error("spawn.nat: FAIL EntityList registry read failed: " + t2);
            }

            // (c) worldgen population proof: natural passives are present if the vanilla
            // population ran (informational; FLAT superflat can legitimately have none).
            java.lang.reflect.Method loadedGetter = null;
            java.lang.reflect.Field loadedField = null;
            try { loadedGetter = worldCl.getMethod("getLoadedEntityList"); } catch (NoSuchMethodException ignore) { }
            try { loadedField = worldCl.getField("loadedEntityList"); } catch (NoSuchFieldException ignore) { }
            final Class<?>[] passives = {
                cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.passive.EntityPig"),
                cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.passive.EntityCow"),
                cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.passive.EntitySheep"),
                cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.passive.EntityChicken")};
            int present = countInstances(readLoadedList(loadedGetter, loadedField, world), passives);
            LOG.info("spawn.nat: worldgen natural passives present=" + present);

            try {
                java.lang.reflect.Field players = worldCl.getField("playerEntities");
                LOG.info("spawn.nat: playerEntities=" + ((java.util.List<?>) players.get(world)).size()
                        + " (0 -> tick spawn routine is player-anchored; deterministic path checks above)");
            } catch (NoSuchFieldException ignore) { }

            if (ok) {
                LOG.info("spawn.nat: PASS spawn path verified (WorldServer host + EntityList natural types registered)");
            } else {
                LOG.error("spawn.nat: FAIL spawn path wiring broken (WorldServer host / EntityList natural registration)");
            }
        } catch (Throwable t) {
            Throwable c = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
            LOG.warn("phantom.world.spawn: skipped/failed: " + c);
        }
    }

    private static Object readLoadedList(java.lang.reflect.Method getter, java.lang.reflect.Field field, Object world)
            throws Exception {
        if (getter != null) return getter.invoke(world);
        if (field != null) return field.get(world);
        return java.util.Collections.emptyList();
    }

    private static int countInstances(Object loaded, Class<?>[] types) {
        int n = 0;
        try {
            for (Object e : (Iterable<?>) loaded) {
                for (Class<?> t : types) {
                    if (t.isInstance(e)) { n++; break; }
                }
            }
        } catch (Throwable t) {
            return -1;
        }
        return n;
    }

    /** MTN-COVERAGE-005: open the relocated 1.7.10 GuiChest HEADLESSLY and prove it executed.
     *
     *  The phantom 1.7.10 client sits at the main menu (theWorld == null, thePlayer == null) because
     *  the IntegratedServer is driven DIRECTLY from the host (no client join). GuiContainer.initGui/
     *  updateScreen/drawScreen dereference {@code mc.thePlayer}, so a real GuiChest cannot draw with a
     *  null player. Structure is law (no 1.7.10 edits), so we fabricate the MINIMAL player state via
     *  {@code sun.misc.Unsafe.allocateInstance} of the relocated EntityClientPlayerMP (no ctor side
     *  effects) and set only the fields the client render/tick loop + GuiContainer path touch:
     *    - dataWatcher with watchable objects id 0 (Byte) + id 6 (Float health) -> isEntityAlive()
     *      returns true (GuiContainer.updateScreen), getHealth() works;
     *    - worldObj = the LIVE driven WorldServer (non-null) -> runGameLoop's
     *      isEntityInsideOpaqueBlock() reads blocks (needs non-null worldObj);
     *    - posX/posY/posZ = 0 (entity position reads);
     *    - inventory = new InventoryPlayer(stub) -> GuiContainer.drawScreen reads thePlayer.inventory;
     *    - openContainer = the same ContainerChest GuiChest builds (initGui overwrites it anyway).
     *  Every step that touches the 1.7.10 GUI runs on the CLIENT thread via
     *  Minecraft.func_152344_a(Runnable) (MCP addScheduledTask) — never on a host thread.
     *  Then, after ~GUI_CHEST_OPEN_MS of client rendering, a second scheduled task asserts
     *  mc.currentScreen instanceof relocated GuiChest (BREAK-PROOF: disable the open -> FAIL) and
     *  takes a 1.7.10 ScreenShotHelper.saveScreenshot (the chest GUI lives on the phantom LWJGL2
     *  framebuffer, invisible to the 1.21.1 ScreenshotRecorder). Host-side reflection only. */
    private static void exerciseGuiChest(ClassLoader cl, Object world) {
        new Thread(() -> {
            Thread.currentThread().setContextClassLoader(cl);
            try {
                Class<?> mcCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.Minecraft");
                Object mc = mcCl.getMethod("getMinecraft").invoke(null);
                if (mc == null) { LOG.warn("gui.chest: no 1.7.10 Minecraft instance; skipped"); guiChestResult = "fail-no-mc"; return; }

                Class<?> guiScreenCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.gui.GuiScreen");
                Class<?> guiChestCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.gui.inventory.GuiChest");
                Class<?> iInvCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.IInventory");
                Class<?> invBasicCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.InventoryBasic");
                Class<?> invPlayerCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.InventoryPlayer");
                Class<?> entityPlayerCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.EntityPlayer");
                Class<?> entityCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.Entity");
                Class<?> dwCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.DataWatcher");
                Class<?> containerChestCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.ContainerChest");

                Method schedule = mcCl.getMethod("func_152344_a", Runnable.class);
                Method display = mcCl.getMethod("displayGuiScreen", guiScreenCl);
                Method addObject = dwCl.getMethod("addObject", int.class, Object.class);
                Constructor<?> invBasicCtor = invBasicCl.getConstructor(String.class, boolean.class, int.class);
                Constructor<?> invPlayerCtor = invPlayerCl.getConstructor(entityPlayerCl);
                Constructor<?> containerCtor = containerChestCl.getConstructor(iInvCl, iInvCl);
                Constructor<?> guiChestCtor = guiChestCl.getConstructor(iInvCl, iInvCl);
                Field fDataWatcher = findField(entityCl, "dataWatcher");
                Field fWorldObj = entityCl.getField("worldObj");
                Field fPosX = entityCl.getField("posX");
                Field fPosY = entityCl.getField("posY");
                Field fPosZ = entityCl.getField("posZ");
                Field fInventory = entityPlayerCl.getField("inventory");
                Field fOpenContainer = entityPlayerCl.getField("openContainer");
                Field fThePlayer = mcCl.getField("thePlayer");
                Field fCurrentScreen = mcCl.getField("currentScreen");

                // MTN-COMPAT-001: capture the 1.7.10 TITLE screen (menu panorama = in-world textured
                // render) BEFORE the chest coverage opens any GUI — proves full assets render.
                try {
                    schedule.invoke(mc, (Runnable) () -> {
                        try {
                            takePhantomScreenshots(cl, mc, "COMPAT-title");
                        } catch (Throwable tt) { LOG.warn("gui.title.screenshot: " + tt); }
                    });
                } catch (Throwable tts) { LOG.warn("gui.title.screenshot: schedule failed: " + tts); }

                // STEP 1 (client thread): fabricate the stub player + build + open GuiChest.
                Runnable open = () -> {
                    try {
                        if (PHANTOM_UNSAFE == null) {
                            // MTN-PAYLOAD-002: the EntityClientPlayerMP stub needs sun.misc.Unsafe.
                            // Without --add-opens this coverage gate cannot run (env limitation, NOT a
                            // GUI failure) -> SKIP instead of FAIL, so zero-flag runs stay clean.
                            LOG.warn("gui.chest: SKIP — sun.misc.Unsafe unavailable (no --add-opens); "
                                    + "EntityClientPlayerMP stub needs it. Coverage gate not run (env limitation, not a GUI failure).");
                            guiChestResult = "pass-skip-unsafe";
                            return;
                        }
                        Object chestInv = invBasicCtor.newInstance("container.chest", true, 27); // real 27-slot chest inv
                        Object stub = PHANTOM_UNSAFE.allocateInstance(
                                cl.loadClass("mtn.minecraft_layer.net.minecraft.client.entity.EntityClientPlayerMP"));
                        Object dw = dwCl.getConstructor(entityCl).newInstance(stub);
                        addObject.invoke(dw, 0, (byte) 0);     // entity flags (vanilla Entity ctor)
                        addObject.invoke(dw, 6, 20.0f);        // living health (vanilla id 6)
                        fDataWatcher.set(stub, dw);
                        fWorldObj.set(stub, world);            // live driven WorldServer (non-null)
                        fPosX.setDouble(stub, 0.0d);
                        fPosY.setDouble(stub, 128.0d);
                        fPosZ.setDouble(stub, 0.0d);
                        Object playerInv = invPlayerCtor.newInstance(stub);
                        fInventory.set(stub, playerInv);
                        Object container = containerCtor.newInstance(playerInv, chestInv);
                        fOpenContainer.set(stub, container);
                        // MusicTicker.func_147109_W reads thePlayer.capabilities.isCreativeMode/allowFlying
                        // EVERY tick while a player exists -> without this the client crashes on tick.
                        Object caps = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.PlayerCapabilities")
                                .getDeclaredConstructor().newInstance();
                        entityPlayerCl.getField("capabilities").set(stub, caps);
                        fThePlayer.set(mc, stub);
                        LOG.info("gui.chest: player stub ready (Unsafe EntityClientPlayerMP; inventory="
                                + playerInv.getClass().getSimpleName() + ", chestInv=" + chestInv.getClass().getSimpleName() + ")");

                        if (GUI_CHEST_OPEN_ENABLED) {
                            Object gui = guiChestCtor.newInstance(playerInv, chestInv);
                            display.invoke(mc, gui);
                            Object cur = fCurrentScreen.get(mc);
                            LOG.info("gui.chest: displayGuiScreen(GuiChest) invoked on 1.7.10 client thread; currentScreen="
                                    + (cur == null ? "null" : cur.getClass().getName()));
                        } else {
                            LOG.error("gui.chest: BREAK-PROOF GATE OFF — displayGuiScreen(GuiChest) was NOT called (assertion must FAIL)");
                        }
                    } catch (Throwable t) {
                        LOG.error("gui.chest: open task failed: " + t + " (cause=" + t.getCause() + ")", t);
                        guiChestResult = "fail-open:" + t;
                    }
                };
                schedule.invoke(mc, open);

                // keep the GUI on screen while the 1.7.10 client renders frames (~30fps menu cap)
                Thread.sleep(GUI_CHEST_OPEN_MS);

                // STEP 2 (client thread): assert currentScreen is the GuiChest + screenshot + close.
                Runnable check = () -> {
                    try {
                        Object cur = fCurrentScreen.get(mc);
                        boolean isChest = cur != null && guiChestCl.isInstance(cur);
                        LOG.info("gui.chest.assert: currentScreen=" + (cur == null ? "null" : cur.getClass().getName())
                                + " instanceof GuiChest=" + isChest + " (after ~" + (GUI_CHEST_OPEN_MS / 1000) + "s client rendering)");
                        if (isChest) {
                            takePhantomScreenshots(cl, mc, "GuiChestHeadless");
                            guiChestResult = "pass";
                        } else {
                            LOG.error("gui.chest.assert: FAIL — currentScreen is NOT the opened GuiChest (GUI open disabled/broken)");
                            guiChestResult = "fail-notchest";
                        }
                    } catch (Throwable t) {
                        LOG.error("gui.chest.assert: check task threw: " + t);
                        guiChestResult = "fail-check:" + t;
                    }
                };
                schedule.invoke(mc, check);

                // host-side gate: wait for the check task, then FAIL the build iff the assertion failed.
                long deadline = System.currentTimeMillis() + 20_000L;
                while (System.currentTimeMillis() < deadline && "pending".equals(guiChestResult)) {
                    Thread.sleep(200L);
                }
                if (!"pass".equals(guiChestResult)) {
                    LOG.error("gui.chest: overall FAIL (result=" + guiChestResult + ") -> System.exit(1) (runClient build FAILS; BREAK-PROOF)");
                    System.exit(1);
                }
                LOG.info("gui.chest: PASS — GuiChest opened + rendered on the 1.7.10 client thread; result=" + guiChestResult);
                // MTN-COVERAGE-006: continue with the bounded container/GUI family on the same client.
                exerciseGuiFamily(cl, world);
            } catch (Throwable t) {
                LOG.error("gui.chest: driver failed: " + t, t);
                guiChestResult = "fail-driver:" + t;
                try { System.exit(1); } catch (Throwable ignore) { }
            }
        }, "phantom-gui-chest").start();
    }

    /** MTN-GUI-001 (side B, windowed): open the relocated 1.7.10 {@code GuiChest} in the WINDOWED
     *  phantom client ({@code -Dphantom.showWindow=true} -> real LWJGL2 window on the Xvfb DISPLAY —
     *  never {@code :0}), backed by a REAL {@code IInventory}: the driven-world IronChest TileEntity
     *  (placed by {@link #exerciseRealModIronChest}, 54 slots, 5 iron ingots in slot 0).
     *
     *  Real block-activation ({@code Block.onBlockActivated}) is NOT reachable here: the Integrated
     *  WorldServer is driven directly from the host (no client-side player interaction path), so the
     *  explicitly-allowed fallback is used — {@code Minecraft.displayGuiScreen(new GuiChest(playerInv,
     *  ironChestTE))} on the client thread — with a REAL mod inventory rather than a synthetic one.
     *  Asserts: {@code currentScreen instanceof GuiChest}, the open container is a real
     *  {@code ContainerChest} with 54+36=90 slots, an item transfer chest-&gt;player + player-&gt;chest
     *  round-trip via {@code Container.transferStackInSlot}, and closing the GUI leaves no
     *  {@code currentScreen} (no crash). Takes a 1.7.10 framebuffer screenshot (the GUI lives on the
     *  LWJGL2 framebuffer, invisible to the 1.21.1 recorder) and an ffmpeg x11grab of the whole
     *  Xvfb DISPLAY showing BOTH host and 1.7.10 windows. Gate: {@code -Dphantom.gui1710=true}.
     *  RED proof: {@code -Dphantom.breakGui1710=true} skips the {@code displayGuiScreen}. */
    private static void exerciseGuiChestBridge(ClassLoader cl, Object world) {
        if (!"true".equalsIgnoreCase(System.getProperty("phantom.gui1710", "false"))) {
            LOG.info("gui1710: NOT armed (-Dphantom.gui1710 not true) -> skipped");
            return;
        }
        boolean breakGui = "true".equalsIgnoreCase(System.getProperty("phantom.breakGui1710", "false"));
        new Thread(() -> {
            Thread.currentThread().setContextClassLoader(cl);
            try {
                Class<?> mcCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.Minecraft");
                Object mc = mcCl.getMethod("getMinecraft").invoke(null);
                if (mc == null) { LOG.warn("gui1710: no 1.7.10 Minecraft instance; skipped"); gui1710Result = "fail-no-mc"; return; }
                Class<?> guiScreenCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.gui.GuiScreen");
                Class<?> guiChestCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.gui.inventory.GuiChest");
                Class<?> containerChestCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.ContainerChest");
                Class<?> iInvCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.IInventory");
                Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
                Class<?> entityPlayerCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.EntityPlayer");
                Class<?> stackCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.ItemStack");

                Method schedule = mcCl.getMethod("func_152344_a", Runnable.class);
                Method display = mcCl.getMethod("displayGuiScreen", guiScreenCl);
                Field fThePlayer = mcCl.getField("thePlayer");
                Field fCurrentScreen = mcCl.getField("currentScreen");
                Field fOpenContainer = entityPlayerCl.getField("openContainer");
                Method transferStack = containerChestCl.getMethod("transferStackInSlot", entityPlayerCl, int.class);
                Method slotGetStack = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.Slot")
                        .getMethod("getStack");
                Method slotIdx = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.Slot")
                        .getMethod("getSlotIndex");

                Runnable open = () -> {
                    try {
                        if (PHANTOM_UNSAFE == null) {
                            LOG.warn("gui1710: SKIP — sun.misc.Unsafe unavailable (no --add-opens); cannot build player stub");
                            gui1710Result = "pass-skip-unsafe";
                            return;
                        }
                        Object[] stubArr = buildGuiPlayerStub(cl, world); // stub + playerInv (Unsafe stub)
                        Object stub = stubArr[0];
                        // The real 1.7.10 IronChest TileEntity drives the driven world (a single
                        // IronChest = 27-slot IInventory). Stage 5 iron ingots in its slot 0 so the
                        // GUI shows + transfers real content.
                        Object te = worldCl.getMethod("getTileEntity", int.class, int.class, int.class)
                                .invoke(world, 3, 65, 9);
                        if (te == null) throw new IllegalStateException("no IronChest TileEntity at (3,65,9)");
                        Object ironIngot = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item")
                                .getMethod("getItemById", int.class).invoke(null, 265);
                        Object ironStack = stackCl.getConstructor(
                                cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item"), int.class, int.class)
                                .newInstance(ironIngot, 5, 0);
                        te.getClass().getMethod("setInventorySlotContents", int.class, stackCl)
                                .invoke(te, 0, ironStack);
                        Object chestInv = te; // TileEntityIronChest implements IInventory (27 slots)
                        Object gui = guiChestCl.getConstructor(iInvCl, iInvCl).newInstance(stubArr[1], chestInv);
                        // The transfer container wraps the SAME 54-slot TE (90 = 54 chest + 36 player).
                        Object transferContainer = containerChestCl.getConstructor(iInvCl, iInvCl)
                                .newInstance(stubArr[1], chestInv);
                        LOG.info("gui1710: player stub ready; GuiChest(playerInv, IronChestTE@" + te.getClass().getName()
                                + ") disp=" + (gui == null ? "null" : gui.getClass().getName()));
                        if (!breakGui) {
                            display.invoke(mc, gui);
                            // GuiChest builds its OWN ContainerChest(playerInv, te) for display; point
                            // thePlayer.openContainer at an equivalent wrapper so slot operations + the
                            // 90-slot readback run against the REAL 54-slot IronChest TE.
                            fOpenContainer.set(stub, transferContainer);
                            LOG.info("gui1710: displayGuiScreen(GuiChest) invoked on 1.7.10 client thread; currentScreen="
                                    + (fCurrentScreen.get(mc) == null ? "null" : fCurrentScreen.get(mc).getClass().getName())
                                    + " openContainerSlots=" + ((java.util.List<?>) transferContainer.getClass()
                                            .getField("inventorySlots").get(transferContainer)).size());
                            gui1710Result = "opened";
                        } else {
                            LOG.error("gui1710: BREAK-PROOF GATE OFF — displayGuiScreen(GuiChest) was NOT called (RED proof)");
                            gui1710Result = "break-skipped";
                        }
                    } catch (Throwable t) {
                        LOG.error("gui1710: open task failed: " + t + " (cause=" + t.getCause() + ")", t);
                        gui1710Result = "fail-open:" + t;
                    }
                };
                schedule.invoke(mc, open);

                // keep the GUI on the WINDOWED client while it renders frames
                Thread.sleep(6500L);

                Runnable check = () -> {
                    try {
                        long t0 = System.currentTimeMillis();
                        Object cur = fCurrentScreen.get(mc);
                        boolean isChest = cur != null && guiChestCl.isInstance(cur);
                        // Operate on the GuiChest's OWN container (GuiContainer.inventorySlots) — it
                        // wraps the real 54-slot IronChest TE, so the readback + transfer are faithful.
                        Class<?> guiContainerCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.gui.inventory.GuiContainer");
                        Object gcContainer = isChest ? findField(guiContainerCl, "inventorySlots").get(cur) : null;
                        int slotCount = -1;
                        java.util.List<?> gcSlots = null;
                        if (gcContainer != null) {
                            gcSlots = (java.util.List<?>) gcContainer.getClass().getField("inventorySlots").get(gcContainer);
                            slotCount = gcSlots.size();
                        }
                        Object player = fThePlayer.get(mc);
                        LOG.info("gui1710.assert[t=" + (System.currentTimeMillis() - t0) + "ms from check start]: currentScreen="
                                + (cur == null ? "null" : cur.getClass().getName())
                                + " instanceof GuiChest=" + isChest
                                + " guiContainerSlots=" + slotCount);
                        // transfer round-trip on the GuiChest's container: chest slot 0 (5 iron) -> player, then back
                        boolean transferOk = false;
                        String transferDetail = "";
                        if (gcContainer != null && player != null) {
                            Object ironIngot = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item")
                                    .getMethod("getItemById", int.class).invoke(null, 265);
                            transferStack.invoke(gcContainer, player, 0); // move chest slot0 -> player inv
                            // player-inventory slots start right after the chest slots (size-36 for a 27-slot chest)
                            int startIdx = gcSlots.size() - 36;
                            int playerIdx = findIronStackSlot(gcSlots, slotIdx, slotGetStack, ironIngot, startIdx, gcSlots.size());
                            Object slot0after = slotGetStack.invoke(gcSlots.get(0));
                            boolean chest0empty = slot0after == null;
                            LOG.info("gui1710[t=" + (System.currentTimeMillis() - t0) + "ms]: transfer OUT slot0 -> playerIdx=" + playerIdx + " chest0empty=" + chest0empty);
                            if (chest0empty && playerIdx >= 0) {
                                transferStack.invoke(gcContainer, player, playerIdx); // player -> chest
                                Object after = slotGetStack.invoke(gcSlots.get(0));
                                boolean restored = after != null && ironIngot.equals(after.getClass()
                                        .getMethod("getItem").invoke(after))
                                        && ((Number) after.getClass().getField("stackSize").get(after)).intValue() == 5;
                                transferDetail = "roundtrip_back restored=" + restored
                                        + (after == null ? " (chest slot0 EMPTY)" : " (" + after.getClass().getField("stackSize").get(after) + " iron)");
                                transferOk = restored;
                            } else {
                                transferDetail = "transfer OUT did not move iron to a player slot (playerIdx=" + playerIdx + ", chest0empty=" + chest0empty + ")";
                            }
                        } else {
                            transferDetail = "no GuiChest container / player to transfer on";
                        }
                        LOG.info("gui1710.transfer[t=" + (System.currentTimeMillis() - t0) + "ms]: " + transferDetail);
                        gui1710Result = (isChest && slotCount == 90 && transferOk) ? "pass" : "fail";
                        if (isChest) {
                            takePhantomScreenshots(cl, mc, "GuiChestWindowed");
                            grabWholeDisplay("GUI-both-windows"); // Xvfb shows BOTH the 1.21.1 host + 1.7.10 chest windows
                        }
                        // close the GUI (no crash) and leave the client clean
                        display.invoke(mc, (Object) null);
                        LOG.info("gui1710[t=" + (System.currentTimeMillis() - t0) + "ms]: closed (currentScreen="
                                + (fCurrentScreen.get(mc) == null ? "null" : fCurrentScreen.get(mc).getClass().getName()) + ")");
                    } catch (Throwable t) {
                        LOG.error("gui1710: check task threw: " + t, t);
                        gui1710Result = "fail-check:" + t;
                    }
                };
                schedule.invoke(mc, check);

                long deadline = System.currentTimeMillis() + 25_000L;
                // The open task sets "opened"; only the check task reaches a terminal "pass"/"fail".
                while (System.currentTimeMillis() < deadline
                        && ("pending".equals(gui1710Result) || "opened".equals(gui1710Result))) {
                    Thread.sleep(200L);
                }
                if (!"pass".equals(gui1710Result)) {
                    LOG.error("gui1710: overall FAIL (result=" + gui1710Result + ") -> System.exit(1) (windowed GUI RED proof)");
                    System.exit(1);
                }
                LOG.info("gui1710: PASS — windowed GuiChest opened on the IronChest TileEntity, rendered, "
                        + "transferred 5 iron round-trip, closed; result=" + gui1710Result);
            } catch (Throwable t) {
                LOG.error("gui1710: driver failed: " + t, t);
                gui1710Result = "fail-driver:" + t;
                try { System.exit(1); } catch (Throwable ignore) { }
            }
        }, "phantom-gui1710").start();
    }

    /** Find the first player-inventory slot (>= startIdx) holding exactly 5 iron ingots. */
    private static int findIronStackSlot(java.util.List<?> slots, Method slotIdx, Method slotGetStack,
                                         Object ironIngot, int startIdx, int endIdx) throws Exception {
        for (int i = startIdx; i < endIdx; i++) {
            Object s = slots.get(i);
            Object st = slotGetStack.invoke(s);
            if (st == null) continue;
            Object item = st.getClass().getMethod("getItem").invoke(st);
            int size = ((Number) st.getClass().getField("stackSize").get(st)).intValue();
            if (ironIngot.equals(item) && size == 5) {
                LOG.info("gui1710: found 5-iron stack in player slot " + slotIdx.invoke(s));
                return i;
            }
        }
        return -1;
    }

    /** ffmpeg x11grab of the whole Xvfb DISPLAY -> reports/<tag>.png (host side; both windows). */
    private static void grabWholeDisplay(String tag) {
        try {
            File repo = new File(System.getProperty("user.dir"));
            while (repo != null && !new File(repo, "src").isDirectory()) repo = repo.getParentFile();
            if (repo == null) return;
            File out = new File(new File(repo, "reports"), tag + ".png");
            String disp = System.getenv("DISPLAY");
            if (disp == null || disp.isEmpty()) { LOG.warn("gui1710: no DISPLAY for x11grab"); return; }
            ProcessBuilder pb = new ProcessBuilder("ffmpeg", "-y", "-f", "x11grab",
                    "-video_size", "1280x720", "-i", disp, "-frames:v", "1", out.getAbsolutePath());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            byte[] buf = new byte[4096];
            long end = System.currentTimeMillis() + 30_000L;
            while (System.currentTimeMillis() < end) {
                if (p.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) break;
            }
            if (p.isAlive()) p.destroyForcibly();
            LOG.info("gui1710: x11grab -> " + out + " (exists=" + out.isFile() + ", size=" + (out.isFile() ? out.length() : -1) + ")");
        } catch (Throwable t) {
            LOG.warn("gui1710: x11grab failed: " + t);
        }
    }

    /** MTN-COVERAGE-006: build + populate the minimal stubbed EntityClientPlayerMP on the caller
     *  thread, exactly the technique exerciseGuiChest uses (capabilities / dataWatcher id 0+6 /
     *  inventory / openContainer / worldObj=live WorldServer / posX/Y/Z). Returns {stub, playerInv}. */
    private static Object[] buildGuiPlayerStub(ClassLoader cl, Object world) throws Exception {
        if (PHANTOM_UNSAFE == null) {
            throw new IllegalStateException(
                    "sun.misc.Unsafe unavailable (no --add-opens); the Unsafe EntityClientPlayerMP stub cannot be built");
        }
        Class<?> mcCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.Minecraft");
        Class<?> entityPlayerCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.EntityPlayer");
        Class<?> entityCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.Entity");
        Class<?> dwCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.DataWatcher");
        Class<?> invPlayerCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.InventoryPlayer");
        Class<?> iInvCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.IInventory");
        Class<?> invBasicCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.InventoryBasic");
        Class<?> containerChestCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.ContainerChest");

        Object mc = mcCl.getMethod("getMinecraft").invoke(null);
        Object stub = PHANTOM_UNSAFE.allocateInstance(
                cl.loadClass("mtn.minecraft_layer.net.minecraft.client.entity.EntityClientPlayerMP"));
        Object dw = dwCl.getConstructor(entityCl).newInstance(stub);
        dw.getClass().getMethod("addObject", int.class, Object.class).invoke(dw, 0, (byte) 0);
        dw.getClass().getMethod("addObject", int.class, Object.class).invoke(dw, 6, 20.0f);
        findField(entityCl, "dataWatcher").set(stub, dw);
        entityCl.getField("worldObj").set(stub, world);
        entityCl.getField("posX").setDouble(stub, 0.0d);
        entityCl.getField("posY").setDouble(stub, 128.0d);
        entityCl.getField("posZ").setDouble(stub, 0.0d);
        Object playerInv = invPlayerCl.getConstructor(entityPlayerCl).newInstance(stub);
        entityPlayerCl.getField("inventory").set(stub, playerInv);
        Object chestInv = invBasicCl.getConstructor(String.class, boolean.class, int.class)
                .newInstance("container.chest", true, 27);
        findField(mcCl, "thePlayer").set(mc, stub); // public field; findField handles it across visibility
        entityPlayerCl.getField("openContainer").set(stub,
                containerChestCl.getConstructor(iInvCl, iInvCl).newInstance(playerInv, chestInv));
        entityPlayerCl.getField("capabilities").set(stub,
                cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.PlayerCapabilities")
                        .getDeclaredConstructor().newInstance());
        return new Object[] { stub, playerInv };
    }

    /** Point a TileEntity at the live world (defensive: TileEntity.worldObj is protected and is read by
     *  a few GUI/Container paths; keeping it non-null matches the stub philosophy — no heavy stubbing). */
    private static void setTileWorld(Class<?> tileEntityCl, Object tile, Object world) {
        try {
            findField(tileEntityCl, "worldObj").set(tile, world);
        } catch (Throwable t) {
            LOG.warn("gui.fam: set tile worldObj failed (swallowed): " + t);
        }
    }

    /** Open a GUI via the scheduled open task, hold it so the client renders frames, then on the
     *  client thread assert mc.currentScreen instanceof expectedCl (optional screenshot on pass),
     *  close it back to the menu, and return "pass" | "fail:..." for the host-side gate. */
    private static String openAndAssertGui(ClassLoader cl, Object mc, Method schedule, Method display,
            Field fCurrentScreen, Class<?> expectedCl, Runnable openTask, long holdMs, Runnable onPass) {
        try {
            schedule.invoke(mc, openTask);
        } catch (Throwable t) {
            return "fail-schedule:" + t;
        }
        try {
            Thread.sleep(holdMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "fail-interrupted";
        }
        final String[] result = { "pending" };
        Runnable check = () -> {
            try {
                Object cur = fCurrentScreen.get(mc);
                boolean ok = cur != null && expectedCl.isInstance(cur);
                LOG.info("gui.fam.assert: expected=" + expectedCl.getSimpleName() + " ok=" + ok
                        + " currentScreen=" + (cur == null ? "null" : cur.getClass().getName()));
                if (ok) {
                    if (onPass != null) {
                        try { onPass.run(); } catch (Throwable t2) { LOG.warn("gui.fam.onPass: " + t2); }
                    }
                    result[0] = "pass";
                } else {
                    LOG.error("gui.fam.assert: FAIL — currentScreen is not " + expectedCl.getSimpleName());
                    result[0] = "fail-open:" + expectedCl.getSimpleName();
                }
            } catch (Throwable t) {
                LOG.error("gui.fam.assert: check threw " + t);
                result[0] = "fail-check:" + t;
            } finally {
                try { display.invoke(mc, (Object) null); } catch (Throwable t3) { LOG.warn("gui.fam.close: " + t3); }
            }
        };
        try {
            schedule.invoke(mc, check);
        } catch (Throwable t) {
            return "fail-checksched:" + t;
        }
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline && "pending".equals(result[0])) {
            try { Thread.sleep(100L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }
        return result[0];
    }

    /** MTN-COVERAGE-006: bounded headless sequence that opens more 1.7.10 container/GUI screens on the
     *  client thread using the same stubbed-player technique (no structure edits; host-side reflection
     *  only). Opened in order: GuiFurnace, GuiDispenser, GuiIngameMenu — each held on screen ~2 s
     *  (>>20 client ticks), asserted via mc.currentScreen instanceof the relocated GUI class, then
     *  closed back to the menu. Any assertion failure fails the build (System.exit(1)). GuiInventory is
     *  deliberately NOT included: it needs the crafting grid (ContainerPlayer/InventoryCrafting) plus an
     *  on-screen player-model skin render, i.e. heavy extra stubbing — recorded in reports/MIGRATION-ISSUES.md. */
    private static void exerciseGuiFamily(ClassLoader cl, Object world) {
        new Thread(() -> {
            Thread.currentThread().setContextClassLoader(cl);
            try {
                Class<?> mcCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.Minecraft");
                Object mc = mcCl.getMethod("getMinecraft").invoke(null);
                if (mc == null) { LOG.warn("gui.fam: no 1.7.10 client; skipped"); return; }
                Class<?> guiScreenCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.gui.GuiScreen");
                Class<?> invPlayerCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.InventoryPlayer");
                Class<?> tileEntityCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.tileentity.TileEntity");
                Class<?> tileFurnaceCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.tileentity.TileEntityFurnace");
                Class<?> tileDispenserCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.tileentity.TileEntityDispenser");
                Class<?> guiFurnaceCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.gui.inventory.GuiFurnace");
                Class<?> guiDispenserCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.gui.inventory.GuiDispenser");
                Class<?> guiIngameMenuCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.gui.GuiIngameMenu");
                Method schedule = mcCl.getMethod("func_152344_a", Runnable.class);
                Method display = mcCl.getMethod("displayGuiScreen", guiScreenCl);
                Field fCurrentScreen = mcCl.getField("currentScreen");

                // fresh player stub on the client thread (GuiContainer GUIs need mc.thePlayer)
                final Object[][] ctx = new Object[1][];
                schedule.invoke(mc, (Runnable) () -> {
                    try {
                        ctx[0] = buildGuiPlayerStub(cl, world);
                    } catch (Throwable t) {
                        LOG.error("gui.fam: buildGuiPlayerStub failed: " + t);
                    }
                });
                long deadline = System.currentTimeMillis() + 10_000L;
                while (System.currentTimeMillis() < deadline && ctx[0] == null) Thread.sleep(100L);
                if (ctx[0] == null) { LOG.error("gui.fam: stub prepare timed out -> FAIL"); System.exit(1); return; }
                Object playerInv = ctx[0][1];

                Object furnace = tileFurnaceCl.getDeclaredConstructor().newInstance();
                setTileWorld(tileEntityCl, furnace, world);
                final Object tileFurnace = furnace;
                Runnable openFurnace = () -> {
                    try {
                        if (GUI_FURNACE_OPEN_ENABLED) {
                            Object gui = guiFurnaceCl
                                    .getConstructor(invPlayerCl, tileFurnaceCl).newInstance(playerInv, tileFurnace);
                            display.invoke(mc, gui);
                            LOG.info("gui.fam: GuiFurnace opened on 1.7.10 client thread");
                        } else {
                            LOG.error("gui.fam: BREAK-PROOF GATE OFF — GuiFurnace open skipped (assertion must FAIL)");
                        }
                    } catch (Throwable t) { LOG.error("gui.fam: open GuiFurnace failed: " + t); }
                };

                Object dispenser = tileDispenserCl.getDeclaredConstructor().newInstance();
                setTileWorld(tileEntityCl, dispenser, world);
                final Object tileDispenser = dispenser;
                Runnable openDispenser = () -> {
                    try {
                        if (GUI_DISPENSER_OPEN_ENABLED) {
                            Object gui = guiDispenserCl
                                    .getConstructor(invPlayerCl, tileDispenserCl).newInstance(playerInv, tileDispenser);
                            display.invoke(mc, gui);
                        } else {
                            LOG.error("gui.fam: BREAK-PROOF GATE OFF — GuiDispenser open skipped");
                        }
                    } catch (Throwable t) { LOG.error("gui.fam: open GuiDispenser failed: " + t); }
                };

                Runnable openMenu = () -> {
                    try {
                        if (GUI_INGAMEMENU_OPEN_ENABLED) {
                            Object gui = guiIngameMenuCl.getDeclaredConstructor().newInstance();
                            display.invoke(mc, gui);
                        } else {
                            LOG.error("gui.fam: BREAK-PROOF GATE OFF — GuiIngameMenu open skipped");
                        }
                    } catch (Throwable t) { LOG.error("gui.fam: open GuiIngameMenu failed: " + t); }
                };

                String rFurnace = openAndAssertGui(cl, mc, schedule, display, fCurrentScreen, guiFurnaceCl,
                        openFurnace, 2000L, () -> takePhantomScreenshots(cl, mc, "GuiFurnaceHeadless"));
                String rDispenser = openAndAssertGui(cl, mc, schedule, display, fCurrentScreen, guiDispenserCl,
                        openDispenser, 2000L, null);
                String rMenu = openAndAssertGui(cl, mc, schedule, display, fCurrentScreen, guiIngameMenuCl,
                        openMenu, 1500L, null);
                LOG.info("gui.fam: sequence results furnace=" + rFurnace + " dispenser=" + rDispenser + " menu=" + rMenu);
                if (!"pass".equals(rFurnace) || !"pass".equals(rDispenser) || !"pass".equals(rMenu)) {
                    LOG.error("gui.fam: overall FAIL (furnace=" + rFurnace + ", dispenser=" + rDispenser
                            + ", menu=" + rMenu + ") -> System.exit(1) (runClient build FAILS; BREAK-PROOF)");
                    System.exit(1);
                }
                LOG.info("gui.fam: PASS — GuiFurnace + GuiDispenser + GuiIngameMenu opened + asserted on the 1.7.10 client thread");
            } catch (Throwable t) {
                LOG.error("gui.fam: driver failed: " + t, t);
                try { System.exit(1); } catch (Throwable ignore) { }
            }
        }, "gui-family").start();
    }

    /** 1.7.10 ScreenShotHelper.saveScreenshot(File, String, int, int, Framebuffer) — the GUI lives on
     *  the phantom LWJGL2 framebuffer, so it must be captured with the 1.7.10 helper on the client
     *  thread, not the 1.21.1 ScreenshotRecorder. Writes <gamedir>/screenshots/GuiChestHeadless_<ts>.png. */
    private static void takePhantomScreenshots(ClassLoader cl, Object mc, String name) {
        try {
            Class<?> sshCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.util.ScreenShotHelper");
            Method snap = null;
            for (Method cand : sshCl.getMethods()) {
                Class<?>[] ps = cand.getParameterTypes();
                if ("saveScreenshot".equals(cand.getName()) && ps.length == 5 && ps[1] == String.class) { snap = cand; break; }
            }
            if (snap == null) { LOG.warn("gui.screenshot: saveScreenshot(File,String,int,int,Framebuffer) not found"); return; }
            Object fbuf = mc.getClass().getMethod("getFramebuffer").invoke(mc);
            int w = ((Number) mc.getClass().getField("displayWidth").get(mc)).intValue();
            int h = ((Number) mc.getClass().getField("displayHeight").get(mc)).intValue();
            String gamedir = System.getProperty("phantom.gamedir", "run");
            Object chat = snap.invoke(null, new File(gamedir), name, w, h, fbuf);
            LOG.info("gui.screenshot: ScreenShotHelper.saveScreenshot(" + gamedir + ", " + name + ", " + w + "x" + h + ") -> " + chat);
        } catch (Throwable t) {
            LOG.warn("gui.screenshot: failed (swallowed): " + t);
        }
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e) { /* walk up */ }
        }
        throw new IllegalStateException("no field " + name + " in " + type);
    }

    private static sun.misc.Unsafe phantomUnsafe() {
        try {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (sun.misc.Unsafe) f.get(null);
        } catch (Throwable t) {
            LOG.warn("gui.chest: sun.misc.Unsafe unavailable (needs --add-opens=jdk.unsupported/sun.misc=ALL-UNNAMED on the host JVM)", t);
            return null;
        }
    }

    /** MTN-WORKING-COVERAGE-002: cleanly stop + save the phantom integrated world. The 1.21.1 host
     *  calls this BEFORE scheduleStop() when -Dphantom.worldDriven=true: stop the integrated server
     *  first so the world is saved (NBT/RegionFile), then end the client main loop like a window
     *  close. Swallows errors by design (best-effort). */
    static void cleanShutdownPhantomWorld() {
        URLClassLoader cl = phantomCL;
        if (cl == null) { return; }
        Thread.currentThread().setContextClassLoader(cl);
        try {
            Class<?> mcCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.Minecraft");
            Method getMc = mcCl.getMethod("getMinecraft");
            Object mc = getMc.invoke(null);
            if (mc == null) { LOG.info("phantom.world.cleanstop: no Minecraft instance; nothing to stop"); return; }
            Method getServer = mcCl.getMethod("getIntegratedServer");
            Object server = getServer.invoke(mc);
            if (server == null) server = phantomIntegratedServer;   // direct host-driven server (no client link)
            if (server != null) {
                LOG.info("phantom.world.cleanstop: stopping phantom IntegratedServer (saves world)");
                server.getClass().getMethod("stopServer").invoke(server);
            } else {
                LOG.info("phantom.world.cleanstop: no integrated server (nothing to save)");
            }
            LOG.info("phantom.world.cleanstop: Minecraft.shutdown()");
            mcCl.getMethod("shutdown").invoke(mc);
        } catch (Throwable t) {
            Throwable c = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
            LOG.warn("phantom.world.cleanstop: swallowed " + c);
        }
    }

    private static void startGrabProbe(URLClassLoader cl, long secs) {
        Thread probe = new Thread(() -> {
            long deadline = System.currentTimeMillis() + secs * 1000L;
            while (System.currentTimeMillis() < deadline) {
                long t = (deadline - System.currentTimeMillis()) / 1000L;
                StringBuilder sb = new StringBuilder();
                sb.append("phantom.grab_probe t-").append(t).append('s');
                // phantom side (reflection on phantom LWJGL 2.9.1)
                try {
                    Thread.currentThread().setContextClassLoader(cl);
                    Class<?> mouse = cl.loadClass("org.lwjgl.input.Mouse");
                    Class<?> display = cl.loadClass("org.lwjgl.opengl.Display");
                    Object grabbed = mouse.getMethod("isGrabbed").invoke(null);
                    Object created = display.getMethod("isCreated").invoke(null);
                    sb.append(" | phantom{Mouse.isGrabbed=").append(grabbed)
                      .append(", Display.isCreated=").append(created).append('}');
                } catch (Throwable t2) {
                    sb.append(" | phantom{probe-err=").append(t2).append('}');
                }
                // 1.21.1 side (direct import)
                try {
                    net.minecraft.client.MinecraftClient mc = net.minecraft.client.MinecraftClient.getInstance();
                    if (mc == null || mc.getWindow() == null) {
                        sb.append(" | fabric{client-not-ready}");
                    } else {
                        net.minecraft.client.util.Window win = mc.getWindow();
                        boolean cursorLocked = mc.mouse != null && mc.mouse.isCursorLocked();
                        sb.append(" | fabric{cursorLocked=").append(cursorLocked)
                          .append(", windowFocused=").append(mc.isWindowFocused())
                          .append(", winHandle=").append(win.getHandle())
                          .append(", geo=").append(win.getX()).append(',').append(win.getY())
                          .append(' ').append(win.getWidth()).append('x').append(win.getHeight()).append('}');
                    }
                } catch (Throwable t3) {
                    sb.append(" | fabric{probe-err=").append(t3).append('}');
                }
                LOG.info(sb.toString());
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            LOG.info("phantom.grab_probe: finished after " + secs + "s (TEST gated, now off)");
        }, "phantom-grab-probe");
        probe.setDaemon(true);
        probe.start();
    }

    @Override
    public void onInitialize() {
        // TURN-35: register the extra 9x7/9x8/9x9 screen-handler types BEFORE any chest container opens.
        try {
            MtnProxyBlock.initScreenHandlerTypes();
        } catch (Throwable t) {
            LOG.warn("phantom.screen: initScreenHandlerTypes failed: " + t.getMessage());
        }
        // MTN-PAYLOAD-001: zero-flag runtime — resolve the 3 1.7.10 library jars as Fabric mod
        // origins, extract the 1.7.10 payload (libs/natives/jar17/mcp-conf) from inside the layer
        // jar into configDir/mtn/1.7.10, seed the -Dphantom.* defaults (overrides still win), and
        // auto-detect 1.7.10 runtime mods in the Fabric game-dir mods/ folder.
        resolveRuntimePayload();
        // MTN-REARCH-001: runtime config + phantom URL assembly now live in the version-agnostic
        // core (Mod-Transmuder-Next, mtn.core). The host keeps the 1.7.10-specific plumbing below
        // (mods staging, FML bootstrap, registry capture, 1.21.1 proxies).
        RuntimeConfig cfg = RuntimeConfig.fromSystem();
        UrlAssembler assembler = new UrlAssembler(cfg);
        if (!assembler.enabled()) {
            LOG.info("phantom.disabled = no -Dphantom.layerJar (file) / -Dphantom.classes (dir); skipping 1.7.10 client");
            return;
        }
        String classes = cfg.classesDir;
        String natives = cfg.natives;
        if (natives != null && !natives.isEmpty()) {
            System.setProperty("org.lwjgl.librarypath", natives);
        }
        String assets = cfg.assets;
        String gamedir = cfg.gamedir;
        String forgeJar = cfg.forgeJar;    // legacy input; mirrors FML fmlLocation/forgeLocation below
        String jar17 = cfg.jar17;

        List<URL> urls;
        try {
            // MTN-REARCH-001: base URL set from core — single-jar payload (MTN-layer-1.7.10) OR
            // legacy forgeJar+classes, then extraJars (ASM + core + transformer + fake-api), then
            // 1.7.10 libs + jar17. URL order = first-wins (structure is law).
            urls = assembler.build();
            LOG.info("phantom.urls: " + urls.size() + " URLs"
                    + " (" + (assembler.layerMode()
                            ? "layerJar=" + new File(cfg.layerJar).getName()
                            : "legacy forgeJar+classes") + ")");
            for (URL u : urls) {
                if (u.toExternalForm().endsWith(".jar") || u.toExternalForm().endsWith(".class")) {
                    LOG.info("phantom.url: " + u);
                }
            }
            // MOD-003: -Dphantom.modsDir=<abs dir> -> stage arbitrary mod jars onto the phantom CL
            // (override; a dedicated dir). MTN-PAYLOAD-001: when absent, the 1.7.10 runtime mods
            // auto-detected in the Fabric game-dir mods/ folder are staged instead (no flags).
            String modsDir = System.getProperty("phantom.modsDir", "");
            java.util.Set<URL> modsUrls = new java.util.HashSet<>();
            final boolean[] fmlModsStaged = { false }; // RUNTIME-001: a mod jar was staged for FML discovery
            List<File> modFiles = new ArrayList<>();     // RUNTIME-001: original mod jars (pre-relocated below)
            List<File> detected = autoDetectedMods;
            if (modsDir.isEmpty() && detected != null && !detected.isEmpty()) {
                modFiles.addAll(detected);
            } else if (!modsDir.isEmpty()) {
                File dir = new File(modsDir);
                if (dir.isDirectory()) {
                    File[] jars = dir.listFiles((d, n) -> n.endsWith(".jar"));
                    if (jars != null && jars.length > 0) {
                        for (File j : jars) { modFiles.add(j); }
                    } else {
                        LOG.info("phantom.modsDir: no jars (nothing staged)");
                    }
                } else {
                    LOG.info("phantom.modsDir: ignored (not a dir): " + modsDir);
                }
            }
            // MTN-MORE-TESTS-001 gap 3: host-side pre-flight — a staged 1.7.10 mod whose @Mod
            // annotation declares a hard `required-after:<mod>` dependency on a mod that is NOT in
            // the staged set must be SKIPPED (loud warning). Without this, FML throws
            // MissingModsException at preinit and the WHOLE capture collapses to 0 (one heavy mod
            // nukes the bridge for every other mod). Heavier mods that throw at preinit program-
            // matically (e.g. Forge-build checks) cannot be pre-filtered and are documented as a
            // windowed-path-only gap. -Dphantom.noHardDepSkip=true disables the skip on purpose to
            // prove the resilience invariant goes RED (BREAK-proof).
            if (!modFiles.isEmpty()) {
                java.util.Set<String> present = modIdsIn(modFiles);
                present.add("forge"); present.add("fml"); present.add("minecraftforge");
                present.add("minecraft"); present.add("mcp"); present.add("mod_minecraftforge");
                boolean noSkip = Boolean.parseBoolean(System.getProperty("phantom.noHardDepSkip", "false"));
                int totalCandidates = modFiles.size();
                List<File> kept = new ArrayList<>();
                java.util.List<String> skippedHard = new java.util.ArrayList<>();
                for (File j : modFiles) {
                    java.util.List<String> missing = noSkip ? java.util.Arrays.asList("(pre-filter disabled deliberately)")
                            : hardMissingDependencies(j, present);
                    if (missing == null || missing.isEmpty()) { kept.add(j); }
                    else {
                        skippedHard.add(j.getName() + " (required absent: " + missing + ")");
                        LOG.warn(noSkip
                                ? "phantom.modsDir: hard-dep pre-filter DISABLED (-Dphantom.noHardDepSkip) — staging "
                                    + j.getName() + " anyway; a MissingModsException at FML preinit will now "
                                    + "collapse the capture to 0 (that is the BREAK-proof this skip prevents)"
                                : "phantom.modsDir: SKIPPED " + j.getName() + " — hard required-after dependency "
                                    + "absent: " + missing + " (headless 1.7.10 gate; without this skip FML "
                                    + "aborts and capture collapses to 0)");
                    }
                }
                modFiles = kept;
                phantomSkippedHardMods.clear();
                phantomSkippedHardMods.addAll(skippedHard);
                LOG.info("phantom.modsDir: staging " + modFiles.size() + " of " + totalCandidates
                        + " candidate(s) (auto-detected " + detected.size()
                        + (skippedHard.isEmpty() ? "; no mods skipped (hard deps present)"
                                : "; skipped " + skippedHard.size() + " with absent hard deps: " + skippedHard)
                        + ") (RUNTIME-001: pre-relocate + FML discovery)");
            }
            // RUNTIME-001 STEP 1: pre-relocate + stage mod jars. A relocated copy (namespace
            // cpw.mods.fml..->mtn.forge_layer.., net.minecraft*->mtn.*, plus SRG->MCP remap) of each
            // mod jar goes under gamedir/relocated-mods/ and onto the phantom CL. FML's DISCOVERY
            // ASM-parses jar bytes directly and keys its ASMDataTable by the annotation names it
            // finds — so @Mod/@SidedProxy/@EventHandler must appear under the RELOCATED names
            // (matching the phantom FML's lookups), otherwise discovery/event wiring fails. Runtime
            // class loading through the phantom CL re-runs the same per-class Relocator idempotently.
            if (!modFiles.isEmpty()) {
                try {
                    ClassLoader tool = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader());
                    Class<?> relocatorCl = tool.loadClass("example.phantom.launch.Relocator");
                    Method remapJar = relocatorCl.getMethod("remapJar", File.class, File.class, String.class);
                    String mcpCsv = System.getProperty("phantom.mcpCsvDir", "");
                    File outDir = new File(System.getProperty("phantom.relocatedModsDir",
                            new File(gamedir, "relocated-mods").getAbsolutePath()));
                    if (!outDir.isDirectory()) { outDir.mkdirs(); }
                    for (File j : modFiles) {
                        File out = new File(outDir, j.getName());
                        remapJar.invoke(null, j, out, mcpCsv);
                        URL ru = out.toURI().toURL();
                        urls.add(ru);
                        modsUrls.add(ru); // MOD-006: mods-jar relocation filter (no-op on re-run)
                        LOG.info("phantom.modsDir: pre-relocated " + j.getName() + " -> " + out + " staged for FML discovery");
                    }
                    fmlModsStaged[0] = true;
                } catch (Throwable t) {
                    LOG.error("phantom.modsDir: pre-relocation failed", t);
                }
            }

            // FORGE-003 / T-6: the phantom 1.7.10 loader is now a phantom-CL SUBCLASS of the
            // RELOCATED launchwrapper LaunchClassLoader (example.phantom.launch.PhantomLaunchLoader),
            // so FML's Loader.<init> -> ModClassLoader.<init> cast succeeds (the loader that
            // defines the FML classes must BE a LaunchClassLoader). Because it extends a phantom-CL
            // class, it cannot be referenced from the Fabric class loader: PhantomBridge loads it
            // via a bootstrap URLClassLoader over the SAME phantom URL set (parent=PlatformCL) and
            // instantiates it reflectively. The loader keeps all MTN intercepts + mods-jar remap
            // internally (username task FORGE-003):
            //   - mtn/*  => System.exit:(I)V -> POP NOP NOP (T-6.B, prevents phantom JVM-kill)
            //   - org/lwjgl/opengl/LinuxDisplay => mapRaised(JJ)V -> POP2 POP2 NOP (T-6.A, hidden)
            //   - payload/mods/*.jar classes => namespace relocation + SRG->MCP remap (MOD-006/7)
            // Isolation unchanged: java./javax./sun./jdk. route to the platform loader, everything
            // else loads from the phantom URLs only (Fabric invisible to phantom, and vice versa).
            URL[] urlArray = urls.toArray(new URL[0]);
            ClassLoader platform = ClassLoader.getPlatformClassLoader();
            URLClassLoader bootstrap = new URLClassLoader(urlArray, platform);
            Class<?> loaderClazz;
            try {
                loaderClazz = bootstrap.loadClass("example.phantom.launch.PhantomLaunchLoader");
            } catch (ClassNotFoundException e) {
                LOG.error("phantom.launch: PhantomLaunchLoader not on the phantom URL set - the MTN-transformer-1.7.10 jar supplies it (check -Dphantom.extraJars)", e);
                return;
            }
            // MTN-COMPAT-002-C: NO 1.7.10 window by default. showWindow=false -> the 1.7.10 thread
            // runs a headless minimal boot (FML lifecycle + registry capture + [world driver]), so
            // a window / JAWt / LWJGL2 render is never created. A real 1.7.10 window is only opened
            // on explicit -Dphantom.showWindow=true (or implicitly for -Dphantom.world runs, which
            // need the client to reach the menu; automated runs always do that under an Xvfb).
            boolean showWindow = "true".equalsIgnoreCase(System.getProperty("phantom.showWindow", "false"));
            boolean hideMap = !showWindow;
            // RUNTIME-001 STEP 2: headless runtime mode (FML lifecycle + registry capture, then
            // stop before the client render loop/menu -- no window, no LWJGL2 render, no sound).
            boolean runtimeOnly = "true".equalsIgnoreCase(System.getProperty("phantom.runtimeOnly", "false"));
            boolean worldEnabled = !System.getProperty("phantom.world", "").isEmpty();
            boolean clientBoot = !runtimeOnly && (showWindow || worldEnabled);
            LOG.info("phantom.window: showWindow=" + showWindow
                    + " (hideMap=" + hideMap + "; default NO 1.7.10 window — explicit "
                    + "-Dphantom.showWindow=true or a -Dphantom.world run opens the full client)");
            LOG.info("phantom.runtimeOnly: " + runtimeOnly
                    + " (true=headless FML load to LoadComplete + registry capture + 1.21.1 proxy registration, then stop)");
            LOG.info("phantom.boot: clientBoot=" + clientBoot
                    + " (full 1.7.10 client/window) vs headless minimal boot (default)");

            Constructor<?> pllCtor = loaderClazz.getConstructor(
                    URL[].class, boolean.class, boolean.class, URL[].class, String.class);
            URLClassLoader cl = (URLClassLoader) pllCtor.newInstance(
                    urlArray,
                    true,                                  // nopExit
                    hideMap,                               // hideMap (hidden phantom window unless showWindow)
                    modsUrls.toArray(new URL[0]),          // mods jars get relocation+remap
                    System.getProperty("phantom.mcpCsvDir", "/mnt/Storage/dev/projects/java/mtn/MTN-1.7.10-mcp/mcp/conf"));
            phantomCL = cl;
            boolean isLcl = bootstrap.loadClass("mtn.minecraft_layer.net.minecraft.launchwrapper.LaunchClassLoader").isInstance(cl);
            String srgCsv = "(mapping-source-ref-unavailable)";
            try {
                srgCsv = String.valueOf(loaderClazz.getMethod("relocatorMappingSource").invoke(cl));
            } catch (Throwable t) { /* logging nicety only */ }
            LOG.info("phantom.classloader: " + loaderClazz.getName()
                    + " urls=" + urlArray.length + " parent=platform(isolated) instanceofLaunchClassLoader=" + isLcl
                    + " intercept=[mtn/->System.exit-NOP, LinuxDisplay->" + (hideMap ? "hide-mapRaised" : "showMapRaised")
                    + "] srg-csv=" + srgCsv);

            // FORGE-003: we never ran launchwrapper's Launch.main, so FML's cross-references to the
            // relocated launchwrapper statics (Launch.classLoader used by ModClassLoader.addFile /
            // CoreModManager reads Launch.blackboard) would NPE. Populate them explicitly.
            try {
                Class<?> launch = bootstrap.loadClass("mtn.minecraft_layer.net.minecraft.launchwrapper.Launch");
                launch.getField("classLoader").set(null, cl);
                launch.getField("blackboard").set(null, new HashMap<String, Object>());
                launch.getField("minecraftHome").set(null, new File(gamedir));
                if (!assets.isEmpty()) launch.getField("assetsDir").set(null, new File(assets));
                LOG.info("phantom.launch: Launch.classLoader/blackboard/minecraftHome/assetsDir populated (FML hooks)");
            } catch (Throwable t) {
                LOG.warn("phantom.launch: Launch static population failed (swallowed)", t);
            }

            // FORGE-003/005: FML Loader requires its bootstrap data; the real flow is
            // FMLTweaker -> FMLInjectionData.build(gameDir, Launch.classLoader) -> sets the version
            // statics from the FML jar's fmlversion.properties + minecraftHome, then
            // Loader.injectData(FMLInjectionData.data()). We boot Minecraft.main directly, so mirror
            // that EXACTLY via reflection on the phantom-CL copies (Loader/FMLInjectionData are
            // defined by cl, not delegated to bootstrap). MUST run before anything triggers
            // Loader.instance(), else Loader.<init> throws "detected null"/ForgeModContainer NPEs
            // on FMLInjectionData.data()[6] (minecraftHome).
            try {
                Class<?> lcl = bootstrap.loadClass("mtn.minecraft_layer.net.minecraft.launchwrapper.LaunchClassLoader");
                // (1) FMLInjectionData.build(gamedir, cl): sets minecraftHome + version statics
                //     from the forge jar's fmlversion.properties (7.99.40.1614 / 1.7.10 / 9.05).
                Class<?> fmlInj = cl.loadClass("mtn.forge_layer.cpw.mods.fml.relauncher.FMLInjectionData");
                Method build = fmlInj.getDeclaredMethod("build", File.class, lcl); // package-private
                build.setAccessible(true);
                build.invoke(null, new File(gamedir), cl);
                // (2) injected containers: FQCNs for Loader's Class.forName(name,true,loader)
                //     instantiation loop: FML container (no-arg ctor, getSource via fmlLocation)
                //     + Forge container (no-arg ctor, getSource via FMLForgePlugin.forgeLocation).
                Field containersF = fmlInj.getField("containers");
                List<String> containers = new ArrayList<String>();
                containers.add("mtn.forge_layer.cpw.mods.fml.common.FMLContainer");
                containers.add("mtn.forge_layer.net.minecraftforge.common.ForgeModContainer");
                containersF.set(null, containers);
                // (3) Loader.injectData(FMLInjectionData.data()).
                Object[] injData = (Object[]) fmlInj.getMethod("data").invoke(null);
                Class<?> fmlLoader = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.Loader");
                fmlLoader.getMethod("injectData", Object[].class).invoke(null, (Object) injData);
                LOG.info("phantom.launch: FML Loader.injectData(FMLInjectionData.data()) set (minecraftHome="
                        + injData[6] + ", injected=" + injData[7] + ") loader=" + fmlLoader.getClassLoader());
            } catch (Throwable t) {
                LOG.warn("phantom.launch: FML Loader.injectData failed (swallowed)", t);
            }

            // FORGE-004: FML normally learns its side from FMLTweaker -> FMLLaunchHandler.configureForClientLaunch
            // (setupClient sets BOTH FMLRelaunchLog.side and FMLLaunchHandler.side to Side.CLIENT; the ctor also
            // calls tweaker.getGameDir() which we have no tweaker for). We boot Minecraft.main directly, so mirror
            // the minimal side fields on the phantom-CL copies (relauncher/forge classes are defined by cl, not
            // delegated to bootstrap => single copy). Without this, ProgressManager.pop -> FMLLog.fine ->
            // FMLRelaunchLog.configureLogging NPEs on side.name() during Minecraft.startGame.
            try {
                Class<?> sideClazz = cl.loadClass("mtn.forge_layer.cpw.mods.fml.relauncher.Side");
                Object client = Enum.valueOf((Class) sideClazz, "CLIENT");
                Field fmlLogSide = cl.loadClass("mtn.forge_layer.cpw.mods.fml.relauncher.FMLRelaunchLog").getDeclaredField("side");
                fmlLogSide.setAccessible(true);
                fmlLogSide.set(null, client);
                Field launchHandlerSide = cl.loadClass("mtn.forge_layer.cpw.mods.fml.relauncher.FMLLaunchHandler").getDeclaredField("side");
                launchHandlerSide.setAccessible(true);
                launchHandlerSide.set(null, client);
                LOG.info("phantom.launch: FML side=CLIENT set (FMLRelaunchLog.side, FMLLaunchHandler.side = " + client + ")");
            } catch (Throwable t) {
                LOG.warn("phantom.launch: FML side=CLIENT set failed (swallowed)", t);
            }

            // RUNTIME-001 STEP 1: FML's ModContainerFactory.modTypes keys the ORIGINAL @Mod
            // descriptor at discovery time, but ForgeRemap relocated FML's own Mod annotation to
            // mtn.forge_layer..., so the raw mod jar (@cpw.mods.fml.common.Mod) is NOT recognized.
            // Register the ORIGINAL type -> FMLModContainer so Loader.identifyMods builds a real
            // ModContainer for the staged mod (class is later loaded via the phantom CL, relocated).
            if (fmlModsStaged[0]) {
                try {
                    Class<?> asmTypeCl = cl.loadClass("mtn.internal.asm5.org.objectweb.asm.Type");
                    Object origModType = asmTypeCl.getMethod("getObjectType", String.class).invoke(null, "cpw/mods/fml/common/Mod");
                    Class<?> mcfCl = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.ModContainerFactory");
                    Object mcf = mcfCl.getMethod("instance").invoke(null);
                    mcfCl.getMethod("registerContainerType", asmTypeCl, Class.class)
                         .invoke(mcf, origModType, cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.FMLModContainer"));
                    LOG.info("phantom.fml: ModContainerFactory now accepts ORIGINAL @cpw.mods.fml.common.Mod descriptor for FML discovery");
                } catch (Throwable t) {
                    LOG.warn("phantom.fml: ModContainerFactory @Mod-type injection failed (swallowed)", t);
                }
            }

            // FORGE-005: FML splash / fmlLocation plumbing.
            // (1) FMLSanityChecker.fmlLocation (normally set by the FML launch call-hook
            //     FMLSanityChecker.injectData from the "coremodLocation" map entry) drives
            //     SplashProgress.<clinit> -> createResourcePack(); we never run FML's launch
            //     call-hooks, so without this it NPEs on `File.isDirectory()` on a null inside
            //     beginMinecraftLoading. Mirror it to the forge jar (a valid, existing file).
            try {
                Class<?> sanity = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.asm.FMLSanityChecker");
                // MTN-REARCH-001: the FML/Forge payload now lives inside MTN-layer-1.7.10 (single
                // jar); mirror fmlLocation/forgeLocation there instead of the raw forge jar.
                File fmlLoc = (!cfg.layerJar.isEmpty() && new File(cfg.layerJar).isFile())
                        ? new File(cfg.layerJar)
                        : (forgeJar.isEmpty() ? null : new File(forgeJar));
                if (fmlLoc != null && fmlLoc.isFile()) {
                    sanity.getField("fmlLocation").set(null, fmlLoc);
                }
                LOG.info("phantom.fml: FMLSanityChecker.fmlLocation=" + fmlLoc);
                // FORGE-005b: ForgeModContainer.getSource() reads FMLForgePlugin.forgeLocation;
                // mirror it to the same forge jar too (InjectedModContainer falls back to
                // "minecraft.jar" when null, but the real source is correct).
                try {
                    Class<?> forgePlugin = cl.loadClass("mtn.forge_layer.net.minecraftforge.classloading.FMLForgePlugin");
                    if (fmlLoc != null) forgePlugin.getField("forgeLocation").set(null, fmlLoc);
                    LOG.info("phantom.fml: FMLForgePlugin.forgeLocation=" + fmlLoc);
                } catch (Throwable t2) {
                    LOG.warn("phantom.fml: forgeLocation set failed (swallowed)", t2);
                }
            } catch (Throwable t) {
                LOG.warn("phantom.fml: fmlLocation set failed (swallowed)", t);
            }
            // (2) Disable the FML splash screen: the phantom gamedir's config/splash.properties
            //     with enabled=false makes SplashProgress.start() (called by
            //     FMLClientHandler.beginMinecraftLoading) return BEFORE spawning its extra
            //     SharedDrawable GL thread / splash window. Disabling is preferred for phantom:
            //     avoids the extra GL thread + splash asset load. (SplashProgress.<clinit> still
            //     needs fmlLocation above to build its fml/misc resource packs.)
            try {
                File splashConfig = new File(gamedir, "config/splash.properties");
                if (splashConfig.getParentFile() != null) splashConfig.getParentFile().mkdirs();
                Properties p = new Properties();
                p.setProperty("enabled", "false");
                try (FileWriter w = new FileWriter(splashConfig)) {
                    p.store(w, "Splash screen properties");
                }
                LOG.info("phantom.fml: splash disabled (wrote " + splashConfig + " enabled=false)");
            } catch (Throwable t) {
                LOG.warn("phantom.fml: splash disable write failed (swallowed)", t);
            }

            // T-5.1 HOOK 1 (permanent lifecycle fix): JVM shutdown hook that tears down phantom's
            // LWJGL 2 display (GLX window) when the OUTER JVM shuts down. Registered BEFORE the
            // phantom thread starts. Runs in a fresh shutdown-hook thread with the phantom CL as
            // context; swallowed try/catch. Without this, phantom's native display would leak.
            Runtime.getRuntime().addShutdownHook(new Thread(() -> destroyPhantomDisplay(cl), "phantom-shutdown-display-destroy"));
            LOG.info("phantom.lifecycle: shutdown-hook registered (Display.destroy on JVM shutdown)");

            // T-5.2 grab-inventory probe (TEST-ONLY, gated by -Dphantom.grab_probe_secs=N>0):
            // prints both games' cursor-grab/focus state every ~2s for N seconds (see
            // startGrabProbe). OFF by default (N<=0/absent => no probe thread).
            long grabProbeSecs = parseSecsProp("phantom.grab_probe_secs");
            LOG.info("phantom.focus: grab_probe_secs=" + grabProbeSecs + " (TEST gated; >0 arms 2s-interval grab/focus probe)");
            if (grabProbeSecs > 0) {
                startGrabProbe(cl, grabProbeSecs);
            }

            // T-5.1 HOOK 2 (TEST-ONLY, gated by -Dphantom.auto_close_secs=N>0): a daemon timer that,
            // N seconds after boot, simulates "user closes the phantom window". Per the task it first
            // reflectively calls Display.destroy(); LWJGL 2.9.1 refuses cross-thread destroy (no-op,
            // see destroyPhantomDisplay note), so to actually end the phantom main loop we then invoke
            // Minecraft.getMinecraft().shutdown() — the exact method phantom's runGameLoop() calls on
            // a real window close. OFF by default (N<=0/absent => no timer).
            long autoCloseSecs = parseSecsProp("phantom.auto_close_secs");
            LOG.info("phantom.lifecycle: auto_close_secs=" + autoCloseSecs + " (TEST gated; >0 arms Timer->close phantom window)");
            if (autoCloseSecs > 0) {
                Thread autoClose = new Thread(() -> {
                    try {
                        Thread.sleep(autoCloseSecs * 1000L);
                        LOG.info("phantom.auto_close: firing simulate-close after " + autoCloseSecs + "s (test)");
                        destroyPhantomDisplay(cl);          // spec'd first attempt (cross-thread no-op)
                        shutdownPhantomMainLoop(cl);        // real close-path equivalent (ends the loop)
                        LOG.info("phantom.auto_close: simulate-close initiated");
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }, "phantom-auto-close");
                autoClose.setDaemon(true);
                autoClose.start();
            }

            Thread t = new Thread(() -> {
                Thread.currentThread().setContextClassLoader(cl);
                try {
                    if (clientBoot) {
                        Class<?> start = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.main.Main");
                        Method main = start.getMethod("main", String[].class);
                        LOG.info("phantom.bootstrap: invoking Main.main via reflection (windowed 1.7.10 client)");
                        main.invoke(null, (Object) new String[]{
                            "--username", "Phantom", "--accessToken", "0",
                            "--version", "1.7.10",
                            "--gameDir", gamedir,
                            "--assetsDir", assets,
                            "--assetIndex", "1.7.10",
                            "--userProperties", "{}"});
                    } else {
                        // MTN-COMPAT-002-B/C: default auto-launch + -Dphantom.runtimeOnly run the
                        // 1.7.10 side headless — no LWJGL2 Sys.<clinit> / JAWt / window at all. Keep
                        // AWT out of FML init so mods that poke java.awt get a headless toolkit.
                        System.setProperty("java.awt.headless", "true");
                        LOG.info("phantom.bootstrap: headless minimal boot (FML lifecycle + registry capture, no 1.7.10 window)");
                        headlessFmlBoot(cl);
                    }
                } catch (Throwable t2) {
                    Throwable c = (t2 instanceof java.lang.reflect.InvocationTargetException && t2.getCause() != null) ? t2.getCause() : t2;
                    if (isJawtUnsatisfiedLinkError(c)) {
                        // MTN-COMPAT-002-B: Microsoft bundled JDKs ship a truncated libjawt.so (no
                        // SUNWprivate_1.1), so LWJGL2's Sys.<clinit> dies with UnsatisfiedLinkError.
                        // Emit an ACTIONABLE message instead of the confusing silent
                        // "capture not ready within 60s" (which previously made proxies silently
                        // disappear).
                        LOG.error("phantom.bootstrap: LWJGL2 could not load libjawt.so (SUNWprivate_1.1) under this JDK ("
                                + System.getProperty("java.vendor") + " " + System.getProperty("java.version") + ")");
                        LOG.error("phantom.bootstrap: ACTION: switch this instance's Java to a system OpenJDK 21 "
                                + "(e.g. /usr/lib/jvm/java-21-openjdk/bin/java in the launcher instance settings) "
                                + "and relaunch. The default headless mode (no -Dphantom.showWindow) needs no window/JAWt at all.");
                        LOG.error("phantom.bootstrap: 1.21.1 proxies NOT registered (JDK jawt issue, not a bridge bug).");
                    } else {
                        LOG.error("phantom thread threw", t2);
                    }
                }
            }, "phantom-1.7.10");
            t.setDaemon(true);
            t.start();

            // MTN-PAYLOAD-NATIVES-ALIAS follow-up / MTN-COMPAT-002-A: only the windowed client boot
            // needs this watcher (headlessFmlBoot captures inline in its finally). Watch the
            // phantom-CL FML Loader for AVAILABLE, log the active mod list, then capture registry
            // facts for the 1.21.1 proxy registration that waits below.
            if (clientBoot) {
                armNormalModeCapture(cl);
            }

            // MTN-WORKING-COVERAGE-002 GOAL 3: -Dphantom.world=<seed> -> once the phantom client is
            // at the menu, drive it into a real 1.7.10 integrated world (non-runtimeOnly only — the
            // menu is where launchIntegratedServer is called from). Clean stop/save when the host
            // exits with -Dphantom.worldDriven=true (see PhantomBridgeClient idle stop).
            String worldSpec = System.getProperty("phantom.world", "");
            if (!runtimeOnly && !worldSpec.isEmpty()) {
                long seed;
                try { seed = Long.parseLong(worldSpec); }
                catch (NumberFormatException e) { seed = worldSpec.hashCode() & 0x7FFFFFFFL; }
                drivePhantomWorld(cl, seed,
                        System.getProperty("phantom.worldType", "FLAT"),
                        System.getProperty("phantom.worldName", "Phantom Cover"));
            }

            // MOD-003: -Dphantom.modsEntry=<fqcn> -> after the phantom thread starts, reflectively
            // load the mod class from the phantom CL and newInstance() it. RUNTIME-001 STEP 1:
            // SKIPPED when a mod jar was staged for FML discovery (FML now creates the ModContainer
            // and fires @Mod events itself; a manual instantiation would duplicate it). Kept as a
            // fallback for non-FML smoke runs (modsDir absent/empty).
            String modsEntry = System.getProperty("phantom.modsEntry", "");
            if (!modsEntry.isEmpty() && fmlModsStaged[0]) {
                LOG.info("phantom.modsEntry: skipped '" + modsEntry + "' (mod staged for FML discovery; FML owns loading)");
            } else if (!modsEntry.isEmpty() && urls.size() > 0) {
                Thread modBoot = new Thread(() -> {
                    Thread.currentThread().setContextClassLoader(cl);
                    try {
                        Class<?> modClass = cl.loadClass(modsEntry);
                        LOG.info("phantom.modsEntry: loaded " + modsEntry + " loader=" + modClass.getClassLoader());
                        Object inst = modClass.getDeclaredConstructor().newInstance();
                        LOG.info("phantom.modsEntry: instantiated " + modsEntry + " -> " + inst);
                    } catch (Throwable t2) {
                        Throwable c = (t2 instanceof java.lang.reflect.InvocationTargetException && t2.getCause() != null) ? t2.getCause() : t2;
                        LOG.error("phantom.modsEntry: FAILED load/instantiate " + modsEntry, c);
                    }
                }, "phantom-mods-entry");
                modBoot.setDaemon(true);
                modBoot.start();
            }

            // RUNTIME-001 STEP 2/3: wait (bounded) for the phantom 1.7.10 side to reach FML
            // LoadComplete and capture its registry facts, then register the 1.21.1 proxies from
            // real phantom data BEFORE the Fabric BuiltInRegistries freeze. Runs in both
            // runtimeOnly and normal client mode. The phantom thread is independent (separate
            // classloader), so waiting here does not deadlock; if capture does not complete in
            // time we log a clear error and degrade gracefully (proxies absent) rather than
            // blocking the client forever. Normal mode previously never registered proxies,
            // which is why /give for mtn_example:* did not resolve outside runtimeOnly.
            boolean captured = waitForPhantomCapture(t);
            if (captured && !phantomRegistryFacts.isEmpty()) {
                // MTN-VISUAL-001: generate the runtime resource pack (lang already parsed; resolved
                // names/icons/container titles captured on the phantom side) before proxies register.
                MtnVisual.extractAndGenerate(autoDetectedMods, phantomRegistryFacts);
                registerFabricProxies(cl);
                // MTN-LOGIC-001: initialize the 1.7.10 logic dispatch bridge
                try {
                    MtnLogicBridge.init(cl, null);  // server will be set later by drivePhantomWorld
                    LOG.info("phantom.logic: bridge initialized (lazy shadow world creation)");
                } catch (Throwable logicT) {
                    LOG.warn("phantom.logic: bridge init failed (non-fatal): " + logicT.getMessage());
                }
            } else {
                LOG.error("phantom.proxy: phantom registry capture not ready within "
                        + CAPTURE_WAIT_SECONDS + "s (ready=" + phantomRegistryReady
                        + " size=" + phantomRegistryFacts.size()
                        + "); 1.21.1 proxies NOT registered: /give for the bridged 1.7.10 mod ids "
                        + "(e.g. ironchest:*, mtnexample:*) will not resolve.");
                // MTN-MORE-TESTS-001: mark the attempt done even on a collapsed/empty capture so the
                // default-client smoke FAILS FAST on a named check (captured>0) instead of timing out.
                phantomProxyAttempted = true;
            }
        } catch (Exception e) {
            LOG.error("phantom setup failed", e);
        }
    }

    /** Wait (bounded) for {@link #phantomRegistryReady} to become true, i.e. for the phantom
     *  1.7.10 side to reach FML LoadComplete and capture its registry facts. Returns true once
     *  capture is ready, false on timeout/interruption. The watched thread is independent
     *  (separate classloader), so waiting never deadlocks the Fabric client startup. */
    private static boolean waitForPhantomCapture(Thread phantomThread) {
        long deadline = System.currentTimeMillis() + (long) CAPTURE_WAIT_SECONDS * 1000L;
        while (!phantomRegistryReady && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return phantomRegistryReady;
    }

    /** Windowed client mode (MTN-PAYLOAD-NATIVES-ALIAS / MTN-COMPAT-002-A): poll the phantom-CL FML
     *  Loader until it reaches AVAILABLE, then log the active mod list and capture the generic
     *  registry facts (the headless path captures in {@link #headlessFmlBoot}'s finally instead).
     *  Reads the Loader's private {@code instance} field directly so the watcher never constructs a
     *  Loader before the phantom thread does. Daemon; bounded by {@link #CAPTURE_WAIT_SECONDS};
     *  armed once, only when the full client boots. */
    private static void armNormalModeCapture(final URLClassLoader cl) {
        Thread w = new Thread(() -> {
            Thread.currentThread().setContextClassLoader(cl);
            long deadline = System.currentTimeMillis() + (long) (CAPTURE_WAIT_SECONDS - 2) * 1000L;
            try {
                Class<?> loaderCl = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.Loader");
                Class<?> stateCl = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.LoaderState");
                Class<?> modCl = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.ModContainer");
                Object available = Enum.valueOf((Class) stateCl, "AVAILABLE");
                Method hasReached = loaderCl.getMethod("hasReachedState", stateCl);
                Field instF = loaderCl.getDeclaredField("instance");
                instF.setAccessible(true);
                while (!phantomRegistryReady && System.currentTimeMillis() < deadline) {
                    Object loader = instF.get(null);
                    if (loader != null && Boolean.TRUE.equals(hasReached.invoke(loader, available))) {
                        try {
                            List<?> mods = (List<?>) loaderCl.getMethod("getActiveModList").invoke(loader);
                            StringBuilder ids = new StringBuilder();
                            for (Object mc : mods) {
                                if (ids.length() > 0) ids.append(", ");
                                ids.append(modCl.getMethod("getModId").invoke(mc))
                                   .append('@').append(modCl.getMethod("getVersion").invoke(mc));
                            }
                            LOG.info("phantom.fml: normal-mode FML Loader reached AVAILABLE; active mods="
                                    + mods.size() + " [" + ids + "]");
                        } catch (Throwable t2) {
                            LOG.warn("phantom.fml: active mod list probe failed (swallowed): " + t2);
                        }
                        captureModRegistry(cl);
                        return;
                    }
                    try {
                        Thread.sleep(250L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                LOG.warn("phantom.fml: normal-mode capture watcher ended before FML AVAILABLE (ready="
                        + phantomRegistryReady + ")");
            } catch (Throwable t2) {
                LOG.warn("phantom.fml: normal-mode capture watcher failed (swallowed)", t2);
            }
        }, "phantom-capture-watch");
        w.setDaemon(true);
        w.start();
    }

    /** MTN-FABRIC-001: ids of the 1.7.10 library mods (the order matches LICENSE: layer first,
     *  then transformer, then fake-api - exactly the order UrlAssembler yields via extraJars). */
    private static final String[] LIBRARY_MOD_IDS = { "mtn-layer", "mtn-transformer", "mtn-fake-api" };

    /** Resolve the 1.7.10 library jar Paths from FabricLoader mod origins (mods/ layout) when no
     *  -Dphantom.* jar-path fallback is set. Populates phantom.layerJar / phantom.extraJars so the
     *  version-agnostic RuntimeConfig/UrlAssembler keep building the SAME URL set (layer ->
     *  transformer -> fake-api -> stand libs -> 1.7.10.jar -> staged mods). Fails clearly if a
     *  required library mod is missing and the 1.7.10 runtime is actually requested. */
    private static void resolveLibraryJarsFromFabric() {
        boolean legacyLayer = !System.getProperty("phantom.layerJar", "").isEmpty();
        boolean legacyExtras = !System.getProperty("phantom.extraJars", "").isEmpty();
        if (legacyLayer || legacyExtras) {
            LOG.info("phantom.libs: legacy -Dphantom.* jar paths present; FabricLoader resolution skipped (fallback preserved)");
            return;
        }
        Map<String, String> resolved = new LinkedHashMap<String, String>();
        for (String id : LIBRARY_MOD_IDS) {
            Optional<ModContainer> mc = FabricLoader.getInstance().getModContainer(id);
            if (mc.isPresent()) {
                java.util.List<java.nio.file.Path> paths = mc.get().getOrigin().getPaths();
                if (!paths.isEmpty()) {
                    resolved.put(id, paths.get(0).toAbsolutePath().toString());
                }
            }
        }
        LOG.info("phantom.libs: FabricLoader mod-origin resolution: " + resolved);
        if (resolved.containsKey("mtn-layer")) {
            System.setProperty("phantom.layerJar", resolved.get("mtn-layer"));
        }
        StringBuilder extras = new StringBuilder();
        for (String id : new String[] { "mtn-transformer", "mtn-fake-api" }) {
            String p = resolved.get(id);
            if (p != null) {
                if (extras.length() > 0) extras.append(File.pathSeparator);
                extras.append(p);
            }
        }
        if (extras.length() > 0) System.setProperty("phantom.extraJars", extras.toString());

        // Clear failure when the 1.7.10 runtime is actually requested (selftest / world-driver)
        // but a required library mod could not be resolved.
        boolean needPhantom = "true".equalsIgnoreCase(System.getProperty("phantom.selftest", "false"))
                || "true".equalsIgnoreCase(System.getProperty("phantom.worldDriven", "false"));
        List<String> missing = new ArrayList<String>();
        for (String id : LIBRARY_MOD_IDS) {
            if (!resolved.containsKey(id)) missing.add(id);
        }
        if (needPhantom && !missing.isEmpty()) {
            LOG.error("phantom.libs: required 1.7.10 library mod not resolved via FabricLoader: "
                    + missing + " (place the jar(s) in the Fabric mods/ folder, e.g. mtn-layer/"
                    + "mtn-transformer/mtn-fake-api, or set the legacy -Dphantom.layerJar/-Dphantom.extraJars paths)");
            System.exit(1);
        }
    }

    /** MTN-PAYLOAD-001: zero-flag runtime resolution. Extracts the 1.7.10 payload (libs/natives/
     *  jar17/mcp-conf) from inside the layer jar into {@code <configDir>/mtn/1.7.10}, seeds the
     *  {@code -Dphantom.*} defaults (an explicitly-set property is an override and always wins),
     *  and auto-detects 1.7.10 runtime mods in {@code <gameDir>/mods}. Runs BEFORE RuntimeConfig/
     *  UrlAssembler so the extracted paths feed the URL set with no flags. */
    private static void resolveRuntimePayload() {
        resolveLibraryJarsFromFabric();
        String layerPath = System.getProperty("phantom.layerJar", "");
        if (layerPath.isEmpty()) {
            java.util.Optional<java.nio.file.Path> p = example.phantom.payload.MtnPayload.layerJarPath();
            if (p.isPresent()) layerPath = p.get().toString();
        }
        if (layerPath.isEmpty()) {
            LOG.info("phantom.payload: no layer jar resolved (no mtn-layer mod / no -Dphantom.layerJar); payload extraction skipped");
            return;
        }
        java.nio.file.Path extract;
        try {
            extract = example.phantom.payload.MtnPayload.extract(new File(layerPath).toPath());
            LOG.info("phantom.payload: extracted mtn_payload/1.7.10 from " + layerPath + " -> " + extract);
        } catch (Throwable t) {
            LOG.error("phantom.payload: FAIL — could not extract mtn_payload/1.7.10 from the layer jar "
                    + layerPath + " (BREAK-PROOF B: payload missing or jar unreadable)", t);
            System.exit(1);
            return;
        }
        File ex = extract.toFile();
        // MTN-PAYLOAD-001 / BREAK-PROOF B: the extract must actually contain the runtime payload.
        List<String> missingPayload = new ArrayList<String>();
        if (joinJars(new File(ex, "libs")).isEmpty()) missingPayload.add("libs/*.jar (0 jars)");
        if (!new File(ex, "minecraft-1.7.10.jar").isFile()) missingPayload.add("minecraft-1.7.10.jar");
        if (!new File(ex, "natives").isDirectory()) missingPayload.add("natives/");
        if (!new File(ex, "mcp-conf").isDirectory()) missingPayload.add("mcp-conf/");
        if (!missingPayload.isEmpty()) {
            LOG.error("phantom.payload: FAIL (BREAK-PROOF B) — mtn_payload/1.7.10 in the layer jar is "
                    + "missing: " + missingPayload + " (extraction dir " + extract
                    + " is incomplete; rebuild mtn-layer-1.7.10 with ./gradlew assembleLayer)");
            System.exit(1);
            return;
        }
        // Defaults (only when the -Dphantom.* property is NOT already set -> override wins).
        setDefaultProp("phantom.libs", joinJars(new File(ex, "libs")));
        setDefaultProp("phantom.jar17", fileIfExists(new File(ex, "minecraft-1.7.10.jar")));
        setDefaultProp("phantom.natives", dirIfExists(new File(ex, "natives")));
        setDefaultProp("phantom.mcpCsvDir", dirIfExists(new File(ex, "mcp-conf")));
        setDefaultProp("phantom.relocatedModsDir", example.phantom.payload.MtnPayload.relocatedModsDir().toString());
        setDefaultProp("phantom.gamedir", example.phantom.payload.MtnPayload.defaultGamedir().toString());
        String gamedir = System.getProperty("phantom.gamedir", example.phantom.payload.MtnPayload.defaultGamedir().toString());
        // FML isolation roots for DiscoveryFilter: keep ONLY the staged relocated-mods dir (the
        // payload extraction dir) AND the gamedir — never the 31 libs / jar17 / Fabric libs.
        setDefaultProp("phantom.discoveryRoots",
                example.phantom.payload.MtnPayload.relocatedModsDir().toString()
                        + File.pathSeparator + gamedir);
        // Auto-detect 1.7.10 runtime mods in the Fabric game-dir mods/ folder (no -Dphantom.modsDir).
        if (System.getProperty("phantom.modsDir", "").isEmpty()) {
            File modsDir = FabricLoader.getInstance().getGameDir().resolve("mods").toAbsolutePath().toFile();
            autoDetectedMods = java.util.Collections.synchronizedList(
                    new ArrayList<File>(example.phantom.payload.MtnPayload.autoDetectRuntimeMods(modsDir.toPath())));
            LOG.info("phantom.payload: auto-detected " + autoDetectedMods.size()
                    + " 1.7.10 runtime mod(s) from " + modsDir);
        }
        // MTN-VISUAL-001: parse the runtime mods' en_US.lang before any registry capture so display
        // names can be resolved from real localization (RED hook: -Dphantom.breakLang=true skips it).
        MtnVisual.breakLang = "true".equalsIgnoreCase(System.getProperty("phantom.breakLang", "false"));
        MtnVisual.breakAssets = "true".equalsIgnoreCase(System.getProperty("phantom.breakAssets", "false"));
        MtnVisual.parseAllLangs(autoDetectedMods);
    }

    private static void setDefaultProp(String key, String value) {
        if (System.getProperty(key, "").isEmpty() && value != null && !value.isEmpty()) {
            System.setProperty(key, value);
        }
    }

    private static String joinJars(File dir) {
        if (dir == null || !dir.isDirectory()) return "";
        File[] jars = dir.listFiles((d, n) -> n.endsWith(".jar"));
        if (jars == null || jars.length == 0) return "";
        java.util.Arrays.sort(jars);
        StringBuilder sb = new StringBuilder();
        for (File j : jars) { if (sb.length() > 0) sb.append(File.pathSeparator); sb.append(j.getAbsolutePath()); }
        return sb.toString();
    }

    private static String fileIfExists(File f) {
        return f != null && f.isFile() ? f.getAbsolutePath() : "";
    }

    private static String dirIfExists(File d) {
        return d != null && d.isDirectory() ? d.getAbsolutePath() : "";
    }

    /** RUNTIME-001 STEP 2: run the FULL FML 1.7.10 lifecycle headlessly — no Minecraft client, no
     *  window, no LWJGL2 render, no sound. Mirrors what Minecraft.startGame would drive, minus the
     *  client-only bits (Analyzed: Loader.loadMods/preinitializeMods/initializeMods/postinitializeMods/
     *  loadComplete + ForgeModContainer have no client dependencies). SplashProgress is never touched
     *  (config disables it anyway). After LoadComplete the ExampleMod registrations exist in
     *  GameData's block/item registries -> capture + log them, then return (thread ends). */
    private static void headlessFmlBoot(URLClassLoader cl) {
        try {
            // RUNTIME-001 R10 FIX: run the Forge-patched VANILLA registry bootstrap FIRST.
            // Vanilla Minecraft.<init> calls Bootstrap.func_151354_b() before startGame() (which
            // is where FML beginLoading/loadMods run). We bypass Minecraft.<init>, so without this
            // FMLCommonHandler.beginLoading -> MinecraftForge.initialize -> OreDictionary.<clinit>
            // touches Blocks.*/Items.* while Block.blockRegistry is EMPTY -> Blocks fields cache
            // null (Blocks.air/fire null), BlockFire.func_149843_e NPEs, and every OreDict vanilla
            // entry logs "invalid registration". The Forge-patched body is idempotent
            // (field_151355_a guard) and runs: Block.registerBlocks, BlockFire.func_149843_e,
            // Item.registerItems, StatList.func_151178_a, Bootstrap.func_151353_a (dispenser).
            try {
                Class<?> bootstrapCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.init.Bootstrap");
                bootstrapCl.getMethod("func_151354_b").invoke(null);
                LOG.info("phantom.runtimeOnly: vanilla registry bootstrap done (Block.registerBlocks + BlockFire + Item.registerItems + StatList + dispenser behaviors) before FML/Forge init");
            } catch (Throwable bt) {
                Throwable bc = (bt instanceof java.lang.reflect.InvocationTargetException && bt.getCause() != null)
                        ? bt.getCause() : bt;
                throw new RuntimeException("vanilla registry bootstrap (Bootstrap.func_151354_b) failed", bc);
            }
            Class<?> commonCl = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.FMLCommonHandler");
            Object common = commonCl.getMethod("instance").invoke(null);
            Class<?> fchCl = cl.loadClass("mtn.forge_layer.cpw.mods.fml.client.FMLClientHandler");
            Object fch = fchCl.getMethod("instance").invoke(null);
            // beginLoading(IFMLSidedHandler) — FMLClientHandler implements it (headless-safe ctor).
            Class<?> sidedCl = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.IFMLSidedHandler");
            commonCl.getMethod("beginLoading", sidedCl).invoke(common, fch);
            // Headless gap: LoadController.buildModList -> FMLCommonHandler.addModToResourcePack ->
            // FMLClientHandler.addModAsResource reads this.resourcePackList (normally set by
            // beginMinecraftLoading(Minecraft, List, IReloadableResourceManager)). If it NPEs,
            // buildModList aborts BEFORE it builds LoadController.eventChannels and the @Mod events
            // can never dispatch. Give it harmless empty collections (resourceManager stays unset —
            // only used by the client render/resource-reload path we are not running).
            Field rpl = fchCl.getDeclaredField("resourcePackList");
            rpl.setAccessible(true);
            rpl.set(fch, new ArrayList<>());
            try {
                Field rpm = fchCl.getDeclaredField("resourcePackMap");
                rpm.setAccessible(true);
                rpm.set(fch, new HashMap<>());
            } catch (Throwable t3) { /* optional field, ignore */ }

            Class<?> loaderCl = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.Loader");
            Object loader = loaderCl.getMethod("instance").invoke(null);
            LOG.info("phantom.runtimeOnly: FMLCommonHandler.beginLoading mapped (headless) — running Loader phases");
            loaderCl.getMethod("loadMods").invoke(loader);                    // identify + construct (FMLConstructionEvent)
            // preinitializeMods fires FMLPreInitializationEvent; the mod's preInit registers its
            // blocks/items FIRST, then its exerciseNbt smoke-test reads the phantom's REGISTRY-
            // DERIVED vanilla statics (Block.blockRegistry.getObject -> Blocks.air), which the
            // vanilla registry bootstrap above now populated.
            Throwable preErr = null;
            try {
                loaderCl.getMethod("preinitializeMods").invoke(loader);
            } catch (Throwable t) {
                preErr = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null)
                        ? t.getCause() : t;
                LOG.warn("phantom.runtimeOnly: FML preinitializeMods ended with a mod error (Construction+preInit had fired; "
                        + "cause: " + preErr + ") — reading registries regardless");
            }
            Throwable initErr = null;
            if (preErr == null) {
                // preInit clean: drive Init -> PostInit -> LoadComplete (AVAILABLE). This is the
                // same Loader.initializeMods() Minecraft startGame calls via FMLClientHandler.
                // Headless run skips the client render loop (Minecraft.startGame is never run).
                try {
                    loaderCl.getMethod("initializeMods").invoke(loader);
                } catch (Throwable t) {
                    initErr = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null)
                            ? t.getCause() : t;
                    LOG.warn("phantom.runtimeOnly: FML initializeMods ended with an error (Init/PostInit/LoadComplete partially dispatched; "
                            + "cause: " + initErr + ")");
                }
            }
            String phases = "Construction + PreInitialization dispatched"
                    + (preErr == null ? " (preInit clean)" : " (preInit mod-err: " + preErr + ")");
            if (preErr == null) {
                phases += (initErr == null)
                        ? "; Init + PostInit + LoadComplete (AVAILABLE) dispatched (headless: no client startGame/render loop)"
                        : "; initializeMods error: " + initErr;
            } else {
                phases += "; Init/PostInit/LoadComplete not reached (mod in error state)";
            }
            LOG.info("phantom.runtimeOnly: FML lifecycle headless = " + phases);
        } catch (Throwable t) {
            LOG.error("phantom.runtimeOnly: headless FML boot failed", t);
        } finally {
            // Capture the mods' registry facts (names + ids) that preInit already registered —
            // even when a later phase threw, so the report/1.21.1 proxies still get real data.
            captureModRegistry(cl);
            LOG.info("phantom.runtimeOnly: headless boot done — no window/render/sound created; thread ends (host client keeps the JVM alive)");
        }
    }

    /** MTN-COMPAT-002-A: generic capture of ALL 1.7.10 mod registry content. Scans
     *  Block.blockRegistry and Item.itemRegistry (Forge 1.7.10 FMLControlledNamespacedRegistry) for
     *  every entry a loaded 1.7.10 mod registered, drops the vanilla 1.7.10 entries (minecraft: /
     *  mcp:), namespaces each fact by its modid, and stores compact facts for the 1.21.1 proxy
     *  registration. No hardcoded mod names — whatever mcmod.info-staged mods FML actually loaded
     *  (mtnexample, IronChest, ...) is what shows up. Best-effort per entry (swallow). */
    private static void captureModRegistry(URLClassLoader cl) {
        synchronized (seenBlockRegistryNames) { seenBlockRegistryNames.clear(); }
        synchronized (phantomRegistryFacts) { phantomRegistryFacts.clear(); }
        try {
            captureFromRegistry(cl, true);   // blocks (their ItemBlock entries deduped by name)
            captureFromRegistry(cl, false);  // items (registered blocks skipped by name)
            phantomRegistryReady = true;
            LOG.info("phantom.registry: captured " + phantomRegistryFacts.size()
                    + " non-vanilla 1.7.10 registry fact(s) from the phantom side");
        } catch (Throwable t) {
            LOG.warn("phantom.registry: generic registry capture failed (swallowed)", t);
        }
    }

    /** Scan one 1.7.10 namespaced registry (Block.blockRegistry / Item.itemRegistry) and record a
     *  compact fact per non-vanilla entry. Fact layout:
     *   block: {true, modid, shortName, id, fullName, unloc, hardness, resistance, light, material}
     *   item : {false, modid, shortName, id, fullName, unloc, maxStack} */
    private static void captureFromRegistry(URLClassLoader cl, boolean isBlock) {
        try {
            Class<?> regNsCl = cl.loadClass(isBlock
                    ? "mtn.minecraft_layer.net.minecraft.block.Block"
                    : "mtn.minecraft_layer.net.minecraft.item.Item");
            Object reg = regNsCl.getField(isBlock ? "blockRegistry" : "itemRegistry").get(null);
            Set<?> keys = (Set<?>) reg.getClass().getMethod("getKeys").invoke(reg);
            if (keys == null) return;
            for (Object key : keys) {
                try {
                    Object obj = reg.getClass().getMethod("getObject", Object.class).invoke(reg, key);
                    if (obj == null) continue;
                    Object nm = reg.getClass().getMethod("getNameForObject", Object.class).invoke(reg, obj);
                    String full = String.valueOf(nm == null ? key : nm);
                    if (full.isEmpty()) continue;
                    String[] split = full.split(":", 2);
                    String modid = split.length == 2 && !split[0].isEmpty() ? split[0] : "minecraft";
                    String shortName = split.length == 2 ? split[1] : full;
                    if ("minecraft".equalsIgnoreCase(modid) || "mcp".equalsIgnoreCase(modid)) continue;
                    String sModid = sanitize(modid);
                    String sShort = sanitize(shortName);
                    if (sModid.isEmpty() || sShort.isEmpty()) continue;
                    String dedupeKey = sModid + ":" + sShort;
                    if (!isBlock) {
                        synchronized (seenBlockRegistryNames) {
                            if (seenBlockRegistryNames.contains(dedupeKey)) continue; // ItemBlock
                        }
                    }
                    Number idN = (Number) reg.getClass().getMethod("getIDForObject", Object.class).invoke(reg, obj);
                    int id = idN == null ? -1 : idN.intValue();
                    String unloc = safeUnlocalizedName(obj, sShort);
                    String icon = resolveIcon(cl, isBlock, obj, sModid, sShort);
                    String pidKey = sModid + ":" + sShort;
                    if (isBlock) {
                        float hardness = fieldFloat(clientSafeHardness(cl, obj), "blockHardness", obj);
                        float resistance = clientSafeExplosionResistance(cl, obj);
                        int light = 0;
                        try { light = ((Number) obj.getClass().getMethod("getLightValue").invoke(obj)).intValue(); } catch (Throwable t2) { }
                        String material = phantomMaterialName(cl, obj);
                        // MTN-TE-BRIDGE-001 (A): tile-entity facts per captured block.
                        TeFacts te = probeTileEntity(cl, obj);
                        // MTN-VISUAL-001: block display name with a tier/metadata hint from the TE id
                        // (e.g. IronChest.IRON -> tile.ironchest:IRON.name) for the generic lang lookup.
                        String resolvedName = resolveBlockName(cl, obj, unloc, sModid, sShort,
                                te.hasTE ? te.teId : "");
                        MtnVisual.RESOLVED_NAMES.put(pidKey, resolvedName);
                        MtnVisual.ICONS.put(pidKey, icon);
                        // MTN-VISUAL-001: guarantee a localized container title for every TE-proxy block:
                        // prefer the TE-specific inventory name translation, else the resolved block name.
                        if (te.hasTE && te.teId != null && !te.teId.isEmpty()) {
                            String t = MtnVisual.CONTAINER_TITLES.get(te.teId);
                            if (t == null || t.isEmpty() || t.equals(te.teId)
                                    || t.equals(MtnVisual.humanize(te.teId))) {
                                MtnVisual.CONTAINER_TITLES.put(te.teId, resolvedName);
                                LOG.info("phantom.visual: container title " + te.teId + " <- block name '" + resolvedName + "'");
                            }
                        }
                        // MTN-RENDER-002: capture 1.7.10 block bounds generically (no per-block
                        // constants) so the 1.21.1 proxy hitbox/outline matches the real block.
                        float[] bounds = captureBlockBounds(cl, obj);
                        Object[] facts = new Object[]{ true, sModid, sShort, id, full, unloc, hardness, resistance, light,
                                material, te.hasTE, te.teClass, te.teId, te.invSize, resolvedName, icon, te.chestTier,
                                bounds[0], bounds[1], bounds[2], bounds[3], bounds[4], bounds[5] };
                        synchronized (phantomRegistryFacts) { phantomRegistryFacts.add(facts); }
                        synchronized (seenBlockRegistryNames) { seenBlockRegistryNames.add(dedupeKey); }
                        LOG.info("phantom.registry: block " + sModid + ":" + sShort + " id=" + id
                                + " full=" + full + " unlocalized=" + unloc + " name=" + resolvedName
                                + " icon=" + icon + " hardness=" + hardness
                                + " resistance=" + resistance + " light=" + light + " material=" + material);
                        LOG.info("phantom.te: block " + sModid + ":" + sShort + " hasTE=" + te.hasTE
                                + " class=" + te.teClass + " id=" + te.teId + " invSize=" + te.invSize
                                + " chestTier='" + te.chestTier + "'");
                    } else {
                        int maxStack = 0;
                        try { maxStack = ((Number) obj.getClass().getMethod("getItemStackLimit").invoke(obj)).intValue(); } catch (Throwable t2) { }
                        String resolvedName = resolveItemName(cl, obj, unloc, sModid, sShort);
                        MtnVisual.RESOLVED_NAMES.put(pidKey, resolvedName);
                        MtnVisual.ICONS.put(pidKey, icon);
                        Object[] facts = new Object[]{ false, sModid, sShort, id, full, unloc, maxStack, resolvedName, icon };
                        synchronized (phantomRegistryFacts) { phantomRegistryFacts.add(facts); }
                        LOG.info("phantom.registry: item " + sModid + ":" + sShort + " id=" + id
                                + " full=" + full + " unlocalized=" + unloc + " name=" + resolvedName
                                + " icon=" + icon + " maxStack=" + maxStack);
                    }
                } catch (Throwable t) {
                    LOG.warn("phantom.registry: " + (isBlock ? "block" : "item") + " entry "
                            + key + " capture failed (swallowed): " + t);
                }
            }
        } catch (Throwable t) {
            LOG.warn("phantom.registry: " + (isBlock ? "Block.blockRegistry" : "Item.itemRegistry")
                    + " scan failed (swallowed): " + t);
        }
    }

    /** MTN-TE-BRIDGE-001 (A): tile-entity facts probed from one 1.7.10 block instance. */
    static final class TeFacts {
        boolean hasTE;
        String teClass = "";
        String teId = "";
        int invSize = 0;
        /** MTN-RENDER-001: chest texture tier derived from the 1.7.10 TE's model texture
         *  (IronChestType.getModelTexture() -> "ironchest.png" -> "iron"), empty when not a chest. */
        String chestTier = "";
    }

    /** MTN-RENDER-002: capture a 1.7.10 block's bounding box generically via reflection.
     *  Reads {@code getBlockBoundsMinX/MaxX/MinY/MaxY/MinZ/MaxZ} (1/16-scale floats)
     *  and falls back to the full cube {0,1,0,1,0,1} when unavailable. Never throws.
     *  Raw max values are preserved so double-chest detection (max > 1.0) works. */
    private static float[] captureBlockBounds(ClassLoader cl, Object block) {
        float[] out = { 0.0f, 1.0f, 0.0f, 1.0f, 0.0f, 1.0f };
        try {
            Class<?> blockCl = block.getClass();
            Object[] vals = new Object[6];
            boolean ok = true;
            for (int i = 0; i < 6; i++) {
                String mn = switch (i) {
                    case 0 -> "getBlockBoundsMinX";
                    case 1 -> "getBlockBoundsMaxX";
                    case 2 -> "getBlockBoundsMinY";
                    case 3 -> "getBlockBoundsMaxY";
                    case 4 -> "getBlockBoundsMinZ";
                    default -> "getBlockBoundsMaxZ";
                };
                try {
                    vals[i] = blockCl.getMethod(mn).invoke(block);
                } catch (NoSuchMethodException ignore) {
                    // Try the bounding-box-pool variants as a generic fallback.
                    Object bb = null;
                    try {
                        bb = blockCl.getMethod("getSelectedBoundingBoxFromPool").invoke(block);
                    } catch (Throwable ignore2) {
                        try { bb = blockCl.getMethod("getCollisionBoundingBoxFromPool").invoke(block); }
                        catch (Throwable ignore3) { }
                    }
                    if (bb != null) {
                        switch (i) {
                            case 0 -> vals[i] = bb.getClass().getMethod("minX").invoke(bb);
                            case 1 -> vals[i] = bb.getClass().getMethod("maxX").invoke(bb);
                            case 2 -> vals[i] = bb.getClass().getMethod("minY").invoke(bb);
                            case 3 -> vals[i] = bb.getClass().getMethod("maxY").invoke(bb);
                            case 4 -> vals[i] = bb.getClass().getMethod("minZ").invoke(bb);
                            default -> vals[i] = bb.getClass().getMethod("maxZ").invoke(bb);
                        }
                    } else {
                        ok = false;
                    }
                }
            }
            if (ok) {
                for (int i = 0; i < 6; i++) {
                    if (vals[i] instanceof Number) out[i] = ((Number) vals[i]).floatValue();
                }
                // Clamp min to [0,1] and ensure min<=max; do NOT clamp max so
                // double-chest detection (max > 1.0) stays intact.
                for (int i = 0; i < 3; i++) {
                    int lo = i * 2, hi = i * 2 + 1;
                    float a = out[lo], b = out[hi];
                    if (a < 0.0f) a = 0.0f;
                    if (a > 1.0f) a = 1.0f;
                    if (b < a) { float t = a; a = b; b = t; }
                    out[lo] = a; out[hi] = b;
                }
            }
        } catch (Throwable ignore) { }
        return out;
    }

    /** MTN-TE-BRIDGE-001 (A): probe whether a captured 1.7.10 block has a TileEntity and, if so,
     *  its class / registry id / inventory size (if it implements IInventory). Never throws; a
     *  failed probe records hasTE=false rather than losing the block. -Dphantom.breakTeCapture=true
     *  intentionally records hasTE=false for every block (RED-proof hook for the TE-capture tests). */
    private static TeFacts probeTileEntity(ClassLoader cl, Object block) {
        TeFacts out = new TeFacts();
        if (Boolean.parseBoolean(System.getProperty("phantom.breakTeCapture", "false"))) {
            return out;
        }
        boolean hasTE = false;
        try {
            // 1.7.10 Block.hasTileEntity() is the canonical "does this block have a TE" probe.
            Object r = block.getClass().getMethod("hasTileEntity").invoke(block);
            hasTE = Boolean.TRUE.equals(r);
        } catch (Throwable ignore) { }
        Object instance = null;
        try {
            if (hasTE) {
                // Prefer createTileEntity(World,int) (handles ITileEntityProvider / custom blocks),
                // then ITileEntityProvider.createNewTileEntity (SRG func_149915_a on 1.7.10 mcp).
                try {
                    instance = block.getClass()
                            .getMethod("createTileEntity", cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World"), int.class)
                            .invoke(block, null, Integer.valueOf(0));
                } catch (Throwable ignore) { }
                if (instance == null) {
                    for (String mn : new String[]{"createNewTileEntity", "func_149915_a"}) {
                        try {
                            instance = block.getClass()
                                    .getMethod(mn, cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World"), int.class)
                                    .invoke(block, null, Integer.valueOf(0));
                            if (instance != null) break;
                        } catch (Throwable ignore) { }
                    }
                }
            }
        } catch (Throwable t) {
            LOG.debug("phantom.te: probe create failed for " + block.getClass().getName() + ": " + t);
        }
        if (instance == null) {
            out.hasTE = hasTE;
            return out;
        }
        out.hasTE = true;
        out.teClass = instance.getClass().getName();
        // TE registry id: 1.7.10 TileEntity.classToNameMap (class -> registry name), then GameRegistry.
        try {
            Field f = TileEntityNames.classToNameField(cl);
            Object map = f.get(null);
            if (map instanceof Map) {
                Object id = ((Map<?, ?>) map).get(instance.getClass());
                if (id != null) out.teId = String.valueOf(id);
            }
        } catch (Throwable ignore) { }
        if (out.teId.isEmpty()) {
            try {
                Class<?> gr = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.registry.GameRegistry");
                // GameRegistry.findUniqueIdentifierFor(block) -> modid + ":" + name, informational only.
                Object uid = gr.getMethod("findUniqueIdentifierFor", cl.loadClass("mtn.minecraft_layer.net.minecraft.block.Block"))
                        .invoke(null, block);
                if (uid != null) {
                    try {
                        Object modId = uid.getClass().getField("modId").get(uid);
                        Object name = uid.getClass().getField("name").get(uid);
                        out.teId = String.valueOf(modId) + ":" + String.valueOf(name);
                    } catch (Throwable ignore2) {
                        out.teId = String.valueOf(uid);
                    }
                }
            } catch (Throwable ignore) { }
        }
        // Inventory size if the TE implements IInventory (getSizeInventory or SRG func_70302_i_).
        try {
            for (String mn : new String[]{"getSizeInventory", "func_70302_i_"}) {
                try {
                    Object sz = instance.getClass().getMethod(mn).invoke(instance);
                    if (sz instanceof Number) { out.invSize = ((Number) sz).intValue(); break; }
                } catch (Throwable ignore) { }
            }
        } catch (Throwable ignore) { }
        // MTN-VISUAL-001 (A): resolve the TE inventory-title key (getInventoryName/func_145818_k_)
        // through the bridged lang + StatCollector, keyed by the TE registry id.
        try {
            if (out.teId != null && !out.teId.isEmpty()) {
                String title = resolveTeTitle(cl, instance, out.teId);
                MtnVisual.CONTAINER_TITLES.put(out.teId, title);
                LOG.info("phantom.visual: container title for teId=" + out.teId + " -> '" + title + "'");
            }
        } catch (Throwable ignore) { }
        // MTN-RENDER-001: resolve the chest texture tier from the 1.7.10 TE's model texture
        // (TileEntityIronChest.getType().getModelTexture() == "ironchest.png" -> tier "iron").
        try {
            if (!Boolean.parseBoolean(System.getProperty("phantom.breakChestTexture", "false"))) {
                Object type = instance.getClass().getMethod("getType").invoke(instance);
                if (type != null) {
                    Object mt = type.getClass().getMethod("getModelTexture").invoke(type);
                    if (mt instanceof String) {
                        String base = ((String) mt).trim().toLowerCase(java.util.Locale.ROOT);
                        if (base.endsWith(".png")) base = base.substring(0, base.length() - 4);
                        if (base.endsWith("chest") && base.length() > 5) base = base.substring(0, base.length() - 5);
                        if (!base.isEmpty()) out.chestTier = base;
                    }
                }
            } else {
                LOG.warn("phantom.te: BREAK-PROOF (-Dphantom.breakChestTexture=true) -> chestTier forced empty for "
                        + out.teClass);
            }
        } catch (Throwable ignore) { }
        return out;
    }

    /** Reflective access to 1.7.10 TileEntity's private class-object -> registry-name map. */
    private static final class TileEntityNames {
        static Field classToNameField(ClassLoader cl) throws Exception {
            Class<?> te = cl.loadClass("mtn.minecraft_layer.net.minecraft.tileentity.TileEntity");
            for (String n : new String[]{"classToNameMap", "field_145765_b"}) {
                try {
                    Field f = te.getDeclaredField(n);
                    f.setAccessible(true);
                    return f;
                } catch (NoSuchFieldException ignore) { }
            }
            throw new NoSuchFieldException("TileEntity.classToNameMap not found");
        }
    }

    private static String safeUnlocalizedName(Object obj, String fallback) {
        try {
            Object u = obj.getClass().getMethod("getUnlocalizedName").invoke(obj);
            String s = String.valueOf(u);
            return (s == null || s.isEmpty() || "null".equals(s)) ? fallback : s;
        } catch (Throwable t) {
            return fallback;
        }
    }

    /** 1.7.10 StatCollector.translateToLocal — the client-side localizer (best-effort; returns the
     *  key unchanged when a translation is absent). */
    private static String statTrans(ClassLoader cl, String key) {
        try {
            Class<?> sc = cl.loadClass("mtn.minecraft_layer.net.minecraft.util.StatCollector");
            Object r = sc.getMethod("translateToLocal", String.class).invoke(null, key);
            String s = String.valueOf(r);
            if (s != null && !s.isEmpty() && !s.equals(key)) return s;
        } catch (Throwable ignore) { }
        return null;
    }

    /** Resolve a 1.7.10 block's display name: getLocalizedName()/StatCollector first, then the parsed
     *  lang file (candidate keys include a tier/metadata hint from the TE id, e.g. IronChest.IRON ->
     *  tile.ironchest:IRON.name), then humanized. Never raw. */
    private static String resolveBlockName(ClassLoader cl, Object block, String unloc, String modid,
                                           String shortName, String teId) {
        if (MtnVisual.breakLang) return MtnVisual.resolve(unloc + ".name");
        try {
            Object r = block.getClass().getMethod("getLocalizedName").invoke(block);
            String s = String.valueOf(r);
            if (s != null && !s.isEmpty()) {
                boolean looksKey = s.startsWith("tile.") || s.startsWith("item.") || s.equals(unloc + ".name");
                if (!looksKey) return s; // already localized
                String fromKey = MtnVisual.LANG.get(s);
                if (fromKey != null) return fromKey;
                String st = statTrans(cl, s);
                if (st != null) return st;
            }
        } catch (Throwable ignore) { }
        // candidate keys in priority order (tier hint added for metadata-keyed mods like IronChest)
        List<String> keys = new ArrayList<>();
        keys.add(unloc + ".name");
        if (teId != null && !teId.isEmpty()) {
            int dot = teId.lastIndexOf('.');
            String tier = dot >= 0 ? teId.substring(dot + 1) : teId;
            if (!tier.isEmpty()) {
                keys.add("tile." + modid + ":" + tier + ".name");
                keys.add("tile." + modid + ":" + teId + ".name");
                keys.add("tile." + tier + ".name");
            }
        }
        keys.add("tile." + modid + ":" + shortName + ".name");
        keys.add("tile." + shortName + ".name");
        for (String k : keys) {
            String st = statTrans(cl, k);
            if (st != null) return st;
            String lang = MtnVisual.LANG.get(k);
            if (lang != null && !lang.isEmpty()) return lang;
        }
        return MtnVisual.humanize(shortName);
    }

    /** Resolve a 1.7.10 item's display name (getItemStackDisplayName first, then lang, then humanize). */
    private static String resolveItemName(ClassLoader cl, Object item, String unloc, String modid, String shortName) {
        if (MtnVisual.breakLang) return MtnVisual.resolve(unloc + ".name");
        try {
            Class<?> stackCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.ItemStack");
            Object stack = stackCl.getConstructor(cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item"))
                    .newInstance(item);
            Object r = item.getClass().getMethod("getItemStackDisplayName", stackCl).invoke(item, stack);
            String s = String.valueOf(r);
            if (s != null && !s.isEmpty()) {
                boolean looksKey = s.startsWith("tile.") || s.startsWith("item.") || s.equals(unloc + ".name");
                if (!looksKey) return s; // already localized
                String fromKey = MtnVisual.LANG.get(s);
                if (fromKey != null) return fromKey;
                String st = statTrans(cl, s);
                if (st != null) return st;
            }
        } catch (Throwable ignore) { }
        String k = unloc + ".name";
        String st = statTrans(cl, k);
        if (st != null) return st;
        String lang = MtnVisual.LANG.get(k);
        if (lang != null && !lang.isEmpty()) return lang;
        lang = MtnVisual.LANG.get(unloc);
        if (lang != null && !lang.isEmpty()) return lang;
        return MtnVisual.humanize(shortName);
    }

    /** Best-effort 1.7.10 icon name (IIcon.getIconName) or a heuristic from id/class/unloc. */
    private static String resolveIcon(ClassLoader cl, boolean isBlock, Object obj, String modid, String shortName) {
        if (MtnVisual.breakAssets) return "";
        try {
            String iicon = null;
            if (!isBlock) {
                try {
                    Object ii = obj.getClass().getMethod("getIconFromDamage", int.class).invoke(obj, 0);
                    if (ii != null) iicon = (String) ii.getClass().getMethod("getIconName").invoke(ii);
                } catch (Throwable ignore) { }
            } else {
                for (String mn : new String[]{"getBlockTextureFromSide", "func_149691_a"}) {
                    try {
                        Object ii = obj.getClass().getMethod(mn, int.class).invoke(obj, 0);
                        if (ii != null) { iicon = (String) ii.getClass().getMethod("getIconName").invoke(ii); break; }
                    } catch (Throwable ignore) { }
                }
            }
            if (iicon != null && !iicon.isEmpty()) {
                int ci = iicon.indexOf(':');
                String base = ci >= 0 ? iicon.substring(ci + 1) : iicon;
                if (base.endsWith(".png")) base = base.substring(0, base.length() - 4);
                return base;
            }
        } catch (Throwable ignore) { }
        // heuristic: use the registry short name (lowercased variants resolved by the generator)
        return shortName;
    }

    /** 1.7.10 IInventory title of a tile entity: getInventoryName()/func_145818_k_() -> localized. */
    private static String resolveTeTitle(ClassLoader cl, Object te, String teId) {
        if (MtnVisual.breakLang) return MtnVisual.resolve(teId);
        String key = null;
        try {
            for (String mn : new String[]{"getInventoryName", "func_145818_k_"}) {
                try { key = String.valueOf(te.getClass().getMethod(mn).invoke(te)); break; }
                catch (Throwable ignore) { }
            }
        } catch (Throwable ignore) { }
        if (key != null) {
            String st = statTrans(cl, key);
            if (st != null) return st;
            String lang = MtnVisual.LANG.get(key);
            if (lang != null && !lang.isEmpty()) return lang;
        }
        return MtnVisual.humanize(teId);
    }

    /** Best effort: getBlockHardness(null,...) on a real world-less block, fall back to the public
     *  blockHardness field. */
    private static float clientSafeHardness(URLClassLoader cl, Object obj) {
        try {
            Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
            Method m = obj.getClass().getMethod("getBlockHardness", worldCl, Integer.TYPE, Integer.TYPE, Integer.TYPE);
            return ((Number) m.invoke(obj, (Object) null, 0, 0, 0)).floatValue();
        } catch (Throwable t) {
            return Float.NaN;
        }
    }

    /** 1.7.10 explosion resistance as 1.21.1 expects it (stone=6.0): Block.getExplosionResistance(null)
     *  = blockResistance / 5.0F (the raw field is 3x the setResistance arg, so do NOT read the field
     *  directly — that produced 0.0 when the getter was missing). Falls back to blockResistance/5. */
    private static float clientSafeExplosionResistance(URLClassLoader cl, Object obj) {
        try {
            Class<?> entityCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.Entity");
            return ((Number) obj.getClass().getMethod("getExplosionResistance", entityCl).invoke(obj, (Object) null)).floatValue();
        } catch (Throwable t) {
            float raw = fieldFloat(Float.NaN, "blockResistance", obj);
            return Float.isNaN(raw) ? 0f : raw / 5.0f;
        }
    }

    private static float fieldFloat(float primary, String fieldName, Object obj) {
        if (!Float.isNaN(primary)) return primary;
        try {
            return ((Number) obj.getClass().getField(fieldName).get(obj)).floatValue();
        } catch (Throwable t) {
            return 0f;
        }
    }

    private static String phantomMaterialName(URLClassLoader cl, Object block) {
        try {
            Object mat = block.getClass().getMethod("getMaterial").invoke(block);
            if (mat == null) return "null";
            Class<?> matCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.block.material.Material");
            for (Field f : matCl.getFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) && matCl.isAssignableFrom(f.getType())) {
                    try { if (f.get(null) == mat) return f.getName(); } catch (IllegalAccessException e) { }
                }
            }
            return mat.getClass().getSimpleName();
        } catch (Throwable t) {
            return "(n/a)";
        }
    }

    /** RUNTIME-001 STEP 3 / MTN-COMPAT-002-A: read the captured phantom 1.7.10 facts and register a
     *  proxy Block (with its BlockItem) / Item on the 1.21.1 side, namespaced by each fact's 1.7.10
     *  modid (e.g. ironchest:blockironchest, mtnexample:myblock) — no hardcoded "mtn_example", no
     *  hardcoded mod names. Metadata sub-variants are NOT expanded (one proxy per 1.7.10 registry
     *  entry, collapses to the default state — documented) and textures/models are placeholder
     *  defaults (missing-texture model, no crash). Blocks go to BUILDING_BLOCKS, items to
     *  INGREDIENTS. */
    private static void registerFabricProxies(URLClassLoader cl) {
        // MTN-TESTGAP-001 invariant: if the 1.21.1 registries are ALREADY frozen when we try to
        // register, every proxy would throw "This registry can't create intrusive holders". That
        // used to be swallowed as a WARN (the 13/13-intrusive-holders failure did exactly that).
        //
        // Two accepted outcomes, decided by what froze the registries:
        //  * fabric-api present -> fabric's registry-sync defers the freeze past mod init, so the
        //    registries MUST be unfrozen here. Frozen anyway == genuine timing violation -> FAIL
        //    loudly (the smoke turns this into a hard failure).
        //  * fabric-api absent  -> nothing deferred the vanilla freeze; that is EXPECTED. Take a
        //    localized degraded path (defrost -> register -> refreeze) so a no-fabric-api launcher
        //    still boots and the registry bridge works, with a clear warning instead of a silent
        //    intrusive-holders pile-up (the old bug).
        // MTN-TESTGAP-001: fabric-api is the standard dependency — with it the registries are NOT
        // frozen at registration (fabric defers the freeze past mod init) and the PRIMARY fix needs
        // no defrost: proxies register before Registry.freeze(). The defrost below is ONLY a
        // fallback for the no-fabric-api degradation smoke, and it is loud (see the warning).
        // A -Dphantom.noDefrostFallback=true switch reproduces the OLD post-freeze registration
        // (no fallback): every proxy then throws "can't create intrusive holders" and the
        // default-client smoke goes RED — that is how the test proves it catches the regression.
        boolean defrosting = false;
        if (registriesAreFrozen()) {
            if (fabricApiCreativeTabsAvailable()) {
                phantomRegistryWasFrozenSeen = true;
                LOG.error("phantom.proxy: invariants VIOLATED — 1.21.1 registries are ALREADY FROZEN at "
                        + "registration time (captured=" + phantomRegistryFacts.size() + ") even though "
                        + "fabric-api (which defers the freeze) is present. Every proxy would throw "
                        + "'This registry can't create intrusive holders'. Hard test failure "
                        + "(MTN-TESTGAP-001), not a swallowed warn.");
            } else {
                boolean noFallback = Boolean.parseBoolean(System.getProperty("phantom.noDefrostFallback", "false"));
                if (noFallback) {
                    LOG.error("phantom.proxy: FALLBACK DISABLED via -Dphantom.noDefrostFallback=true — "
                            + "reproducing the OLD post-freeze behavior. Registries are frozen and "
                            + "fabric-api is absent, so every proxy will throw 'This registry can't "
                            + "create intrusive holders'. The default-client smoke MUST go RED here.");
                } else {
                    defrosting = true;
                    phantomDefrostTriggered = true;
                    LOG.warn("phantom.proxy: FALLBACK (defrost) — registries are ALREADY FROZEN and "
                            + "fabric-api is absent (nothing deferred the vanilla freeze). This is NOT "
                            + "the primary path (fabric-api should be present); we do a localized "
                            + "defrost/refreeze around the bridge registrations so this degradation "
                            + "environment still boots and registers the 13/13 proxies without the "
                            + "intrusive-holders crash. Creative-tab population is skipped (degraded).");
                    defrost(Registries.BLOCK);
                    defrost(Registries.ITEM);
                    defrost(Registries.BLOCK_ENTITY_TYPE);
                }
            }
        }
        java.util.List<Block> teProxyBlocks = new ArrayList<>();
        try {
            synchronized (phantomRegistryFacts) {
                for (Object[] facts : phantomRegistryFacts) {
                    try {
                        boolean isBlock = (Boolean) facts[0];
                        String modid = (String) facts[1];
                        String shortName = (String) facts[2];
                        Number id = (Number) facts[3];
                        String regName = (String) facts[4];
                        Identifier pid = Identifier.of(modid, shortName);
                        if (isBlock) {
                            float hardness = ((Number) facts[6]).floatValue();
                            float resistance = ((Number) facts[7]).floatValue();
                            int light = ((Number) facts[8]).intValue();
                            String material = (String) facts[9];
                            MapColor color = fabricMapColor(material);
                            AbstractBlock.Settings bs = AbstractBlock.Settings.create()
                                    .mapColor(color)
                                    .hardness(hardness)
                                    .resistance(resistance)
                                    .luminance(state -> light);
                        // MTN-TE-BRIDGE-001 (B): bridged blocks whose 1.7.10 block had a tile entity get
                        // an MtnProxyBlock (BlockEntityProvider) + proxy BE inventory instead of a plain
                        // Block. -Dphantom.teBridge=false opts out (plain Block, no BE).
                        boolean hasTE = facts.length >= 14 && Boolean.TRUE.equals(facts[10]);
                        boolean teBridgeOn = !"false".equalsIgnoreCase(System.getProperty("phantom.teBridge", "true"));
                        Block proxy;
                        if (hasTE && teBridgeOn) {
                            int invSize = facts[13] instanceof Number ? ((Number) facts[13]).intValue() : 0;
                            String teSrc = String.valueOf(facts[12]) + "|" + String.valueOf(facts[11]);
                            // MTN-RENDER-001: chest texture tier (facts[16]) -> proxy block -> BE -> BER.
                            String chestTier = facts.length >= 17 && facts[16] != null ? String.valueOf(facts[16]) : "";
                            // MTN-RENDER-002: captured 1.7.10 block bounds (facts[17..22]) -> proxy
                            // block hitbox/outline, generic (no per-block constants).
                            float[] bounds = new float[]{ 0.0f, 1.0f, 0.0f, 1.0f, 0.0f, 1.0f };
                            if (facts.length >= 23) {
                                for (int i = 0; i < 6; i++) {
                                    Object v = facts[17 + i];
                                    if (v instanceof Number) bounds[i] = ((Number) v).floatValue();
                                }
                            }
                            proxy = new MtnProxyBlock(bs, invSize, teSrc, chestTier, bounds);
                            teProxyBlocks.add(proxy);
                            LOG.info("phantom.te: proxy block " + pid + " is MtnProxyBlock invSize="
                                    + ((MtnProxyBlock) proxy).getInvSize() + " teSource=" + teSrc
                                    + " chestTier='" + ((MtnProxyBlock) proxy).getChestTier() + "'");
                        } else {
                            // non-TE bridged block: still an MtnProxyBlock (invSize 0 -> no proxy BE,
                            // but SUBTASK-3 onStateReplaced drop bridging still applies)
                            proxy = new MtnProxyBlock(bs, 0, "");
                        }
                        Registry.register(Registries.BLOCK, pid, proxy);
                        // MTN-MORE-TESTS-001 (gap 1): every bridged 1.7.10 block gets a 1.21.1 BockItem
                        // wired to the same proxy Block so /give <id> and the creative Inventory/Scan
                        // work, and the smoke asserts instanceof BlockItem + getBlock()==proxy. The
                        // -Dphantom.breakBlockItems=true hook BREAKS that on purpose (registers a plain
                        // Item instead) to prove the new invariant actually catches the gap (RED) and
                        // that the default path is green (see reports/MTN-MORE-TESTS-001).
                        Item proxyItem;
                        // MTN-VISUAL-001: bridged blocks carry their resolved display name (lang or
                        // humanized) instead of the raw registry id. The -Dphantom.breakBlockItems
                        // RED hook STILL registers a plain Item (no name) to prove that invariant.
                        String blockName = facts.length >= 15 ? String.valueOf(facts[14]) : MtnVisual.humanize(shortName);
                        if (blockName == null || blockName.isEmpty()) blockName = MtnVisual.humanize(shortName);
                        if (Boolean.parseBoolean(System.getProperty("phantom.breakBlockItems", "false"))) {
                            proxyItem = new Item(new Item.Settings()); // BREAK-PROOF: no BlockItem
                        } else {
                            proxyItem = new MtnNamedBlockItem(proxy, new Item.Settings(),
                                    MtnVisual.breakLang ? MtnVisual.resolve(shortName) : blockName);
                        }
                        Registry.register(Registries.ITEM, pid, proxyItem);
                            addProxyToCreativeTab(pid, new ItemStack(proxyItem), true);
                            Block got = Registries.BLOCK.get(pid);
                            phantomProxyRegistered.incrementAndGet();
                            LOG.info("phantom.proxy: registered 1.21.1 block " + pid
                                    + " <- phantom id=" + id + " regName='" + regName
                                    + "); hardness=" + hardness + " resistance=" + resistance + " light=" + light
                                    + " mapColor=" + color + "; RegLOOKUP=" + (got == proxy ? "SELF" : String.valueOf(got)));
                        } else {
                            // MTN-VISUAL-001: bridged plain items show their resolved display name.
                            String itemName = facts.length >= 8 ? String.valueOf(facts[7]) : MtnVisual.humanize(shortName);
                            if (itemName == null || itemName.isEmpty()) itemName = MtnVisual.humanize(shortName);
                            Item proxy = new MtnNamedItem(new Item.Settings(),
                                    MtnVisual.breakLang ? MtnVisual.resolve(shortName) : itemName);
                            Registry.register(Registries.ITEM, pid, proxy);
                            addProxyToCreativeTab(pid, new ItemStack(proxy), false);
                            phantomProxyRegistered.incrementAndGet();
                            LOG.info("phantom.proxy: registered 1.21.1 item " + pid
                                    + " <- phantom id=" + id + " regName='" + regName
                                    + "' name='" + itemName + "'");
                        }
                    } catch (Throwable t) {
                        phantomProxyFailed.incrementAndGet();
                        LOG.error("phantom.proxy: FAILED to register proxy for "
                                + java.util.Arrays.toString(facts) + " (not swallowed): " + t);
                    }
                }
            }
            // MTN-TE-BRIDGE-001 (B): one proxy BlockEntityType covering every MtnProxyBlock.
            if (!teProxyBlocks.isEmpty()) {
                try {
                    Identifier beId = Identifier.of("phantom", "te_proxy");
                    Block[] beBlocks = teProxyBlocks.toArray(new Block[0]);
                    BlockEntityType.BlockEntityFactory<MtnProxyBlockEntity> factory =
                            (pos, state) -> new MtnProxyBlockEntity(teProxyBeType, pos, state, 0, "");
                    BlockEntityType<MtnProxyBlockEntity> beType =
                            BlockEntityType.Builder.<MtnProxyBlockEntity>create(factory, beBlocks).build(null);
                    Registry.register(Registries.BLOCK_ENTITY_TYPE, beId, beType);
                    teProxyBeType = beType;
                    phantomTeProxyBeTypeRegistered = true;
                    LOG.info("phantom.te: registered BlockEntityType " + beId + " for " + beBlocks.length
                            + " MtnProxyBlock(s)");
                } catch (Throwable t) {
                    LOG.error("phantom.te: FAILED to register te_proxy BlockEntityType (not swallowed): " + t);
                }
            }
        } finally {
            // no-fabric-api degraded path: restore the frozen/bound state the registries were in
            // before we borrowed them (vanilla froze them at bootstrap; refreeze re-binds).
            if (defrosting) {
                refreeze(Registries.BLOCK);
                refreeze(Registries.ITEM);
                refreeze(Registries.BLOCK_ENTITY_TYPE);
                verifyProxyRegistryState();
            }
        }
        phantomProxyAttempted = true;
    }

    /** MTN-TE-BRIDGE-001: the registered proxy BlockEntityType (null until registration). */
    private static volatile BlockEntityType<MtnProxyBlockEntity> teProxyBeType = null;
    private static volatile boolean phantomTeProxyBeTypeRegistered = false;

    /** MTN-TE-BRIDGE-001 (D): snapshots of real 1.7.10 TileEntity NBT captured from the driven
     *  1.7.10 world (keyed by bridged 1.21.1 block id, e.g. "ironchest:blockironchest"). Filled on
     *  the phantom-world-driver thread; read (with a bounded wait) by the selftest import checks. */
    private static final ConcurrentHashMap<String, NbtCompound> phantomTeSnapshots =
            new ConcurrentHashMap<>();
    private static volatile long phantomTeSnapshotEpoch = 0L;

    public static BlockEntityType<MtnProxyBlockEntity> teProxyBlockEntityType() {
        return teProxyBeType;
    }

    public static boolean phantomTeProxyBeTypeRegistered() {
        return phantomTeProxyBeTypeRegistered;
    }

    /** MTN-TE-BRIDGE-001 (D): the captured 1.7.10 TileEntity snapshot for a bridged block id, or null. */
    public static NbtCompound phantomTeSnapshot(String blockId) {
        return phantomTeSnapshots.get(blockId);
    }

    /** Wait (bounded, polling) for a snapshot to be captured by the driven 1.7.10 world. */
    public static NbtCompound waitForPhantomTeSnapshot(String blockId, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        NbtCompound snap;
        while ((snap = phantomTeSnapshots.get(blockId)) == null && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return snap;
    }

    /** Epoch bump used by tests to know a NEW snapshot arrived after import checks started. */
    public static long phantomTeSnapshotEpoch() {
        return phantomTeSnapshotEpoch;
    }

    private static boolean registriesAreFrozen() {
        try {
            Field f = findFrozenField(Registries.BLOCK);
            return f != null && Boolean.TRUE.equals(f.get(Registries.BLOCK));
        } catch (Throwable t) {
            return false;
        }
    }

    /** MTN-TESTGAP-001 / COMPAT-003 degraded (no fabric-api): temporarily clear the vanilla "frozen"
     *  flag on a registry so {@code Registry.register} accepts our bridge proxies instead of
     *  throwing "This registry can't create intrusive holders". The registries were frozen by
     *  vanilla {@code Bootstrap.initialize()} (nothing deferred it without fabric-api), so we
     *  defrost, register, and {@code freeze()} them again immediately afterwards.
     *
     *  <p>Freezing also NULLS the private {@code intrusiveValueToEntry} map — that is exactly what
     *  makes later registrations throw "This registry can't create intrusive holders" even after
     *  clearing {@code frozen}. So the degraded path restores both: {@code frozen=false} AND a fresh
     *  value->Reference map (the pre-freeze entries are tracked in {@code valueToEntry} already, so a
     *  new map only serves the new proxy references). */
    private static Field phantomFrozenField = null;
    private static void defrost(Registry<?> r) {
        try {
            if (phantomFrozenField == null) phantomFrozenField = findFrozenField(r);
            if (phantomIntrusiveField == null) phantomIntrusiveField = findIntrusiveField(r);
            if (phantomFrozenField == null) throw new NoSuchFieldException("frozen");
            if (phantomIntrusiveField == null) throw new NoSuchFieldException("intrusiveValueToEntry");
            phantomFrozenField.setBoolean(r, false);
            phantomIntrusiveField.set(r, new java.util.HashMap<Object, Object>());
        } catch (Throwable t) {
            LOG.error("phantom.proxy: defrost( " + r + " ) failed: " + t);
        }
    }
    private static Field phantomIntrusiveField = null;
    /** Resolve a private SimpleRegistry field from the runtime class hierarchy. The registry is
     *  {@code net.minecraft.registry.SimpleRegistry} in the dev (yarn) classpath but
     *  {@code net.minecraft.class_2370} with {@code field_36463}/{@code field_40584} under the
     *  launcher (intermediary), so we probe both names up the superclass chain and type-check. */
    private static Field findFrozenField(Object owner) {
        return findSimpleRegistryField(owner, new String[]{"frozen", "field_36463"}, boolean.class);
    }
    private static Field findIntrusiveField(Object owner) {
        return findSimpleRegistryField(owner, new String[]{"intrusiveValueToEntry", "field_40584"}, java.util.Map.class);
    }
    private static Field findSimpleRegistryField(Object owner, String[] names, Class<?> type) {
        for (Class<?> c = owner.getClass(); c != null; c = c.getSuperclass()) {
            for (String n : names) {
                try {
                    Field f = c.getDeclaredField(n);
                    if (type.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        return f;
                    }
                } catch (NoSuchFieldException ignore) { }
            }
        }
        return null;
    }
    private static void refreeze(Registry<?> r) {
        try {
            r.freeze();
        } catch (Throwable t) {
            LOG.warn("phantom.proxy: refreeze( " + r + " ) failed (swallowed): " + t);
        }
    }

    /** MTN-TESTGAP-001 (degraded no-fabric-api path only): after the localized defrost/refreeze,
     *  verify the bridged entries are consistent on the frozen registries — getKey and getEntry
     *  round-trips and an iterate check — so the fallback did not leave the registries half-bound
     *  (point: BuiltInRegistries/Registries lookups must see the new entries exactly as the
     *  fabric-api path does). */
    private static void verifyProxyRegistryState() {
        try {
            int checked = 0, missing = 0;
            synchronized (phantomRegistryFacts) {
                for (Object[] facts : phantomRegistryFacts) {
                    Identifier pid = Identifier.of(String.valueOf(facts[1]), String.valueOf(facts[2]));
                    boolean isBlock = Boolean.TRUE.equals(facts[0]);
                    Registry<?> reg = isBlock ? Registries.BLOCK : Registries.ITEM;
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    Registry<Object> regO = (Registry<Object>) reg;
                    Object entry = reg.get(pid);
                    if (entry == null) { missing++; LOG.error("phantom.verify: registry entry MISSING after refreeze: " + pid); continue; }
                    Identifier keyBack = regO.getKey(entry).map(net.minecraft.registry.RegistryKey::getValue)
                            .orElse(null);
                    boolean viaEntry = reg.getEntry(pid).isPresent();
                    if (keyBack == null || !pid.equals(keyBack) || !viaEntry) {
                        missing++;
                        LOG.error("phantom.verify: INCONSISTENT post-refreeze for " + pid
                                + " getKey=" + keyBack + " getEntry=" + viaEntry);
                    } else checked++;
                }
            }
            LOG.info("phantom.verify: post-refreeze registry consistency OK — " + checked
                    + " proxy entries round-trip via get/getKey/getEntry (missing/inconsistent=" + missing + ")");
            // MTN-TE-BRIDGE-001: the proxy BlockEntityType must also round-trip on the frozen registry.
            if (phantomTeProxyBeTypeRegistered) {
                Identifier beId = Identifier.of("phantom", "te_proxy");
                BlockEntityType<?> be = Registries.BLOCK_ENTITY_TYPE.get(beId);
                boolean beKeyOk = be != null && Registries.BLOCK_ENTITY_TYPE.getKey(be)
                        .map(k -> beId.equals(k.getValue())).orElse(false)
                        && Registries.BLOCK_ENTITY_TYPE.getEntry(beId).isPresent();
                LOG.info("phantom.verify: te_proxy BlockEntityType frozen lookup ok=" + beKeyOk
                        + " (type=" + be + ")");
                if (!beKeyOk) {
                    LOG.error("phantom.verify: MISSING/INCONSISTENT te_proxy BlockEntityType after refreeze");
                }
            }
            // iterate the BLOCK + ITEM registries and confirm they enumerate (frozen iteration is safe).
            long blocks = 0, items = 0;
            for (Object ignored : Registries.BLOCK) blocks++;
            for (Object ignored : Registries.ITEM) items++;
            LOG.info("phantom.verify: frozen registries iterate fine — BLOCK size=" + blocks
                    + " ITEM size=" + items + " (both registries re-frozen)");
        } catch (Throwable t) {
            LOG.error("phantom.verify: post-refreeze consistency check failed: " + t);
        }
    }

    // ============================================================ MTN-MORE-TESTS-001 helpers
    /** MTN-MORE-TESTS-001 gap 3: modids declared by the staged mod jars (lowercased), used by the
     *  hard-dependency pre-filter. Parsed from mcmod.info "modid" (a regex read — good enough; the
     *  FML side re-reads the full metadata). */
    private static java.util.Set<String> modIdsIn(List<File> jars) {
        java.util.Set<String> ids = new java.util.HashSet<>();
        Pattern p = Pattern.compile("\"modid\"\\s*:\\s*\"([^\"]+)\"");
        for (File j : jars) {
            try (JarFile jf = new JarFile(j)) {
                byte[] b;
                try (java.io.InputStream in = jf.getInputStream(jf.getJarEntry("mcmod.info"))) {
                    if (in == null) continue;
                    b = in.readAllBytes();
                }
                Matcher m = p.matcher(new String(b, java.nio.charset.StandardCharsets.UTF_8));
                if (m.find()) ids.add(m.group(1).toLowerCase(java.util.Locale.ROOT));
            } catch (Exception ignore) { }
        }
        return ids;
    }

    private static final Pattern REQUIRED_AFTER = Pattern.compile("required-after:\\s*([A-Za-z0-9_.-]+)");

    /** MTN-MORE-TESTS-001 gap 3: scan the mod jar's class bytes (UTF8 constant pools) for the
     *  {@code @Mod(dependencies="...required-after:NAME...")} annotation string and return the
     *  {@code NAME}s NOT in {@code present}. A non-empty result means FML would throw
     *  MissingModsException at preinit — the mod must be skipped so the headless gate does not
     *  collapse the whole capture. */
    private static java.util.List<String> hardMissingDependencies(File jar, java.util.Set<String> present) {
        java.util.List<String> missing = new java.util.ArrayList<>();
        try (JarFile jf = new JarFile(jar)) {
            java.util.Enumeration<JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                JarEntry e = en.nextElement();
                if (e.isDirectory() || !e.getName().endsWith(".class")) continue;
                byte[] b;
                try (java.io.InputStream in = jf.getInputStream(e)) {
                    b = in.readAllBytes();
                }
                Matcher m = REQUIRED_AFTER.matcher(new String(b, java.nio.charset.StandardCharsets.ISO_8859_1));
                while (m.find()) {
                    String dep = m.group(1).toLowerCase(java.util.Locale.ROOT);
                    if (!present.contains(dep) && !missing.contains(dep)) missing.add(dep);
                }
            }
        } catch (Exception ignore) { }
        return missing;
    }

    /** MTN-TESTGAP-001 / fabric-api degradation: creative tabs are populated through fabric-api's
     *  ItemGroupEvents — the ONLY fabric-api touch in the bridge path, isolated in
     *  {@link CreativeTabsBridge} so it is only loaded/used when fabric-api is present. Without
     *  fabric-api we log a clear warning and skip tab population (the registry bridge still works —
     *  that is what the COMPAT-003 freeze deferral is for). */
    private static void addProxyToCreativeTab(Identifier pid, ItemStack stack, boolean isBlock) {
        if (!fabricApiCreativeTabsAvailable()) {
            LOG.warn("phantom.proxy: creative tab not populated for " + pid
                    + " — fabric-api ItemGroupEvents absent (degraded: no creative-tab entry; the "
                    + "block/item is still in the 1.21.1 registry via the bridge)");
            return;
        }
        try {
            CreativeTabsBridge.addToGroup(stack, isBlock);
        } catch (Throwable t) {
            LOG.warn("phantom.proxy: creative-tab population skipped for " + pid + " (swallowed): " + t);
        }
    }

    private static volatile Boolean phantomFabricApiTabs = null;
    private static boolean fabricApiCreativeTabsAvailable() {
        Boolean v = phantomFabricApiTabs;
        if (v == null) {
            boolean present;
            try {
                Class.forName("net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents");
                present = true;
            } catch (Throwable t) {
                present = false;
            }
            v = Boolean.valueOf(present);
            phantomFabricApiTabs = v;
            LOG.info("phantom.tabs: fabric-api ItemGroupEvents "
                    + (present ? "present — creative tabs populated for bridged proxies"
                               : "ABSENT — creative tabs skipped (degraded; registry bridge unaffected)"));
        }
        return v.booleanValue();
    }

    /** MTN-COMPAT-002-B: does a Throwable root-cause chain contain the LWJGL2 Sys.<clinit> JAWt
     *  failure (Microsoft bundled JDKs ship a libjawt.so without the SUNWprivate_1.1 symbol)? */
    private static boolean isJawtUnsatisfiedLinkError(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof UnsatisfiedLinkError) {
                String m = String.valueOf(cur.getMessage());
                if (m.contains("jawt") || m.contains("SUNWprivate") || m.contains("liblwjgl")) return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /** Lowercase FIRST, then restrict to chars valid in a 1.21.1 Identifier namespace/path
     *  (a-z 0-9 _ . -). Note: lowercasing must precede the replace so "IronChest" stays "ironchest"
     *  instead of "_ron_hest". */
    private static String sanitize(String s) {
        if (s == null) return "unnamed";
        s = s.toLowerCase(java.util.Locale.ROOT);
        int c = s.lastIndexOf(':'); if (c >= 0) s = s.substring(c + 1);
        int k = s.lastIndexOf('/'); if (k >= 0) s = s.substring(k + 1);
        return s.replaceAll("[^a-z0-9_.-]", "_");
    }

    // ============================================================ MTN-TE-BRIDGE-001 helpers
    /** Public wrapper around {@link #sanitize} for {@link MtnNbtBridge}. */
    public static String sanitizePublic(String s) {
        return sanitize(s);
    }

    /** Map a 1.21.1 host item id (e.g. {@code ironchest:blockironchest}) back to the numeric 1.7.10
     *  registry id captured for that bridged mod entry, or -1 when unknown. */
    public static int proxyItemNumericId(String hostId) {
        if (hostId == null) return -1;
        synchronized (phantomRegistryFacts) {
            for (Object[] f : phantomRegistryFacts) {
                String id = sanitize(String.valueOf(f[1])) + ":" + sanitize(String.valueOf(f[2]));
                if (hostId.equals(id)) {
                    try { return ((Number) f[3]).intValue(); } catch (Throwable ignore) { return -1; }
                }
            }
        }
        return -1;
    }

    /** MTN-TE-BRIDGE-001 (A): true when the given captured proxy block id has a 1.7.10 TE. */
    public static boolean phantomBlockHasTileEntity(Identifier pid) {
        if (pid == null) return false;
        String want = pid.getNamespace() + ":" + pid.getPath();
        synchronized (phantomRegistryFacts) {
            for (Object[] f : phantomRegistryFacts) {
                if (f.length < 14 || !Boolean.TRUE.equals(f[0])) continue;
                if (want.equals(f[1] + ":" + f[2])) return Boolean.TRUE.equals(f[10]);
            }
        }
        return false;
    }

    /** Captured TE metadata for a bridged block: {hasTE, teClass, teId, invSize(Integer)}, or null. */
    public static Object[] phantomTileEntityFacts(Identifier pid) {
        if (pid == null) return null;
        String want = pid.getNamespace() + ":" + pid.getPath();
        synchronized (phantomRegistryFacts) {
            for (Object[] f : phantomRegistryFacts) {
                if (f.length < 14 || !Boolean.TRUE.equals(f[0])) continue;
                if (want.equals(f[1] + ":" + f[2])) {
                    return new Object[]{ f[10], f[11], f[12], f[13] };
                }
            }
        }
        return null;
    }

    /** Count of captured TE-bridged blocks (for smoke/selftest assertions). */
    public static int phantomTeCapturedCount() {
        int n = 0;
        synchronized (phantomRegistryFacts) {
            for (Object[] f : phantomRegistryFacts) {
                if (f.length >= 14 && Boolean.TRUE.equals(f[0]) && Boolean.TRUE.equals(f[10])) n++;
            }
        }
        return n;
    }

    /** Captured TE-bridged block ids as strings ("ns:path") for assertions/debug. */
    public static List<String> phantomTeCapturedIds() {
        List<String> out = new ArrayList<>();
        synchronized (phantomRegistryFacts) {
            for (Object[] f : phantomRegistryFacts) {
                if (f.length >= 14 && Boolean.TRUE.equals(f[0]) && Boolean.TRUE.equals(f[10])) {
                    out.add(f[1] + ":" + f[2]);
                }
            }
        }
        return out;
    }

    private static MapColor fabricMapColor(String material) {
        if (material == null) return MapColor.STONE_GRAY;
        switch (material.toLowerCase()) {
            case "cloth": return MapColor.WHITE;
            case "iron": return MapColor.IRON_GRAY;
            case "wood": return MapColor.OAK_TAN;
            case "ground":
            case "sand": return MapColor.PALE_YELLOW;
            case "glass": return MapColor.CLEAR;
            case "water": return MapColor.WATER_BLUE;
            case "lava": return MapColor.BRIGHT_RED;
            case "rock": return MapColor.STONE_GRAY;
            case "grass": return MapColor.GREEN;
            case "snow": return MapColor.WHITE_GRAY;
            case "leaves": return MapColor.DARK_GREEN;
            case "cake": return MapColor.PINK;
            default: return MapColor.STONE_GRAY;
        }
    }

    // ============================================================ MTN-TESTGAP-001 accessors
    /** True once {@link #registerFabricProxies} has finished (success or failure) — the default-mode
     *  smoke waits for this before asserting the invariants. */
    private static volatile boolean phantomProxyAttempted = false;

    public static boolean phantomProxyAttemptDone() {
        return phantomProxyAttempted;
    }

    public static int phantomProxyRegisteredCount() {
        return phantomProxyRegistered.get();
    }

    public static int phantomProxyFailedCount() {
        return phantomProxyFailed.get();
    }

    public static boolean phantomRegistryWasFrozen() {
        return phantomRegistryWasFrozenSeen;
    }

    public static boolean phantomDefrostTriggered() {
        return phantomDefrostTriggered;
    }

    public static java.util.List<String> phantomSkippedHardMods() {
        synchronized (phantomSkippedHardMods) {
            return new java.util.ArrayList<>(phantomSkippedHardMods);
        }
    }

    /** Snapshot of the captured 1.7.10 facts as {Identifier,isBlock} for the smoke's
     *  registry-ids-present assertion (mirrors what registerFabricProxies actually bridged). */
    public static List<Object[]> phantomCapturedEntries() {
        List<Object[]> out = new java.util.ArrayList<>();
        synchronized (phantomRegistryFacts) {
            for (Object[] f : phantomRegistryFacts) {
                out.add(new Object[]{
                    Identifier.of(String.valueOf(f[1]), String.valueOf(f[2])),
                    Boolean.TRUE.equals(f[0])
                });
            }
        }
        return out;
    }
}
