package dev.axiom.agent;

import dev.axiom.boot.AxiomProbes;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Low-overhead ASM bytecode transformer that:
 * <ol>
 *   <li>Hooks JUnit 4 {@code RunNotifier} automatically so zero test-code changes are needed.</li>
 *   <li>Injects sticky member ({@code M:}) and hierarchy/vtable ({@code H:}) probes into app bytecode.</li>
 *   <li>Replaces monolithic Compose/Android resource accessor hits with key-level ({@code R:}) witnesses.</li>
 * </ol>
 *
 * <p>Uses {@link ClassWriter#COMPUTE_MAXS} (never {@code COMPUTE_FRAMES}) because single-int
 * probe calls at method entry never alter stack map frames and avoid classloading cycles.
 */
public final class AxiomClassTransformer implements ClassFileTransformer {

    private static final String PROBES_OWNER = "dev/axiom/boot/AxiomProbes";
    private static final String JUNIT4_BRIDGE_OWNER = "dev/axiom/agent/AxiomJUnit4Bridge";

    private static final String[] IGNORED_PREFIXES = {
        "java/", "javax/", "sun/", "jdk/", "com/sun/",
        "dev/axiom/", "org/objectweb/asm/",
        "org/gradle/", "worker/org/gradle/",
        "org/junit/", "junit/",
        "kotlin/", "kotlinx/", "org/jetbrains/kotlin/",
        "org/robolectric/", "net/bytebuddy/", "io/mockk/", "org/mockito/",
        "androidx/test/", "com/android/tools/", "org/hamcrest/",
        "org/slf4j/", "ch/qos/logback/"
    };

    private final List<String> includePrefixes;
    private final boolean debug;

    public AxiomClassTransformer(List<String> includePrefixes, boolean debug) {
        this.includePrefixes = includePrefixes;
        this.debug = debug;
    }

    @Override
    public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (className == null || classfileBuffer == null) {
            return null;
        }
        try {
            if ("org/junit/runner/notification/RunNotifier".equals(className)) {
                return instrumentJUnit4RunNotifier(classfileBuffer);
            }
            if ("org/robolectric/internal/bytecode/InstrumentationConfiguration$Builder".equals(className)) {
                return instrumentRobolectricConfigBuilder(classfileBuffer);
            }
            if (!shouldInstrument(className)) {
                return null;
            }
            boolean inRobolectricSandbox = loader != null
                    && loader.getClass().getName().contains("SandboxClassLoader");
            return instrumentAppClass(className, classfileBuffer, inRobolectricSandbox);
        } catch (Throwable t) {
            if (debug) {
                System.err.println("[axiom] Skipping transform of " + className + ": " + t);
            }
            return null;
        }
    }

    private boolean shouldInstrument(String className) {
        for (String ignored : IGNORED_PREFIXES) {
            if (className.startsWith(ignored)) {
                return false;
            }
        }
        if (className.contains("$$Lambda") || className.contains("$MockitoMock$") || className.contains("$Subclass")) {
            return false;
        }
        if (!includePrefixes.isEmpty()) {
            for (String prefix : includePrefixes) {
                if (className.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    private byte[] instrumentAppClass(String className, byte[] bytecode, boolean inRobolectricSandbox) {
        ClassReader cr = new ClassReader(bytecode);
        if ((cr.getAccess() & Opcodes.ACC_INTERFACE) != 0 && (cr.getAccess() & Opcodes.ACC_ABSTRACT) != 0) {
            // Still instrument default methods / companion static methods on interfaces below.
        }
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        int hierarchyAtomId = AxiomProbes.registerAtom("H:" + className);
        int roboSandboxAtomId = inRobolectricSandbox ? AxiomProbes.registerAtom("ENV:robolectric") : -1;
        boolean isComposeResClass = isComposeResourceAccessorClass(className);

        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(
                    int access,
                    String name,
                    String descriptor,
                    String signature,
                    String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                    return mv;
                }
                // Robolectric renames instrumented bodies to `$$robo$$*` / `__robo_*` and keeps the
                // original canonical method name as an invokedynamic trampoline. Skip M: entry probe on
                // synthetic trampolines (so atoms match un-instrumented .class files) while STILL scanning
                // their body instructions for R$* resource reads, PUTSTATIC writes, and reflection taints!
                boolean isRoboBody = name.startsWith("$$robo$$") || name.startsWith("__robo_");

                // Compose Multiplatform generated resource accessor (e.g. String0Kt.getUptime_load_failed)
                if (!isRoboBody && isComposeResClass && name.startsWith("get") && descriptor.endsWith("Resource;")) {
                    String resKey = toSnakeResourceKey(name.substring(3));
                    String resAtom = "R:compose:" + resKey;
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            mv.visitLdcInsn(resAtom);
                            mv.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    PROBES_OWNER,
                                    "recordResourceKey",
                                    "(Ljava/lang/String;)V",
                                    false);
                        }
                    };
                }

                int methodAtomId = isRoboBody ? -1 : AxiomProbes.registerAtom("M:" + className + "#" + name + descriptor);
                // Record H:<className> on every non-trampoline method entry so even when <clinit> or
                // fixture construction ran during an earlier test in the same JVM, this test still
                // records a witness on H:<className> (which folds <clinit> + vtable + static fields).
                boolean recordHierarchy = !isRoboBody;
                boolean isClinit = "<clinit>".equals(name);

                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        if (methodAtomId >= 0) {
                            mv.visitLdcInsn(methodAtomId);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "hit", "(I)V", false);
                        }
                        if (recordHierarchy) {
                            mv.visitLdcInsn(hierarchyAtomId);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "hitHierarchy", "(I)V", false);
                            if (roboSandboxAtomId >= 0) {
                                mv.visitLdcInsn(roboSandboxAtomId);
                                mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "hit", "(I)V", false);
                            }
                        }
                    }

                    @Override
                    public void visitFieldInsn(int opcode, String owner, String fName, String fDesc) {
                        // Track Android R$string / R$plurals / R$array static reads at key granularity
                        if (opcode == Opcodes.GETSTATIC && isAndroidRClass(owner)) {
                            String resType = owner.substring(owner.lastIndexOf('$') + 1);
                            mv.visitLdcInsn("R:android:" + resType + ":" + fName);
                            mv.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    PROBES_OWNER,
                                    "recordResourceKey",
                                    "(Ljava/lang/String;)V",
                                    false);
                        } else if (opcode == Opcodes.GETSTATIC && shouldInstrument(owner)) {
                            // Reading a static field of an app class depends on its <clinit> & static
                            // initializer even if <clinit> already executed in an earlier test in this JVM.
                            int ownerHierarchyId = AxiomProbes.registerAtom("H:" + owner);
                            mv.visitLdcInsn(ownerHierarchyId);
                            mv.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    PROBES_OWNER,
                                    "hitHierarchy",
                                    "(I)V",
                                    false);
                        }
                        // Track mutable static writes outside <clinit> for hermeticity leak detection
                        if (opcode == Opcodes.PUTSTATIC && !isClinit && !fName.startsWith("$")) {
                            mv.visitLdcInsn(owner + "#" + fName);
                            mv.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    PROBES_OWNER,
                                    "recordStaticWrite",
                                    "(Ljava/lang/String;)V",
                                    false);
                        }
                        super.visitFieldInsn(opcode, owner, fName, fDesc);
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String mName, String mDesc, boolean isInterface) {
                        // Soundness Trap #4: dynamic reflection, classpath resources and file reads.
                        // Where the looked-up name or path is on the operand stack in a shape we can
                        // copy, record it as an exact lookup; everything else stays a blanket taint.
                        String site = className + "#" + name;
                        boolean isLoaderOwner = "java/lang/ClassLoader".equals(owner) || "java/lang/Class".equals(owner);
                        if ("java/lang/Class".equals(owner) && "forName".equals(mName)) {
                            if ("(Ljava/lang/String;)Ljava/lang/Class;".equals(mDesc)) {
                                mv.visitInsn(Opcodes.DUP);
                                lookupCall("recordClassLookup", "(Ljava/lang/String;Ljava/lang/String;)V", site);
                            } else {
                                taint("REFLECTION_CLASS_FOR_NAME:" + site);
                            }
                        } else if ("java/util/ServiceLoader".equals(owner) && "load".equals(mName)) {
                            if ("(Ljava/lang/Class;)Ljava/util/ServiceLoader;".equals(mDesc)) {
                                mv.visitInsn(Opcodes.DUP); // service
                                lookupCall("recordServiceLookup", "(Ljava/lang/Class;Ljava/lang/String;)V", site);
                            } else if ("(Ljava/lang/Class;Ljava/lang/ClassLoader;)Ljava/util/ServiceLoader;".equals(mDesc)) {
                                mv.visitInsn(Opcodes.DUP2); // service, loader
                                lookupCall("recordServiceLookup",
                                        "(Ljava/lang/Class;Ljava/lang/ClassLoader;Ljava/lang/String;)V", site);
                            } else {
                                // load(ModuleLayer, Class): providers come from module descriptors
                                taint("REFLECTION_SERVICE_LOADER:" + site);
                            }
                        } else if (isLoaderOwner
                                && ("getResource".equals(mName)
                                        || "getResources".equals(mName)
                                        || "getResourceAsStream".equals(mName))) {
                            if (opcode == Opcodes.INVOKEVIRTUAL && mDesc.startsWith("(Ljava/lang/String;)")) {
                                mv.visitInsn(Opcodes.DUP2); // receiver, name
                                mv.visitInsn("getResources".equals(mName) ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                                lookupCall("recordResourceLookup",
                                        "(Ljava/lang/Object;Ljava/lang/String;ZLjava/lang/String;)V", site);
                            } else {
                                taint("CLASSPATH_RESOURCE_LOOKUP:" + site);
                            }
                        } else if ("java/lang/ClassLoader".equals(owner)
                                && opcode == Opcodes.INVOKESTATIC
                                && ("getSystemResource".equals(mName)
                                        || "getSystemResources".equals(mName)
                                        || "getSystemResourceAsStream".equals(mName))
                                && mDesc.startsWith("(Ljava/lang/String;)")) {
                            mv.visitInsn(Opcodes.DUP); // name, name
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            mv.visitInsn(Opcodes.SWAP); // name, null (system loader), name
                            mv.visitInsn("getSystemResources".equals(mName) ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                            lookupCall("recordResourceLookup",
                                    "(Ljava/lang/Object;Ljava/lang/String;ZLjava/lang/String;)V", site);
                        } else if ("java/lang/System".equals(owner) && "getenv".equals(mName)) {
                            taint("ENV_VAR_LOOKUP:" + site);
                        } else if (isFileReadCall(owner, mName)) {
                            // The file is always the first argument; copy it from under the rest
                            int extraArgs = referenceOrIntArgCount(mDesc) - 1;
                            if (extraArgs == 0) {
                                mv.visitInsn(Opcodes.DUP);
                                lookupCall("recordFileRead", "(Ljava/lang/Object;Ljava/lang/String;)V", site);
                            } else if (extraArgs == 1) {
                                mv.visitInsn(Opcodes.DUP2);
                                mv.visitInsn(Opcodes.POP);
                                lookupCall("recordFileRead", "(Ljava/lang/Object;Ljava/lang/String;)V", site);
                            } else if (extraArgs == 3) {
                                // Kotlin `readText$default(file, charset, mask, marker)`
                                mv.visitInsn(Opcodes.DUP2_X2); // m k f c m k
                                mv.visitInsn(Opcodes.POP2);    // m k f c
                                mv.visitInsn(Opcodes.DUP2_X2); // f c m k f c
                                mv.visitInsn(Opcodes.POP);     // f c m k f
                                lookupCall("recordFileRead", "(Ljava/lang/Object;Ljava/lang/String;)V", site);
                            } else {
                                taint("FILESYSTEM_READ:" + site);
                            }
                        }
                        super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface);
                    }

                    private void taint(String reason) {
                        mv.visitLdcInsn(reason);
                        mv.visitMethodInsn(
                                Opcodes.INVOKESTATIC, PROBES_OWNER, "recordTaint", "(Ljava/lang/String;)V", false);
                    }

                    /** Calls a lookup probe whose last parameter is the call site; its other arguments are already on the stack. */
                    private void lookupCall(String probe, String probeDesc, String site) {
                        mv.visitLdcInsn(site);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, probe, probeDesc, false);
                    }
                };
            }
        };

        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    /** JDK and Kotlin stdlib calls that open a file for reading, with the file as first argument. */
    private static boolean isFileReadCall(String owner, String mName) {
        if ("java/nio/file/Files".equals(owner)) {
            return "readString".equals(mName)
                    || "readAllBytes".equals(mName)
                    || "readAllLines".equals(mName)
                    || "newInputStream".equals(mName)
                    || "newBufferedReader".equals(mName)
                    || "lines".equals(mName);
        }
        if ("java/io/FileInputStream".equals(owner) || "java/io/FileReader".equals(owner)) {
            return "<init>".equals(mName);
        }
        // `File.readText()` & co. are not inline: the FileInputStream is opened inside kotlin-stdlib,
        // which is never instrumented, so the read has to be caught at the caller
        if ("kotlin/io/FilesKt".equals(owner)) {
            return "readText".equals(mName) || "readText$default".equals(mName)
                    || "readBytes".equals(mName)
                    || "readLines".equals(mName) || "readLines$default".equals(mName);
        }
        return false;
    }

    /**
     * Number of arguments in {@code desc} if every one of them takes a single stack slot
     * (references and ints), else -1. Only such calls can have their first argument copied
     * with the DUP family.
     */
    static int referenceOrIntArgCount(String desc) {
        int count = 0;
        for (org.objectweb.asm.Type t : org.objectweb.asm.Type.getArgumentTypes(desc)) {
            if (t.getSize() != 1) return -1;
            count++;
        }
        return count;
    }

    /**
     * Hooks JUnit 4's {@code RunNotifier} so every JUnit 4 / kotlin.test / Robolectric test
     * automatically opens and closes its Axiom witness window with zero build-file edits.
     */
    private byte[] instrumentJUnit4RunNotifier(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(
                    int access,
                    String name,
                    String descriptor,
                    String signature,
                    String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("fireTestStarted".equals(name) && "(Lorg/junit/runner/Description;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    JUNIT4_BRIDGE_OWNER,
                                    "onTestStarted",
                                    "(Ljava/lang/Object;)V",
                                    false);
                        }
                    };
                }
                if ("fireTestFailure".equals(name) && "(Lorg/junit/runner/notification/Failure;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    JUNIT4_BRIDGE_OWNER,
                                    "onTestFailure",
                                    "(Ljava/lang/Object;)V",
                                    false);
                        }
                    };
                }
                if ("fireTestFinished".equals(name) && "(Lorg/junit/runner/Description;)V".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            mv.visitVarInsn(Opcodes.ALOAD, 1);
                            mv.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    JUNIT4_BRIDGE_OWNER,
                                    "onTestFinished",
                                    "(Ljava/lang/Object;)V",
                                    false);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    /**
     * Hooks Robolectric's {@code InstrumentationConfiguration$Builder.build()} so Robolectric's
     * {@code SandboxClassLoader} NEVER acquires or instruments {@code dev.axiom.*} classes.
     * Works across Robolectric 4.x with zero compile-time dependency or user configuration.
     */
    private byte[] instrumentRobolectricConfigBuilder(byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(
                    int access,
                    String name,
                    String descriptor,
                    String signature,
                    String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("build".equals(name)
                        && "()Lorg/robolectric/internal/bytecode/InstrumentationConfiguration;".equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            // this.doNotAcquirePackage("dev.axiom.");
                            mv.visitVarInsn(Opcodes.ALOAD, 0);
                            mv.visitLdcInsn("dev.axiom.");
                            mv.visitMethodInsn(
                                    Opcodes.INVOKEVIRTUAL,
                                    "org/robolectric/internal/bytecode/InstrumentationConfiguration$Builder",
                                    "doNotAcquirePackage",
                                    "(Ljava/lang/String;)Lorg/robolectric/internal/bytecode/InstrumentationConfiguration$Builder;",
                                    false);
                            mv.visitInsn(Opcodes.POP);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    static boolean isComposeResourceAccessorClass(String internalName) {
        return internalName.contains("/generated/resources/");
    }

    static boolean isAndroidRClass(String internalName) {
        return internalName.contains("/R$");
    }

    static String toSnakeResourceKey(String getterSuffix) {
        if (getterSuffix.isEmpty()) return getterSuffix;
        return Character.toLowerCase(getterSuffix.charAt(0)) + getterSuffix.substring(1);
    }
}
