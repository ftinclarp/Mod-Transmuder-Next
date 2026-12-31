import example.phantom.launch.Relocator;
import mtn.internal.asm5.org.objectweb.asm.ClassReader;
import mtn.internal.asm5.org.objectweb.asm.ClassVisitor;
import mtn.internal.asm5.org.objectweb.asm.MethodVisitor;
import mtn.internal.asm5.org.objectweb.asm.Opcodes;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** TURN-50 / item 4: dry/static proof that the REAL CurseForge SRG IronChest jar's members are remapped to
 *  MCP at load time by the generic Relocator + MCP conf + bundled srgmcp resources. Verifies the ASM
 *  INSTRUCTION REFS (FieldInsnNode/MethodInsnNode) after remap — a leftover CONSTANT-POOL UTF8 entry is
 *  ignored (ASM never prunes unused constants; only live references matter). */
public class DiagSrg {
    public static void main(String[] args) throws Exception {
        String jar = args[0];
        String mcpCsv = args[1];
        // A leftover live SRG ref is SRG-PRESERVED only if the LAYER (or the mod jar itself) declares a
        // class member with that exact name — MCP left a few client-render internals un-deobfuscated, and
        // the layer keeps the SAME SRG name, so the reference resolves at runtime. SRG vanilla names are
        // globally unique, so a name-match anywhere in the scanned jars is the defining member.
        java.util.Set<String> declared = new java.util.HashSet<String>();
        for (String j : new String[]{ args.length > 2 ? args[2] : null, args[0] }) {
            if (j == null) continue;
            collectDeclared(j, declared);
        }
        Relocator r = new Relocator(mcpCsv);
        System.out.println("[srg] mapping source: " + r.mappingSource());
        int n = 0, jarsFields = 0, jarsMethods = 0;
        List<String> unresolved = new ArrayList<String>();
        List<String> srgRefsLeft = new ArrayList<String>();
        Set<String> classesWithLeftoverRef = new HashSet<String>();
        try (JarFile jf = new JarFile(jar)) {
            Enumeration<JarEntry> e = jf.entries();
            while (e.hasMoreElements()) {
                JarEntry je = e.nextElement();
                if (!je.getName().endsWith(".class")) continue;
                String internal = je.getName().substring(0, je.getName().length() - 6).replace('\\', '/');
                byte[] src = readFully(jf.getInputStream(je));
                byte[][] out = new byte[1][];
                Relocator.Summary s = r.relocate(internal, src, out);
                jarsFields += s.fieldRemaps; jarsMethods += s.methodRemaps;
                unresolved.addAll(s.unmappedSrg);
                // verify the remapped INSTRUCTION refs carry no SRG names
                List<String> left = liveSrgRefs(out[0]);
                if (!left.isEmpty()) { srgRefsLeft.addAll(left); classesWithLeftoverRef.add(internal); }
                if (!left.isEmpty()) {
                    for (String r2 : left) {
                        int dot = r2.lastIndexOf('.');
                        String name = r2.substring(dot + 1);
                        if (declared.contains(name)) preserved.add(r2);
                        else trulyUnresolved.add(r2);
                    }
                }
                System.out.println("[srg-probe] " + internal
                        + " fields=" + s.fieldRemaps + " methods=" + s.methodRemaps
                        + (s.unmappedSrg.isEmpty() ? "" : " unmapped=" + s.unmappedSrg)
                        + (left.isEmpty() ? "" : " LIVE-SRG-REFS-LEFT=" + left.subList(0, Math.min(4, left.size()))));
                n++;
            }
            System.out.println("[srg] classes=" + n + " totalFields=" + jarsFields + " totalMethods=" + jarsMethods);
        }
        System.out.println("[srg] classes with a LIVE SRG member ref after remap: " + classesWithLeftoverRef);
        System.out.println("[srg] SRG-PRESERVED (mod self or layer declares the same-name SRG member -> resolves): " + preserved);
        System.out.println("[srg] TRULY UNRESOLVED (neither mod nor layer declares it -> linkage hazard): " + trulyUnresolved);
        System.out.println("[srg] unresolved SRG names recorded by Relocator: " + (unresolved.isEmpty() ? "NONE" : unresolved.toString()));
        boolean pass = jarsFields + jarsMethods > 0 && trulyUnresolved.isEmpty();
        System.out.println("[srg] RESULT: " + (pass
                ? (trulyUnresolved.isEmpty() && preserved.isEmpty()
                    ? "PASS - every live SRG member reference fully remapped to MCP on the real CurseForge jar"
                    : "PASS - live SRG refs are all SRG-PRESERVED (resolvable via the layer's own same-name members); none unresolved")
                : "FAIL - live SRG refs remain that the layer cannot resolve"));
    }
    static final List<String> preserved = new ArrayList<String>();
    static final List<String> trulyUnresolved = new ArrayList<String>();
    static void collectDeclared(String jarPath, Set<String> out) throws Exception {
        try (JarFile jf = new JarFile(jarPath)) {
            Enumeration<JarEntry> e = jf.entries();
            while (e.hasMoreElements()) {
                JarEntry je = e.nextElement();
                if (!je.getName().endsWith(".class")) continue;
                final List<String> names = new ArrayList<String>();
                ClassReader cr = new ClassReader(jf.getInputStream(je));
                cr.accept(new mtn.internal.asm5.org.objectweb.asm.ClassVisitor(mtn.internal.asm5.org.objectweb.asm.Opcodes.ASM5) {
                    @Override public mtn.internal.asm5.org.objectweb.asm.FieldVisitor visitField(int a, String n, String d, String sig, Object v) {
                        if (n.startsWith("field_")) names.add(n);
                        return super.visitField(a, n, d, sig, v);
                    }
                    @Override public mtn.internal.asm5.org.objectweb.asm.MethodVisitor visitMethod(int a, String n, String d, String sig, String[] ex) {
                        if (n.startsWith("func_")) names.add(n);
                        return super.visitMethod(a, n, d, sig, ex);
                    }
                }, 0);
                out.addAll(names);
            }
        }
    }
    /** Scan a remapped class for live FieldInsnNode/MethodInsnNode whose name still starts field_/func_. */
    static List<String> liveSrgRefs(byte[] classBytes) {
        final List<String> out = new ArrayList<String>();
        ClassReader cr = new ClassReader(classBytes);
        cr.accept(new ClassVisitor(Opcodes.ASM5) {
            @Override public MethodVisitor visitMethod(int a, String n, String d, String sig, String[] ex) {
                return new MethodVisitor(Opcodes.ASM5) {
                    @Override public void visitFieldInsn(int op, String owner, String name, String desc) {
                        if (name.startsWith("field_")) out.add(owner + "." + name);
                        super.visitFieldInsn(op, owner, name, desc);
                    }
                    @Override public void visitMethodInsn(int op, String owner, String name, String desc, boolean itf) {
                        if (name.startsWith("func_")) out.add(owner + "." + name);
                        super.visitMethodInsn(op, owner, name, desc, itf);
                    }
                };
            }
        }, 0);
        return out;
    }
    static byte[] readFully(java.io.InputStream is) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int x;
        while ((x = is.read(buf)) > -1) b.write(buf, 0, x);
        return b.toByteArray();
    }
}
