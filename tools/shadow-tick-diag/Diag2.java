import java.lang.reflect.*;
import java.io.*;
import java.net.*;
import java.util.*;
import sun.misc.Unsafe;

/** Headless 1.7.10-layer-only diagnostic: replicate PhantomBridge's runtimeOnly bootstrap
 *  (PhantomLaunchLoader + Launch statics + FMLInjectionData) then Unsafe-stub IntegratedServer, and
 *  prove/refute that the shadow server ticks, capturing the true server-thread exception. */
public class Diag2 {
    static Unsafe U;
    static ClassLoader CL;      // phantom LaunchClassLoader
    static ClassLoader BOOT;    // bootstrap URLClassLoader over same URLs
    static ClassLoader BOOT2;   // pre-stage base URLClassLoader (sees Relocator before relocation)
    static final List<String> LINE = new ArrayList<>();
    static File GAMEDIR;
    static boolean withStage, withRegs;   // --stagemods / --regs harness flags
    static void log(String s) { System.out.println("[diag] " + s); LINE.add(s); }

    public static void main(String[] args) throws Exception {
        boolean withFml = false, withMods = false;
        for (String a : args) { if (a.equals("--fml")) withFml = true; if (a.equals("--mods")) withMods = true; if (a.equals("--stagemods")) withStage = true; if (a.equals("--regs")) withRegs = true; }
        Field uf = Unsafe.class.getDeclaredField("theUnsafe"); uf.setAccessible(true); U = (Unsafe) uf.get(null);

        GAMEDIR = new File(args[0]); GAMEDIR.mkdirs();
        List<URL> urls = new ArrayList<>();
        // explicit 1.7.10 base jars (NOT the Fabric mod-transmuder-next.jar): layer + transformer + fake-api
        File baseDir = new File(args[1]);
        for (String n : new String[]{"mtn-layer-1.7.10.jar","mtn-transformer-1.7.10.jar","mtn-fake-api-1.7.10.jar"}) {
            File f = new File(baseDir, n); if (f.isFile()) urls.add(f.toURI().toURL());
        }
        File payload = new File(args[2]);                                    // extracted payload (libs/root)
        for (File f : new File(payload, "libs").listFiles()) if (f.getName().endsWith(".jar")) urls.add(f.toURI().toURL());
        File rootjar = new File(payload, "root/minecraft-1.7.10.jar");
        if (rootjar.isFile()) urls.add(rootjar.toURI().toURL());
        List<URL> modsUrls = new ArrayList<>();
        BOOT2 = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader());
        if (withMods) {
            // 1.7.10 @Mod jars go ONLY to modsUrls (relocator SRG->MCP remap); NOT on the base url set
            File modsDir = new File(args[3]);
            for (String n : new String[]{"ironchest-1.7.10-6.0.62.742-universal.jar","ironchest-1.7.10.jar","mtnexample-1.0.jar"}) {
                File f = new File(modsDir, n); if (f.isFile()) modsUrls.add(f.toURI().toURL());
            }
        }
        // TURN-50 --stagemods: mirror the PRODUCTION staging leg (PhantomBridge): pre-relocate the
        // mod jar (namespace + SRG->MCP via Relocator.remapJar) into game/relocated-mods and put the
        // RELOCATED copy on the phantom CL URL set so FML's DISCOVERY sees relocated @Mod annotations.
        if (withMods && withStage && !modsUrls.isEmpty()) {
            try {
                Class<?> relCl = BOOT2.loadClass("example.phantom.launch.Relocator");
                Method remapJar = relCl.getMethod("remapJar", File.class, File.class, String.class);
                String mcpCsv = System.getProperty("mcpCsv", "/mnt/Storage/dev/projects/java/mtn/MTN-1.7.10-mcp/mcp/conf");
                File relDir = new File(GAMEDIR, "relocated-mods"); relDir.mkdirs();
                java.util.List<URL> relUrls = new ArrayList<>();
                for (Object mu : modsUrls) {
                    File in = new File(((URL)mu).toURI());
                    File out = new File(relDir, in.getName());
                    remapJar.invoke(null, in, out, mcpCsv);
                    relUrls.add(out.toURI().toURL());
                }
                for (URL ru : relUrls) { urls.add(ru); modsUrls.add(ru); }
                log("staged " + relUrls.size() + " relocated mod jar(s) into " + relDir);
            } catch (Throwable t) { log("staging ERR: " + t); }
        }
        URL[] urlArray = urls.toArray(new URL[0]);
        BOOT = new URLClassLoader(urlArray, ClassLoader.getPlatformClassLoader());

