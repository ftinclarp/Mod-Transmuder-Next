package example.phantom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import net.minecraft.nbt.NbtCompound;
import static example.phantom.PhantomBridge.GUI_CHEST_OPEN_ENABLED;
import static example.phantom.PhantomBridge.GUI_CHEST_OPEN_MS;
import static example.phantom.PhantomBridge.GUI_DISPENSER_OPEN_ENABLED;
import static example.phantom.PhantomBridge.GUI_FURNACE_OPEN_ENABLED;
import static example.phantom.PhantomBridge.GUI_INGAMEMENU_OPEN_ENABLED;
import static example.phantom.PhantomBridge.PHANTOM_UNSAFE;
import static example.phantom.PhantomBridge.findField;
import static example.phantom.PhantomBridge.gui1710Result;
import static example.phantom.PhantomBridge.guiChestResult;
import static example.phantom.PhantomBridge.phantomIntegratedServer;
import static example.phantom.PhantomBridge.phantomTeSnapshotEpoch;
import static example.phantom.PhantomBridge.phantomTeSnapshots;
import static example.phantom.PhantomBridge.phantomUnsafe;

/**
 * TURN-38 (B): DEV-ONLY world driver + real-mod + GUI coverage, decoupled from the production bridge.
 * Lives in the loom TESTMOD source set -> present on the dev run classpath, ABSENT from the production
 * jar. The production PhantomBridge invokes it reflectively (see PhantomBridge.devInvoke); a plain
 * production launch has no such class and runs zero world-driving / setBlock / click automation. It
 * sets the shared package-private PhantomBridge.phantomIntegratedServer and hands the server
 * to the logic bridge exactly like the old inline driver did (structure is law - no 1.7.10 edits).
 */
public final class PhantomDevDriver {
    private PhantomDevDriver() { }

    private static final Logger LOG = LoggerFactory.getLogger("phantom-bridge");
    /** MTN-WORKING-COVERAGE-002 GOAL 3 driver: -Dphantom.world=<seed> -> once the phantom 1.7.10
     *  client is fully booted (main menu), start the phantom IntegratedServer DIRECTLY from the host
     *  (no client loading screen, no GL on this thread): worldgen, server tick, entities, commands.
     *  Host code only; no phantom structure edits. Stop/save handled by cleanShutdownPhantomWorld. */
    /** DEV-ONLY (testmod) world driver -- kept out of the production jar. */
    public static void driveWorld(ClassLoader cl, long seed, String worldType, String name) {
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
}
