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
        "org/jacoco/", "com/vladium/emma/rt/",
        "org/gradle/", "worker/org/gradle/", "org/apache/maven/surefire/",
        "org/junit/", "junit/",
        "kotlin/", "kotlinx/", "org/jetbrains/kotlin/", "_COROUTINE/", // the last: kotlinx.coroutines' stack-trace frames
        "org/robolectric/", "net/bytebuddy/", "io/mockk/", "org/mockito/",
        "androidx/test/", "com/android/tools/", "org/hamcrest/",
        "org/slf4j/", "ch/qos/logback/",
        "org/testng/", "org/spockframework/", "spock/",
        // Not Kotest's matchers and extensions, which read files and the environment for a test
        "io/kotest/core/", "io/kotest/engine/", "io/kotest/runner/", "io/kotest/framework/", "io/kotest/common/",
        "io/kotest/mpp/",
        // How Groovy finds the method to call. Its helpers that read files for a test are elsewhere
        "org/codehaus/groovy/reflection/", "org/codehaus/groovy/vmplugin/",
        // Only what looks for extension modules: what loads their classes says which ones Groovy calls can end in
        "org/codehaus/groovy/runtime/m12n/ExtensionModuleScanner",
        "org/codehaus/groovy/runtime/callsite/", "groovy/lang/GroovyClassLoader",
        // Kotest 5 looks for test classes with it in every run. A call from other code is a taint, see isClassGraph
        "io/github/classgraph/", "nonapi/io/github/classgraph/"
    };

    private final List<String> includePrefixes;
    private final boolean debug;
    /** {@code ENV:<env>}, recorded by every instrumented method; null: Robolectric's sandbox alone records one. */
    private final String environmentAtom;
    /** Finds classes of downloaded artifacts, which need no {@code M:}/{@code H:} probes; null: probe every class. */
    private final ExternalCode external;
    /** With {@link #external}: classes seen that may be the repository's, and types library classes refer to. */
    private final java.util.Set<String> ownClasses = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Classes of the repository whose loading was seen, and those with tests in them. */
    private final java.util.Set<String> loadedClasses = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Map<String, Boolean> withTests = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> testClasses = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> namedByLibraries = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public AxiomClassTransformer(List<String> includePrefixes, boolean debug) {
        this(includePrefixes, debug, null, null);
    }

    /** @param env {@code android} when the tests run a packaged app ({@code ENV:android}); null otherwise */
    public AxiomClassTransformer(List<String> includePrefixes, boolean debug, String env) {
        this(includePrefixes, debug, env, null);
    }

    /** @param external see {@link ExternalCode}; only for captures whose witnesses are cumulative */
    public AxiomClassTransformer(List<String> includePrefixes, boolean debug, String env, ExternalCode external) {
        this.external = external;
        this.includePrefixes = includePrefixes;
        this.debug = debug;
        this.environmentAtom = env == null || env.isBlank() ? null : "ENV:" + env.trim();
    }

    @Override
    public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (className != null && className.startsWith("com/tngtech/archunit/")) {
            AxiomProbes.archUnitLoaded();
        }
        if (className == null || classfileBuffer == null) {
            return null;
        }
        GroovyCalls.sawClass(className);
        ExternalCode.Origin origin = ExternalCode.Origin.UNKNOWN;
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
            origin = isKotlinFileHelper(className) ? ExternalCode.Origin.LIBRARY
                    : external == null || isComposeResourceAccessorClass(className)
                    ? ExternalCode.Origin.UNKNOWN : external.originOf(loader, className, protectionDomain);
            if (origin == ExternalCode.Origin.UNKNOWN) sawClass(className);
            ClassReader cr = new ClassReader(classfileBuffer);
            if (GroovyCalls.isMadeByGroovy(cr)) origin = ExternalCode.Origin.LIBRARY; // a call to `Table.value`, in `Table$value`
            if (external != null) noteUsesByLibraries(className, cr, origin);
            if (origin != ExternalCode.Origin.UNKNOWN && !needsLookupProbes(cr, loader, origin)) {
                return null;
            }
            return instrumentAppClass(className, cr, inRobolectricSandbox, loader, origin);
        } catch (Throwable t) {
            if (origin == ExternalCode.Origin.UNKNOWN) sawClass(className);
            // Without probes nothing says what this class does. A proxy the JDK made holds no code of the
            // repository, and Android's own classes are trusted like the JDK's
            if (origin == ExternalCode.Origin.ANDROID_FRAMEWORK || isJdkProxy(className)) {
                if (debug) System.err.println("[axiom] No probes in " + className + ": " + t);
                return null;
            }
            String reason = t instanceof org.objectweb.asm.MethodTooLargeException large
                    ? "method " + large.getMethodName() + " is too large to add probes to" : String.valueOf(t);
            AxiomProbes.transformFailed(className, reason);
            System.err.println("[axiom] Could not add probes to " + className.replace('/', '.') + ": " + reason
                    + ". The tests that run after it was loaded, in the same JVM, will always run. "
                    + (t instanceof org.objectweb.asm.MethodTooLargeException
                            ? "Split the method to change that." : "Please report this with the class file."));
            return null;
        }
    }

    /** Lists a class as loaded in this JVM, unless a change to it selects every test anyway. */
    void sawClass(String className) {
        if (!shouldInstrument(className)) return;
        AxiomProbes.classSeen(className);
        if (className.endsWith("$-CC")) AxiomProbes.classSeen(className.substring(0, className.length() - 4));
    }

    /** A class made by {@code java.lang.reflect.Proxy}: in the package of its interface if that is not public. */
    private static boolean isJdkProxy(String className) {
        String name = className.substring(className.lastIndexOf('/') + 1);
        return name.startsWith("$Proxy") && name.length() > 6 && name.chars().skip(6).allMatch(Character::isDigit);
    }

    /**
     * Where the Kotlin standard library opens, copies and lists files ({@code File.copyTo},
     * {@code Path.listDirectoryEntries}). A caller's bytecode does not always have the file within
     * reach of a probe, and this code is only a few classes.
     */
    private static boolean isKotlinFileHelper(String className) {
        return className.startsWith("kotlin/io/FilesKt__") || className.startsWith("kotlin/io/FileTreeWalk")
                || className.startsWith("kotlin/io/path/");
    }

    private boolean shouldInstrument(String className) {
        if (isKotlinFileHelper(className)) return includePrefixes.isEmpty();
        for (String ignored : IGNORED_PREFIXES) {
            if (className.startsWith(ignored)) {
                return className.startsWith("org/spockframework/mock/"); // makes proxies of the repository's types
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

    private static final AxiomClassTransformer DEFAULTS = new AxiomClassTransformer(List.of(), false);

    /**
     * Whether an {@code M:}, {@code F:} or {@code H:} atom belongs to a class that never gets probes because of its
     * name. A repository can have such a class (its own {@code org.mockito.configuration.MockitoConfiguration}, or
     * all of Mockito), and then no witness names it: a change to it says nothing about who depends on it.
     * So does a class that starts or stops to be one that Kotest applies to every spec.
     */
    public static boolean isNeverRecorded(String atom) {
        if (atom.startsWith(dev.axiom.hash.AxiomCanonicalHasher.SCANNED_PREFIX)) return true;
        if (!atom.startsWith("M:") && !atom.startsWith("F:") && !atom.startsWith("H:")) return false;
        int member = atom.indexOf('#');
        return !DEFAULTS.shouldInstrument(atom.substring(2, member < 0 ? atom.length() : member));
    }

    /**
     * A library class can extend or implement a type of the repository (a plugin compiled against
     * its published API), or read a static field of one. It has no probes to say so, so the use is
     * recorded when the later of the two classes loads: {@code H:} of the repository's class, for
     * the open test and, as witnesses are cumulative, for every later one.
     */
    private void noteUsesByLibraries(String className, ClassReader cr, ExternalCode.Origin origin) {
        if (origin == ExternalCode.Origin.UNKNOWN) {
            ownClasses.add(className);
            if (namedByLibraries.contains(className)) AxiomProbes.hit(AxiomProbes.registerAtom("H:" + className));
        } else if (origin == ExternalCode.Origin.LIBRARY) {
            if (cr.getSuperName() != null) usedByLibrary(cr.getSuperName());
            for (String type : cr.getInterfaces()) usedByLibrary(type);
            char[] buf = new char[cr.getMaxStringLength()];
            for (int i = 1; i < cr.getItemCount(); i++) {
                int at = cr.getItem(i);
                if (at == 0 || cr.readByte(at - 1) != 9) continue; // Fieldref
                String owner = cr.readClass(at, buf);
                if (!className.equals(owner)) usedByLibrary(owner);
            }
        }
    }

    private void usedByLibrary(String type) {
        // Whichever of the two classes loads last sees what the other one added
        if (shouldInstrument(type) && namedByLibraries.add(type) && ownClasses.contains(type)) {
            AxiomProbes.hit(AxiomProbes.registerAtom("H:" + type));
        }
    }

    /**
     * Whether external code contains anything {@link #instrumentAppClass} would put a lookup or taint
     * probe on. Library code can reach the repository by name (a class it instantiates, a resource
     * or file it opens, an {@code R} field the app overrides), so those probes stay; a class with
     * no such reference in its constant pool is left alone, without parsing its methods.
     * Uses the same predicates as the instrumentation and errs on the side of true.
     */
    static boolean needsLookupProbes(ClassReader cr, ClassLoader loader, ExternalCode.Origin origin) {
        boolean inputs = origin != ExternalCode.Origin.ANDROID_FRAMEWORK;
        char[] buf = new char[cr.getMaxStringLength()];
        String self = cr.getClassName();
        String superName = cr.getSuperName();
        for (int i = 1; i < cr.getItemCount(); i++) {
            int at = cr.getItem(i);
            if (at == 0) continue; // second slot of a long or double
            switch (cr.readByte(at - 1)) {
                case 9 -> { // Fieldref
                    if (isAndroidRClass(cr.readClass(at, buf))) return true;
                }
                case 10, 11 -> { // Methodref, InterfaceMethodref
                    int nameAndType = cr.getItem(cr.readUnsignedShort(at + 2));
                    String owner = cr.readClass(at, buf);
                    String name = cr.readUTF8(nameAndType, buf);
                    String desc = cr.readUTF8(nameAndType + 2, buf);
                    if (inputs && (FileCall.of(owner, name, desc) != null || isProxyCreation(owner, name))) return true;
                    if (callNeedsProbe(owner, name, desc, cr.readByte(at - 1) == 11, loader, self, superName)) {
                        return true;
                    }
                }
                case 15 -> { // MethodHandle
                    int kind = cr.readByte(at);
                    int ref = cr.getItem(cr.readUnsignedShort(at + 1));
                    int nameAndType = cr.getItem(cr.readUnsignedShort(ref + 2));
                    if (isDynamicLookupHandle(new org.objectweb.asm.Handle(kind, cr.readClass(ref, buf),
                            cr.readUTF8(nameAndType, buf), cr.readUTF8(nameAndType + 2, buf), false),
                            loader, self, superName)) {
                        return true;
                    }
                }
                case 17 -> { // Dynamic constant
                    return true;
                }
                default -> { }
            }
        }
        return false;
    }

    // Inputs of a child process or native library are outside the JVM recorder. Parsers
    // can also open secondary files (entities, schemas, stylesheets) inside the JDK.
    private static boolean opaqueInput(String owner, String name) {
        return switch (owner) {
            case "java/lang/ProcessBuilder" -> name.equals("start") || name.equals("startPipeline");
            case "java/lang/Runtime" -> name.equals("exec") || name.equals("load") || name.equals("loadLibrary");
            case "java/lang/System" -> name.equals("load") || name.equals("loadLibrary");
            case "javax/imageio/ImageIO" -> name.equals("read") || name.equals("createImageInputStream");
            case "javax/xml/parsers/DocumentBuilder", "javax/xml/parsers/SAXParser", "org/xml/sax/XMLReader" ->
                    name.equals("parse");
            case "javax/xml/validation/SchemaFactory" -> name.equals("newSchema");
            case "javax/xml/transform/TransformerFactory" -> name.equals("newTransformer") || name.equals("newTemplates");
            case "javax/xml/transform/Transformer" -> name.equals("transform");
            case "javax/xml/xpath/XPath", "javax/xml/xpath/XPathExpression" ->
                    name.equals("evaluate") || name.equals("evaluateExpression");
            default -> false;
        };
    }

    /**
     * Conscrypt loads the library it has just unpacked from its own jar, which {@code TASK:} holds whole. Robolectric
     * does so in every sandbox, so without this most Robolectric tests would run for every change. No native method of
     * Conscrypt takes a path: keys and certificates come from Java as bytes, and its streams call back into Java. Its
     * fallback, {@code System.loadLibrary}, takes whatever file {@code java.library.path} leads to, and stays a taint.
     */
    private static boolean loadsConscrypt(ExternalCode.Origin origin, String site, String owner, String name) {
        return origin == ExternalCode.Origin.LIBRARY && "org/conscrypt/NativeLibraryUtil#loadLibrary".equals(site)
                && "java/lang/System".equals(owner) && "load".equals(name);
    }

    /** Over-approximates the call sites for which {@code visitMethodInsn} below emits a lookup or taint probe. */
    private static boolean callNeedsProbe(
            String owner, String name, String desc, boolean onInterface, ClassLoader loader, String self,
            String superName) {
        switch (name) {
            case "forName", "getResource", "getResourceAsStream", "loadClass", "findClass", "findSystemClass",
                    "findLoadedClass", "findResource", "findResources", "getResources", "resources",
                    "getSystemResource", "getSystemResources", "getSystemResourceAsStream",
                    "fromMethodDescriptorString", "resolveConstantDesc", "getenv", "mismatch" -> {
                return true;
            }
            case "findVirtual", "findStatic", "findSpecial", "findConstructor", "unreflect", "unreflectConstructor",
                    "bind" -> {
                if ("java/lang/invoke/MethodHandles$Lookup".equals(owner)) return true;
            }
            case "invoke" -> {
                if ("java/lang/reflect/Method".equals(owner)) return true;
            }
            case "invokeMethod" -> {
                if (isJUnitReflection(owner)) return true;
            }
            case "newInstance" -> {
                if ("java/lang/reflect/Constructor".equals(owner)) return true;
            }
            case "instantiate" -> {
                if ("java/beans/Beans".equals(owner)) return true;
            }
            case "load" -> {
                if ("java/util/ServiceLoader".equals(owner)) return true;
            }
            default -> { }
        }
        if (opaqueInput(owner, name) || isDirectArchiveLookupCall(owner, name) || isFileReadCall(owner, name)) return true;
        if (archiveMethodArity(name, desc) >= 0 && !isCommonNonArchiveInterface(owner, name)
                && (onInterface || isArchiveType(owner, loader, self, superName))) {
            return true;
        }
        if (archiveUrlCallKind(owner, name, desc, loader, self, superName) >= 0) return true;
        for (int opcode : INVOKES) {
            if (archivePathCallExtraArgs(opcode, owner, name, desc, loader, self, superName) >= 0) return true;
        }
        return false;
    }

    private static final int[] INVOKES = {
        Opcodes.INVOKEVIRTUAL, Opcodes.INVOKESPECIAL, Opcodes.INVOKESTATIC, Opcodes.INVOKEINTERFACE
    };

    /** @param origin where the class comes from: code of a downloaded artifact gets lookup and taint probes only */
    private byte[] instrumentAppClass(
            String className, ClassReader cr, boolean inRobolectricSandbox, ClassLoader loader, ExternalCode.Origin origin) {
        boolean lookupsOnly = origin != ExternalCode.Origin.UNKNOWN;
        boolean ownCode = !lookupsOnly;
        boolean kotlinFileHelper = isKotlinFileHelper(className);
        // The Android framework finds its own data in places no checkout has (/apex, /data): trusted, like the JDK
        boolean recordsInputs = origin != ExternalCode.Origin.ANDROID_FRAMEWORK;
        String superName = cr.getSuperName();
        java.util.Set<String> ownStaticFields = lookupsOnly ? java.util.Set.of() : staticFieldsOf(cr);
        if ((cr.getAccess() & Opcodes.ACC_INTERFACE) != 0 && (cr.getAccess() & Opcodes.ACC_ABSTRACT) != 0) {
            // Still instrument default methods / companion static methods on interfaces below.
        }
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        int hierarchyAtomId = lookupsOnly ? -1 : AxiomProbes.registerAtom(
                "H:" + (className.endsWith("$-CC") ? className.substring(0, className.length() - 4) : className));
        if (!lookupsOnly) {
            registerSupers(hierarchyAtomId, cr);
            // Compose resources are followed by key: the accessor class changes with every string that is added
            if (!isComposeResourceAccessorClass(className)) classLoaded(className, cr, loader, hierarchyAtomId);
        }
        int roboSandboxAtomId = environmentAtom != null ? AxiomProbes.registerAtom(environmentAtom)
                : inRobolectricSandbox ? AxiomProbes.registerAtom("ENV:robolectric") : -1;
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
                if ((access & Opcodes.ACC_SYNTHETIC) != 0 && "$jacocoInit".equals(name)) {
                    // JaCoCo runtime/offline probe-array initializer: coverage bookkeeping, not app code.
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

                int methodAtomId = isRoboBody || lookupsOnly ? -1
                        : AxiomProbes.registerAtom(compiledMethodAtom(className, name, descriptor));
                // Res.readBytes(path) and Res.getUri(path): the file named is what the caller depends on
                boolean readsResourceFile = isComposeResClass && className.endsWith("/Res")
                        && ("readBytes".equals(name) || "getUri".equals(name))
                        && descriptor.startsWith("(Ljava/lang/String;");
                // Record H:<className> on every non-trampoline method entry so even when <clinit> or
                // fixture construction ran during an earlier test in the same JVM, this test still
                // records a witness on H:<className> (which folds <clinit> + vtable + static fields).
                boolean recordHierarchy = !isRoboBody && !lookupsOnly;
                boolean isClinit = !lookupsOnly && "<clinit>".equals(name);
                // Robolectric moves the body of <clinit> to this method and calls it from <clinit>
                boolean isStaticInit = isClinit || "__staticInitializer__".equals(name);

                return new MethodVisitor(Opcodes.ASM9, mv) {
                    private boolean csvSource;

                    @Override
                    public org.objectweb.asm.AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                        // Jupiter opens CSV files before entering the test, inside framework code.
                        if (desc.equals("Lorg/junit/jupiter/params/provider/CsvFileSource;")
                                || desc.equals("Lorg/junit/jupiter/params/provider/CsvFileSources;")) csvSource = true;
                        return super.visitAnnotation(desc, visible);
                    }

                    @Override
                    public void visitCode() {
                        super.visitCode();
                        if (csvSource) taint("OPAQUE_INPUT:CsvFileSource:" + className + "#" + name);
                        if (readsResourceFile) {
                            mv.visitLdcInsn("R:compose-file:");
                            mv.visitVarInsn(Opcodes.ALOAD, (access & Opcodes.ACC_STATIC) != 0 ? 0 : 1);
                            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "concat",
                                    "(Ljava/lang/String;)Ljava/lang/String;", false);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "recordResourceFile",
                                    "(Ljava/lang/String;)V", false);
                        }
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
                        } else if (opcode == Opcodes.GETSTATIC && !lookupsOnly && !"$jacocoData".equals(fName) && shouldInstrument(owner)) {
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
                        if (opcode == Opcodes.PUTSTATIC && !lookupsOnly && !fName.startsWith("$")) {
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
                        if (!lookupsOnly && isLazyGetValue(opcode, owner, mName, mDesc)) {
                            lazyRead(mv, () -> super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface));
                            return;
                        }
                        String site = className + "#" + name;
                        if (opaqueInput(owner, mName) && !loadsConscrypt(origin, site, owner, mName)) taint("OPAQUE_INPUT:" + owner + "#" + mName + ":" + site);
                        // Kotlin's tree walks ask of every entry if it is a directory, which the listing holds
                        FileCall file = !recordsInputs || kotlinFileHelper && className.contains("TreeWalk")
                                && "isDirectory".equals(mName) ? null : FileCall.of(owner, mName, mDesc);
                        if (kotlinFileHelper && "walkFileTree".equals(mName)) {
                            fileProbe(new FileCall(FileCall.Kind.TREE, referenceOrIntArgCount(mDesc)), site);
                            super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface);
                            return;
                        } else if (file != null) {
                            fileProbe(file, site);
                        } else if (recordsInputs && isProxyCreation(owner, mName)) {
                            // Stack: ..., loader, interfaces[, handler]
                            boolean withHandler = "newProxyInstance".equals(mName);
                            mv.visitInsn(withHandler ? Opcodes.DUP2 : Opcodes.DUP);
                            if (withHandler) mv.visitInsn(Opcodes.POP);
                            lookupCall("recordProxy", "([Ljava/lang/Class;Ljava/lang/String;)V", site);
                        }
                        boolean isInstanceCall = opcode == Opcodes.INVOKEVIRTUAL
                                || opcode == Opcodes.INVOKESPECIAL
                                || opcode == Opcodes.INVOKEINTERFACE;
                        boolean isClassLoaderInstanceCandidate = isInstanceCall
                                && matchesClassLoaderInstanceDesc(mName, mDesc);
                        boolean isClassLoaderStaticCandidate = opcode == Opcodes.INVOKESTATIC
                                && matchesClassLoaderStaticDesc(mName, mDesc);
                        boolean isClassLoaderCallSite = (isClassLoaderInstanceCandidate
                                        && (opcode == Opcodes.INVOKEINTERFACE
                                                || isClassLoaderType(owner, loader, className, superName)))
                                || (isClassLoaderStaticCandidate
                                        && isClassLoaderType(owner, loader, className, superName));
                        int archiveArity = isInstanceCall ? archiveMethodArity(mName, mDesc) : -1;
                        int jarUrlKind = (opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKESPECIAL
                                        || "kotlin/io/TextStreamsKt".equals(owner))
                                ? archiveUrlCallKind(owner, mName, mDesc, loader, className, superName) : -1;
                        if ("java/lang/Class".equals(owner) && "forName".equals(mName)) {
                            if ("(Ljava/lang/String;)Ljava/lang/Class;".equals(mDesc)) {
                                mv.visitInsn(Opcodes.DUP);
                                lookupCall("recordClassLookup", "(Ljava/lang/String;Ljava/lang/String;)V", site);
                            } else if ("(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;".equals(mDesc)) {
                                // Stack: ..., name, initialize, loader (all category-1). Copy the name
                                mv.visitInsn(Opcodes.DUP2_X1); // init, loader, name, init, loader
                                mv.visitInsn(Opcodes.POP2);    // init, loader, name
                                mv.visitInsn(Opcodes.DUP);     // init, loader, name, name
                                lookupCall("recordClassLookup", "(Ljava/lang/String;Ljava/lang/String;)V", site);
                                mv.visitInsn(Opcodes.DUP_X2);  // name, init, loader, name
                                mv.visitInsn(Opcodes.POP);     // name, init, loader
                            } else {
                                taint("REFLECTION_CLASS_FOR_NAME:" + site);
                            }
                        } else if ("java/lang/invoke/MethodHandles$Lookup".equals(owner)
                                && "findClass".equals(mName)
                                && "(Ljava/lang/String;)Ljava/lang/Class;".equals(mDesc)) {
                            mv.visitInsn(Opcodes.DUP);
                            lookupCall("recordClassLookup", "(Ljava/lang/String;Ljava/lang/String;)V", site);
                        } else if ("java/lang/invoke/MethodHandles$Lookup".equals(owner)
                                && ("findVirtual".equals(mName)
                                        || "findStatic".equals(mName)
                                        || "findSpecial".equals(mName)
                                        || "findConstructor".equals(mName)
                                        || "unreflect".equals(mName)
                                        || "unreflectConstructor".equals(mName)
                                        || "bind".equals(mName))) {
                            taint("REFLECTION_METHOD_HANDLE:" + owner + "#" + mName + ":" + site);
                        } else if ("java/lang/reflect/Method".equals(owner)
                                        && "invoke".equals(mName)
                                        && "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;".equals(mDesc)
                                || isJUnitReflection(owner)
                                        && "invokeMethod".equals(mName)
                                        && ("(Ljava/lang/reflect/Method;Ljava/lang/Object;[Ljava/lang/Object;)"
                                                + "Ljava/lang/Object;").equals(mDesc)) {
                            // Stack: ..., method, target, args (all category-1). Copy (method, target)
                            // without introducing locals or altering @CallerSensitive dispatch.
                            mv.visitInsn(Opcodes.DUP2_X1); // target, args, method, target, args
                            mv.visitInsn(Opcodes.POP);     // target, args, method, target
                            mv.visitInsn(Opcodes.DUP2);    // target, args, method, target, method, target
                            lookupCall("checkReflectiveMethod",
                                    "(Ljava/lang/reflect/Method;Ljava/lang/Object;Ljava/lang/String;)V", site);
                            mv.visitInsn(Opcodes.POP);     // target, args, method
                            mv.visitInsn(Opcodes.DUP_X2);  // method, target, args, method
                            mv.visitInsn(Opcodes.POP);     // method, target, args
                        } else if ("java/lang/reflect/Constructor".equals(owner)
                                && "newInstance".equals(mName)
                                && "([Ljava/lang/Object;)Ljava/lang/Object;".equals(mDesc)) {
                            mv.visitInsn(Opcodes.DUP2); // ctor, args, ctor, args
                            mv.visitInsn(Opcodes.POP);  // ctor, args, ctor
                            lookupCall("checkReflectiveConstructor",
                                    "(Ljava/lang/reflect/Constructor;Ljava/lang/String;)V", site);
                        } else if (("java/lang/invoke/MethodType".equals(owner)
                                        && "fromMethodDescriptorString".equals(mName))
                                || ("resolveConstantDesc".equals(mName)
                                        && mDesc != null
                                        && mDesc.startsWith("(Ljava/lang/invoke/MethodHandles$Lookup;)"))
                                || ("java/beans/Beans".equals(owner) && "instantiate".equals(mName))) {
                            taint("REFLECTION_CLASS_LOAD:" + site);
                        } else if ("java/lang/Module".equals(owner) && "getResourceAsStream".equals(mName)) {
                            taint("CLASSPATH_RESOURCE_LOOKUP:" + site);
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
                        } else if (isClassLoaderCallSite && isClassLoaderInstanceCandidate) {
                            if ("loadClass".equals(mName)
                                    || "findClass".equals(mName)
                                    || "findSystemClass".equals(mName)
                                    || "findLoadedClass".equals(mName)) {
                                if ("(Ljava/lang/String;)Ljava/lang/Class;".equals(mDesc)) {
                                    mv.visitInsn(Opcodes.DUP2); // receiver, name
                                    lookupCall("recordClassLoaderLookup",
                                            "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)V", site);
                                } else {
                                    taint("REFLECTION_CLASS_LOAD:" + site);
                                }
                            } else if ("findResource".equals(mName) || "findResources".equals(mName)) {
                                if (mDesc.startsWith("(Ljava/lang/String;)")) {
                                    mv.visitInsn(Opcodes.DUP2);
                                    mv.visitInsn(Opcodes.POP); // receiver
                                    taintReceiver("taintIfClassLoader", "CLASSPATH_RESOURCE_LOOKUP:" + site);
                                } else {
                                    taint("CLASSPATH_RESOURCE_LOOKUP:" + site);
                                }
                            } else if (opcode == Opcodes.INVOKESPECIAL) {
                                // Do not call recordResourceLookup on super.getResource*: virtual dispatch
                                // inside the probe can re-enter the subclass override and overflow the stack.
                                mv.visitInsn(Opcodes.DUP2);
                                mv.visitInsn(Opcodes.POP); // receiver
                                taintReceiver("taintIfClassLoader", "CLASSPATH_RESOURCE_LOOKUP:" + site);
                            } else {
                                mv.visitInsn(Opcodes.DUP2); // receiver, name
                                boolean allResources = "getResources".equals(mName) || "resources".equals(mName);
                                mv.visitInsn(allResources ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                                lookupCall("recordResourceLookup",
                                        "(Ljava/lang/Object;Ljava/lang/String;ZLjava/lang/String;)V", site);
                            }
                        } else if ("java/lang/Class".equals(owner)
                                && ("getResource".equals(mName) || "getResourceAsStream".equals(mName))) {
                            if (opcode == Opcodes.INVOKEVIRTUAL && mDesc.startsWith("(Ljava/lang/String;)")) {
                                mv.visitInsn(Opcodes.DUP2); // receiver, name
                                mv.visitInsn(Opcodes.ICONST_0);
                                lookupCall("recordResourceLookup",
                                        "(Ljava/lang/Object;Ljava/lang/String;ZLjava/lang/String;)V", site);
                            } else {
                                taint("CLASSPATH_RESOURCE_LOOKUP:" + site);
                            }
                        } else if ("java/lang/ClassLoader".equals(owner)
                                && ("getResource".equals(mName)
                                        || "getResources".equals(mName)
                                        || "getResourceAsStream".equals(mName)
                                        || "resources".equals(mName)
                                        || "findResource".equals(mName)
                                        || "findResources".equals(mName))) {
                            taint("CLASSPATH_RESOURCE_LOOKUP:" + site);
                        } else if (isClassLoaderCallSite && isClassLoaderStaticCandidate) {
                            mv.visitInsn(Opcodes.DUP); // name, name
                            mv.visitInsn(Opcodes.ACONST_NULL);
                            mv.visitInsn(Opcodes.SWAP); // name, null (system loader), name
                            mv.visitInsn("getSystemResources".equals(mName) ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                            lookupCall("recordResourceLookup",
                                    "(Ljava/lang/Object;Ljava/lang/String;ZLjava/lang/String;)V", site);
                        } else if (isDirectArchiveLookupCall(owner, mName)) {
                            taint("ARCHIVE_ENUMERATION:" + site);
                        } else if (archiveArity >= 0
                                && ((opcode != Opcodes.INVOKEINTERFACE
                                                && isArchiveType(owner, loader, className, superName))
                                        || (opcode == Opcodes.INVOKEINTERFACE
                                                && !isCommonNonArchiveInterface(owner, mName)))) {
                            if (archiveArity == 0) {
                                mv.visitInsn(Opcodes.DUP); // receiver
                            } else {
                                mv.visitInsn(Opcodes.DUP2); // receiver, arg
                                mv.visitInsn(Opcodes.POP);  // receiver
                            }
                            taintReceiver("taintIfArchive", "ARCHIVE_ENUMERATION:" + site);
                        } else if (jarUrlKind >= 0) {
                            String reason = "ARCHIVE_ENUMERATION:" + site;
                            if (jarUrlKind == 13) {
                                taint(reason);
                            } else if (jarUrlKind == 12) {
                                // Stack: ..., conn, name, def (all category-1)
                                mv.visitInsn(Opcodes.DUP2_X1);
                                mv.visitInsn(Opcodes.POP2);
                                mv.visitInsn(Opcodes.DUP);
                                mv.visitInsn(Opcodes.ICONST_1);
                                mv.visitLdcInsn(reason);
                                mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "taintIfArchiveUrl",
                                        "(Ljava/lang/Object;ZLjava/lang/String;)V", false);
                                mv.visitInsn(Opcodes.DUP_X2);
                                mv.visitInsn(Opcodes.POP);
                            } else {
                                boolean metadataRead = jarUrlKind >= 10;
                                int arity = metadataRead ? jarUrlKind - 10 : jarUrlKind;
                                if (arity == 0) {
                                    mv.visitInsn(Opcodes.DUP); // receiver
                                } else {
                                    mv.visitInsn(Opcodes.DUP2); // receiver, arg
                                    mv.visitInsn(Opcodes.POP);  // receiver
                                }
                                mv.visitInsn(metadataRead ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                                mv.visitLdcInsn(reason);
                                mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "taintIfArchiveUrl",
                                        "(Ljava/lang/Object;ZLjava/lang/String;)V", false);
                            }
                        } else if ("java/lang/System".equals(owner) && "getenv".equals(mName)) {
                            // The Android framework itself (ANDROID_ROOT, ANDROID_DATA, ...) is trusted
                            // like the JDK and Robolectric, which read the environment too
                            if (origin != ExternalCode.Origin.ANDROID_FRAMEWORK) taint("ENV_VAR_LOOKUP:" + site);
                        } else if (isFileReadCall(owner, mName) && kotlinFileHelper) {
                            // The caller may be a library: tracked in the repository, no dependency elsewhere
                            int arguments = referenceOrIntArgCount(mDesc);
                            if (arguments >= 1 && arguments <= 4) {
                                copyArgument(0, arguments);
                                mv.visitInsn(Opcodes.ICONST_0);
                                lookupCall("recordFileStat", "(Ljava/lang/Object;ZLjava/lang/String;)V", site);
                            }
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
                        } else if ("java/nio/file/Files".equals(owner)
                                && opcode == Opcodes.INVOKESTATIC
                                && "mismatch".equals(mName)
                                && "(Ljava/nio/file/Path;Ljava/nio/file/Path;)J".equals(mDesc)) {
                            mv.visitInsn(Opcodes.DUP2); // p1, p2, p1, p2
                            mv.visitLdcInsn("ARCHIVE_ENUMERATION:" + site);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "taintIfArchivePaths",
                                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)V", false);
                        } else {
                            int archivePathExtra = archivePathCallExtraArgs(
                                    opcode, owner, mName, mDesc, loader, className, superName);
                            if (archivePathExtra == 0) {
                                mv.visitInsn(Opcodes.DUP);
                                taintReceiver("taintIfArchivePath", "ARCHIVE_ENUMERATION:" + site);
                            } else if (archivePathExtra == 1) {
                                mv.visitInsn(Opcodes.DUP2);
                                mv.visitInsn(Opcodes.POP);
                                taintReceiver("taintIfArchivePath", "ARCHIVE_ENUMERATION:" + site);
                            } else if (archivePathExtra == 2) {
                                mv.visitInsn(Opcodes.DUP2_X1);
                                mv.visitInsn(Opcodes.POP2);
                                mv.visitInsn(Opcodes.DUP);
                                taintReceiver("taintIfArchivePath", "ARCHIVE_ENUMERATION:" + site);
                                mv.visitInsn(Opcodes.DUP_X2);
                                mv.visitInsn(Opcodes.POP);
                            } else if (archivePathExtra == 3) {
                                // Stack: ..., path, a1, a2, a3 (all category-1)
                                mv.visitInsn(Opcodes.DUP2_X2); // a2, a3, path, a1, a2, a3
                                mv.visitInsn(Opcodes.POP2);    // a2, a3, path, a1
                                mv.visitInsn(Opcodes.DUP2_X2); // path, a1, a2, a3, path, a1
                                mv.visitInsn(Opcodes.POP);     // path, a1, a2, a3, path
                                taintReceiver("taintIfArchivePath", "ARCHIVE_ENUMERATION:" + site);
                            }
                        }
                        super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface);
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        if (ownCode && value instanceof org.objectweb.asm.Type type) {
                            if (type.getSort() == org.objectweb.asm.Type.ARRAY) type = type.getElementType();
                            if (type.getSort() == org.objectweb.asm.Type.OBJECT && shouldInstrument(type.getInternalName())
                                    && !isComposeResourceAccessorClass(type.getInternalName())) {
                                mv.visitLdcInsn(AxiomProbes.registerAtom("H:" + type.getInternalName()));
                                mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, "hit", "(I)V", false);
                            }
                        }
                        // Direct CONSTANT_MethodHandle / CONSTANT_Dynamic loads (e.g. LDC constructor handle + invokeExact)
                        if (value instanceof org.objectweb.asm.Handle || value instanceof org.objectweb.asm.ConstantDynamic) {
                            String reason = findDynamicLookupTaint(
                                    value, className + "#" + name, 0,
                                    java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
                            if (reason != null) {
                                taint(reason);
                            }
                        }
                        super.visitLdcInsn(value);
                    }

                    @Override
                    public void visitInvokeDynamicInsn(
                            String indyName, String indyDesc, org.objectweb.asm.Handle bsm, Object... bsmArgs) {
                        if (ownCode) bsmArgs = FileCall.withProbes(bsm, bsmArgs, PROBES_OWNER);
                        // Method references like Class::forName or ClassLoader::loadClass bypass visitMethodInsn.
                        String site = className + "#" + name;
                        String reason = null;
                        if (bsm != null && isDynamicLookupHandle(bsm, loader, className, superName)) {
                            reason = "REFLECTION_METHOD_HANDLE:" + bsm.getOwner() + "#" + bsm.getName() + ":" + site;
                        }
                        if (reason == null && bsmArgs != null) {
                            java.util.Set<Object> visited =
                                    java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                            for (Object arg : bsmArgs) {
                                reason = findDynamicLookupTaint(arg, site, 0, visited);
                                if (reason != null) break;
                            }
                        }
                        if (reason != null) {
                            taint(reason);
                        }
                        super.visitInvokeDynamicInsn(indyName, indyDesc, bsm, bsmArgs);
                    }

                    private String findDynamicLookupTaint(
                            Object val, String site, int depth, java.util.Set<Object> visited) {
                        if (val == null) return null;
                        if (depth > 8 || visited.size() >= 64) {
                            return "REFLECTION_METHOD_HANDLE:CONSTANT_DYNAMIC_DEPTH:" + site;
                        }
                        if (val instanceof org.objectweb.asm.Handle h) {
                            if (isDynamicLookupHandle(h, loader, className, superName)
                                    || (ownCode && (isProxyCreation(h.getOwner(), h.getName())
                                            || FileCall.of(h.getOwner(), h.getName(), h.getDesc()) != null))) {
                                return "REFLECTION_METHOD_HANDLE:" + h.getOwner() + "#" + h.getName() + ":" + site;
                            }
                            return null;
                        }
                        if (val instanceof org.objectweb.asm.ConstantDynamic cd) {
                            if (!visited.add(cd)) return null;
                            String bsmHit = findDynamicLookupTaint(cd.getBootstrapMethod(), site, depth + 1, visited);
                            if (bsmHit != null) return bsmHit;
                            int argc = cd.getBootstrapMethodArgumentCount();
                            for (int i = 0; i < argc; i++) {
                                String argHit = findDynamicLookupTaint(
                                        cd.getBootstrapMethodArgument(i), site, depth + 1, visited);
                                if (argHit != null) return argHit;
                            }
                        }
                        return null;
                    }

                    /** Copies one argument of a call whose {@code count} arguments are on the stack, one slot each. */
                    private void copyArgument(int index, int count) {
                        switch (count - 1 - index) {
                            case 0 -> mv.visitInsn(Opcodes.DUP);
                            case 1 -> {
                                mv.visitInsn(Opcodes.DUP2);
                                mv.visitInsn(Opcodes.POP);
                            }
                            case 2 -> { // a b c
                                mv.visitInsn(Opcodes.DUP2_X1); // b c a b c
                                mv.visitInsn(Opcodes.POP2);    // b c a
                                mv.visitInsn(Opcodes.DUP_X2);  // a b c a
                            }
                            case 3 -> { // a b c d
                                mv.visitInsn(Opcodes.DUP2_X2); // c d a b c d
                                mv.visitInsn(Opcodes.POP2);    // c d a b
                                mv.visitInsn(Opcodes.DUP2_X2); // a b c d a b
                                mv.visitInsn(Opcodes.POP);     // a b c d a
                            }
                            default -> throw new IllegalStateException("argument " + index + " of " + count);
                        }
                    }

                    private void fileProbe(FileCall file, String site) {
                        int own = ownCode ? Opcodes.ICONST_1 : Opcodes.ICONST_0;
                        switch (file.kind()) {
                            case READ -> {
                                copyArgument(0, file.arguments());
                                if (ownCode) {
                                    lookupCall("recordFileRead", "(Ljava/lang/Object;Ljava/lang/String;)V", site);
                                } else {
                                    mv.visitInsn(own);
                                    lookupCall("recordFileStat", "(Ljava/lang/Object;ZLjava/lang/String;)V", site);
                                }
                            }
                            case STAT, TYPE, MODE -> {
                                copyArgument(0, file.arguments());
                                mv.visitInsn(own);
                                lookupCall(switch (file.kind()) {
                                    case STAT -> "recordFileStat";
                                    case TYPE -> "recordFileType";
                                    default -> "recordFileMode";
                                }, "(Ljava/lang/Object;ZLjava/lang/String;)V", site);
                            }
                            case COMPARE -> {
                                mv.visitInsn(Opcodes.DUP2);
                                for (int i = 0; i < 2; i++) {
                                    mv.visitInsn(own);
                                    lookupCall("recordFileStat", "(Ljava/lang/Object;ZLjava/lang/String;)V", site);
                                }
                            }
                            case DIR, TREE -> {
                                copyArgument(0, file.arguments());
                                mv.visitLdcInsn(file.kind().name());
                                mv.visitInsn(own);
                                lookupCall("recordListing", "(Ljava/lang/Object;Ljava/lang/String;ZLjava/lang/String;)V", site);
                            }
                            case OPEN -> {
                                // Path and mode come first: bring them to the top, and back after the probe
                                if (file.arguments() == 3) { // p m a
                                    mv.visitInsn(Opcodes.DUP_X2);
                                    mv.visitInsn(Opcodes.POP);
                                } else if (file.arguments() == 4) { // p m e a
                                    mv.visitInsn(Opcodes.DUP2_X2);
                                    mv.visitInsn(Opcodes.POP2);
                                }
                                mv.visitInsn(Opcodes.DUP2);
                                mv.visitInsn(own);
                                lookupCall("recordFileOpen",
                                        "(Ljava/lang/Object;Ljava/lang/Object;ZLjava/lang/String;)V", site);
                                if (file.arguments() == 3) { // a p m
                                    mv.visitInsn(Opcodes.DUP2_X1);
                                    mv.visitInsn(Opcodes.POP2);
                                } else if (file.arguments() == 4) { // e a p m
                                    mv.visitInsn(Opcodes.DUP2_X2);
                                    mv.visitInsn(Opcodes.POP2);
                                }
                            }
                        }
                    }

                    private void taint(String reason) {
                        mv.visitLdcInsn(reason);
                        mv.visitMethodInsn(
                                Opcodes.INVOKESTATIC, PROBES_OWNER, "recordTaint", "(Ljava/lang/String;)V", false);
                    }

                    /** Calls a receiver-guarded taint probe with the receiver already on top of the stack. */
                    private void taintReceiver(String probe, String reason) {
                        mv.visitLdcInsn(reason);
                        mv.visitMethodInsn(
                                Opcodes.INVOKESTATIC, PROBES_OWNER, probe, "(Ljava/lang/Object;Ljava/lang/String;)V", false);
                    }

                    /** Calls a lookup probe whose last parameter is the call site; its other arguments are already on the stack. */
                    private void lookupCall(String probe, String probeDesc, String site) {
                        mv.visitLdcInsn(site);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES_OWNER, probe, probeDesc, false);
                    }
                };
            }
        };

        cr.accept(ownCode && GroovyCalls.isGroovy(cr) ? new GroovyCalls(cv, cr) : cv, 0);
        return cw.toByteArray();
    }

    /** Declaring class of a static field, by owner and name; see {@link #staticFieldOwner}. */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> FIELD_OWNERS = new java.util.concurrent.ConcurrentHashMap<>();
    /** Per-ClassLoader cache of whether an internal class name is (or may be) a {@code ClassLoader} subtype. */
    private static final java.util.WeakHashMap<ClassLoader, java.util.concurrent.ConcurrentHashMap<String, Boolean>> CLASSLOADER_SUBTYPES_BY_LOADER =
            new java.util.WeakHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> BOOTSTRAP_CLASSLOADER_SUBTYPES =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Per-ClassLoader cache of whether an internal class name is (or may be) a {@code ZipFile}/{@code ZipInputStream} subtype. */
    private static final java.util.WeakHashMap<ClassLoader, java.util.concurrent.ConcurrentHashMap<String, Boolean>> ARCHIVE_SUBTYPES_BY_LOADER =
            new java.util.WeakHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> BOOTSTRAP_ARCHIVE_SUBTYPES =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static java.util.concurrent.ConcurrentHashMap<String, Boolean> loaderSubtypeCache(ClassLoader loader) {
        if (loader == null) return BOOTSTRAP_CLASSLOADER_SUBTYPES;
        synchronized (CLASSLOADER_SUBTYPES_BY_LOADER) {
            return CLASSLOADER_SUBTYPES_BY_LOADER.computeIfAbsent(
                    loader, k -> new java.util.concurrent.ConcurrentHashMap<>());
        }
    }

    private static java.util.concurrent.ConcurrentHashMap<String, Boolean> archiveSubtypeCache(ClassLoader loader) {
        if (loader == null) return BOOTSTRAP_ARCHIVE_SUBTYPES;
        synchronized (ARCHIVE_SUBTYPES_BY_LOADER) {
            return ARCHIVE_SUBTYPES_BY_LOADER.computeIfAbsent(
                    loader, k -> new java.util.concurrent.ConcurrentHashMap<>());
        }
    }

    private static boolean matchesClassLoaderInstanceDesc(String mName, String mDesc) {
        if (mDesc == null) return false;
        return switch (mName) {
            case "loadClass", "findClass", "findSystemClass", "findLoadedClass" ->
                mDesc.endsWith(")Ljava/lang/Class;");
            case "getResource" -> "(Ljava/lang/String;)Ljava/net/URL;".equals(mDesc);
            case "getResources", "findResources" -> "(Ljava/lang/String;)Ljava/util/Enumeration;".equals(mDesc);
            case "getResourceAsStream" -> "(Ljava/lang/String;)Ljava/io/InputStream;".equals(mDesc);
            case "resources" -> "(Ljava/lang/String;)Ljava/util/stream/Stream;".equals(mDesc);
            case "findResource" -> "(Ljava/lang/String;)Ljava/net/URL;".equals(mDesc)
                    || "(Ljava/lang/String;Ljava/lang/String;)Ljava/net/URL;".equals(mDesc);
            default -> false;
        };
    }

    private static boolean matchesClassLoaderStaticDesc(String mName, String mDesc) {
        if (mDesc == null) return false;
        return switch (mName) {
            case "getSystemResource" -> "(Ljava/lang/String;)Ljava/net/URL;".equals(mDesc);
            case "getSystemResources" -> "(Ljava/lang/String;)Ljava/util/Enumeration;".equals(mDesc);
            case "getSystemResourceAsStream" -> "(Ljava/lang/String;)Ljava/io/InputStream;".equals(mDesc);
            default -> false;
        };
    }

    /**
     * Returns true if {@code owner} is {@code java/lang/ClassLoader}, a subclass of it in
     * {@code loader}, OR cannot be resolved to {@code java/lang/Object} (fail closed so unresolved
     * custom loaders never lose lookup probes).
     */
    private static boolean isClassLoaderType(
            String owner, ClassLoader loader, String currentClass, String currentSuper) {
        if (owner == null) return false;
        if ("java/lang/ClassLoader".equals(owner)) return true;
        if ("java/lang/Object".equals(owner) || "java/lang/Class".equals(owner)) return false;
        if (owner.startsWith("java/lang/") && !owner.endsWith("ClassLoader")) return false;
        if (owner.equals(currentClass)) {
            return resolveIsClassLoader(currentSuper, loader, 1);
        }
        java.util.concurrent.ConcurrentHashMap<String, Boolean> cache = loaderSubtypeCache(loader);
        Boolean cached = cache.get(owner);
        if (cached != null) return cached;
        boolean result = resolveIsClassLoader(owner, loader, 0);
        cache.put(owner, result);
        return result;
    }

    private static boolean resolveIsClassLoader(String cls, ClassLoader loader, int depth) {
        if (cls == null || "java/lang/Object".equals(cls)) return false;
        if ("java/lang/ClassLoader".equals(cls)) return true;
        if (depth > 32) return true; // fail closed on deep/cyclic hierarchy
        ClassReader cr = readClass(cls, loader);
        if (cr == null) return true; // fail closed when owner bytecode is unreadable/unresolved
        return resolveIsClassLoader(cr.getSuperName(), loader, depth + 1);
    }

    private static boolean isArchiveType(
            String owner, ClassLoader loader, String currentClass, String currentSuper) {
        if (owner == null) return false;
        if ("java/util/zip/ZipFile".equals(owner)
                || "java/util/jar/JarFile".equals(owner)
                || "java/util/zip/ZipInputStream".equals(owner)
                || "java/util/jar/JarInputStream".equals(owner)) {
            return true;
        }
        if ("java/lang/Object".equals(owner) || owner.startsWith("java/lang/") || owner.startsWith("kotlin/")) {
            return false;
        }
        if (owner.startsWith("java/util/")
                && !owner.startsWith("java/util/zip/")
                && !owner.startsWith("java/util/jar/")) {
            return false;
        }
        if (owner.equals(currentClass)) {
            return resolveIsArchive(currentSuper, loader, 1);
        }
        java.util.concurrent.ConcurrentHashMap<String, Boolean> cache = archiveSubtypeCache(loader);
        Boolean cached = cache.get(owner);
        if (cached != null) return cached;
        boolean result = resolveIsArchive(owner, loader, 0);
        cache.put(owner, result);
        return result;
    }

    private static boolean resolveIsArchive(String cls, ClassLoader loader, int depth) {
        if (cls == null || "java/lang/Object".equals(cls)) return false;
        if ("java/util/zip/ZipFile".equals(cls)
                || "java/util/jar/JarFile".equals(cls)
                || "java/util/zip/ZipInputStream".equals(cls)
                || "java/util/jar/JarInputStream".equals(cls)) {
            return true;
        }
        if (depth > 32) return true; // fail closed on deep/cyclic hierarchy
        ClassReader cr = readClass(cls, loader);
        if (cr == null) return true; // fail closed when owner bytecode is unreadable/unresolved
        return resolveIsArchive(cr.getSuperName(), loader, depth + 1);
    }

    private static int archiveMethodArity(String mName, String mDesc) {
        if (mDesc == null) return -1;
        return switch (mName) {
            case "entries" -> "()Ljava/util/Enumeration;".equals(mDesc) ? 0 : -1;
            case "stream", "versionedStream" -> "()Ljava/util/stream/Stream;".equals(mDesc) ? 0 : -1;
            case "size" -> "()I".equals(mDesc) ? 0 : -1;
            case "getNextEntry" -> "()Ljava/util/zip/ZipEntry;".equals(mDesc) ? 0 : -1;
            case "getNextJarEntry" -> "()Ljava/util/jar/JarEntry;".equals(mDesc) ? 0 : -1;
            case "getEntry" -> "(Ljava/lang/String;)Ljava/util/zip/ZipEntry;".equals(mDesc) ? 1 : -1;
            case "getJarEntry" -> "(Ljava/lang/String;)Ljava/util/jar/JarEntry;".equals(mDesc) ? 1 : -1;
            case "getInputStream" -> "(Ljava/util/zip/ZipEntry;)Ljava/io/InputStream;".equals(mDesc)
                    || "(Ljava/util/jar/JarEntry;)Ljava/io/InputStream;".equals(mDesc) ? 1 : -1;
            default -> -1;
        };
    }

    private static boolean isCommonNonArchiveInterface(String owner, String mName) {
        return ("size".equals(mName) || "stream".equals(mName))
                && (owner.startsWith("java/") || owner.startsWith("kotlin/"));
    }

    /** Scans whole archives, so its caller cannot be told what it depends on. */
    private static boolean isClassGraph(String owner) {
        return "io/github/classgraph/ClassGraph".equals(owner);
    }

    /** JUnit's helpers for extensions, which are not instrumented. */
    private static boolean isJUnitReflection(String owner) {
        return "org/junit/platform/commons/support/ReflectionSupport".equals(owner)
                || "org/junit/platform/commons/util/ReflectionUtils".equals(owner);
    }

    private static boolean isDirectArchiveLookupCall(String owner, String mName) {
        if (isClassGraph(owner)) return true;
        // Lists the classes of a package, a module or a directory
        if (isJUnitReflection(owner)) {
            return mName.startsWith("findAllClassesIn") || mName.startsWith("findAllResourcesIn")
                    || mName.startsWith("streamAllClassesIn") || mName.startsWith("streamAllResourcesIn");
        }
        if ("java/lang/module/ModuleFinder".equals(owner)) return "of".equals(mName);
        if ("java/lang/module/ModuleReader".equals(owner)) return !"close".equals(mName);
        if ("javax/tools/JavaFileManager".equals(owner) || "javax/tools/StandardJavaFileManager".equals(owner)) {
            return "list".equals(mName);
        }
        // Call any method by name
        if ("java/beans/Expression".equals(owner) || "java/beans/Statement".equals(owner)) return "<init>".equals(mName);
        if ("java/util/jar/JarFile".equals(owner) || "java/util/zip/ZipFile".equals(owner)) {
            return "entries".equals(mName)
                    || "stream".equals(mName)
                    || "versionedStream".equals(mName)
                    || "getEntry".equals(mName)
                    || "getJarEntry".equals(mName)
                    || "getInputStream".equals(mName)
                    || "size".equals(mName);
        }
        if ("java/util/jar/JarInputStream".equals(owner) || "java/util/zip/ZipInputStream".equals(owner)) {
            return "getNextEntry".equals(mName) || "getNextJarEntry".equals(mName);
        }
        if ("java/nio/file/FileSystems".equals(owner) && "newFileSystem".equals(mName)) {
            return true;
        }
        if ("java/nio/file/Files".equals(owner)
                && ("find".equals(mName) || "walkFileTree".equals(mName))) {
            return true;
        }
        if ("java/nio/file/spi/FileSystemProvider".equals(owner)
                && ("newFileSystem".equals(mName)
                        || "newInputStream".equals(mName)
                        || "newFileChannel".equals(mName)
                        || "newAsynchronousFileChannel".equals(mName)
                        || "newByteChannel".equals(mName)
                        || "readAttributes".equals(mName)
                        || "getFileAttributeView".equals(mName)
                        || "copy".equals(mName))) {
            return true;
        }
        if ("java/net/JarURLConnection".equals(owner)
                && ("getJarFile".equals(mName) || "getJarEntry".equals(mName))) {
            return true;
        }
        return false;
    }

    /**
     * Classifies URL/URLConnection calls that can observe archive contents or metadata:
     * 0/1 = 0-arg/1-arg content read; 10/11/12 = 0-arg/1-arg/2-arg metadata read;
     * 13 = direct taint metadata read (category-2 arg); -1 = unrelated.
     */
    private static int archiveUrlCallKind(
            String owner, String mName, String mDesc,
            ClassLoader loader, String currentClass, String currentSuper) {
        if (owner == null || mDesc == null) return -1;
        if ("java/net/URL".equals(owner)) {
            return switch (mName) {
                case "openStream" -> "()Ljava/io/InputStream;".equals(mDesc) ? 0 : -1;
                case "openConnection" -> "()Ljava/net/URLConnection;".equals(mDesc) ? 0
                        : "(Ljava/net/Proxy;)Ljava/net/URLConnection;".equals(mDesc) ? 1 : -1;
                case "getContent" -> "()Ljava/lang/Object;".equals(mDesc) ? 0
                        : "([Ljava/lang/Class;)Ljava/lang/Object;".equals(mDesc) ? 1 : -1;
                default -> -1;
            };
        }
        // `url.readBytes()`, also inlined from `url.readText()`: the standard library opens the stream
        if ("kotlin/io/TextStreamsKt".equals(owner)) {
            return "readBytes".equals(mName) && "(Ljava/net/URL;)[B".equals(mDesc) ? 0 : -1;
        }
        int connKind = switch (mName) {
            case "connect" -> "()V".equals(mDesc) ? 0 : -1;
            case "getInputStream" -> "()Ljava/io/InputStream;".equals(mDesc) ? 0 : -1;
            case "getContent" -> "()Ljava/lang/Object;".equals(mDesc) ? 0
                    : "([Ljava/lang/Class;)Ljava/lang/Object;".equals(mDesc) ? 1 : -1;
            case "getContentLength" -> "()I".equals(mDesc) ? 10 : -1;
            case "getContentLengthLong", "getLastModified", "getDate", "getExpiration" -> "()J".equals(mDesc) ? 10 : -1;
            case "getContentType", "getContentEncoding" -> "()Ljava/lang/String;".equals(mDesc) ? 10 : -1;
            case "getHeaderFields" -> "()Ljava/util/Map;".equals(mDesc) ? 10 : -1;
            case "getHeaderField" -> "(Ljava/lang/String;)Ljava/lang/String;".equals(mDesc)
                    || "(I)Ljava/lang/String;".equals(mDesc) ? 11 : -1;
            case "getHeaderFieldKey" -> "(I)Ljava/lang/String;".equals(mDesc) ? 11 : -1;
            case "getHeaderFieldInt" -> "(Ljava/lang/String;I)I".equals(mDesc) ? 12 : -1;
            case "getHeaderFieldLong", "getHeaderFieldDate" -> "(Ljava/lang/String;J)J".equals(mDesc) ? 13 : -1;
            default -> -1;
        };
        if (connKind < 0) return -1;
        if ("java/net/URLConnection".equals(owner)
                || "java/net/JarURLConnection".equals(owner)
                || isUrlConnectionType(owner, loader, currentClass, currentSuper)) {
            return connKind;
        }
        return -1;
    }

    private static final java.util.WeakHashMap<ClassLoader, java.util.concurrent.ConcurrentHashMap<String, Boolean>> URLCONN_SUBTYPES_BY_LOADER =
            new java.util.WeakHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> BOOTSTRAP_URLCONN_SUBTYPES =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static java.util.concurrent.ConcurrentHashMap<String, Boolean> urlConnSubtypeCache(ClassLoader loader) {
        if (loader == null) return BOOTSTRAP_URLCONN_SUBTYPES;
        synchronized (URLCONN_SUBTYPES_BY_LOADER) {
            return URLCONN_SUBTYPES_BY_LOADER.computeIfAbsent(
                    loader, k -> new java.util.concurrent.ConcurrentHashMap<>());
        }
    }

    private static boolean isUrlConnectionType(
            String owner, ClassLoader loader, String currentClass, String currentSuper) {
        if (owner == null || "java/lang/Object".equals(owner)
                || owner.startsWith("java/lang/")
                || owner.startsWith("java/util/")
                || owner.startsWith("kotlin/")) {
            return false;
        }
        if ("java/net/URLConnection".equals(owner) || "java/net/JarURLConnection".equals(owner)) {
            return true;
        }
        if (owner.equals(currentClass)) {
            return resolveIsUrlConnection(currentSuper, loader, 1);
        }
        java.util.concurrent.ConcurrentHashMap<String, Boolean> cache = urlConnSubtypeCache(loader);
        Boolean cached = cache.get(owner);
        if (cached != null) return cached;
        boolean result = resolveIsUrlConnection(owner, loader, 0);
        cache.put(owner, result);
        return result;
    }

    private static boolean resolveIsUrlConnection(String cls, ClassLoader loader, int depth) {
        if (cls == null || "java/lang/Object".equals(cls)) return false;
        if ("java/net/URLConnection".equals(cls) || "java/net/JarURLConnection".equals(cls)) return true;
        if (depth > 32) return true;
        ClassReader cr = readClass(cls, loader);
        if (cr == null) return true;
        return resolveIsUrlConnection(cr.getSuperName(), loader, depth + 1);
    }

    private static boolean isDynamicLookupHandle(
            org.objectweb.asm.Handle h, ClassLoader loader, String currentClass, String currentSuper) {
        String owner = h.getOwner();
        String mName = h.getName();
        String mDesc = h.getDesc();
        if (opaqueInput(owner, mName)) return true;
        if ("java/lang/Class".equals(owner)
                && ("forName".equals(mName) || "getResource".equals(mName) || "getResourceAsStream".equals(mName))) {
            return true;
        }
        if ("java/lang/invoke/MethodHandles$Lookup".equals(owner)
                && ("findClass".equals(mName)
                        || "findVirtual".equals(mName)
                        || "findStatic".equals(mName)
                        || "findSpecial".equals(mName)
                        || "findConstructor".equals(mName)
                        || "unreflect".equals(mName)
                        || "unreflectConstructor".equals(mName)
                        || "bind".equals(mName))) {
            return true;
        }
        if ("java/lang/reflect/Method".equals(owner) && "invoke".equals(mName)) return true;
        if (isJUnitReflection(owner) && "invokeMethod".equals(mName)) return true;
        if ("java/lang/reflect/Constructor".equals(owner) && "newInstance".equals(mName)) return true;
        if ("<init>".equals(mName)
                && ("java/io/RandomAccessFile".equals(owner)
                        || "java/util/zip/ZipFile".equals(owner)
                        || "java/util/jar/JarFile".equals(owner)
                        || "java/util/zip/ZipInputStream".equals(owner)
                        || "java/util/jar/JarInputStream".equals(owner)
                        || "java/io/FileInputStream".equals(owner)
                        || "java/io/FileReader".equals(owner)
                        || "java/net/URL".equals(owner)
                        || "java/net/URLClassLoader".equals(owner))) {
            return true;
        }
        if ("java/nio/file/Files".equals(owner) && "mismatch".equals(mName)) return true;
        if ("java/lang/invoke/MethodType".equals(owner) && "fromMethodDescriptorString".equals(mName)) return true;
        if ("resolveConstantDesc".equals(mName)
                && mDesc != null
                && mDesc.startsWith("(Ljava/lang/invoke/MethodHandles$Lookup;)")) {
            return true;
        }
        if ("java/beans/Beans".equals(owner) && "instantiate".equals(mName)) return true;
        if ("java/lang/Module".equals(owner) && "getResourceAsStream".equals(mName)) return true;
        if ("java/util/ServiceLoader".equals(owner) && "load".equals(mName)) return true;
        if ("java/lang/System".equals(owner) && "getenv".equals(mName)) return true;
        if (isDirectArchiveLookupCall(owner, mName)) return true;
        if (archiveUrlCallKind(owner, mName, mDesc, loader, currentClass, currentSuper) >= 0) return true;
        if (archiveMethodArity(mName, mDesc) >= 0
                && (isArchiveType(owner, loader, currentClass, currentSuper)
                        || (h.getTag() == Opcodes.H_INVOKEINTERFACE && !isCommonNonArchiveInterface(owner, mName)))) {
            return true;
        }
        if (isFileReadCall(owner, mName)) return true;
        if (isArchivePathHandle(h, loader, currentClass, currentSuper)) return true;
        if (matchesClassLoaderInstanceDesc(mName, mDesc)
                && (h.getTag() == Opcodes.H_INVOKEINTERFACE
                        || isClassLoaderType(owner, loader, currentClass, currentSuper))) {
            return true;
        }
        if (matchesClassLoaderStaticDesc(mName, mDesc)
                && isClassLoaderType(owner, loader, currentClass, currentSuper)) {
            return true;
        }
        return false;
    }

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

    /**
     * Counts a class as visible to reflection. A test engine loads the test classes of a JVM, and the classes
     * nested in them, to look for tests: that makes no test depend on the others. What is nested in a test
     * class counts for the tests of that class.
     */
    private void classLoaded(String className, ClassReader cr, ClassLoader loader, int hierarchyAtomId) {
        loadedClasses.add(className.replace('/', '.'));
        if (AxiomProbes.inTest()) {
            AxiomProbes.classLoaded(hierarchyAtomId, false);
            return;
        }
        if (hasTests(className, cr, loader)) {
            testClasses.add(className);
            return;
        }
        for (int at = className.indexOf('$'); at > 0; at = className.indexOf('$', at + 1)) {
            String outer = className.substring(0, at);
            if (testClasses.contains(outer)) {
                AxiomProbes.registerNested(AxiomProbes.registerAtom("H:" + outer), hierarchyAtomId);
                return;
            }
        }
        // Discovery can run code of the repository, such as the parameters of a JUnit 4 test
        boolean byOwnCode = !AxiomProbes.isCumulative() && StackWalker.getInstance().walk(frames ->
                frames.anyMatch(f -> loadedClasses.contains(f.getClassName())));
        AxiomProbes.classLoaded(hierarchyAtomId, byOwnCode);
    }

    /**
     * Whether a test engine finds tests in the class: its own, inherited ones or {@code @Nested} ones. Its supertypes
     * load after it, so they are read here. Missing a kind of test only selects more.
     */
    private boolean hasTests(String type, ClassReader cr, ClassLoader loader) {
        Boolean known = withTests.get(type);
        if (known != null) return known;
        withTests.put(type, false); // a cycle ends here
        boolean[] found = new boolean[1];
        java.util.Set<String> inner = new java.util.LinkedHashSet<>();
        if (cr == null) cr = readClass(type, loader);
        if (cr == null) return false;
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visitInnerClass(String name, String outerName, String innerName, int access) {
                if (type.equals(outerName) && (access & Opcodes.ACC_STATIC) == 0) inner.add(name);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
                return found[0] ? null : new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public org.objectweb.asm.AnnotationVisitor visitAnnotation(String annotation, boolean visible) {
                        if (dev.axiom.hash.AxiomCanonicalHasher.isTestAnnotation(annotation)
                                || annotation.equals("Lorg/testng/annotations/Test;")) {
                            found[0] = true;
                        }
                        return null;
                    }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
        String parent = cr.getSuperName();
        boolean tests = found[0] || parent != null && (parent.startsWith("io/kotest/core/spec/")
                || parent.equals("spock/lang/Specification") || parent.equals("junit/framework/TestCase")
                || shouldInstrument(parent) && hasTests(parent, null, loader));
        for (String supertype : cr.getInterfaces()) tests = tests || shouldInstrument(supertype) && hasTests(supertype, null, loader);
        for (String name : inner) tests = tests || isNested(name, loader) && hasTests(name, null, loader);
        withTests.put(type, tests);
        return tests;
    }

    private static boolean isNested(String type, ClassLoader loader) {
        ClassReader cr = readClass(type, loader);
        boolean[] nested = new boolean[1];
        if (cr != null) {
            cr.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public org.objectweb.asm.AnnotationVisitor visitAnnotation(String annotation, boolean visible) {
                    nested[0] |= annotation.equals("Lorg/junit/jupiter/api/Nested;");
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
        }
        return nested[0];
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

    private static boolean isProxyCreation(String owner, String method) {
        return "java/lang/reflect/Proxy".equals(owner)
                && ("newProxyInstance".equals(method) || "getProxyClass".equals(method));
    }

    /**
     * What the handler of a proxy of {@code type} can see by reflection: the atoms of the interface,
     * of its superinterfaces and of the annotation types on them and on their methods and parameters.
     * Empty for types of libraries; null when the class file cannot be read.
     */
    java.util.Collection<String> contractOf(Class<?> type) {
        String name = type.getName().replace('.', '/');
        ClassLoader loader = type.getClassLoader();
        if (!shouldInstrument(name) || external != null
                && external.originOf(loader, name, type.getProtectionDomain()) != ExternalCode.Origin.UNKNOWN) {
            return List.of();
        }
        java.util.Set<String> atoms = new java.util.TreeSet<>();
        return addContract(name, loader, atoms) ? atoms : null;
    }

    private boolean addContract(String type, ClassLoader loader, java.util.Set<String> atoms) {
        if (!atoms.add("H:" + type)) return true;
        ClassReader cr = readClass(type, loader);
        if (cr == null) return false;
        java.util.Set<String> more = new java.util.LinkedHashSet<>(java.util.Arrays.asList(cr.getInterfaces()));
        org.objectweb.asm.AnnotationVisitor nested = new org.objectweb.asm.AnnotationVisitor(Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.AnnotationVisitor visitAnnotation(String name, String desc) {
                more.add(org.objectweb.asm.Type.getType(desc).getInternalName());
                return this;
            }

            @Override
            public org.objectweb.asm.AnnotationVisitor visitArray(String name) {
                return this;
            }
        };
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                return visible ? nested.visitAnnotation(null, desc) : null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
                if ((access & Opcodes.ACC_STATIC) != 0) return null;
                atoms.add("M:" + type + "#" + name + desc);
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public org.objectweb.asm.AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                        return visible ? nested.visitAnnotation(null, desc) : null;
                    }

                    @Override
                    public org.objectweb.asm.AnnotationVisitor visitParameterAnnotation(int parameter, String desc, boolean visible) {
                        return visible ? nested.visitAnnotation(null, desc) : null;
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        for (String name : more) {
            if (!shouldInstrument(name)) continue;
            if (external != null) {
                java.net.URL url = loader.getResource(name + ".class");
                if (url != null && external.originOf(url.toString()) != ExternalCode.Origin.UNKNOWN) continue;
            }
            addContract(name, loader, atoms); // unreadable: an annotation the JVM leaves out as well
        }
        return true;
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

    private static final java.util.WeakHashMap<ClassLoader, java.util.concurrent.ConcurrentHashMap<String, Boolean>> FILE_SUBTYPES_BY_LOADER =
            new java.util.WeakHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> BOOTSTRAP_FILE_SUBTYPES =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static java.util.concurrent.ConcurrentHashMap<String, Boolean> fileSubtypeCache(ClassLoader loader) {
        if (loader == null) return BOOTSTRAP_FILE_SUBTYPES;
        synchronized (FILE_SUBTYPES_BY_LOADER) {
            return FILE_SUBTYPES_BY_LOADER.computeIfAbsent(
                    loader, k -> new java.util.concurrent.ConcurrentHashMap<>());
        }
    }

    private static boolean isFileType(
            String owner, ClassLoader loader, String currentClass, String currentSuper) {
        if (owner == null) return false;
        if ("java/io/File".equals(owner)) return true;
        if ("java/lang/Object".equals(owner)
                || owner.startsWith("java/lang/")
                || owner.startsWith("java/util/")
                || owner.startsWith("kotlin/")) {
            return false;
        }
        if (owner.equals(currentClass)) {
            return resolveIsFile(currentSuper, loader, 1);
        }
        java.util.concurrent.ConcurrentHashMap<String, Boolean> cache = fileSubtypeCache(loader);
        Boolean cached = cache.get(owner);
        if (cached != null) return cached;
        boolean result = resolveIsFile(owner, loader, 0);
        cache.put(owner, result);
        return result;
    }

    private static boolean resolveIsFile(String cls, ClassLoader loader, int depth) {
        if (cls == null || "java/lang/Object".equals(cls)) return false;
        if ("java/io/File".equals(cls)) return true;
        if (depth > 32) return true;
        ClassReader cr = readClass(cls, loader);
        if (cr == null) return true;
        return resolveIsFile(cr.getSuperName(), loader, depth + 1);
    }

    /**
     * Filesystem metadata / raw-channel calls where observing an archive ({@code .jar}/{@code .zip}/
     * {@code .aar}) or {@code .class} file can detect added classes. Returns the number of extra
     * category-1 arguments above the {@code Path}/{@code File}/{@code String} on the operand stack
     * (0, 1, 2, or 3), or -1 if unrelated.
     */
    private static int archivePathCallExtraArgs(
            int opcode, String owner, String mName, String mDesc,
            ClassLoader loader, String currentClass, String currentSuper) {
        if (mDesc == null) return -1;
        if (("length".equals(mName) || "lastModified".equals(mName))
                && "()J".equals(mDesc)
                && ((opcode == Opcodes.INVOKEINTERFACE)
                        || ((opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKESPECIAL)
                                && isFileType(owner, loader, currentClass, currentSuper)))) {
            return 0;
        }
        if ("java/nio/file/Files".equals(owner) && opcode == Opcodes.INVOKESTATIC) {
            return switch (mName) {
                case "size" -> "(Ljava/nio/file/Path;)J".equals(mDesc) ? 0 : -1;
                case "probeContentType" -> "(Ljava/nio/file/Path;)Ljava/lang/String;".equals(mDesc) ? 0 : -1;
                case "copy" -> "(Ljava/nio/file/Path;Ljava/io/OutputStream;)J".equals(mDesc)
                        ? 1
                        : "(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)Ljava/nio/file/Path;".equals(mDesc)
                                ? 2 : -1;
                case "getLastModifiedTime" ->
                    "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Ljava/nio/file/attribute/FileTime;".equals(mDesc)
                            ? 1 : -1;
                case "newByteChannel" ->
                    "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/nio/channels/SeekableByteChannel;".equals(mDesc)
                            ? 1
                            : "(Ljava/nio/file/Path;Ljava/util/Set;[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/channels/SeekableByteChannel;".equals(mDesc)
                                    ? 2 : -1;
                case "readAttributes" ->
                    "(Ljava/nio/file/Path;Ljava/lang/Class;[Ljava/nio/file/LinkOption;)Ljava/nio/file/attribute/BasicFileAttributes;".equals(mDesc)
                            || "(Ljava/nio/file/Path;Ljava/lang/String;[Ljava/nio/file/LinkOption;)Ljava/util/Map;".equals(mDesc)
                            ? 2 : -1;
                case "getFileAttributeView" ->
                    "(Ljava/nio/file/Path;Ljava/lang/Class;[Ljava/nio/file/LinkOption;)Ljava/nio/file/attribute/FileAttributeView;".equals(mDesc)
                            ? 2 : -1;
                case "getAttribute" ->
                    "(Ljava/nio/file/Path;Ljava/lang/String;[Ljava/nio/file/LinkOption;)Ljava/lang/Object;".equals(mDesc)
                            ? 2 : -1;
                default -> -1;
            };
        }
        if ("java/nio/channels/FileChannel".equals(owner)
                && opcode == Opcodes.INVOKESTATIC
                && "open".equals(mName)) {
            return "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/nio/channels/FileChannel;".equals(mDesc)
                    ? 1
                    : "(Ljava/nio/file/Path;Ljava/util/Set;[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/channels/FileChannel;".equals(mDesc)
                            ? 2 : -1;
        }
        if ("java/nio/channels/AsynchronousFileChannel".equals(owner)
                && opcode == Opcodes.INVOKESTATIC
                && "open".equals(mName)) {
            return "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/nio/channels/AsynchronousFileChannel;".equals(mDesc)
                    ? 1
                    : "(Ljava/nio/file/Path;Ljava/util/Set;Ljava/util/concurrent/ExecutorService;[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/channels/AsynchronousFileChannel;".equals(mDesc)
                            ? 3 : -1;
        }
        if ("java/io/RandomAccessFile".equals(owner)
                && opcode == Opcodes.INVOKESPECIAL
                && "<init>".equals(mName)) {
            return "(Ljava/io/File;Ljava/lang/String;)V".equals(mDesc)
                    || "(Ljava/lang/String;Ljava/lang/String;)V".equals(mDesc) ? 1 : -1;
        }
        return -1;
    }

    private static boolean isArchivePathHandle(
            org.objectweb.asm.Handle h, ClassLoader loader, String currentClass, String currentSuper) {
        String owner = h.getOwner();
        String mName = h.getName();
        String mDesc = h.getDesc();
        int op = switch (h.getTag()) {
            case Opcodes.H_INVOKESTATIC -> Opcodes.INVOKESTATIC;
            case Opcodes.H_INVOKEINTERFACE -> Opcodes.INVOKEINTERFACE;
            case Opcodes.H_INVOKESPECIAL, Opcodes.H_NEWINVOKESPECIAL -> Opcodes.INVOKESPECIAL;
            default -> Opcodes.INVOKEVIRTUAL;
        };
        return archivePathCallExtraArgs(op, owner, mName, mDesc, loader, currentClass, currentSuper) >= 0;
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

    /**
     * The atom of the compiled method that {@code className#name} comes from. D8 moves the bodies of
     * an interface's default, static and private methods to a companion class {@code Foo$-CC} when the
     * app's minSdk has no default methods; every other method keeps its name.
     */
    static String compiledMethodAtom(String className, String name, String descriptor) {
        if (className.endsWith("$-CC")) {
            String owner = className.substring(0, className.length() - "$-CC".length());
            for (String moved : new String[] {"$default$", "$private$"}) {
                String self = "(L" + owner + ";";
                if (name.startsWith(moved) && descriptor.startsWith(self)) {
                    return "M:" + owner + "#" + name.substring(moved.length()) + "(" + descriptor.substring(self.length());
                }
            }
            return "M:" + owner + "#" + name + descriptor;
        }
        return "M:" + className + "#" + name + descriptor;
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
