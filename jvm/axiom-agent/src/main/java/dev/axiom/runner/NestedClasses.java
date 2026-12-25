package dev.axiom.runner;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * How JUnit reaches a Jupiter {@code @Nested} class: through the class that contains it and through every subclass
 * of that class. It names the tests after the nested class alone, so {@code Contract$Shared#price} is a test of
 * each class that extends {@code Contract}. Workers load this class, so it needs nothing but the JDK.
 */
public final class NestedClasses {

    private NestedClasses() {}

    /**
     * What a class says about nesting. Names are internal ({@code a/b/Outer$Inner}) or binary, all of them alike.
     *
     * @param inner the inner (not static) member classes it declares
     * @param isInner whether it is an inner, local or anonymous class, which only runs through another class
     */
    public record Type(int access, String superName, List<String> inner, boolean isInner) {
        public boolean isConcrete() {
            return (access & (Modifier.ABSTRACT | Modifier.INTERFACE)) == 0;
        }
    }

    /** More than any real class: a cycle of nested classes that extend each other ends here. */
    private static final int MAX_DEPTH = 24;
    private static final int MAX_PATHS = 4096;

    /**
     * One way from a test class to a nested class.
     *
     * @param nested the nested classes on the way, the last one being where it ends
     * @param inherited whether a superclass declares one of them: the name of the last one then does not start
     *     with the name of the test class
     */
    public record Way(List<String> nested, boolean inherited) {
        public String last() {
            return nested.get(nested.size() - 1);
        }
    }

    /**
     * The nested classes that JUnit runs when it runs {@code host}, or nothing when it does not run {@code host}
     * by itself (an abstract class, an interface, or an inner class).
     */
    public static List<Way> ways(String host, Function<String, Type> types) {
        Type type = types.apply(host);
        if (type == null || type.isInner() || !type.isConcrete()) return List.of();
        List<Way> out = new ArrayList<>();
        walk(host, types, new ArrayList<>(), false, out);
        return out;
    }

    private static void walk(String cls, Function<String, Type> types, List<String> path, boolean inherited, List<Way> out) {
        if (path.size() >= MAX_DEPTH) return;
        Set<String> seen = new HashSet<>();
        for (String owner = cls; owner != null && !owner.equals("java/lang/Object") && !owner.equals("java.lang.Object") && seen.add(owner); ) {
            Type type = types.apply(owner);
            if (type == null) return;
            for (String nested : type.inner()) {
                Type inner = types.apply(nested);
                if (inner == null || !inner.isConcrete() || path.contains(nested) || out.size() >= MAX_PATHS) continue;
                List<String> next = new ArrayList<>(path);
                next.add(nested);
                boolean throughSuper = inherited || !owner.equals(cls);
                out.add(new Way(next, throughSuper));
                walk(nested, types, next, throughSuper, out);
            }
            owner = type.superName();
        }
    }
}
