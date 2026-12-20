package example.phantom.intercept;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** MOD-006/007: relocate + SRG->MCP remap mod bytecode (from payload/mods/*.jar) at defineClass
 *  time so the mod binds to the RELOCATED phantom API (mtn.minecraft_layer.net.minecraft.*) AND the
 *  MCP (deobfuscated) field/method names it provides.
 *
 *  Pipeline per class: (1) namespace relocation (prepend prefixes), (2) SRG member remap:
 *  field_* -> fields.csv name, func_* -> methods.csv name (side 0 = client, the phantom). The
 *  phantom was compiled from mcp 9.08 client (deobf) sources, so the client-side csv names match.
 *
 *  Maps loaded from MCP conf dir: System.getProperty("phantom.mcpCsvDir",
 *  "<MCP>/conf") fields.csv + methods.csv (columns: searge,name,side,desc; side 0 wins).
 *  Never touches instruction bodies/frames (width-preserving); only mods-jar classes are gated here
 *  (URL filter in PhantomLoader); phantom/JDK/Fabric/org.lwjgl classes skipped by name. */
public final class PhantomRelocator {

    /** Per-class relocation summary (for the load log; no test harness). */
    public static final class Summary {
        public int fieldRemaps = 0;
        public int methodRemaps = 0;
        public final List<String> unmappedSrg = new ArrayList<>(8);
    }

    private final Map<String, String> fieldMap = new HashMap<>();
    private final Map<String, String> methodMap = new HashMap<>();
    private String sourceDesc = "none";

    public PhantomRelocator() {
        loadMappings(System.getProperty("phantom.mcpCsvDir", "/mnt/Storage/dev/projects/java/mtn/MTN-1.7.10-mcp/mcp/conf"));
    }

    public String mappingSource() { return sourceDesc; }

    /** Name-based gate: anything already relocated, JDK/platform, or LWJGL is skipped. */
    public boolean applies(String internalName) {
        if (internalName == null) return false;
        if (internalName.startsWith("mtn/minecraft_layer/") || internalName.startsWith("mtn/forge_layer/")) return false;
        if (internalName.startsWith("java/") || internalName.startsWith("javax/") || internalName.startsWith("jdk/") || internalName.startsWith("sun/")) return false;
        if (internalName.startsWith("org/lwjgl/")) return false;
        return true;
    }

    /** Run relocation + SRG->MCP remap; returns bytes + summary (always non-null). */
    public Summary relocate(String internalName, byte[] source, byte[][] outBytes) {
        Summary s = new Summary();
        ClassReader cr = new ClassReader(source);
        ClassWriter cw = new ClassWriter(cr, 0); // width-preserving -> no COMPUTE_FRAMES
        Remapper r = new Remapper() {
            @Override public String map(String id) {
                if (id.startsWith("net/minecraft/"))      return "mtn/minecraft_layer/" + id;
                if (id.startsWith("net/minecraftforge/")) return "mtn/forge_layer/" + id;
                if (id.startsWith("cpw/mods/fml/"))       return "mtn/forge_layer/" + id;
                if (id.startsWith("net.minecraft."))      return "mtn.minecraft_layer." + id;
                if (id.startsWith("net.minecraftforge.")) return "mtn.forge_layer." + id;
                if (id.startsWith("cpw.mods.fml."))       return "mtn.forge_layer." + id;
                return id;
            }
            @Override public Object mapValue(Object value) {
                if (value instanceof String) {
                    String v = (String) value;
                    String m = map(v);
                    if (!m.equals(v)) return m;
                }
                return super.mapValue(value);
            }
            @Override public String mapFieldName(String owner, String name, String descriptor) {
                if (name.startsWith("field_")) {
                    String mcp = fieldMap.get(name);
                    if (mcp != null) { s.fieldRemaps++; return mcp; }
                    s.unmappedSrg.add("F:" + name);
                }
                return name;
            }
            @Override public String mapMethodName(String owner, String name, String descriptor) {
                if (name.startsWith("func_")) {
                    String mcp = methodMap.get(name);
                    if (mcp != null) { s.methodRemaps++; return mcp; }
                    s.unmappedSrg.add("M:" + name);
                }
                return name;
            }
        };
        cr.accept(new ClassRemapper(cw, r), 0);
        outBytes[0] = cw.toByteArray();
        return s;
    }

    // ---- MCP conf csv loading (searge,name,side,desc) ----
    private void loadMappings(String confDir) {
        File fields = new File(confDir, "fields.csv");
        File methods = new File(confDir, "methods.csv");
        int f = loadCsv(fields, fieldMap);
        int m = loadCsv(methods, methodMap);
        sourceDesc = confDir + " (fields.csv=" + f + ", methods.csv=" + m + ")";
    }

    /** Parses "searge,name,side,desc" with possible commas inside quoted desc; side 0 wins. */
    private static int loadCsv(File f, Map<String, String> out) {
        int n = 0;
        if (!f.isFile()) return 0;
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String line;
            boolean first = true;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                if (first) { first = false; continue; } // header: searge,name,side,desc
                String searge, name = null, side = null;
                int c1 = line.indexOf(',');
                if (c1 < 0) continue;
                searge = line.substring(0, c1);
                int c2 = line.indexOf(',', c1 + 1);
                if (c2 < 0) continue;
                name = line.substring(c1 + 1, c2);
                int c3 = line.indexOf(',', c2 + 1);
                side = c3 < 0 ? "" : line.substring(c2 + 1, c3);
                if (searge.isEmpty() || name.isEmpty()) continue;
                // side 0 (client) wins; otherwise keep first
                if ("0".equals(side)) out.put(searge, name);
                else out.putIfAbsent(searge, name);
                n++;
            }
        } catch (IOException e) {
            throw new IllegalStateException("phRSRG: cannot read " + f, e);
        }
        return n;
    }
}
