package example.phantom.intercept;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** The two MTN-PHANTOM-INTERCEPT-001 runtime transforms (structure is law: phantom sources are
 *  never edited; these patch class bytes at load time inside the phantom URLClassLoader).
 *
 *  Both replacements are WIDTH-PRESERVING (3 bytes -> 3 bytes), so instruction offsets and the
 *  existing StackMapTable stay valid; never jump/hook, never mutate the exception table. */
public final class PhantomTransformers {

    private PhantomTransformers() {}

    /** (T-6.B) Neutralize java/lang/System.exit:(I)V — phantom Minecraft.run() finally calls
     *  System.exit(0) which (T-5.1) killed the ENTIRE shared JVM on phantom window close.
     *  Replaces the 3-byte INVOKESTATIC with {@code POP NOP NOP}: pops the int exit-code arg,
     *  returns void — stack-equivalent to the original call. Registered under prefix "mtn/" so it
     *  covers Minecraft (all 5 sites) and any later-loaded phantom class. */
    public static PhantomIntercept.Transformer nopSystemExit() {
        return (internalName, source) -> transform(source, superMv -> new MethodVisitor(Opcodes.ASM9, superMv) {
            @Override public void visitMethodInsn(int opcode, String owner, String mname, String mdesc, boolean itf) {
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
        });
    }

    /** (T-6.A) Hide the phantom 1.7.10 window: LinuxDisplay.createWindow(...) ends with
     *  {@code INVOKESTATIC LinuxDisplay.mapRaised(JJ)V} — the ONLY mapping call in LWJGL 2.9.1
     *  (native XMapRaised(display, window)). Replacing it with {@code POP2 POP2 NOP} pops the two
     *  long args and leaves the X window CREATED but NEVER MAPPED => not viewable on :0, while the
     *  GLX context, swap buffers and sound all keep working (verified by javap in T-6.A). */
    public static PhantomIntercept.Transformer hideMapRaised() {
        return (internalName, source) -> transform(source, superMv -> new MethodVisitor(Opcodes.ASM9, superMv) {
            @Override public void visitMethodInsn(int opcode, String owner, String mname, String mdesc, boolean itf) {
                if (opcode == Opcodes.INVOKESTATIC
                        && "org/lwjgl/opengl/LinuxDisplay".equals(owner)
                        && "mapRaised".equals(mname) && "(JJ)V".equals(mdesc)) {
                    super.visitInsn(Opcodes.POP2);
                    super.visitInsn(Opcodes.POP2);
                    super.visitInsn(Opcodes.NOP);
                    return;
                }
                super.visitMethodInsn(opcode, owner, mname, mdesc, itf);
            }
        });
    }

    // ---- plumbing: run a MethodVisitorFactory over every method, width-preserving ----
    private interface MethodVisitorFactory { MethodVisitor wrap(MethodVisitor superMv); }

    private static byte[] transform(byte[] source, MethodVisitorFactory f) {
        ClassReader cr = new ClassReader(source);
        ClassWriter cw = new ClassWriter(cr, 0); // no COMPUTE_MAXS/FRAMES (width-preserving)
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override public MethodVisitor visitMethod(int access, String name, String desc,
                    String signature, String[] exceptions) {
                return f.wrap(super.visitMethod(access, name, desc, signature, exceptions));
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }
}
