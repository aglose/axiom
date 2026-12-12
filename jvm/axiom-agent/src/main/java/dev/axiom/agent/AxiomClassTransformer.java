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
 *   <li>Marks where values are computed once and read by later tests: static initializers,
 *       {@code kotlin.Lazy} reads, and static fields written outside a static initializer
 *       (see {@link AxiomProbes}).</li>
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
        "kotlin/", "kotlinx/", "org/jetbrains/kotlin/", "_COROUTINE/", // the last: kotlinx.coroutines' stack-trace frames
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
            if (loader != null && loader == ClassLoader.getPlatformClassLoader()) {
                return null; // a JDK module outside java.* (org.jcp.xml.dsig, ...): never the repository's code
            }
            boolean inRobolectricSandbox = loader != null
                    && loader.getClass().getName().contains("SandboxClassLoader");
            return instrumentAppClass(className, classfileBuffer, inRobolectricSandbox, loader);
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

    private byte[] instrumentAppClass(String className, byte[] bytecode, boolean inRobolectricSandbox, ClassLoader loader) {
        ClassReader cr = new ClassReader(bytecode);
        java.util.Set<String> ownStaticFields = staticFieldsOf(cr);
        if ((cr.getAccess() & Opcodes.ACC_INTERFACE) != 0 && (cr.getAccess() & Opcodes.ACC_ABSTRACT) != 0) {
            // Still instrument default methods / companion static methods on interfaces below.
        }
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        int hierarchyAtomId = AxiomProbes.registerAtom("H:" + className);
        registerSupers(hierarchyAtomId, cr);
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

                // Compose Multiplatform generated resource accessor (e.g. String0Kt.getUptime_load_failed),
                // and the generated code that builds the resource the first time it is read
                // (`uptime_load_failed_delegate$lambda$0`, `init_uptime_load_failed`). That code is
                // offsets into the compiled resource files, which move when any other string is
                // edited; what a reader depends on is the key, hashed from the XML in every locale.
                String composeResKey = !isRoboBody && isComposeResClass && descriptor.endsWith("Resource;")
                        ? composeResourceKey(name) : null;
                if (composeResKey != null && !isComposeAccessor(name) && !isComposeStringResource(descriptor)) {
                    // A drawable's or font's initializer lists its variants (densities, themes, paths):
                    // no R:compose atom is hashed for them, so its own M: probe stays the witness
                    composeResKey = null;
                }
                if (composeResKey != null) {
                    String resAtom = "R:compose:" + composeResKey;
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

                        @Override
                        public void visitMethodInsn(
                                int opcode, String owner, String mName, String mDesc, boolean isInterface) {
                            if (isLazyGetValue(opcode, owner, mName, mDesc)) {
                                // The resource object is built by library code the first time only
                                lazyRead(mv, () -> super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface));
                            } else {
                                super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface);
                            }
                        }
                    };
                }

                if (isComposeResClass && ("<clinit>".equals(name) || "<init>".equals(name))) {
                    // Creates the lazies above, one per key, and the `Res.string` namespace objects:
                    // nothing a reader of one key depends on
                    return mv;
                }

                int methodAtomId = isRoboBody ? -1 : AxiomProbes.registerAtom("M:" + className + "#" + name + descriptor);
                // Record H:<className> on every non-trampoline method entry so even when <clinit> or
                // fixture construction ran during an earlier test in the same JVM, this test still
                // records a witness on H:<className> (which folds <clinit> + vtable + static fields).
                boolean recordHierarchy = !isRoboBody;
                boolean isClinit = "<clinit>".equals(name);
                // Robolectric moves the body of <clinit> to this method and calls it from <clinit>
                boolean isStaticInit = isClinit || "__staticInitializer__".equals(name);

                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        if (isClinit) {
                            // What the initializer runs is what every later reader of this
                            // class's static state depends on
                            mv.visitLdcInsn(hierarchyAtomId);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "enterInit", "(I)V", false);
                        }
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
                    public void visitInsn(int opcode) {
                        if (isClinit && opcode == Opcodes.RETURN) {
                            mv.visitLdcInsn(hierarchyAtomId);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "exitInit", "(I)V", false);
                        }
                        super.visitInsn(opcode);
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
                            // The probe is per field: it counts as a use of the class (H:<owner>), and
                            // tells whose value was read if the field is written outside <clinit>.
                            // Keyed by the class that declares the field, which `Sub.FIELD` does not name.
                            String declaring = staticFieldOwner(owner, fName, loader, className, ownStaticFields);
                            mv.visitLdcInsn(AxiomProbes.registerStaticField(declaring, fName, shouldInstrument(declaring)));
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "hit", "(I)V", false);
                        }
                        // A static written outside <clinit> is state one test can leave for the next, and
                        // so is one an initializer writes into another class. Writes to the
                        // initializer's own class are what H:<class> stands for. `$`-prefixed fields
                        // are compiler and coverage bookkeeping ($jacocoData).
                        if (opcode == Opcodes.PUTSTATIC && !fName.startsWith("$")) {
                            String declaring = shouldInstrument(owner)
                                    ? staticFieldOwner(owner, fName, loader, className, ownStaticFields) : owner;
                            if (!isStaticInit || !declaring.equals(className)) {
                                mv.visitLdcInsn(AxiomProbes.registerStaticField(declaring, fName, shouldInstrument(declaring)));
                                mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "staticWrite", "(I)V", false);
                            }
                        }
                        super.visitFieldInsn(opcode, owner, fName, fDesc);
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String mName, String mDesc, boolean isInterface) {
                        // Soundness Trap #4: dynamic reflection, classpath resources and file reads.
                        // Where the looked-up name or path is on the operand stack in a shape we can
                        // copy, record it as an exact lookup; everything else stays a blanket taint.
                        if (isLazyGetValue(opcode, owner, mName, mDesc)) {
                            lazyRead(mv, () -> super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface));
                            return;
                        }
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

    /** Declaring class of a static field, by owner and name; see {@link #staticFieldOwner}. */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> FIELD_OWNERS = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The class that declares static field {@code name} as {@code GETSTATIC/PUTSTATIC owner.name}
     * resolves it (JVMS 5.4.3.2: the class, its superinterfaces, then its superclass), so that
     * {@code Sub.FIELD} and {@code Base.FIELD} are one field. Read from the class files, without
     * loading anything; {@code owner} when a class file cannot be read.
     */
    static String staticFieldOwner(String owner, String name, ClassLoader loader, String current, java.util.Set<String> currentStatics) {
        if (owner.equals(current)) {
            if (currentStatics.contains(name)) return owner;
        }
        String key = owner + "#" + name;
        String cached = FIELD_OWNERS.get(key);
        if (cached != null) return cached;
        String found = resolveField(owner, name, loader, 0);
        String result = found != null ? found : owner;
        FIELD_OWNERS.put(key, result);
        return result;
    }

    private static String resolveField(String cls, String name, ClassLoader loader, int depth) {
        if (cls == null || depth > 32) return null;
        ClassReader cr = readClass(cls, loader);
        if (cr == null) return null;
        java.util.Set<String> fields = new java.util.HashSet<>();
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.FieldVisitor visitField(int access, String n, String d, String sig, Object value) {
                fields.add(n);
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (fields.contains(name)) return cls;
        for (String iface : cr.getInterfaces()) {
            String r = resolveField(iface, name, loader, depth + 1);
            if (r != null) return r;
        }
        return resolveField(cr.getSuperName(), name, loader, depth + 1);
    }

    private static ClassReader readClass(String internalName, ClassLoader loader) {
        String resource = internalName + ".class";
        try (java.io.InputStream in = loader != null
                ? loader.getResourceAsStream(resource) : ClassLoader.getSystemResourceAsStream(resource)) {
            return in == null ? null : new ClassReader(in.readAllBytes());
        } catch (Throwable t) {
            return null;
        }
    }

    private static java.util.Set<String> staticFieldsOf(ClassReader cr) {
        java.util.Set<String> out = new java.util.HashSet<>();
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.FieldVisitor visitField(int access, String n, String d, String sig, Object value) {
                if ((access & Opcodes.ACC_STATIC) != 0) out.add(n);
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return out;
    }

    static boolean isLazyGetValue(int opcode, String owner, String name, String desc) {
        return opcode == Opcodes.INVOKEINTERFACE
                && "kotlin/Lazy".equals(owner)
                && "getValue".equals(name)
                && "()Ljava/lang/Object;".equals(desc);
    }

    /**
     * Brackets {@code lazy.getValue()} (`by lazy`): the first read runs the initializer, later
     * reads, in later tests, only get its value. Stack: lazy -> value, with the token of the
     * capture the first read opened kept underneath across the call.
     */
    private static void lazyRead(MethodVisitor mv, Runnable getValue) {
        mv.visitInsn(Opcodes.DUP);
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "kotlin/Lazy", "isInitialized", "()Z", true);
        mv.visitLdcInsn(AxiomProbes.registerLazySite());
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "lazyRead", "(Ljava/lang/Object;ZI)I", false);
        mv.visitInsn(Opcodes.SWAP);
        getValue.run();
        mv.visitInsn(Opcodes.SWAP);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "lazyDone", "(I)V", false);
    }

    /** A use of a class is a use of what it inherits static state and dispatch from. */
    private void registerSupers(int hierarchyAtomId, ClassReader cr) {
        List<String> supers = new java.util.ArrayList<>();
        if (cr.getSuperName() != null) supers.add(cr.getSuperName());
        supers.addAll(java.util.Arrays.asList(cr.getInterfaces()));
        supers.removeIf(s -> !shouldInstrument(s));
        if (supers.isEmpty()) return;
        int[] ids = new int[supers.size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = AxiomProbes.registerAtom("H:" + supers.get(i));
        }
        AxiomProbes.registerSupers(hierarchyAtomId, ids);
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

    /**
     * The resource key a method of a generated Compose resource class stands for, or null:
     * {@code getFoo_bar} (the accessor), {@code foo_bar_delegate$lambda$0} (the initializer of
     * its lazy) and {@code init_foo_bar} (the same in newer generators) all give {@code foo_bar}.
     */
    static String composeResourceKey(String methodName) {
        // First: the initializer of a key that starts with "get" (get_started_delegate$lambda$0)
        int delegate = methodName.indexOf("_delegate$lambda$");
        if (delegate > 0) {
            return methodName.substring(0, delegate);
        }
        if (methodName.startsWith("get") && methodName.length() > 3) {
            return toSnakeResourceKey(methodName.substring(3));
        }
        if (methodName.startsWith("init_") && methodName.length() > 5) {
            return methodName.substring(5);
        }
        return null;
    }

    /** The accessor of a key ({@code getFoo_bar}), not the code that builds its resource. */
    static boolean isComposeAccessor(String methodName) {
        return methodName.startsWith("get") && methodName.indexOf("_delegate$lambda$") < 0;
    }

    /** Resources whose value is text, hashed per key from the XML in every locale ({@code R:compose:<key>}). */
    static boolean isComposeStringResource(String descriptor) {
        return descriptor.endsWith("StringResource;") || descriptor.endsWith("StringArrayResource;");
    }

    static String toSnakeResourceKey(String getterSuffix) {
        if (getterSuffix.isEmpty()) return getterSuffix;
        return Character.toLowerCase(getterSuffix.charAt(0)) + getterSuffix.substring(1);
    }
}
