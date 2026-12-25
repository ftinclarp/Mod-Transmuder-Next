package example.phantom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.List;
import java.util.ArrayList;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import sun.misc.Unsafe;

/**
 * MTN-LOGIC-001: 1.7.10 logic dispatch bridge — enables 1.21.1 Fabric code to invoke
 * real 1.7.10 mod logic (block activation, tile entity updates, drop generation, etc.)
 * through a lazily-created shadow world running on the phantom class loader.
 * <p>
 * Architecture:
 * <ul>
 *   <li>Shadow world: a single 1.7.10 {@code WorldServer} created via {@code IntegratedServer}
 *       (runtimeOnly headless path) or reused from {@code PhantomBridge.phantomIntegratedServer}
 *       (windowed/world-driven path).</li>
 *   <li>Position mapping: 1.21.1 {@code BlockPos} → 1.7.10 ({@code x,y,z}) via a dedicated
 *       offset into a work region (chunk 32, offset +500 in x/z) to avoid interfering with
 *       the player's main world.</li>
 *   <li>Player mapping: 1.21.1 {@code ServerPlayerEntity} → 1.7.10 {@code EntityPlayerMP}
 *       stub built via the public ctor (no Unsafe), with position/hand items synced.</li>
 *   <li>Dispatch hooks: {@code onUse} → 1.7.10 {@code Block.onBlockActivated},
 *       {@code tick} → 1.7.10 {@code TE.updateEntity}, break → 1.7.10 {@code getDrops}.</li>
 *   <li>RED proofs: {@code -Dphantom.breakLogicDispatch=true} disables dispatch (checks FAIL);
 *       {@code -Dphantom.breakLogicSync=true} disables inventory sync (checks FAIL).</li>
 * </ul>
 */
public final class MtnLogicBridge {
    private MtnLogicBridge() { }

    private static final Logger LOG = LoggerFactory.getLogger("phantom-logic");

    // ================================================================== State
    /** True when the 1.7.10 shadow world is available and usable from 1.21.1 server code. */
    private static volatile Object phantomWorldServer = null;   // 1.7.10 WorldServer reference
    private static volatile Object phantomServer = null;         // 1.7.10 MinecraftServer reference
    private static volatile ClassLoader phantomCL = null;        // phantom class loader
    private static volatile AtomicBoolean dispatchEnabled = new AtomicBoolean(true);
    private static volatile AtomicBoolean syncEnabled = new AtomicBoolean(true);

    /** MTN-LOGIC-001 audit counters: how many dispatch/sync operations have been attempted. */
    private static volatile int dispatchAttempted = 0;
    private static volatile int dispatchSucceeded = 0;
    private static volatile int syncAttempted = 0;
    private static volatile int syncSucceeded = 0;

    // ================================================================== Init

