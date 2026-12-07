import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import jdk.internal.org.objectweb.asm.ClassReader;
import jdk.internal.org.objectweb.asm.ClassVisitor;
import jdk.internal.org.objectweb.asm.ClassWriter;
import jdk.internal.org.objectweb.asm.MethodVisitor;
import jdk.internal.org.objectweb.asm.Opcodes;

/** Instruments the same metric entry points in each unmodified production revision. */
public final class StageTimingAgent implements Opcodes {
    private static final String METRICS = "io/github/externalvnc/common/SessionMetrics";

    public static void premain(String options, Instrumentation instrumentation) {
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override public byte[] transform(Module module, ClassLoader loader, String className, Class<?> oldClass,
                                              ProtectionDomain domain, byte[] original) {
                if (!METRICS.equals(className) && !(METRICS + "$FrameTimings").equals(className)) return null;
                ClassReader reader = new ClassReader(original);
                boolean legacyTimeout = lacksDetailedTimeout(reader);
                ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
                reader.accept(new ClassVisitor(ASM8, writer) {
                    @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                                               String[] exceptions) {
                        MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                        return new MethodVisitor(ASM8, delegate) {
                            @Override public void visitCode() {
                                super.visitCode();
                                entry(mv, name, descriptor, legacyTimeout);
                            }
                        };
                    }
                }, 0);
                return writer.toByteArray();
            }
        });
    }

    private static boolean lacksDetailedTimeout(ClassReader reader) {
        boolean[] detailed = {false};
        reader.accept(new ClassVisitor(ASM8) {
            @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                                       String[] exceptions) {
                if ("captureLockMissed".equals(name) && "(JJ)V".equals(descriptor)) detailed[0] = true;
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return !detailed[0];
    }

    private static void entry(MethodVisitor method, String name, String descriptor, boolean legacyTimeout) {
        switch (name) {
            case "recordLock" -> {
                method.visitVarInsn(LLOAD, 1);
                method.visitVarInsn(LLOAD, 3);
                method.visitVarInsn(ILOAD, 5);
                call(method, "lock", "(JJZ)V");
            }
            case "captureLockMissed" -> {
                if ("(JJ)V".equals(descriptor)) {
                    method.visitVarInsn(LLOAD, 1);
                    method.visitVarInsn(LLOAD, 3);
                    call(method, "timeout", "(JJ)V");
                } else if (legacyTimeout) {
                    method.visitVarInsn(LLOAD, 1);
                    call(method, "legacyTimeout", "(J)V");
                }
            }
            case "recordStage" -> {
                method.visitVarInsn(ALOAD, 1);
                method.visitVarInsn(LLOAD, 2);
                call(method, "stage", "(Ljava/lang/Object;J)V");
            }
            case "planPixels" -> {
                method.visitVarInsn(LLOAD, 1);
                call(method, "plan", "(J)V");
            }
            case "decodedRectangle" -> {
                if ("(IJJJJJII)V".equals(descriptor)) {
                    method.visitVarInsn(LLOAD, 8);
                    method.visitVarInsn(LLOAD, 10);
                    call(method, "decoded", "(JJ)V");
                }
            }
            case "recordPixelCopy" -> measureLong(method, "copy", 3);
            case "capturePixels" -> measureLong(method, "copy", 8);
            case "applied" -> measureLong(method, "apply", 1);
            case "inputStarted", "inputSent" -> measureLong(method, name, 1);
            case "presentationAttempt" -> {
                method.visitVarInsn(LLOAD, 2);
                method.visitVarInsn(LLOAD, 4);
                method.visitVarInsn(LLOAD, 6);
                call(method, "presentation", "(JJJ)V");
            }
            default -> { }
        }
    }

    private static void measureLong(MethodVisitor method, String name, int index) {
        method.visitVarInsn(LLOAD, index);
        call(method, name, "(J)V");
    }

    private static void call(MethodVisitor method, String name, String descriptor) {
        method.visitMethodInsn(INVOKESTATIC, "StageTiming", name, descriptor, false);
    }
}
