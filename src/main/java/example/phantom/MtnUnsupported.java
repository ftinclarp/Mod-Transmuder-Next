package example.phantom;

import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.registry.Registries;
import org.objectweb.asm.ClassReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * GLOBAL FIX / Phase 1 (ARCHITECTURE.md rule): NO silent fallback, NO imitation, NO mod-specific facts.
 *
 * <p>Any 1.7.10 client API the mod needs that the boundary does not yet implement must FAIL-FAST with
 * {@code FAIL: unsupported <api> <caller class>} and refuse to render/open — never emulate with a
 * host-side lookalike.
 *
 * <p>{@link #probeUnsupported(ClassLoader)} runs once on the loaded 1.7.10 runtime + mod jar and, READ-ONLY
 * (reflection over registries + ASM over class bytes, zero behaviour), records and logs every unsupported
 * adaptation the loaded mod(s) depend on:
 * <ul>
 *   <li>TileEntitySpecialRenderer bindings (runtime SPECIAL renderer map) —
 *       e.g. {@code cpw.mods.ironchest.client.TileEntityIronChestRenderer}.</li>
 *   <li>block render types ({@code Block.getRenderType()} != 0) — e.g. chest render type 22.</li>
 *   <li>{@code GuiContainer} subclasses (read-only jar scan of mod classes) —
 *       e.g. {@code cpw.mods.ironchest.client.GUIChest}.</li>
 * </ul>
 * The names come from the mod itself — nothing here recognises "ironchest", tiers, meta or textures.
 */
public final class MtnUnsupported {
    private static final Logger LOG = LoggerFactory.getLogger("phantom-bridge");

    private static final List<String> TESR_BINDINGS = new ArrayList<>();        // "renderer <-> teClass"
    private static final List<String> GUI_CLASSES = new ArrayList<>();          // "guiClass (extends GuiContainer)"
    private static final List<String> CONTAINER_CLASSES = new ArrayList<>();     // "containerClass (extends Container)"
    private static final Map<String, Integer> BLOCK_RENDER_TYPES = new LinkedHashMap<>(); // 1.7.10 regName -> renderType
    private static final AtomicBoolean GUI_FAILED = new AtomicBoolean();
    private static final AtomicBoolean RENDER_FAILED = new AtomicBoolean();

    private MtnUnsupported() { }

    /** Read-only collection + FAIL-fast logging of the loaded 1.7.10 mods' unsupported client APIs. */
    public static void probeUnsupported(ClassLoader cl) {
        if (cl == null) return;
        probeTesrBindings(cl);
        probeBlockRenderTypes(cl);
        scanGuiContainerSubclasses(cl);
        if (TESR_BINDINGS.isEmpty() && GUI_CLASSES.isEmpty() && BLOCK_RENDER_TYPES.isEmpty()) {
            LOG.info("phantom.unsupported: probe clean — no unsupported TESR/GUI/renderType found");
        }
    }

    /** TRUE when the probe found an unsupported client API (probe MUST run first). */
    public static boolean hasUnsupported() {
        return !TESR_BINDINGS.isEmpty() || !GUI_CLASSES.isEmpty() || !BLOCK_RENDER_TYPES.isEmpty();
    }

    public static String tesrSummary() { return TESR_BINDINGS.isEmpty() ? "none" : String.join(", ", TESR_BINDINGS); }
    public static String guiSummary() { return GUI_CLASSES.isEmpty() ? "none" : String.join(", ", GUI_CLASSES); }
    public static String renderTypeSummary() {
        if (BLOCK_RENDER_TYPES.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : BLOCK_RENDER_TYPES.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.getKey()).append("->").append(e.getValue());
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ TESR bindings (runtime map)
    private static void probeTesrBindings(ClassLoader cl) {
        try {
            Class<?> disp = cl.loadClass("mtn.minecraft_layer.net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher");
            Object inst = disp.getField("instance").get(null);
            Object map = disp.getField("mapSpecialRenderers").get(inst);
            if (!(map instanceof Map)) return;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) map).entrySet()) {
                Object teObj = e.getKey();
                Object r = e.getValue();
                if (r == null) continue;
                String teName = teObj instanceof Class ? ((Class<?>) teObj).getName() : String.valueOf(teObj);
                String rName = r instanceof Class ? ((Class<?>) r).getName() : r.getClass().getName();
                if (teName.startsWith("mtn.minecraft_layer") || teName.startsWith("mtn.forge_layer")) continue;
                TESR_BINDINGS.add(rName + " <-> " + teName);
                LOG.error("FAIL: unsupported TileEntitySpecialRenderer " + rName
                        + " (bound to TE " + teName + ") caller=" + teName + " — refusing to render");
            }
        } catch (Throwable t) {
            LOG.warn("phantom.unsupported: TESR probe failed (read-only): " + t.getMessage());
        }
    }

    // ------------------------------------------------------------------- block render types (runtime)
    private static void probeBlockRenderTypes(ClassLoader cl) {
        try {
            Class<?> blockCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.block.Block");
            Object reg = blockCl.getField("blockRegistry").get(null);
            java.lang.reflect.Method keys = reg.getClass().getMethod("getKeys");
            java.lang.reflect.Method getRT = blockCl.getMethod("getRenderType");
            java.lang.reflect.Method getObject = reg.getClass().getMethod("getObject", Object.class);
            for (Object k : (Iterable<?>) keys.invoke(reg)) {
                String name = String.valueOf(k);
                if (name.startsWith("mtn.minecraft_layer") || name.startsWith("minecraft:")) continue;
                Object b = getObject.invoke(reg, k);
                if (b == null) continue;
                int rt = ((Number) getRT.invoke(b)).intValue();
                if (rt != 0) {
                    BLOCK_RENDER_TYPES.put(name, rt);
                    LOG.error("FAIL: unsupported block renderType " + rt + " for " + name
                            + " caller=" + b.getClass().getName() + " — refusing to render");
                }
            }
        } catch (Throwable t) {
            LOG.warn("phantom.unsupported: block renderType probe failed (read-only): " + t.getMessage());
        }
    }

    // ----------------------------------------------------------------- GuiContainer/Container subclasses (read-only jar scan)
    private static void scanGuiContainerSubclasses(ClassLoader cl) {
        if (!(cl instanceof URLClassLoader)) return;
        for (java.net.URL u : ((URLClassLoader) cl).getURLs()) {
            if (!"file".equals(u.getProtocol())) continue;
            File f;
            try { f = new File(u.toURI()); } catch (Throwable ignore) { continue; }
            if (!f.isFile()) continue;
            try (JarFile jf = new JarFile(f)) {
                java.util.Enumeration<JarEntry> en = jf.entries();
                while (en.hasMoreElements()) {
                    JarEntry je = en.nextElement();
                    if (!je.getName().endsWith(".class")) continue;
                    String cls = je.getName().substring(0, je.getName().length() - 6).replace('/', '.');
                    if (cls.startsWith("mtn.") || cls.startsWith("net.minecraft.") || cls.startsWith("net.minecraftforge.")
                            || cls.startsWith("cpw.mods.fml.") || cls.startsWith("com.google.") || cls.startsWith("org.")
                            || cls.startsWith("io.netty.") || cls.startsWith("javax.")) continue;
                    String supMapped;
                    try {
                        ClassReader cr = new ClassReader(jf.getInputStream(je).readAllBytes());
                        String sup = cr.getSuperName();
                        if (sup == null) continue;
                        supMapped = mapOwner(sup);
                    } catch (Throwable te) { continue; }
                    if (supMapped.endsWith("client/gui/inventory/GuiContainer")) {
                        if (!GUI_CLASSES.contains(cls)) {
                            GUI_CLASSES.add(cls);
                            LOG.error("FAIL: unsupported GuiContainer " + cls + " (extends " + supMapped
                                    + ") caller=" + cls + " — refusing to open");
                        }
                    } else if (supMapped.endsWith("inventory/Container")) {
                        if (!CONTAINER_CLASSES.contains(cls)) CONTAINER_CLASSES.add(cls);
                    }
                }
            } catch (Throwable ignore) { }
        }
    }

    private static String mapOwner(String raw) {
        if (raw.startsWith("net/minecraft/")) return "mtn/minecraft_layer/" + raw;
        if (raw.startsWith("net/minecraftforge/")) return "mtn/forge_layer/" + raw;
        return raw;
    }

    // ------------------------------------------------------------------ fail-fast entry points (host)
    /** Refuse to open a 1.21.1 container screen for a bridged 1.7.10 block (simulated 9xN screens removed). */
    public static void failGui(String blockRegName, String where) {
        if (GUI_FAILED.compareAndSet(false, true)) {
            LOG.error("FAIL: unsupported GuiContainer " + guiSummary()
                    + " for block " + blockRegName + " at " + where
                    + " caller=" + blockRegName + " — refusing to open (simulated screen removed)");
        } else {
            LOG.debug("phantom.unsupported: gui FAIL already reported; refusing open at " + where);
        }
    }

    /** A host BER that draws NOTHING and FAIL-fast-logs once — the registered TESR is not simulated. */
    public static BlockEntityRenderer<MtnProxyBlockEntity> failRenderer() {
        return new BlockEntityRenderer<MtnProxyBlockEntity>() {
            @Override
            public void render(MtnProxyBlockEntity be, float tickDelta, MatrixStack matrices,
                               VertexConsumerProvider vertexConsumers, int light, int overlay) {
                if (RENDER_FAILED.compareAndSet(false, true)) {
                    String reg = "?";
                    try { reg = Registries.BLOCK.getId(be.getCachedState().getBlock()).toString(); } catch (Throwable ignore) { }
                    LOG.error("FAIL: unsupported TileEntitySpecialRenderer " + tesrSummary()
                            + " for " + reg + " at " + (be != null ? be.getPos() : "?")
                            + " — refusing to render (simulated BER removed)");
                }
            }
        };
    }
}
