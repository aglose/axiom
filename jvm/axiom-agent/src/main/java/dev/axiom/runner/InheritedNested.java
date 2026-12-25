package dev.axiom.runner;

import dev.axiom.runner.NestedClasses.Type;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

/**
 * The test classes of a manifest that run a {@code @Nested} class ({@link NestedClasses}), from the class files.
 *
 * <p>Finding the subclasses of a class means reading other class files, which takes a while in a large project.
 * A final class has none, and those of a class that is not public are in its own package. So most questions read
 * no more than a few files, and only one about a public class reads the test classes of every row, once.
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

    /** A class in a directory of test classes. */
    private record Header(String name, int access, String superName, Path dir) {}

    private final Map<String, List<AxiomRunner.ClassLocation>> index;
    private final Map<String, AxiomRunner.ModuleClasspath> manifest;
    /** The directories of test classes of each package, and the rows that have each directory. */
    private Map<String, Set<Path>> dirsByPackage;
    private final Map<Path, Set<String>> rowsByDir = new HashMap<>();
    private final Map<String, Set<Path>> dirsByRow = new HashMap<>();
    private final Map<String, Set<String>> classesByRow = new HashMap<>();
    /** The direct subclasses in the directories that were read. */
    private final Map<String, List<Header>> subclasses = new HashMap<>();
    private final Set<Path> readDirs = new HashSet<>();
    /** The names of the classes in those directories, and of the library classes that were read. */
    private final Set<String> testClasses = new HashSet<>();
    private boolean readLibraries;
    private final Map<String, Optional<Type>> types = new HashMap<>();
    private final Map<String, Map<String, Map<String, Boolean>>> answers = new HashMap<>();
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
        if (!answers.containsKey(className)) answers.put(className, find(className.replace('.', '/')));
        return answers.get(className);
    }

    private Map<String, Map<String, Boolean>> find(String nested) {
        if (dirsByPackage == null) readIndex();
        boolean inner = false;
        boolean known = false;
        for (Path dir : dirsByPackage.getOrDefault(packageOf(nested), Set.of())) {
            Type type = typeIn(dir, nested);
            known |= type != null;
            inner |= type != null && type.isInner();
        }
        if (known && !inner) return null;

        Map<String, Map<String, Boolean>> out = new TreeMap<>();
        Set<Header> hosts = new LinkedHashSet<>();
        addHosts(nested, new HashSet<>(), hosts);
        for (Header host : hosts) {
            String name = host.name().replace('/', '.');
            for (String row : rowsByDir.get(host.dir())) {
                Set<String> runs = classesByRow.get(row);
                if (!runs.contains(name) && !runs.contains(AxiomRunner.outerClassName(name))) continue;
                // So far only names were compared, and two rows can have different classes of the same name
                for (NestedClasses.Way way : NestedClasses.ways(host.name(), cls -> typeOf(cls, row))) {
                    if (way.last().equals(nested)) {
                        out.computeIfAbsent(row, k -> new TreeMap<>()).merge(name, way.inherited(), Boolean::logicalOr);
                    }
                }
            }
        }
        // Without a class file that says so, a class is not taken for one that has lost its test classes
        return out.isEmpty() && (!known || incomplete) ? null : out;
    }

    /** The classes that contain {@code nested} or a class that inherits it, as far as names can tell. */
    private void addHosts(String nested, Set<String> onTheWay, Set<Header> out) {
        if (nested.lastIndexOf('$') <= 0 || !onTheWay.add(nested)) return;
        String owner = nested.substring(0, nested.lastIndexOf('$'));
        Set<String> seen = new HashSet<>(Set.of(owner));
        ArrayDeque<String> open = new ArrayDeque<>(seen);
        while (!open.isEmpty()) {
            String cls = open.poll();
            for (Header sub : subclassesOf(cls)) if (seen.add(sub.name())) open.add(sub.name());
            for (Path dir : dirsByPackage.getOrDefault(packageOf(cls), Set.of())) {
                Type type = typeIn(dir, cls);
                if (type == null || !type.isConcrete()) continue;
                if (type.isInner()) addHosts(cls, onTheWay, out);
                else out.add(new Header(cls, type.access(), type.superName(), dir));
            }
        }
        onTheWay.remove(nested);
    }

    private List<Header> subclassesOf(String cls) {
        Set<Path> own = dirsByPackage.getOrDefault(packageOf(cls), Set.of());
        boolean known = false;
        boolean isFinal = true;
        boolean isPublic = false;
        for (Path dir : own) {
            Type type = typeIn(dir, cls);
            if (type == null) continue;
            known = true;
            isFinal &= (type.access() & Opcodes.ACC_FINAL) != 0;
            isPublic |= (type.access() & Opcodes.ACC_PUBLIC) != 0;
        }
        if (known && isFinal) return List.of();
        readHeaders(known && !isPublic ? own : rowsByDir.keySet());
        // Test classes can extend a library class that extends another one. No library extends a test class
        if (!known && !readLibraries) readLibraries();
        return subclasses.getOrDefault(cls, List.of());
    }

    private void readIndex() {
        dirsByPackage = new HashMap<>();
        index.forEach((cls, locs) -> {
            for (AxiomRunner.ClassLocation loc : locs) {
                Path dir = loc.classFile().getParent();
                dirsByPackage.computeIfAbsent(packageOf(cls.replace('.', '/')), k -> new LinkedHashSet<>()).add(dir);
                rowsByDir.computeIfAbsent(dir, k -> new TreeSet<>()).add(loc.moduleId());
                dirsByRow.computeIfAbsent(loc.moduleId(), k -> new LinkedHashSet<>()).add(dir);
                classesByRow.computeIfAbsent(loc.moduleId(), k -> new HashSet<>()).add(cls);
            }
        });
    }

    private void readHeaders(Set<Path> dirs) {
        List<Path> files = new ArrayList<>();
        for (Path dir : dirs) {
            if (!readDirs.add(dir)) continue;
            try (var stream = Files.newDirectoryStream(dir, "*.class")) {
                stream.forEach(files::add);
            } catch (IOException | DirectoryIteratorException unreadable) {
                incomplete = true;
            }
        }
        List<Header> headers = files.parallelStream().map(file -> {
            try {
                ClassReader cr = new ClassReader(Files.readAllBytes(file));
                return new Header(cr.getClassName(), cr.getAccess(), cr.getSuperName(), file.getParent());
            } catch (IOException | RuntimeException unreadable) {
                incomplete = true;
                return null;
            }
        }).toList();
        for (Header h : headers) {
            if (h != null) testClasses.add(h.name());
            if (h == null || h.superName() == null || h.superName().equals("java/lang/Object")) continue;
            subclasses.computeIfAbsent(h.superName(), k -> new ArrayList<>(2)).add(h);
        }
    }

    /** Adds the library classes between the test classes that were read and the superclasses of those. */
    private void readLibraries() {
        readLibraries = true;
        for (List<Header> extending : List.copyOf(subclasses.values())) {
            String row = rowsByDir.get(extending.get(0).dir()).iterator().next();
            for (String cls = extending.get(0).superName(); cls != null && testClasses.add(cls); ) {
                Type type = typeOf(cls, row);
                if (type == null || type.superName() == null) break;
                subclasses.computeIfAbsent(type.superName(), k -> new ArrayList<>(2))
                        .add(new Header(cls, type.access(), type.superName(), null));
                cls = type.superName();
            }
        }
    }

    private static String packageOf(String internalName) {
        return internalName.substring(0, Math.max(0, internalName.lastIndexOf('/')));
    }

    /** The class if its file is in this directory of its package, else null. */
    private Type typeIn(Path dir, String name) {
        Path file = dir.resolve(name.substring(name.lastIndexOf('/') + 1) + ".class");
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
            Type type = dirsByRow.get(row).contains(dir) ? typeIn(dir, name) : null;
            if (type != null) return type;
        }
        // None of these extends a class with nested tests, and most test classes that extend anything extend them
        if (name.startsWith("java/") || name.startsWith("javax/") || name.startsWith("kotlin/")
                || name.startsWith("junit/") || name.startsWith("org/junit/")) {
            return null;
        }
        return types.computeIfAbsent(row + "\t" + name, k -> {
            AxiomRunner.ModuleClasspath mcp = manifest.get(row);
            if (mcp == null) return Optional.empty();
            try (URLClassLoader loader = new URLClassLoader(mcp.urls().toArray(new URL[0]), null);
                    InputStream in = loader.getResourceAsStream(name + ".class")) {
                return in == null ? Optional.empty() : Optional.of(read(in.readAllBytes()));
            } catch (IOException | RuntimeException unreadable) {
                incomplete = true;
                return Optional.empty();
            }
        }).orElse(null);
    }
}
