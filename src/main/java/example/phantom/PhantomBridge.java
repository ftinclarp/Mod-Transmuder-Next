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
    static final boolean GUI_CHEST_OPEN_ENABLED = true;
    static final long GUI_CHEST_OPEN_MS = 6000L;   // keep the GUI on screen & rendering ~6 s (>>20 client ticks)
    // MTN-COVERAGE-006: container/GUI family (GuiFurnace / GuiDispenser / GuiIngameMenu).
    // BREAK-PROOF: flip GUI_FURNACE_OPEN_ENABLED to false -> GuiFurnace is never opened -> the
    // gui.fam assertion on it FAILs -> System.exit(1) -> runClient build FAILS.
    static final boolean GUI_FURNACE_OPEN_ENABLED = true;
    static final boolean GUI_DISPENSER_OPEN_ENABLED = true;
    static final boolean GUI_INGAMEMENU_OPEN_ENABLED = true;
    /** MTN-COVERAGE-005: driver/check outcome ("pending" | "pass" | "fail..."). */
    static volatile String guiChestResult = "pending";
    /** MTN-GUI-001 (side B): windowed GuiChest outcome. */
    static volatile String gui1710Result = "pending";
    static final sun.misc.Unsafe PHANTOM_UNSAFE = phantomUnsafe();

    static Field findField(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e) { /* walk up */ }
        }
        throw new IllegalStateException("no field " + name + " in " + type);
    }

    static sun.misc.Unsafe phantomUnsafe() {
        try {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (sun.misc.Unsafe) f.get(null);
        } catch (Throwable t) {
            LOG.warn("gui.chest: sun.misc.Unsafe unavailable (needs --add-opens=jdk.unsupported/sun.misc=ALL-UNNAMED on the host JVM)", t);
            return null;
        }
    }

    /** Turn-38 (B): invoke a DEV-ONLY (testmod) helper reflectively so the production jar has NO compile
     *  or runtime dependency on the selftest/world-driver harness. When the class is absent (production
     *  launch) this logs and skips — the automation path never runs. */
    private static Object devInvoke(String className, String method, Class<?>[] paramTypes, Object[] args) {
        try {
            Class<?> c = Class.forName(className);
            Method m = c.getMethod(method, paramTypes);
            return m.invoke(null, args);
        } catch (ClassNotFoundException e) {
            LOG.info("phantom.dev: " + className + " not on the classpath (production jar) — dev-only "
                    + method + "() skipped");
        } catch (Throwable t) {
            Throwable c = (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
            LOG.warn("phantom.dev: " + className + "." + method + "() failed (swallowed): " + c);
        }
        return null;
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
        // TURN-52 / GLOBAL FIX Phase 1: NO simulated screen-handler types are registered in production —
        // the 1.7.10 GuiContainer FAIL-FASTs (MtnUnsupported). The dev harness keeps its own per-row
        // handler types in the TESTMOD MtnProxyScreenHandler.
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
                // Turn-38 (B): the world-driver lives in the dev TESTMOD PhantomDevDriver (absent from
                // the production jar). Invoke it reflectively; a production launch simply skips dev
                // world-driving (no PhantomDevDriver class on the classpath).
                devInvoke("example.phantom.PhantomDevDriver", "driveWorld",
                        new Class<?>[]{ ClassLoader.class, long.class, String.class, String.class },
                        new Object[]{ cl, seed,
                            System.getProperty("phantom.worldType", "FLAT"),
                            System.getProperty("phantom.worldName", "Phantom Cover") });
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
                // GLOBAL FIX Phase 1: FAIL-FAST probe of the loaded 1.7.10 mods' unsupported client APIs
                // (TESR bindings, block render types, GuiContainer subclasses) — read-only, logs
                // "FAIL: unsupported <api> <caller>" and refuses every simulated render/open.
                try {
                    MtnUnsupported.probeUnsupported(cl);
                } catch (Throwable probeT) {
                    LOG.warn("phantom.unsupported: probe failed (non-fatal): " + probeT.getMessage());
                }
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

        // Fail fast when the 1.7.10 runtime is actually requested (selftest harness; the world-driver is a
        // separate testmod class invoked reflectively and is not keyed here) but a required library mod
        // could not be resolved.
        boolean needPhantom = "true".equalsIgnoreCase(System.getProperty("phantom.selftest", "false"))
                || !System.getProperty("phantom.world", "").isEmpty();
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
     *   block: {true, modid, shortName, id, fullName, unloc, hardness, resistance, light,
     *           materialColorIndex (1.7.10 MapColor palette id, -1 when n/a)}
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
                        int materialColorIndex = phantomMaterialColorIndex(cl, obj);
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
                                materialColorIndex, te.hasTE, te.teClass, te.teId, te.invSize, resolvedName, icon, te.chestTier,
                                bounds[0], bounds[1], bounds[2], bounds[3], bounds[4], bounds[5] };
                        synchronized (phantomRegistryFacts) { phantomRegistryFacts.add(facts); }
                        synchronized (seenBlockRegistryNames) { seenBlockRegistryNames.add(dedupeKey); }
                        LOG.info("phantom.registry: block " + sModid + ":" + sShort + " id=" + id
                                + " full=" + full + " unlocalized=" + unloc + " name=" + resolvedName
                                + " icon=" + icon + " hardness=" + hardness
                                + " resistance=" + resistance + " light=" + light
                                + " materialColorIndex=" + materialColorIndex);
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

    /** Generic 1.7.10 material map-palette index: {@code block.getMaterial().getMaterialMapColor().colorIndex}
     *  (the vanilla palette id, stable across 1.7.10 -> 1.21.1). -1 when unavailable. No material/tier
     *  name literals — the 1.21.1 MapColor is resolved by palette id (see {@link #fabricMapColor}). */
    private static int phantomMaterialColorIndex(URLClassLoader cl, Object block) {
        try {
            Object mat = block.getClass().getMethod("getMaterial").invoke(block);
            if (mat == null) return -1;
            Object mc = mat.getClass().getMethod("getMaterialMapColor").invoke(mat);
            if (mc == null) return -1;
            return ((Number) mc.getClass().getField("colorIndex").get(mc)).intValue();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** RUNTIME-001 STEP 3 / MTN-COMPAT-002-A: read the captured phantom 1.7.10 facts and register a
     *  proxy Block (with its BlockItem) / Item on the 1.21.1 side, namespaced by each fact's 1.7.10
     *  modid (e.g. ironchest:blockironchest, mtnexample:myblock) — no hardcoded "mtn_example", no
     *  hardcoded mod names. Metadata sub-variants are NOT expanded (one proxy per 1.7.10 registry
     *  entry, collapses to the default state — documented) and textures/models are placeholder
     *  defaults (missing-texture model, no crash). Blocks go to BUILDING_BLOCKS, items to
     *  INGREDIENTS. */
    /** TURN-51 (#3): register one proxy block + BlockItem PER metadata subtype a 1.7.10 block exposes.
     *  Generic — the subtype list comes from the mod itself (Item.getSubItems); each subtype proxy maps to
     *  the SAME legacy block registry name + its metadata, so placement/break/use/dispatch materialize the
     *  right 1.7.10 tier (gold/diamond chest etc.). The base (meta 0) keeps the original registry id. */
    private static void registerBlockSubtypes(URLClassLoader cl, Object[] facts, boolean hasTE, boolean teBridgeOn,
            AbstractBlock.Settings bs, String modid, String shortName, String regName, String baseName,
            java.util.List<Block> teProxyBlocks) {
        try {
            java.util.List<Object[]> subs = blockSubtypes(cl, regName);
            if (subs.size() <= 1) return;   // single-metadata block: the base proxy already covers it
            int invSize = facts[13] instanceof Number ? ((Number) facts[13]).intValue() : 0;
            String teSrc = String.valueOf(facts[12]) + "|" + String.valueOf(facts[11]);
            String chestTier = facts.length >= 17 && facts[16] != null ? String.valueOf(facts[16]) : "";
            float[] bounds = new float[]{ 0.0f, 1.0f, 0.0f, 1.0f, 0.0f, 1.0f };
            if (facts.length >= 23) {
                for (int i = 0; i < 6; i++) {
                    Object v = facts[17 + i];
                    if (v instanceof Number) bounds[i] = ((Number) v).floatValue();
                }
            }
            for (Object[] st : subs) {
                int meta = ((Number) st[0]).intValue();
                if (meta == 0) continue;    // base variant stays under the original id
                Identifier spid = Identifier.of(modid, shortName + "_" + meta);
                MtnProxyBlock sp = (hasTE && teBridgeOn)
                        ? new MtnProxyBlock(bs, invSize, teSrc, chestTier, bounds, regName, meta)
                        : new MtnProxyBlock(bs, 0, "", "", bounds, regName, meta);
                Registry.register(Registries.BLOCK, spid, sp);
                if (teProxyBlocks != null) teProxyBlocks.add(sp);   // include in the shared te_proxy BE type
                String subName = (st.length > 1 && st[1] != null && !String.valueOf(st[1]).isEmpty())
                        ? String.valueOf(st[1]) : (baseName + " #" + meta);
                Item spItem = new MtnNamedBlockItem(sp, new Item.Settings(),
                        MtnVisual.breakLang ? MtnVisual.resolve(shortName + "_" + meta) : subName);
                Registry.register(Registries.ITEM, spid, spItem);
                addProxyToCreativeTab(spid, new ItemStack(spItem), true);
                phantomProxyRegistered.incrementAndGet();
                LOG.info("phantom.proxy: registered subtype block " + spid
                        + " <- " + regName + " meta=" + meta + " name='" + subName + "'");
            }
        } catch (Throwable t) {
            LOG.info("phantom.proxy: subtype expansion skipped for " + regName + ": " + t);
        }
    }

    /** TURN-51 (#3): reflect the 1.7.10 item's {@code Item.getSubItems} for a block's registry name and
     *  return per-subtype {metadata, displayName}. Empty list = single-metadata block. */
    private static java.util.List<Object[]> blockSubtypes(URLClassLoader cl, String regName) {
        java.util.List<Object[]> out = new java.util.ArrayList<>();
        try {
            if (cl == null || regName == null || regName.isEmpty()) return out;
            Class<?> itemCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item");
            Object itemReg = itemCl.getField("itemRegistry").get(null);
            Object item = itemReg.getClass().getMethod("getObject", Object.class).invoke(itemReg, regName);
            if (item == null) return out;
            Class<?> itemStackCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.ItemStack");
            Class<?> tabsCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.creativetab.CreativeTabs");
            java.util.List<Object> list = new java.util.ArrayList<>();
            itemCl.getMethod("getSubItems", itemCl, tabsCl, java.util.List.class)
                    .invoke(item, item, null, list);
            java.util.Set<Integer> seen = new java.util.LinkedHashSet<>();
            for (Object stack : list) {
                try {
                    int meta = ((Number) itemStackCl.getMethod("getItemDamage").invoke(stack)).intValue();
                    if (!seen.add(meta)) continue;
                    String name = null;
                    try {
                        name = String.valueOf(itemStackCl.getMethod(
                                "getItemStackDisplayName", itemStackCl).invoke(null, stack));
                    } catch (Throwable ignore) { }
                    out.add(new Object[]{ meta, name });
                } catch (Throwable ignore) { }
            }
            if (out.size() > 1) {
                LOG.info("phantom.proxy: blockSubtypes(" + regName + ") -> " + out.size() + " metadata variants");
            }
        } catch (Throwable t) {
            LOG.info("phantom.proxy: blockSubtypes reflect failed for " + regName + ": " + t);
        }
        return out;
    }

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
                            int materialColorIndex = facts[9] instanceof Number
                                    ? ((Number) facts[9]).intValue() : -1;
                            MapColor color = fabricMapColor(materialColorIndex);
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
                            // TURN-51 (#3): metadata subtypes — a 1.7.10 block that exposes multiple
                            // ItemStack subtypes (ItemBlock.getSubItems -> metadata) gets one proxy block
                            // + BlockItem PER subtype, so the creative menu shows every variant (gold/
                            // diamond/... chest) and placing the variant directly materializes the right
                            // 1.7.10 metadata tier. Generic: subtype list is read reflectively from the
                            // mod itself (Item.getSubItems), zero per-mod rules.
                            registerBlockSubtypes(cl, facts, hasTE, teBridgeOn, bs,
                                    modid, shortName, regName, blockName, teProxyBlocks);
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
    static final ConcurrentHashMap<String, NbtCompound> phantomTeSnapshots =
            new ConcurrentHashMap<>();
    static volatile long phantomTeSnapshotEpoch = 0L;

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

    private static MapColor fabricMapColor(int materialColorIndex) {
        // Generic: 1.7.10 MapColor.colorIndex <-> 1.21.1 MapColor.get(id) use the SAME vanilla palette
        // ids, so the block colour follows the captured material with NO material/tier-name literals.
        if (materialColorIndex < 0) return MapColor.STONE_GRAY;
        MapColor c;
        try { c = MapColor.get(materialColorIndex); } catch (Throwable t) { return MapColor.STONE_GRAY; }
        return c == null ? MapColor.STONE_GRAY : c;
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
