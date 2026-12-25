package dev.axiom.maven;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Parameters of a configured Surefire or Failsafe goal, by the names a {@code pom.xml} uses. Read and set as
 * fields, because not every version has a method for each of them.
 */
record Params(Object mojo) {

    /** The goal lacks a parameter that Axiom needs: a version that Axiom does not support. */
    static final class MissingParameter extends RuntimeException {
        MissingParameter(String name, Throwable cause) {
            super("has no parameter " + name, cause);
        }
    }

    private Field field(String name) {
        for (Class<?> c = mojo.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException inSuperclass) {
                // keep looking
            }
        }
        return null;
    }

    boolean has(String name) {
        return field(name) != null;
    }

    Object get(String name) {
        Field f = field(name);
        if (f == null) throw new MissingParameter(name, null);
        try {
            return f.get(mojo);
        } catch (IllegalAccessException e) {
            throw new MissingParameter(name, e);
        }
    }

    /** The value, or null when this version has no such parameter. */
    Object find(String name) {
        return has(name) ? get(name) : null;
    }

    void set(String name, Object value) {
        Field f = field(name);
        if (f == null) throw new MissingParameter(name, null);
        try {
            f.set(mojo, value);
        } catch (IllegalAccessException | IllegalArgumentException e) {
            throw new MissingParameter(name, e);
        }
    }

    void setIfPresent(String name, Object value) {
        if (has(name)) set(name, value);
    }

    boolean isTrue(String name) {
        return Boolean.TRUE.equals(find(name));
    }

    String text(String name) {
        Object value = find(name);
        return value == null ? "" : value.toString().trim();
    }

    File file(String name) {
        return (File) get(name);
    }

    List<String> strings(String name) {
        Object value = find(name);
        Collection<?> all = value == null ? List.of() : value instanceof Object[] array ? Arrays.asList(array) : (Collection<?>) value;
        return all.stream().filter(Objects::nonNull).map(v -> v.toString().trim()).filter(v -> !v.isEmpty()).toList();
    }

    Object call(String method) {
        for (Class<?> c = mojo.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(method);
                m.setAccessible(true);
                return m.invoke(mojo);
            } catch (NoSuchMethodException inSuperclass) {
                // keep looking
            } catch (ReflectiveOperationException e) {
                throw new MissingParameter(method, e);
            }
        }
        throw new MissingParameter(method, null);
    }

    /** Whether the goal is told not to run any test. */
    boolean skipped() {
        return isTrue("skip") || isTrue("skipTests") || isTrue("skipExec") || isTrue("skipITs");
    }
}