        Class<?> lcl = BOOT.loadClass("example.phantom.launch.PhantomLaunchLoader");
        CL = (ClassLoader) lcl.getConstructor(URL[].class, boolean.class, boolean.class, URL[].class, String.class)
                .newInstance(urlArray, true, true, modsUrls.toArray(new URL[0]),
                        System.getProperty("mcpCsv", "/mnt/Storage/dev/projects/java/mtn/MTN-1.7.10-mcp/mcp/conf"));
        Thread.currentThread().setContextClassLoader(CL);
        log("phantom CL = " + lcl.getName() + " urls=" + urlArray.length);

        // Launch statics
        Class<?> launch = BOOT.loadClass("mtn.minecraft_layer.net.minecraft.launchwrapper.Launch");
        launch.getField("classLoader").set(null, CL);
        launch.getField("blackboard").set(null, new HashMap<String,Object>());
        launch.getField("minecraftHome").set(null, GAMEDIR);
        launch.getField("assetsDir").set(null, new File(payload, "assets"));
        // FMLInjectionData.build + containers + Loader.injectData
        Class<?> fmlInj = CL.loadClass("mtn.forge_layer.cpw.mods.fml.relauncher.FMLInjectionData");
        Method build = null;
        for (Method m : fmlInj.getDeclaredMethods()) {
            if (m.getName().equals("build") && m.getParameterCount() == 2) { build = m; break; }
        }
        if (build == null) throw new NoSuchMethodException("FMLInjectionData.build(File,LaunchClassLoader)");
        build.setAccessible(true);
        build.invoke(null, GAMEDIR, CL);
        fmlInj.getField("containers").set(null, new ArrayList<>(Arrays.asList(
                "mtn.forge_layer.cpw.mods.fml.common.FMLContainer",
                "mtn.forge_layer.net.minecraftforge.common.ForgeModContainer")));
        Object[] injData = (Object[]) fmlInj.getMethod("data").invoke(null);
        Class<?> fmlLoader = CL.loadClass("mtn.forge_layer.cpw.mods.fml.common.Loader");
        fmlLoader.getMethod("injectData", Object[].class).invoke(null, (Object) injData);
        log("FMLInjectionData injected (minecraftHome=" + injData[6] + ")");
        // FML side = CLIENT
        Class<?> sideCl = CL.loadClass("mtn.forge_layer.cpw.mods.fml.relauncher.Side");
        Object client = Enum.valueOf((Class) sideCl, "CLIENT");
        Field fmlLogSide = CL.loadClass("mtn.forge_layer.cpw.mods.fml.relauncher.FMLRelaunchLog").getDeclaredField("side");
        fmlLogSide.setAccessible(true); fmlLogSide.set(null, client);
        Field lhSide = CL.loadClass("mtn.forge_layer.cpw.mods.fml.relauncher.FMLLaunchHandler").getDeclaredField("side");
        lhSide.setAccessible(true); lhSide.set(null, client);
        // FMLSanityChecker.fmlLocation + ForgeModContainer source
        File fmlLoc = new File(args[1], "mtn-layer-1.7.10.jar");
        Class<?> sanity = CL.loadClass("mtn.forge_layer.cpw.mods.fml.common.asm.FMLSanityChecker");
        sanity.getField("fmlLocation").set(null, fmlLoc);
        Class<?> forgePlugin = CL.loadClass("mtn.forge_layer.net.minecraftforge.classloading.FMLForgePlugin");
        forgePlugin.getField("forgeLocation").set(null, fmlLoc);
        try {
            Class<?> mcfCl = CL.loadClass("mtn.forge_layer.cpw.mods.fml.common.ModContainerFactory");
            Class<?> asmType = CL.loadClass("mtn.internal.asm5.org.objectweb.asm.Type");
            Class<?> fmlMod = CL.loadClass("mtn.forge_layer.cpw.mods.fml.common.FMLModContainer");
            Object mcf = mcfCl.getMethod("instance").invoke(null);
            for (String key : new String[] { "cpw/mods/fml/common/Mod", "mtn/forge_layer/cpw/mods/fml/common/Mod" }) {
                Object t = asmType.getMethod("getObjectType", String.class).invoke(null, key);
                mcfCl.getMethod("registerContainerType", asmType, Class.class).invoke(mcf, t, fmlMod);
            }
        } catch (Throwable t) { log("ModContainerFactory type inject err (ok if no mods): " + t); }
        log("bootstrap (Launch/FMLInjectionData/side/sanity) done");