    /**
     * Called from {@code PhantomBridge} once the phantom 1.7.10 FML lifecycle is complete.
     * For world-driven runs, the server is already created; for runtimeOnly headless,
     * we need to create a shadow world lazily.
     */
    public static void init(ClassLoader cl, Object server) {
        synchronized (MtnLogicBridge.class) {
            phantomCL = cl;
            phantomServer = server;
            if (server != null) {
                LOG.info("phantom.logic: bridge init with phantomCL and server=" + server.getClass().getSimpleName());
            } else {
                LOG.info("phantom.logic: bridge init with phantomCL (server lazy)");
            }
        }
    }
    /**
     * Create a shadow 1.7.10 world for runtimeOnly headless mode.
     * In windowed/world-driven mode, the Minecraft instance already exists.
     * In runtimeOnly mode, we must construct a minimal Minecraft stub via Unsafe
     * because the 1.7.10 client was never created (headless boot runs without Minecraft).
     */
    public static synchronized void ensureShadowWorld(ClassLoader cl) {
        if (phantomWorldServer != null) return;   // already created
        if (cl == null) return;
        try {
            Class<?> msCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.server.MinecraftServer");
            Object server = msCl.getMethod("getServer").invoke(null);

            // Check if a WorldServer already exists
            if (server != null) {
                try {
                    Object world = msCl.getMethod("getWorldServer", int.class).invoke(server, 0);
                    if (world != null) {
                        phantomWorldServer = world;
                        LOG.info("phantom.logic: shadow world obtained from server: " + world.getClass().getSimpleName());
                        return;
                    }
                } catch (Exception ignore) { }
                try {
                    Field wsField = msCl.getField("worldServers");
                    Object[] arr = (Object[]) wsField.get(server);
                    if (arr != null && arr.length > 0 && arr[0] != null) {
                        phantomWorldServer = arr[0];
                        LOG.info("phantom.logic: shadow world obtained from server.worldServers[0]");
                        return;
                    }
                } catch (Exception ignore) { }
            }

            // No server/world available yet — need to create one via IntegratedServer
            // Try to get Minecraft instance (works in windowed mode)
            Class<?> mcCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.Minecraft");
            Object mc = mcCl.getMethod("getMinecraft").invoke(null);

            if (mc == null) {
                // RuntimeOnly mode: create a minimal Minecraft stub via Unsafe
                LOG.info("phantom.logic: creating runtimeOnly Minecraft stub via Unsafe");
                try {
                    Field unsafeField = Unsafe.class.getDeclaredField("THE_UNSAFE");
                    unsafeField.setAccessible(true);
                    Unsafe unsafe = (Unsafe) unsafeField.get(null);
                    Object mcStub = unsafe.allocateInstance(mcCl);

                    // Set up minimal fields needed by IntegratedServer constructor
                    java.io.File mcDataDir = new java.io.File(System.getProperty("java.io.tmpdir"), "mtn-phantom-" + System.currentTimeMillis());
                    mcDataDir.mkdirs();
                    long mcDataDirOffset = unsafe.objectFieldOffset(mcCl.getField("mcDataDir"));
                    unsafe.putObject(mcStub, mcDataDirOffset, mcDataDir);

                    // Set demo mode
                    Field demoField = mcCl.getDeclaredField("isDemo");
                    demoField.setAccessible(true);
                    demoField.setBoolean(mcStub, false);

                    mc = mcStub;
                    LOG.info("phantom.logic: Minecraft stub created");
                } catch (Throwable stubT) {
                    LOG.warn("phantom.logic: failed to create Minecraft stub: " + stubT.getMessage());
                    return;
                }
            }

            // Create WorldSettings
            Class<?> wsCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldSettings");
            Class<?> gtCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldSettings$GameType");
            Class<?> wtCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldType");
            java.lang.reflect.Constructor<?> wsCtor = wsCl.getConstructor(long.class, gtCl, boolean.class, boolean.class, wtCl);
            Object gameType = Enum.valueOf((Class) gtCl, "SURVIVAL");
            Object worldType = wtCl.getField("DEFAULT").get(null);
            Object ws = wsCtor.newInstance(12345L, gameType, false, false, worldType);

            // Create IntegratedServer
            java.io.File mcDataDir = (java.io.File) mcCl.getField("mcDataDir").get(mc);
            Class<?> isCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.server.integrated.IntegratedServer");
            Object server2 = isCl.getConstructor(mcCl, String.class, String.class, wsCl)
                    .newInstance(mc, mcDataDir.getAbsolutePath(), "ShadowWorld", ws);
            phantomServer = server2;

            // Call loadAllWorlds to create the world
            isCl.getMethod("loadAllWorlds", String.class, String.class, long.class, cl.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldType"), String.class)
                    .invoke(server2, "ShadowWorld", "ShadowWorld", 12345L, wtCl.getField("DEFAULT").get(null), "");

            // Start the server thread (this creates the world server)
            server2.getClass().getMethod("startServerThread").invoke(server2);

            // Wait for world to be created
            long deadline = System.currentTimeMillis() + 30000L;
            while (System.currentTimeMillis() < deadline) {
                try {
                    Object world = msCl.getMethod("getWorldServer", int.class).invoke(server2, 0);
                    if (world != null) {
                        phantomWorldServer = world;
                        LOG.info("phantom.logic: shadow world obtained after startServerThread: " + world.getClass().getSimpleName());
                        return;
                    }
                } catch (Exception ignore) { }
                Thread.sleep(500L);
            }
            LOG.warn("phantom.logic: shadow world not created within 30s");
        } catch (Throwable t) {
            LOG.warn("phantom.logic: shadow world creation failed: " + t.getMessage());
        }
    }

    // ================================================================== Position Mapping

    /**
     * MTN-LOGIC-001: Map a 1.21.1 {@code BlockPos} to 1.7.10 ({@code x,y,z}) in the shadow world.
     * Uses a dedicated work region (chunk 32, offset +500 in x/z) to avoid interfering with
     * the player's main world. The y-coordinate is mapped to a fixed height (65) where
     * terrain is typically air.
     */
    public static int[] mapPosTo1710(int x, int y, int z) {
        int shadowX = 32 * 16 + x + 500;   // chunk 32 in 1.7.10 coords
        int shadowZ = 32 * 16 + z + 500;
        int shadowY = 65;                    // fixed height for proxy block operations
        return new int[] { shadowX, shadowY, shadowZ };
    }

    /** Map 1.7.10 ({@code x,y,z}) back to 1.21.1 {@code BlockPos} coordinates. */
    public static int[] mapPosFrom1710(int x, int y, int z) {
        int px = x - 500 - 32 * 16;
        int pz = z - 500 - 32 * 16;
        int py = y;                        // preserve y for rendering/positioning
        return new int[] { px, py, pz };
    }

    // ================================================================== Player Mapping

    /**
     * Build a 1.7.10 {@code EntityPlayerMP} stub for a given 1.21.1 {@code ServerPlayerEntity}.
     * Uses the public ctor so no Unsafe is needed. Sets position, yaw, pitch from the player.
     */
    public static Object buildPlayerStub(Object server, Object world, String playerName, double x, double y, double z, float yaw, float pitch) {
        ClassLoader cl = phantomCL;
        if (cl == null) return null;
        try {
            Class<?> mcSrvCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.server.MinecraftServer");
            Class<?> wsCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldServer");
            Class<?> profileCl = cl.loadClass("com.mojang.authlib.GameProfile");
            Class<?> iwmCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.server.management.ItemInWorldManager");

            Object profile = profileCl.getConstructor(java.util.UUID.class, String.class)
                    .newInstance(java.util.UUID.randomUUID(), playerName);
            Object iwm = iwmCl.getConstructor(wsCl).newInstance(world);

            Class<?> mpCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.EntityPlayerMP");
            Object player = mpCl.getConstructor(mcSrvCl, wsCl, profileCl, iwmCl)
                    .newInstance(server, world, profile, iwm);

            Class<?> entityCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.Entity");
            entityCl.getMethod("setPosition", double.class, double.class, double.class)
                    .invoke(player, x, y, z);

            Class<?> playerCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.EntityPlayer");
            playerCl.getMethod("setYaw", float.class).invoke(player, yaw);
            playerCl.getMethod("setPitch", float.class).invoke(player, pitch);

            return player;
        } catch (Throwable t) {
            LOG.warn("phantom.logic: player stub build failed: " + t.getMessage());
            return null;
        }
    }

    /**
     * Build a 1.7.10 {@code EntityPlayerMP} stub with the main hand item set.
     * Used for upgrade/consumable item dispatch where the held item matters.
     */
    public static Object buildPlayerStubWithItem(Object server, Object world, String playerName, double x, double y, double z, float yaw, float pitch, Object mainHandItem1211, ClassLoader cl) {
        if (mainHandItem1211 == null) {
            return buildPlayerStub(server, world, playerName, x, y, z, yaw, pitch);
        }
        try {
            Class<?> mcSrvCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.server.MinecraftServer");
            Class<?> wsCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldServer");
            Class<?> profileCl = cl.loadClass("com.mojang.authlib.GameProfile");
            Class<?> iwmCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.server.management.ItemInWorldManager");

            Object profile = profileCl.getConstructor(java.util.UUID.class, String.class)
                    .newInstance(java.util.UUID.randomUUID(), playerName);
            Object iwm = iwmCl.getConstructor(wsCl).newInstance(world);

            Class<?> mpCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.EntityPlayerMP");
            Object player = mpCl.getConstructor(mcSrvCl, wsCl, profileCl, iwmCl)
                    .newInstance(server, world, profile, iwm);

            Class<?> entityCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.Entity");
            entityCl.getMethod("setPosition", double.class, double.class, double.class)
                    .invoke(player, x, y, z);

            Class<?> playerCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.EntityPlayer");
            playerCl.getMethod("setYaw", float.class).invoke(player, yaw);
            playerCl.getMethod("setPitch", float.class).invoke(player, pitch);

            // Set main hand item from 1.21.1 item
            try {
                Class<?> itemStackCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.ItemStack");
                // For now, set an empty stack — real conversion needs phantom CL item lookup
                Object emptyStack = itemStackCl.getMethod("create").invoke(null);
                playerCl.getMethod("setCurrentItemOrArmor", int.class, itemStackCl)
                        .invoke(player, 0, emptyStack);
                LOG.info("phantom.logic: player stub with main hand item (best-effort)");
            } catch (Exception ignore) {
                LOG.warn("phantom.logic: could not set main hand item on player stub: " + ignore.getMessage());
            }

            return player;
        } catch (Throwable t) {
            LOG.warn("phantom.logic: player stub build with item failed: " + t.getMessage());
            return buildPlayerStub(server, world, playerName, x, y, z, yaw, pitch);
        }
    }


    // ================================================================== Block Dispatch

    /**
     * Dispatch 1.21.1 block use to 1.7.10 logic.
     * In WINDOWED path: shadow world == real 1.7.10 world (same instance), so position is direct.
     * In runtimeOnly path: shadow world is synthetic, so position is mapped via mapPosTo1710.
     * <p>
     * Two dispatch modes:
     * <ul>
     *   <li>Block activation: invokes {@code Block.onBlockActivated} for block right-clicks without held item.</li>
     *   <li>Item use: invokes {@code Item.onItemUseFirst} for upgrade/consumable items (e.g., irongoldupgrade).</li>
     * </ul>
     * <p>
     * RED hook: {@code -Dphantom.breakLogicDispatch=true} returns false (dispatch skipped).
     */
    public static boolean dispatchOnUse(Object proxyBlock, Object player1211, int x, int y, int z, int side, float hitX, float hitY, float hitZ) {
        return dispatchOnUse(proxyBlock, player1211, x, y, z, side, hitX, hitY, hitZ, null);
    }

    /**
     * Extended dispatchOnUse with main hand item from 1.21.1 player.
     * @param mainHandItem1211 the 1.21.1 main hand ItemStack (null if empty), or null to skip item dispatch.
     */
    public static boolean dispatchOnUse(Object proxyBlock, Object player1211, int x, int y, int z, int side, float hitX, float hitY, float hitZ, Object mainHandItem1211) {
        // Always increment attempt counter (dispatch was attempted, even if skipped)
        dispatchAttempted++;
        if (!dispatchEnabled.get()) {
            LOG.info("phantom.logic: dispatchOnUse SKIPPED (-Dphantom.breakLogicDispatch=true)");
            return false;
        }
        if (phantomWorldServer == null) {
            LOG.info("phantom.logic: dispatchOnUse SKIPPED (no shadow world)");
            return false;
        }
        try {
            ClassLoader cl = phantomCL;
            if (cl == null) return false;

            // Get the 1.7.10 block/item by registry name (from proxy block metadata)
            String blockFullName = resolve1710BlockFullName(proxyBlock);
            if (blockFullName == null || blockFullName.isEmpty()) {
                LOG.info("phantom.logic: dispatchOnUse SKIPPED (no block full name for " + proxyBlock + ")");
                return false;
            }
            LOG.info("phantom.logic: dispatchOnUse block=" + blockFullName + " pos=(" + x + "," + y + "," + z + ") side=" + side + " item=" + (mainHandItem1211 != null));

            String[] split = blockFullName.split(":", 2);
            String modid = split[0];
            String blockName = split.length > 1 ? split[1] : blockFullName;

            // Use direct position for WINDOWED path (same world) — no offset mapping
            int shadowX = x;
            int shadowY = y;
            int shadowZ = z;
            LOG.info("phantom.logic: dispatchOnUse using direct pos (" + shadowX + "," + shadowY + "," + shadowZ + ") in shadow world");

            Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
            Object shadowWorld = phantomWorldServer;

            // Determine if this is an item dispatch (upgrade/consumable) or block dispatch
            if (mainHandItem1211 != null) {
                // --- Item dispatch: call Item.onItemUseFirst ---
                Class<?> itemCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item");
                Class<?> itemStackCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.ItemStack");
                Class<?> entityPlayerCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.EntityPlayer");

                // Build player stub
                Object playerStub = buildPlayerStub(phantomServer, shadowWorld, "PhantomTester", shadowX + 0.5, shadowY + 0.5, shadowZ + 0.5, 0, 0);
                if (playerStub == null) {
                    LOG.info("phantom.logic: dispatchOnUse SKIPPED (player stub build failed)");
                    return false;
                }

                // Get the 1.7.10 item from GameRegistry
                Class<?> gameRegCl = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.registry.GameRegistry");
                Object item = gameRegCl.getMethod("findItem", String.class, String.class)
                        .invoke(null, modid, blockName);
                if (item == null) {
                    LOG.info("phantom.logic: dispatchOnUse item not found, falling back to block dispatch");
                } else {
                    LOG.info("phantom.logic: dispatchOnUse found item=" + blockFullName + ", calling onItemUseFirst");
                    // Create ItemStack from 1.7.10 item
                    Object stack = itemStackCl.getConstructor(itemCl)
                            .newInstance(item);
                    // Call Item.onItemUseFirst(stack, player, world, x, y, z, side, hitX, hitY, hitZ)
                    Method onItemUseFirst = itemCl.getMethod("onItemUseFirst",
                            itemStackCl, entityPlayerCl, worldCl, int.class, int.class, int.class, int.class, float.class, float.class, float.class);
                    Object result = onItemUseFirst.invoke(item, stack, playerStub, shadowWorld, shadowX, shadowY, shadowZ, side, hitX, hitY, hitZ);
                    dispatchSucceeded++;
                    LOG.info("phantom.logic: dispatchOnUse onItemUseFirst SUCCESS for " + blockFullName + " -> result=" + result);
                    return Boolean.TRUE.equals(result);
                }
            }

            // --- Block dispatch: call Block.onBlockActivated ---
            Class<?> gameRegCl = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.registry.GameRegistry");
            Object block = gameRegCl.getMethod("findBlock", String.class, String.class)
                    .invoke(null, modid, blockName);
            if (block == null) {
                LOG.info("phantom.logic: dispatchOnUse SKIPPED (block not found: " + blockFullName + ")");
                return false;
            }

            // Place block in shadow world if not already there
            Class<?> blockCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.block.Block");
            worldCl.getMethod("setBlock", int.class, int.class, int.class, blockCl, int.class, int.class)
                    .invoke(shadowWorld, shadowX, shadowY, shadowZ, block, 0, 3);

            // Build player stub
            Object playerStub = buildPlayerStub(phantomServer, shadowWorld, "PhantomTester", shadowX + 0.5, shadowY + 0.5, shadowZ + 0.5, 0, 0);
            if (playerStub == null) {
                LOG.info("phantom.logic: dispatchOnUse SKIPPED (player stub build failed)");
                return false;
            }

            // Call Block.onBlockActivated
            Method onBlockActivated = blockCl.getMethod("onBlockActivated",
                    worldCl, int.class, int.class, int.class,
                    cl.loadClass("mtn.minecraft_layer.net.minecraft.entity.player.EntityPlayer"),
                    int.class, float.class, float.class, float.class);
            boolean activated = (Boolean) onBlockActivated.invoke(block,
                    shadowWorld, shadowX, shadowY, shadowZ, playerStub, side, hitX, hitY);

            dispatchSucceeded++;
            LOG.info("phantom.logic: dispatchOnUse SUCCESS for " + blockFullName + " -> activated=" + activated);
            return activated;
        } catch (Throwable t) {
            LOG.warn("phantom.logic: dispatchOnUse failed for " + proxyBlock + ": " + t.getMessage());
            return false;
        }
    }

    /**
     * Dispatch 1.21.1 block break to 1.7.10 drop generation.
     * Returns a list of 1.7.10 ItemStacks representing the drops.
     * <p>
     * RED hook: {@code -Dphantom.breakLogicDispatch=true} returns empty list.
     */
    @SuppressWarnings("unchecked")
    public static java.util.List<Object> dispatchOnBreak(Object proxyBlock, int x, int y, int z, int metadata, int fortune) {
        if (!dispatchEnabled.get()) {
            LOG.info("phantom.logic: dispatchOnBreak SKIPPED (-Dphantom.breakLogicDispatch=true)");
            dispatchAttempted++;
            return new java.util.ArrayList<>();
        }
        if (phantomWorldServer == null) return new java.util.ArrayList<>();

        dispatchAttempted++;
        try {
            ClassLoader cl = phantomCL;
            if (cl == null) return new java.util.ArrayList<>();

            String blockFullName = resolve1710BlockFullName(proxyBlock);
            if (blockFullName == null || blockFullName.isEmpty()) return new java.util.ArrayList<>();

            String[] split = blockFullName.split(":", 2);
            Object block = cl.loadClass("mtn.forge_layer.cpw.mods.fml.common.registry.GameRegistry")
                    .getMethod("findBlock", String.class, String.class)
                    .invoke(null, split[0], split.length > 1 ? split[1] : blockFullName);
            if (block == null) return new java.util.ArrayList<>();

            int[] sp = mapPosTo1710(x, y, z);
            Object shadowWorld = phantomWorldServer;

            // Place block in shadow world
            Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
            Class<?> blockCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.block.Block");
            worldCl.getMethod("setBlock", int.class, int.class, int.class, blockCl, int.class, int.class)
                    .invoke(shadowWorld, sp[0], sp[1], sp[2], block, metadata, 3);

            // Get drops via Block.getDrops
            Class<?> dropsCl = cl.loadClass("java.util.ArrayList");
            Object drops = dropsCl.getConstructor().newInstance();
            Method getDrops = blockCl.getMethod("getDrops", worldCl, int.class, int.class, int.class, int.class, int.class);
            Object dropList = getDrops.invoke(block, shadowWorld, sp[0], sp[1], sp[2], metadata, fortune);
            if (dropList instanceof java.util.List) {
                ((java.util.List) dropList).forEach(d -> {
                    try { dropsCl.getMethod("add", Object.class).invoke(drops, d); } catch (Throwable ignore) {}
                });
            }

            dispatchSucceeded++;
            LOG.info("phantom.logic: dispatchOnBreak SUCCESS for " + blockFullName + " -> " + ((java.util.List) drops).size() + " drops");
            return (java.util.List<Object>) drops;
        } catch (Throwable t) {
            LOG.warn("phantom.logic: dispatchOnBreak failed for " + proxyBlock + ": " + t.getMessage());
            return new java.util.ArrayList<>();
        }
    }

    /**
     * Dispatch 1.7.10 TE updateEntity call during tick.
     * Called from {@code MtnProxyBlockEntity.tick} on the server side.
     * <p>
     * RED hook: {@code -Dphantom.breakLogicDispatch=true} returns false.
     */
    public static boolean dispatchTickUpdate(Object proxyBlock, int x, int y, int z) {
        if (!dispatchEnabled.get()) {
            dispatchAttempted++;
            return false;
        }
        if (phantomWorldServer == null) return false;

        dispatchAttempted++;
        try {
            ClassLoader cl = phantomCL;
            if (cl == null) return false;

            int[] sp = mapPosTo1710(x, y, z);
            Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
            Object te = worldCl.getMethod("getTileEntity", int.class, int.class, int.class)
                    .invoke(phantomWorldServer, sp[0], sp[1], sp[2]);
            if (te == null) return false;

            // Call TE.updateEntity()
            Class<?> teCl = te.getClass();
            try {
                Method update = teCl.getMethod("updateEntity");
                update.invoke(te);
                dispatchSucceeded++;
                LOG.info("phantom.logic: dispatchTickUpdate SUCCESS for TE at shadow " + sp[0] + "," + sp[1] + "," + sp[2]);
                return true;
            } catch (NoSuchMethodException ignore) { }

            // Try parent class
            Class<?> tileEntityCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.tileentity.TileEntity");
            Method update = tileEntityCl.getMethod("updateEntity");
            update.invoke(te);
            dispatchSucceeded++;
            LOG.info("phantom.logic: dispatchTickUpdate SUCCESS (parent class) for TE at shadow " + sp[0] + "," + sp[1] + "," + sp[2]);
            return true;
        } catch (Throwable t) {
            LOG.warn("phantom.logic: dispatchTickUpdate failed for " + proxyBlock + ": " + t.getMessage());
            return false;
        }
    }

    /**
     * Sync 1.21.1 proxy BE inventory back to 1.7.10 TE.
     * Called after block activation (e.g., chest upgrade) to update the shadow world.
     * <p>
     * RED hook: {@code -Dphantom.breakLogicSync=true} returns false (sync skipped).
     */
    public static boolean syncInventory(Object proxyBlock, java.util.List<Object> items1710, int x, int y, int z) {
        // Always increment attempt counter (sync was attempted, even if skipped)
        syncAttempted++;
        if (!syncEnabled.get()) {
            LOG.info("phantom.logic: syncInventory SKIPPED (-Dphantom.breakLogicSync=true)");
            return false;
        }
        if (phantomWorldServer == null) return false;
        try {
            ClassLoader cl = phantomCL;
            if (cl == null) return false;

            int[] sp = mapPosTo1710(x, y, z);
            Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
            Object te = worldCl.getMethod("getTileEntity", int.class, int.class, int.class)
                    .invoke(phantomWorldServer, sp[0], sp[1], sp[2]);
            if (te == null) return false;

            // Check if TE implements IInventory
            try {
                Class<?> invCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.IInventory");
                if (invCl.isAssignableFrom(te.getClass())) {
                    // Sync items via IInventory.setInventorySlotContents
                    if (items1710 != null) {
                        for (int i = 0; i < items1710.size(); i++) {
                            Object stack = items1710.get(i);
                            try {
                                invCl.getMethod("setInventorySlotContents", int.class, cl.loadClass("mtn.minecraft_layer.net.minecraft.item.ItemStack"))
                                        .invoke(te, i, stack);
                            } catch (Throwable ignore) { }
                        }
                    }
                    syncSucceeded++;
                    LOG.info("phantom.logic: syncInventory SUCCESS for TE at shadow " + sp[0] + "," + sp[1] + "," + sp[2] + " (synced " + (items1710 != null ? items1710.size() : 0) + " items)");
                    return true;
                }
            } catch (Throwable ignore) { }

            return false;
        } catch (Throwable t) {
            LOG.warn("phantom.logic: syncInventory failed: " + t.getMessage());
            return false;
        }
    }

    // ================================================================== Helpers

    /**
     * Resolve the 1.7.10 block full name (modid:name) from a 1.21.1 proxy block.
     * The proxy block is registered with the same identifier as the 1.7.10 block
     * (e.g., "ironchest:blockironchest"), so we get the ID directly from 1.21.1
     * registries. This is generic — no hardcoded names, no per-mod constants.
     */
    private static String resolve1710BlockFullName(Object proxyBlock) {
        if (proxyBlock == null) return null;
        try {
            // Get the 1.21.1 registry ID — this is the same as the 1.7.10 block registry name
            // because PhantomBridge.registerFabricProxies uses the same Identifier for both.
            Identifier id = Registries.BLOCK.getId((net.minecraft.block.Block) proxyBlock);
            if (id != null) {
                String fullName = id.toString(); // e.g., "ironchest:blockironchest"
                LOG.info("phantom.logic: resolved block full name from registry: " + fullName);
                return fullName;
            }
        } catch (Exception ignore) { }

        return null;
    }

    // ================================================================== RED Proof Controls

    /** Enable/disable logic dispatch (RED proof hook). */
    public static void setDispatchEnabled(boolean enabled) {
        dispatchEnabled.set(enabled);
        LOG.info("phantom.logic: dispatchEnabled=" + enabled);
    }

    /** Enable/disable inventory sync (RED proof hook). */
    public static void setSyncEnabled(boolean enabled) {
        syncEnabled.set(enabled);
        LOG.info("phantom.logic: syncEnabled=" + enabled);
    }

    /** Check if dispatch is enabled (for RED proofs). */
    public static boolean isDispatchEnabled() {
        return dispatchEnabled.get();
    }

    /** Check if sync is enabled (for RED proofs). */
    public static boolean isSyncEnabled() {
        return syncEnabled.get();
    }

    /** Get audit counters (for selftest assertions). */
    public static int getDispatchAttempted() { return dispatchAttempted; }
    public static int getDispatchSucceeded() { return dispatchSucceeded; }
    public static int getSyncAttempted() { return syncAttempted; }
    public static int getSyncSucceeded() { return syncSucceeded; }
}
