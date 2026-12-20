package jacocotool;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.stream.Stream;

/**
 * TESTS-REAL-001 PART A — replay the T-6.B nopSystemExit transform over the merged classfile dir,
 * byte-for-byte as the phantom loader does at defineClass time (see
 * tools/phantom-launch/src/example/phantom/launch/Transformers.java):
 *
 *   INVOKESTATIC java/lang/System.exit:(I)V  ->  POP NOP NOP   (width-preserving, ASM 5.0.3).
 *
 * Compiled against ../MTN-transformer-1.7.10/lib/asm-all-5.0.3.jar (ASM 5.0.3, same as the runtime loader), so the
 * emitted bytes equal the loaded bytes and JaCoCo reports 0 mismatches. Applied to every mtn/*
 * class EXCEPT the two the runtime loads WITHOUT the transform:
 *   - mtn/forge_layer/.../ObjectHolderRef.class      (served VERBATIM from the loader override)
 *   - mtn/minecraft_layer/net/minecraft/launchwrapper/  (routed to the UNTRANSFORMED bootstrap CL)
 * Usage: ApplyNopExit <classfile-dir>.
 */
public final class ApplyNopExit {

    private ApplyNopExit() {}

    private static boolean skip(String internal) {
        if ("mtn/forge_layer/cpw/mods/fml/common/registry/ObjectHolderRef".equals(internal)) return true;
        if (internal.startsWith("mtn/minecraft_layer/net/minecraft/launchwrapper/")) return true;
        return false;
    }

    private static byte[] run(byte[] source) throws IOException {
        ClassReader cr = new ClassReader(source);
        ClassWriter cw = new ClassWriter(cr, 0); // no COMPUTE_MAXS/FRAMES (width-preserving)
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM5, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                    String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM5, super.visitMethod(access, name, desc, signature, exceptions)) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mname, String mdesc, boolean itf) {
                        if (opcode == Opcodes.INVOKESTATIC
                                && "java/lang/System".equals(owner)
                                && "exit".equals(mname) && "(I)V".equals(mdesc)) {
                            super.visitInsn(Opcodes.POP);
                            super.visitInsn(Opcodes.NOP);
                            super.visitInsn(Opcodes.NOP);
                            return;
                        }
                        super.visitMethodInsn(opcode, owner, mname, mdesc, itf);
                    }
                };
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    public static void main(String[] args) throws IOException {
        Path root = Paths.get(args[0]);
        int changed = 0, files = 0;
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile).filter(f -> f.toString().endsWith(".class"))::iterator) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                String internal = rel.substring(0, rel.length() - ".class".length());
                if (skip(internal)) {
                    continue;
                }
                byte[] orig = Files.readAllBytes(p);
                byte[] out = run(orig);
                files++;
                if (!java.util.Arrays.equals(orig, out)) {
                    Files.write(p, out);
                    changed++;
                }
            }
        }
        System.out.println("ApplyNopExit: " + files + " classes scanned, " + changed + " rewritten (System.exit site(s))");
    }
}
