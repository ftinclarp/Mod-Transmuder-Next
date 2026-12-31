import java.lang.reflect.*;
import java.io.*;
import java.net.*;
import java.util.*;
import sun.misc.Unsafe;

/** Headless 1.7.10-layer-only diagnostic: replicate PhantomBridge's runtimeOnly bootstrap
 *  (PhantomLaunchLoader + Launch statics + FMLInjectionData) then Unsafe-stub IntegratedServer, and
 *  prove/refute that the shadow server ticks, capturing the true server-thread exception. */
public class Diag {
    static Unsafe U;
    static ClassLoader CL;      // phantom LaunchClassLoader
    static ClassLoader BOOT;    // bootstrap URLClassLoader over same URLs
    static final List<String> LINE = new ArrayList<>();
    static File GAMEDIR;
    static void log(String s) { System.out.println("[diag] " + s); LINE.add(s); }

    public static void main(String[] args) throws Exception {
        boolean withFml = false, withMods = false;
        for (String a : args) { if (a.equals("--fml")) withFml = true; if (a.equals("--mods")) withMods = true; }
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
        if (withMods) {
            // 1.7.10 @Mod jars go ONLY to modsUrls (relocator SRG->MCP remap); NOT on the base url set
            File modsDir = new File(args[3]);
            for (String n : new String[]{"ironchest-1.7.10-6.0.62.742-universal.jar","ironchest-1.7.10.jar","mtnexample-1.0.jar"}) {
                File f = new File(modsDir, n); if (f.isFile()) modsUrls.add(f.toURI().toURL());
            }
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
            Object orig = asmType.getMethod("getObjectType", String.class).invoke(null, "cpw/mods/fml/common/Mod");
            mcfCl.getMethod("registerContainerType", asmType, Class.class)
                 .invoke(mcfCl.getMethod("instance").invoke(null), orig,
                         CL.loadClass("mtn.forge_layer.cpw.mods.fml.common.FMLModContainer"));
        } catch (Throwable t) { log("ModContainerFactory type inject err (ok if no mods): " + t); }
        log("bootstrap (Launch/FMLInjectionData/side/sanity) done");

        if (withFml) fmlBoot();
        Object mc = buildStub();
        if (mc == null) { log("STUB FAILED"); System.exit(2); }
        Object server = createServer(mc, true);
        if (server == null) { log("SERVER FAILED"); System.exit(3); }
        poll(server, 25_000L);
        System.exit(0);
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
}
