package dev.axiom.hash;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Comparator;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.IntFunction;

/**
 * Builds a {@link TreeMap} from keys that are already in ascending order. {@code TreeMap} does
 * this in linear time and without comparing keys, where a million {@code put} calls cost twenty
 * string comparisons each. The result is an ordinary, mutable {@code TreeMap}.
 */
public final class AscendingMaps {

    private AscendingMaps() {}

    /** Whether {@code keys[0..size)} is strictly ascending in natural order: sorted and without duplicates. */
    public static boolean isStrictlyAscending(String[] keys, int size) {
        for (int i = 1; i < size; i++) {
            if (keys[i - 1].compareTo(keys[i]) >= 0) return false;
        }
        return true;
    }

    /**
     * @param size number of entries
     * @param key the key of entry {@code i}; strictly ascending in {@code i} (the caller guarantees it)
     * @param value the value of entry {@code i}
     */
    public static <V> TreeMap<String, V> treeMap(int size, IntFunction<String> key, IntFunction<V> value) {
        return new TreeMap<>(new Ascending<>(size, i -> new AbstractMap.SimpleImmutableEntry<>(key.apply(i), value.apply(i))));
    }

    /** @param entries the first {@code size} of them hold the map; their keys strictly ascending (the caller guarantees it) */
    public static <V> TreeMap<String, V> treeMap(Map.Entry<String, V>[] entries, int size) {
        return new TreeMap<>(new Ascending<>(size, i -> entries[i]));
    }

    /**
     * The keys of {@code map} that start with {@code prefix}, in the order of the
     * map. In a naturally sorted map they are one range, found without looking at the other keys.
     */
    public static <V> java.util.Collection<String> keysWithPrefix(Map<String, V> map, String prefix) {
        return keysWithPrefixMap(map, prefix).keySet();
    }

    /**
     * Submap of entries whose keys start with {@code prefix}. On a naturally sorted {@link SortedMap},
     * returns an O(log N) subMap view without touching other keys.
     */
    public static <V> Map<String, V> keysWithPrefixMap(Map<String, V> map, String prefix) {
        if (map instanceof SortedMap && ((SortedMap<String, V>) map).comparator() == null) {
            // Every string from the prefix up to, not including, the prefix with its last character
            // raised by one starts with the prefix, and no other does
            int last = prefix.length() - 1;
            if (last >= 0 && prefix.charAt(last) < Character.MAX_VALUE) {
                String firstKeyAfter = prefix.substring(0, last) + (char) (prefix.charAt(last) + 1);
                return ((SortedMap<String, V>) map).subMap(prefix, firstKeyAfter);
            }
        }
        Map<String, V> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, V> e : map.entrySet()) {
            if (e.getKey().startsWith(prefix)) out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    /** Just enough of a {@link SortedMap} for {@code new TreeMap<>(SortedMap)}: comparator, size, entries in order. */
    private static final class Ascending<V> extends AbstractMap<String, V> implements SortedMap<String, V> {
        private final int size;
        private final IntFunction<Map.Entry<String, V>> entry;

        Ascending(int size, IntFunction<Map.Entry<String, V>> entry) {
            this.size = size;
            this.entry = entry;
        }

        @Override
        public int size() {
            return size;
        }

        @Override
        public Comparator<? super String> comparator() {
            return null; // natural ordering
        }

        @Override
        public Set<Map.Entry<String, V>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public int size() {
                    return size;
                }

                @Override
                public Iterator<Map.Entry<String, V>> iterator() {
                    return new Iterator<>() {
                        private int next;

                        @Override
                        public boolean hasNext() {
                            return next < size;
                        }

                        @Override
                        public Map.Entry<String, V> next() {
                            if (next >= size) throw new NoSuchElementException();
                            return entry.apply(next++);
                        }
                    };
                }
            };
        }

        @Override
        public String firstKey() {
            if (size == 0) throw new NoSuchElementException();
            return entry.apply(0).getKey();
        }

        @Override
        public String lastKey() {
            if (size == 0) throw new NoSuchElementException();
            return entry.apply(size - 1).getKey();
        }

        @Override
        public SortedMap<String, V> subMap(String fromKey, String toKey) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SortedMap<String, V> headMap(String toKey) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SortedMap<String, V> tailMap(String fromKey) {
            throw new UnsupportedOperationException();
        }
    }
}
