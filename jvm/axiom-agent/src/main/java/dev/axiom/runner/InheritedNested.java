package dev.axiom.runner;

import dev.axiom.runner.NestedClasses.Type;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

/**
 * The test classes of a manifest that run a {@code @Nested} class ({@link NestedClasses}), from the class files.
 *
 * <p>Nothing can inherit a nested class of a final class. For any other one, the test classes of every row are
 * read, once, with the superclasses that they have elsewhere on the class path.
 */
public final class InheritedNested {

    /** Reads what {@link Type} needs while something else visits the class. */
    public static final class TypeReader {
        private final String name;
        private List<String> inner = List.of();
        private boolean isInner;

        public TypeReader(String name) {
            this.name = name;
        }

        /** The arguments of {@link ClassVisitor#visitInnerClass}. */
        public void visitInnerClass(String type, String outer, int access) {
            if (type.equals(name)) {
                isInner = outer == null || (access & Opcodes.ACC_STATIC) == 0;
            } else if (name.equals(outer) && (access & Opcodes.ACC_STATIC) == 0) {
                if (inner.isEmpty()) inner = new ArrayList<>(2);
                inner.add(type);
            }
        }

        public Type type(int access, String superName) {
            return new Type(access, superName, inner, isInner);
        }
    }

    private static Type read(byte[] classFile) {
        ClassReader cr = new ClassReader(classFile);
        TypeReader reader = new TypeReader(cr.getClassName());
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visitInnerClass(String type, String outer, String simpleName, int access) {
                reader.visitInnerClass(type, outer, access);
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return reader.type(cr.getAccess(), cr.getSuperName());
    }

    /** One entry of a class path: a jar, a directory, or neither. */
    private record PathEntry(ZipFile jar, Path dir) {}

    private final Map<String, List<AxiomRunner.ClassLocation>> index;
    private final Map<String, AxiomRunner.ModuleClasspath> manifest;
    /** The directories of test classes of each package, and the rows that have each directory. */
    private Map<String, Set<Path>> dirsByPackage;
    private final Map<Path, Set<String>> rowsByDir = new HashMap<>();
    private final Map<String, Map<Path, String>> packagesByRow = new TreeMap<>();
    private final Map<String, Set<String>> classesByRow = new HashMap<>();
    private final Map<String, Optional<Type>> types = new ConcurrentHashMap<>();
    /** The answers for all nested classes: by nested class and row, the test classes that run it. */
    private Map<String, Map<String, Map<String, Boolean>>> allHosts;
    /** While {@link #allHosts} is being filled. Rows share most entries of their class paths. */
    private final Map<String, PathEntry> pathEntries = new ConcurrentHashMap<>();
    private final Map<String, Optional<Type>> fromClassPath = new ConcurrentHashMap<>();
    private volatile boolean incomplete;

    /**
     * @param index the test classes that each row runs
     * @param manifest the class paths of the rows, for superclasses that are not in the row's test classes
     */
    public InheritedNested(
            Map<String, List<AxiomRunner.ClassLocation>> index, Map<String, AxiomRunner.ModuleClasspath> manifest) {
        this.index = index;
        this.manifest = manifest;
    }

    /** Whether every class was read, so that a row {@link #hostsOf} does not name cannot run the class. */
    public boolean isComplete() {
        return !incomplete;
    }

    /**
     * The test classes that run {@code className}, by row, each with whether it inherits it: from a superclass,
     * of its own or of one of its nested classes. Otherwise it contains it. Null when it is not a nested class
     * that only runs through others, so that its own row and name say all there is to know. The map is empty when
     * no test class runs it: the class that contains it is abstract and nothing extends that any more.
     */
    public synchronized Map<String, Map<String, Boolean>> hostsOf(String className) {
        if (className.indexOf('$') <= 0) return null;
        String nested = className.replace('.', '/');
        if (dirsByPackage == null) readIndex();
        boolean inner = false;
        boolean known = false;
        for (Path dir : dirsByPackage.getOrDefault(packageOf(nested), Set.of())) {
            Type type = typeIn(dir, nested);
            known |= type != null;
            inner |= type != null && type.isInner();
        }
        if (known && !inner) return null;

        Map<String, Map<String, Boolean>> out = inFinalClass(nested);
        if (out == null) {
            if (allHosts == null) allHosts = readAllHosts();
            out = allHosts.getOrDefault(nested, Map.of());
        }
        // Without a class file that says so, a class is not taken for one that has lost its test classes
        return out.isEmpty() && (!known || incomplete) ? null : out;
    }

    /** The answer when only final classes contain {@code nested}, as in Kotlin: nothing can inherit it. Else null. */
    private Map<String, Map<String, Boolean>> inFinalClass(String nested) {
        Map<String, Map<String, Boolean>> out = new TreeMap<>();
        for (Path dir : dirsByPackage.getOrDefault(packageOf(nested), Set.of())) {
            String cls = nested;
            Type type = typeIn(dir, cls);
            if (type == null) continue;
            while (type.isInner()) {
                int cut = cls.lastIndexOf('$');
                Type owner = cut <= 0 ? null : typeIn(dir, cls.substring(0, cut));
                if (owner == null || (owner.access() & Opcodes.ACC_FINAL) == 0 || !type.isConcrete()
                        || !owner.inner().contains(cls)) {
                    return null;
                }
                cls = cls.substring(0, cut);
                type = owner;
            }
            for (String row : rowsByDir.get(dir)) {
                if (runs(row, cls)) out.put(row, Map.of(cls.replace('/', '.'), false));
            }
        }
        return out.isEmpty() ? null : out;
    }

    private boolean runs(String row, String cls) {
        String name = cls.replace('/', '.');
        Set<String> classes = classesByRow.get(row);
        return classes.contains(name) || classes.contains(AxiomRunner.outerClassName(name));
    }

    private void readIndex() {
        dirsByPackage = new HashMap<>();
        index.forEach((cls, locs) -> {
            String pkg = packageOf(cls.replace('.', '/'));
            for (AxiomRunner.ClassLocation loc : locs) {
                Path dir = loc.classFile().getParent();
                dirsByPackage.computeIfAbsent(pkg, k -> new LinkedHashSet<>()).add(dir);
                rowsByDir.computeIfAbsent(dir, k -> new TreeSet<>()).add(loc.moduleId());
                packagesByRow.computeIfAbsent(loc.moduleId(), k -> new LinkedHashMap<>()).put(dir, pkg);
                classesByRow.computeIfAbsent(loc.moduleId(), k -> new HashSet<>()).add(cls);
            }
        });
    }

    /**
     * What every test class runs. It starts from the classes that run, as JUnit does, and not from the nested
     * class: what is in between can be anywhere on the class path, such as in another module that extends a
     * test class, or in a package that the test task excludes.
     */
    private Map<String, Map<String, Map<String, Boolean>>> readAllHosts() {
        record Host(String nested, String row, String name, boolean inherited) {}
        Map<Path, List<String>> namesByDir = new HashMap<>();
        List<Path> files = new ArrayList<>();
        for (Path dir : rowsByDir.keySet()) {
            List<String> names = namesByDir.computeIfAbsent(dir, k -> new ArrayList<>());
            try (var stream = Files.newDirectoryStream(dir, "*.class")) {
                for (Path file : stream) {
                    String name = file.getFileName().toString();
                    names.add(name.substring(0, name.length() - ".class".length()));
                    if (name.indexOf('$') < 0) files.add(file); // the others only when something needs them
                }
            } catch (IOException | DirectoryIteratorException unreadable) {
                incomplete = true;
            }
        }
        files.parallelStream().forEach(this::typeOfFile);
        try {
            List<Host> hosts = packagesByRow.entrySet().parallelStream().flatMap(e -> {
                String row = e.getKey();
                List<Host> out = new ArrayList<>();
                e.getValue().forEach((dir, pkg) -> {
                    for (String simple : namesByDir.get(dir)) {
                        String cls = pkg.isEmpty() ? simple : pkg + "/" + simple;
                        int cut = simple.lastIndexOf('$');
                        Type owner = cut <= 0 ? null : typeIn(dir, simple.substring(0, cut));
                        if (owner != null && owner.inner().contains(cls)) continue;
                        Type type = typeIn(dir, cls);
                        if (type == null || type.isInner() || !type.isConcrete()
                                || type.inner().isEmpty() && "java/lang/Object".equals(type.superName()) || !runs(row, cls)) {
                            continue;
                        }
                        for (NestedClasses.Way way : NestedClasses.ways(cls, name -> typeOf(name, row))) {
                            out.add(new Host(way.last(), row, cls.replace('/', '.'), way.inherited()));
                        }
                    }
                });
                return out.stream();
            }).toList();
            Map<String, Map<String, Map<String, Boolean>>> out = new HashMap<>();
            for (Host h : hosts) {
                out.computeIfAbsent(h.nested(), k -> new TreeMap<>()).computeIfAbsent(h.row(), k -> new TreeMap<>())
                        .merge(h.name(), h.inherited(), Boolean::logicalOr);
            }
            return out;
        } finally {
            for (PathEntry entry : pathEntries.values()) {
                try {
                    if (entry.jar() != null) entry.jar().close();
                } catch (IOException ignored) {
                    // it was only read
                }
            }
            pathEntries.clear();
            fromClassPath.clear();
        }
    }

    private static String packageOf(String internalName) {
        return internalName.substring(0, Math.max(0, internalName.lastIndexOf('/')));
    }

    /** The class if its file is in this directory of its package, else null. */
    private Type typeIn(Path dir, String name) {
        return typeOfFile(dir.resolve(name.substring(name.lastIndexOf('/') + 1) + ".class"));
    }

    private Type typeOfFile(Path file) {
        return types.computeIfAbsent(file.toString(), k -> {
            try {
                return Files.isRegularFile(file) ? Optional.of(read(Files.readAllBytes(file))) : Optional.empty();
            } catch (IOException | RuntimeException unreadable) {
                incomplete = true;
                return Optional.empty();
            }
        }).orElse(null);
    }

    private Type typeOf(String name, String row) {
        for (Path dir : dirsByPackage.getOrDefault(packageOf(name), Set.of())) {
            Type type = packagesByRow.get(row).containsKey(dir) ? typeIn(dir, name) : null;
            if (type != null) return type;
        }
        // None of these extends a class with nested tests, and most test classes that extend anything extend them
        if (name.startsWith("java/") || name.startsWith("javax/") || name.startsWith("kotlin/")
                || name.startsWith("junit/") || name.startsWith("org/junit/")) {
            return null;
        }
        return fromClassPath.computeIfAbsent(row + "\t" + name, k -> Optional.ofNullable(findOnClassPath(name, row))).orElse(null);
    }

    private Type findOnClassPath(String name, String row) {
        AxiomRunner.ModuleClasspath mcp = manifest.get(row);
        if (mcp == null) {
            incomplete = true;
            return null;
        }
        String file = name + ".class";
        for (String raw : mcp.rawEntries()) {
            PathEntry entry = pathEntries.computeIfAbsent(raw, this::open);
            if (entry.dir() != null) {
                Type type = typeOfFile(entry.dir().resolve(file));
                if (type != null) return type;
            } else if (entry.jar() != null) {
                ZipEntry found = entry.jar().getEntry(file);
                if (found == null) continue;
                return types.computeIfAbsent(raw + "\t" + name, k -> {
                    try (InputStream in = entry.jar().getInputStream(found)) {
                        return Optional.of(read(in.readAllBytes()));
                    } catch (IOException | RuntimeException unreadable) {
                        incomplete = true;
                        return Optional.empty();
                    }
                }).orElse(null);
            }
        }
        // A test class without its superclass does not run, unless the jar was just not there to be read
        if (!mcp.missingEntries().isEmpty()) incomplete = true;
        return null;
    }

    private PathEntry open(String raw) {
        Path path = Path.of(raw);
        if (Files.isDirectory(path)) return new PathEntry(null, path);
        try {
            return new PathEntry(new ZipFile(path.toFile()), null);
        } catch (ZipException notAJar) {
            return new PathEntry(null, null); // the JVM skips it too
        } catch (IOException unreadable) {
            incomplete = true;
            return new PathEntry(null, null);
        }
    }
}
