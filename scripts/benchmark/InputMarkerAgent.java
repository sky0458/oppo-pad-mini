import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import jdk.internal.org.objectweb.asm.ClassReader;
import jdk.internal.org.objectweb.asm.ClassVisitor;
import jdk.internal.org.objectweb.asm.ClassWriter;
import jdk.internal.org.objectweb.asm.MethodVisitor;
import jdk.internal.org.objectweb.asm.Opcodes;

/** Test-only clocks at the real JVM transport queue and key writer; no APK hooks. */
public final class InputMarkerAgent implements Opcodes {
    private static final String RFB = "io/github/externalvnc/repo/manager/rfb/";

    public static void premain(String options, Instrumentation instrumentation) {
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override public byte[] transform(Module module, ClassLoader loader, String className, Class<?> old,
                                              ProtectionDomain domain, byte[] original) {
                if (!(RFB + "RfbClient").equals(className) && !(RFB + "OutboundScheduler").equals(className)
                        && !(RFB + "RfbInputWire").equals(className)) return null;
                ClassReader reader = new ClassReader(original);
                ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
                reader.accept(new ClassVisitor(ASM8, writer) {
                    @Override public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                              String signature, String[] exceptions) {
                        MethodVisitor downstream = super.visitMethod(access, name, descriptor, signature, exceptions);
                        boolean producer = (RFB + "RfbClient").equals(className) && name.equals("sendKey")
                                && descriptor.startsWith("(IZ)");
                        boolean enqueue = (RFB + "OutboundScheduler").equals(className) && name.equals("offer");
                        boolean write = (RFB + "RfbInputWire").equals(className) && name.equals("key")
                                && descriptor.equals("(IZZ)V");
                        if (!(producer || enqueue || write)) return downstream;
                        return new MethodVisitor(ASM8, downstream) {
                            @Override public void visitCode() {
                                super.visitCode();
                                if (producer) tagged(mv, "producer");
                                if (enqueue) call(mv, "enqueue", "()V");
                                if (write) tagged(mv, "wireStart");
                            }

                            @Override public void visitInsn(int op) {
                                if (producer && (op == ARETURN || op == ATHROW)) call(mv, "producerDone", "()V");
                                if (write && op == RETURN) tagged(mv, "wireReturned");
                                super.visitInsn(op);
                            }
                        };
                    }
                }, 0);
                return writer.toByteArray();
            }
        });
    }

    private static void tagged(MethodVisitor method, String hook) {
        method.visitVarInsn(ILOAD, 1);
        method.visitVarInsn(ILOAD, 2);
        call(method, hook, "(IZ)V");
    }

    private static void call(MethodVisitor method, String hook, String descriptor) {
        method.visitMethodInsn(INVOKESTATIC, "InputMarkerLoopback", hook, descriptor, false);
    }
}