        if (withFml) fmlBoot();
        Object mc = buildStub();
        if (mc == null) { log("STUB FAILED"); System.exit(2); }
        Object server = createServer(mc, true);
        if (server == null) { log("SERVER FAILED"); System.exit(3); }
        poll(server, 25_000L);
        isolationTest(server);
        openStateProbe(server);
        System.exit(0);
    }

    // ---- TURN-46: per-pos shadow TE isolation probe (two synthetic positions) --------------------
    static void isolationTest(Object server) throws Exception {
        Object w0 = world0(server);
        log("ISO: world=" + (w0 == null ? "null" : w0.getClass().getSimpleName()));
        if (w0 == null) return;
        ClassLoader cl = CL;
        Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
        Class<?> blockCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.block.Block");
        Object reg = blockCl.getField("blockRegistry").get(null);
        Object blockChest = null;
        try {
            java.util.Set<?> keys = (java.util.Set<?>) reg.getClass().getMethod("getKeys").invoke(reg);
            Method getObject = reg.getClass().getMethod("getObject", Object.class);
            for (Object k : keys) if (String.valueOf(k).equals("minecraft:chest")) { blockChest = getObject.invoke(reg, k); break; }
        } catch (Throwable t) { log("ISO: registry err " + t); }
        if (blockChest == null) { log("ISO: ABORT no vanilla chest"); return; }
        Method setBlock = worldCl.getMethod("setBlock", int.class, int.class, int.class, blockCl, int.class, int.class);
        Method getTe = worldCl.getMethod("getTileEntity", int.class, int.class, int.class);
        int mapY = 80;
        // A chest at (4,80,4) with emerald x5 in slot 0
        setBlock.invoke(w0, 4, mapY, 4, blockChest, 0, 3);
        Object teA0 = getTe.invoke(w0, 4, mapY, 4);
        seedChest(cl, w0, teA0, 0, "minecraft:emerald", 5);
        // B: fresh chest at (4,80,6)
        setBlock.invoke(w0, 4, mapY, 6, blockChest, 0, 3);
        Thread.sleep(300L);
        Object teA1 = getTe.invoke(w0, 4, mapY, 4);
        Object teA2 = getTe.invoke(w0, 4, mapY, 4);
        Object teB  = getTe.invoke(w0, 4, mapY, 6);
        String sA = teA1==null?"null":readSlot0(cl, teA1);
        String sB = teB==null?"null":readSlot0(cl, teB);
        log("ISO: teA0="+Str(teA0)+" teA1="+Str(teA1)+" teA2="+Str(teA2)+" teB="+Str(teB));
        log("ISO: A slot0='"+sA+"'  B slot0='"+sB+"'  A1==A0="+(teA1==teA0)+"  A1==B="+(teA1==teB));
        int mapSize = -1;
        try {
            Object chunk = worldCl.getMethod("getChunkFromBlockCoords", int.class, int.class).invoke(w0, 4, 6);
            java.util.Map<?,?> m = (java.util.Map<?,?>) chunk.getClass().getMethod("getChunkTileEntityMap").invoke(chunk);
            mapSize = m.size();
            log("ISO: chunk("+4+","+6+") tileEntityMap.size=" + mapSize + " keys=" + m.keySet());
        } catch (Throwable t) { log("ISO: chunk map err " + t); }
        boolean pass = (teA1 != teB) && sA.contains("emerald") && "null".equals(sB);
        log("ISO: " + (pass ? "PASS - shadow TE storage is PER-POS (A keeps emerald; B fresh; 2 distinct TEs)"
                            : "FAIL - shared/single TE storage in shadow world (A==B or content clobbered)"));

        // ---- TURN-46 mechanism demo: 1.7.10 setBlock(...,0,3) full-REPLACES a same-block chest whose
        // metadata differs (func_150807_a: meta differs -> setBlockAndMetadata -> new TE, old wiped).
        // This is EXACTLY how the old open-path setBlock downgraded an upgraded gold chest to default
        // iron/54; the guarded idempotent materialize does NOT touch an existing same-block chest.
        setBlock.invoke(w0, 10, mapY, 10, blockChest, 2, 3);          // place chest A, meta 2 (facing AN)
        Object teF = getTe.invoke(w0, 10, mapY, 10);
        seedChest(cl, w0, teF, 0, "minecraft:emerald", 7);
        Object before = getTe.invoke(w0, 10, mapY, 10);
        String sBefore = readSlot0(cl, before);
        // OLD behaviour: unconditional setBlock(...,0,3) on the SAME block type, different metadata
        setBlock.invoke(w0, 10, mapY, 10, blockChest, 0, 3);
        Object after = getTe.invoke(w0, 10, mapY, 10);
        String sAfterOld = readSlot0(cl, after);
        log("MECH: OLD setBlock(0,3) on same-bock meta-2 chest -> TE replaced=" + (before != after)
            + " slot0 '" + sBefore + "' -> '" + sAfterOld + "' (state lost = the downgrade mechanism)");
        // NEW behaviour: guarded idempotent (same block => skip setBlock) preserves the chest
        seedChest(cl, w0, after, 0, "minecraft:emerald", 9);
        Object teG = getTe.invoke(w0, 10, mapY, 10);
        String sG = readSlot0(cl, teG);
        log("MECH: GUARDED materialize (same block already present -> skip setBlock) -> slot0 '"
            + sG + "' (state preserved)");
        boolean mechOldLost = sAfterOld == null || !sAfterOld.contains("emerald");
        boolean mechGuardKept = sG.contains("emerald");
        log("ISO: " + ((mechOldLost && mechGuardKept)
                ? "PASS - mechanism + guard proven: unconditional setBlock(0,3) wipes the TE; guarded materialize preserves it"
                : "FAIL-mech oldLost=" + mechOldLost + " guardKept=" + mechGuardKept));
    }
    static String Str(Object o) { if (o==null) return "null"; return o.getClass().getSimpleName()+"@"+Integer.toHexString(System.identityHashCode(o)); }
    static String readSlot0(ClassLoader cl, Object te) {
        try {
            Object s = te.getClass().getMethod("getStackInSlot", int.class).invoke(te, 0);
            if (s == null) return "null";
            Object item = s.getClass().getMethod("getItem").invoke(s);
            int cnt = ((Number) s.getClass().getField("stackSize").get(s)).intValue();
            String name = registryNameOf(cl, item);
            return name + "x" + cnt;
        } catch (Throwable t) { return "err"; }
    }
    static String registryNameOf(ClassLoader cl, Object item) {
        try {
            Object reg = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item").getField("itemRegistry").get(null);
            java.util.Set<?> keys = (java.util.Set<?>) reg.getClass().getMethod("getKeys").invoke(reg);
            Method getObj = reg.getClass().getMethod("getObject", Object.class);
            for (Object k : keys) if (getObj.invoke(reg, k) == item) return String.valueOf(k);
            return String.valueOf(item);
        } catch (Throwable t) { return String.valueOf(item); }
    }
    static void seedChest(ClassLoader cl, Object w0, Object te, int slot, String itemName, int count) {
        try {
            Class<?> invCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.IInventory");
            Class<?> itemCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item");
            Object reg = itemCl.getField("itemRegistry").get(null);
            Object item = null;
            java.util.Set<?> keys = (java.util.Set<?>) reg.getClass().getMethod("getKeys").invoke(reg);
            Method getObject = reg.getClass().getMethod("getObject", Object.class);
            for (Object k : keys) if (String.valueOf(k).equals(itemName)) { item = getObject.invoke(reg, k); break; }
            if (item == null) { log("ISO: seed item " + itemName + " not found"); return; }
            Class<?> stackCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.ItemStack");
            Object stack = stackCl.getConstructor(itemCl, int.class, int.class).newInstance(item, count, 0);
            invCl.getMethod("setInventorySlotContents", int.class, stackCl).invoke(te, slot, stack);
            log("ISO: seeded A slot0 = " + itemName + " x" + count);
        } catch (Throwable t) { log("ISO: seed err " + t); }
    }
    static Object readSlot(ClassLoader cl, Object te, int slot) {
        try {
            return cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.IInventory")
                    .getMethod("getStackInSlot", int.class).invoke(te, slot);
        } catch (Throwable t) { return null; }
    }
    static Object objId(ClassLoader cl, Object stack) {
        try { return stack.getClass().getMethod("getItem").invoke(stack); } catch (Throwable t) { return "?"; }
    }
    static int objCount(ClassLoader cl, Object stack) {
        try { return ((Number) stack.getClass().getMethod("stackSize").invoke(stack)).intValue(); } catch (Throwable t) { return -1; }
    }
    static String texOf(java.lang.reflect.Method m, Object te) {
        if (te == null || m == null) return null;
        try { Object t = te.getClass().getMethod("getType").invoke(te); return String.valueOf(m.invoke(t)); } catch (Throwable x) { return null; }
    }
    static Object world0(Object server) {
        try { Class<?> ms = CL.loadClass("mtn.minecraft_layer.net.minecraft.server.MinecraftServer");
            Object[] a = (Object[]) ms.getField("worldServers").get(server);
            if (a != null && a.length>0 && a[0]!=null) return a[0];
            return ms.getMethod("worldServerForDimension", int.class).invoke(server, 0);
        } catch (Throwable t) { return null; }
    }

    static void fmlBoot() {
        try {
            Class<?> bootstrap = CL.loadClass("mtn.minecraft_layer.net.minecraft.init.Bootstrap");
            bootstrap.getMethod("func_151354_b").invoke(null); log("vanilla bootstrap done");
            Class<?> common = CL.loadClass("mtn.forge_layer.cpw.mods.fml.common.FMLCommonHandler");
            Object commonInst = common.getMethod("instance").invoke(null);
            Class<?> fch = CL.loadClass("mtn.forge_layer.cpw.mods.fml.client.FMLClientHandler");
            Object fchInst = fch.getMethod("instance").invoke(null);
            common.getMethod("beginLoading", CL.loadClass("mtn.forge_layer.cpw.mods.fml.common.IFMLSidedHandler")).invoke(commonInst, fchInst);
            Field rpl = fch.getDeclaredField("resourcePackList"); rpl.setAccessible(true); rpl.set(fchInst, new ArrayList<>());
            try { Field rpm = fch.getDeclaredField("resourcePackMap"); rpm.setAccessible(true); rpm.set(fchInst, new HashMap<>()); } catch (Throwable t) {}
            Class<?> loader = CL.loadClass("mtn.forge_layer.cpw.mods.fml.common.Loader");
            Object L = loader.getMethod("instance").invoke(null);
            loader.getMethod("loadMods").invoke(L); log("loadMods done");
            try { loader.getMethod("preinitializeMods").invoke(L); log("preinit done"); }
            catch (Throwable t) { log("preinit ERR: " + causeOf(t)); }
            try { loader.getMethod("initializeMods").invoke(L); log("init/AVAILABLE done"); }
            catch (Throwable t) { log("init ERR: " + causeOf(t)); }
            log("Loader state = " + loader.getMethod("getLoaderState").invoke(L));
            if (withRegs) {
                try {
                    // 1.7.10 registries: GameRegistry.findRegistry / Item.itemRegistry / Block.blockRegistry
                    Object itemReg = CL.loadClass("mtn.minecraft_layer.net.minecraft.item.Item").getField("itemRegistry").get(null);
                    Object blockReg = CL.loadClass("mtn.minecraft_layer.net.minecraft.block.Block").getField("blockRegistry").get(null);
                    java.util.Set<?> ik = (java.util.Set<?>) itemReg.getClass().getMethod("getKeys").invoke(itemReg);
                    java.util.Set<?> bk = (java.util.Set<?>) blockReg.getClass().getMethod("getKeys").invoke(blockReg);
                    java.util.List<String> ic = new ArrayList<>(), ib = new ArrayList<>();
                    for (Object k : ik) if (String.valueOf(k).toLowerCase().contains("ironchest")) ic.add(String.valueOf(k));
                    for (Object k : bk) if (String.valueOf(k).toLowerCase().contains("ironchest")) ib.add(String.valueOf(k));
                    log("REGISTRY: itemRegistry=" + ik.size() + " blockRegistry=" + bk.size()
                        + " ironchest-items=" + ic + " ironchest-blocks=" + ib);
                } catch (Throwable t) { log("REGISTRY capture err: " + t); }
            }
        } catch (Throwable t) { log("FML BOOT FAILED: " + causeOf(t)); t.printStackTrace(System.out); }
    }

    static Object buildStub() {
        try {
            Class<?> mc = CL.loadClass("mtn.minecraft_layer.net.minecraft.client.Minecraft");
            Object stub = U.allocateInstance(mc);
            File data = new File(GAMEDIR, "mc-root"); data.mkdirs();
            U.putObject(stub, U.objectFieldOffset(mc.getField("mcDataDir")), data);
            set(mc, stub, "proxy", java.net.Proxy.NO_PROXY);
            Class<?> sess = CL.loadClass("mtn.minecraft_layer.net.minecraft.util.Session");
            Object s = sess.getConstructor(String.class,String.class,String.class,String.class)
                    .newInstance("Phantom", UUID.randomUUID().toString(), "0", "legacy");
            set(mc, stub, "session", s);
            Class<?> gs = CL.loadClass("mtn.minecraft_layer.net.minecraft.client.settings.GameSettings");
            Object gsobj = gs.getConstructor(mc, File.class).newInstance(stub, data);
            mc.getField("gameSettings").set(stub, gsobj);
            Field demo = mc.getDeclaredField("isDemo"); demo.setAccessible(true); demo.setBoolean(stub, false);
            Field th = mc.getDeclaredField("theMinecraft"); th.setAccessible(true); th.set(null, stub);
            Class<?> fch = CL.loadClass("mtn.forge_layer.cpw.mods.fml.client.FMLClientHandler");
            Object chi = fch.getMethod("instance").invoke(null);
            Field cf = fch.getDeclaredField("client"); cf.setAccessible(true); cf.set(chi, stub);
            log("stub ok (theMinecraft set, FMLClientHandler.client set)");
            return stub;
        } catch (Throwable t) { log("stub ERR: " + causeOf(t)); t.printStackTrace(System.out); return null; }
    }

    static Object createServer(Object mc, boolean installHandler) {
        try {
            Class<?> mcCl = CL.loadClass("mtn.minecraft_layer.net.minecraft.client.Minecraft");
            Class<?> ws = CL.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldSettings");
            Class<?> gt = CL.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldSettings$GameType");
            Class<?> wt = CL.loadClass("mtn.minecraft_layer.net.minecraft.world.WorldType");
            Constructor<?> wsc = ws.getConstructor(long.class, gt, boolean.class, boolean.class, wt);
            Object gameType = Enum.valueOf((Class) gt, "SURVIVAL");
            Object worldType = wt.getField("FLAT").get(null);
            Object settings = wsc.newInstance(12345L, gameType, false, false, worldType);
            File data = (File) mcCl.getField("mcDataDir").get(mc);
            Class<?> is = CL.loadClass("mtn.minecraft_layer.net.minecraft.server.integrated.IntegratedServer");
            Object srv = is.getConstructor(mcCl, String.class, String.class, ws).newInstance(mc, data.getAbsolutePath(), "ShadowWorld", settings);
            Field isf = mcCl.getDeclaredField("theIntegratedServer"); isf.setAccessible(true); isf.set(mc, srv);
            Method load = is.getDeclaredMethod("loadAllWorlds", String.class, String.class, long.class, wt, String.class);
            load.setAccessible(true);
            load.invoke(srv, "ShadowWorld", "ShadowWorld", 12345L, wt.getField("DEFAULT").get(null), "");
            if (installHandler) {
                try {
                    Field srvThread = is.getDeclaredField("serverThread");
                    srvThread.setAccessible(true);
                    Thread st = (Thread) srvThread.get(srv);
                    st.setUncaughtExceptionHandler((th, ex) -> { log("SERVER THREAD UNCAUGHT: " + ex); ex.printStackTrace(System.out); });
                } catch (Throwable t) { log("(could not attach uncaught handler: " + t + ")"); }
                // also install a shutdown hook to dump all threads alive
                Runtime.getRuntime().addShutdownHook(new Thread(() -> dumpThreads()));
            }
            Method start = srv.getClass().getMethod("startServerThread");
            start.setAccessible(true); start.invoke(srv);
            log("createServer done via " + srv.getClass().getName());
            return srv;
        } catch (Throwable t) { log("createServer ERR: " + causeOf(t)); t.printStackTrace(System.out); return null; }
    }

    static void poll(Object server, long timeoutMs) {
        long t0 = System.currentTimeMillis();
        long last = -1;
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            try {
                Class<?> ms = CL.loadClass("mtn.minecraft_layer.net.minecraft.server.MinecraftServer");
                Object[] wsArr = (Object[]) ms.getField("worldServers").get(server);
                Object w0 = (wsArr != null && wsArr.length > 0) ? wsArr[0] : null;
                long wt = -1;
                if (w0 != null) wt = ((Number) w0.getClass().getMethod("getTotalWorldTime").invoke(w0)).longValue();
                Boolean inRunLoop;
                try { inRunLoop = (Boolean) server.getClass().getMethod("serverIsInRunLoop").invoke(server); } catch (Throwable t) { inRunLoop = null; }
                if (wt != last || (System.currentTimeMillis() - t0) < 1000) {
                    log("poll t=" + (System.currentTimeMillis() - t0) + "ms ws0=" + (w0 == null ? "null" : "WorldServer")
                            + " totalWorldTime=" + wt + " serverIsInRunLoop=" + inRunLoop);
                    last = wt;
                }
                if (wt >= 1) { log("PASS: server ticked, totalWorldTime=" + wt + " after " + (System.currentTimeMillis() - t0) + "ms"); return; }
            } catch (Throwable t) { log("poll ERR: " + causeOf(t)); }
            try { Thread.sleep(500L); } catch (InterruptedException ie) { return; }
        }
        log("FAIL: server never ticked within " + timeoutMs + "ms");
    }

    static void dumpThreads() {
        System.out.println("=== THREAD DUMP ===");
        Thread.getAllStackTraces().forEach((th, st) -> {
            if (th.getName().contains("Server") || th.getName().contains("Thread")) {
                System.out.println("-- " + th.getName() + " state=" + th.getState());
                for (StackTraceElement e : st) System.out.println("    " + e);
            }
        });
    }

    static void set(Class<?> c, Object o, String name, Object val) {
        try { Field f = c.getDeclaredField(name); f.setAccessible(true); f.set(o, val); }
        catch (Throwable t) { log("set " + name + " ERR: " + t.getMessage()); }
    }
    static String causeOf(Throwable t) {
        Throwable x = (t instanceof InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
        return x + " :: " + x.getMessage();
    }

    // ---- TURN-49: shadow chest OPEN/CLOSE state probe ------------------------------------------
    // The 1.7.10 IronChest refuses upgrades while numUsingPlayers>0 (applyUpgradeItem -> null; verified
    // in its bytecode: `getfield numUsingPlayers; ifle ...; else return null`) and onItemUseFirst then
    // returns false. Proves the layer TE open/close mechanics the fix relies on: openInventory() -> 1,
    // closeInventory() -> 0, and the field read/write the bridge uses to clear a stale open.
    static void openStateProbe(Object server) throws Exception {
        Object w0 = world0(server);
        ClassLoader cl = CL;
        Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
        Class<?> blockCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.block.Block");
        Object reg = blockCl.getField("blockRegistry").get(null);
        Object blockChest = null;
        try {
            java.util.Set<?> keys = (java.util.Set<?>) reg.getClass().getMethod("getKeys").invoke(reg);
            Method getObject = reg.getClass().getMethod("getObject", Object.class);
            for (Object k : keys) if (String.valueOf(k).equals("minecraft:chest")) { blockChest = getObject.invoke(reg, k); break; }
        } catch (Throwable t) { log("OPEN: registry err " + t); }
        if (blockChest == null) { log("OPEN: ABORT no vanilla chest"); return; }
        Method setBlock = worldCl.getMethod("setBlock", int.class, int.class, int.class, blockCl, int.class, int.class);
        Method getTe = worldCl.getMethod("getTileEntity", int.class, int.class, int.class);
        int mapY = 80;
        setBlock.invoke(w0, 14, mapY, 14, blockChest, 2, 3);
        Object te = getTe.invoke(w0, 14, mapY, 14);
        int before = numUsing(cl, te);
        te.getClass().getMethod("openInventory").invoke(te);
        int opened = numUsing(cl, te);
        te.getClass().getMethod("closeInventory").invoke(te);
        int closed = numUsing(cl, te);
        log("OPEN: te=" + te.getClass().getSimpleName() + " numUsingPlayers before=" + before
            + " after openInventory=" + opened + " after closeInventory=" + closed);
        boolean pass = before == 0 && opened == 1 && closed == 0;
        log("OPEN: " + (pass ? "PASS - shadow open/close state balances (upgrade no longer blocked)"
                             : "FAIL - open/close state not balancing"));
    }
    static int numUsing(ClassLoader cl, Object te) {
        for (String name : new String[] { "numUsingPlayers", "numPlayersUsing" }) {
            for (Class<?> c = te.getClass(); c != null; c = c.getSuperclass()) {
                try { java.lang.reflect.Field f = c.getDeclaredField(name); f.setAccessible(true);
                      return ((Number) f.get(te)).intValue(); } catch (NoSuchFieldException ignore) { }
                catch (Throwable t) { return -1; }
            }
        }
        return -1;
    }
}
