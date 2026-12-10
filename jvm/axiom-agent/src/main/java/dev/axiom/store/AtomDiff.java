package dev.axiom.store;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The atoms that differ between a golden store and the working tree: a different hash, or
 * present on one side only.
 *
 * <p>Both sides have a million atoms and almost all are equal. Two sorted maps are compared by
 * walking them side by side, one comparison per atom (looking every key up in a {@code TreeMap}
 * costs twenty), and in pieces, in parallel.
 */
public final class AtomDiff {

    private static final int MIN_PIECE = 20_000;
    private static final int MAX_PIECES = 64;

    private AtomDiff() {}

    /**
     * @param atoms keys whose value differs, or that only one of the maps has
     * @param missingFromCurrent golden keys the working tree does not have
     */
    public record Changed(Set<String> atoms, int missingFromCurrent) {}

    public static Changed between(Map<String, String> golden, Map<String, String> current) {
        if (isNaturallySorted(golden) && isNaturallySorted(current)) {
            return sideBySideInParallel((SortedMap<String, String>) golden, (SortedMap<String, String>) current);
        }
        return byLookup(golden, current);
    }

    /** Cuts both maps at the same keys and compares the pieces in parallel. */
    private static Changed sideBySideInParallel(SortedMap<String, String> golden, SortedMap<String, String> current) {
        int pieces = Math.min(MAX_PIECES, golden.size() / MIN_PIECE);
        if (pieces < 2) {
            return sideBySide(golden, current);
        }
        List<String> cuts = new ArrayList<>(pieces - 1);
        int step = golden.size() / pieces;
        int i = 0;
        for (String key : golden.keySet()) {
            if (i > 0 && i % step == 0 && cuts.size() < pieces - 1) cuts.add(key);
            i++;
        }
        List<Changed> perPiece = IntStream.rangeClosed(0, cuts.size())
                .parallel()
                .mapToObj(p -> {
                    String from = p == 0 ? null : cuts.get(p - 1);
                    String to = p == cuts.size() ? null : cuts.get(p);
                    return sideBySide(range(golden, from, to), range(current, from, to));
                })
                .collect(Collectors.toList());
        Set<String> changed = new TreeSet<>();
        int missing = 0;
        for (Changed piece : perPiece) {
            changed.addAll(piece.atoms());
            missing += piece.missingFromCurrent();
        }
        return new Changed(changed, missing);
    }

    /** The entries of {@code map} with {@code from <= key < to}; null is no bound. */
    private static SortedMap<String, String> range(SortedMap<String, String> map, String from, String to) {
        if (from == null) return to == null ? map : map.headMap(to);
        return to == null ? map.tailMap(from) : map.subMap(from, to);
    }

    private static boolean isNaturallySorted(Map<String, String> map) {
        return map instanceof SortedMap && ((SortedMap<String, String>) map).comparator() == null;
    }

    private static Changed sideBySide(Map<String, String> golden, Map<String, String> current) {
        Set<String> changed = new TreeSet<>();
        int missing = 0;
        Iterator<Map.Entry<String, String>> goldenEntries = golden.entrySet().iterator();
        Iterator<Map.Entry<String, String>> currentEntries = current.entrySet().iterator();
        Map.Entry<String, String> g = goldenEntries.hasNext() ? goldenEntries.next() : null;
        Map.Entry<String, String> c = currentEntries.hasNext() ? currentEntries.next() : null;
        while (g != null || c != null) {
            int order = g == null ? 1 : c == null ? -1 : g.getKey().compareTo(c.getKey());
            if (order < 0) {
                missing++;
                changed.add(g.getKey());
                g = goldenEntries.hasNext() ? goldenEntries.next() : null;
            } else if (order > 0) {
                changed.add(c.getKey());
                c = currentEntries.hasNext() ? currentEntries.next() : null;
            } else {
                String cur = c.getValue();
                if (cur == null) {
                    missing++;
                    changed.add(g.getKey());
                } else if (!cur.equals(g.getValue())) {
                    changed.add(g.getKey());
                }
                g = goldenEntries.hasNext() ? goldenEntries.next() : null;
                c = currentEntries.hasNext() ? currentEntries.next() : null;
            }
        }
        return new Changed(changed, missing);
    }

    /** For maps without a common order (a text golden store is read into a hash map). */
    private static Changed byLookup(Map<String, String> golden, Map<String, String> current) {
        Set<String> changed = new TreeSet<>();
        int inBoth = 0;
        for (Map.Entry<String, String> c : current.entrySet()) {
            String cur = c.getValue();
            String gold = golden.get(c.getKey());
            if (gold == null && !golden.containsKey(c.getKey())) {
                changed.add(c.getKey()); // new
            } else if (cur == null) {
                changed.add(c.getKey()); // counted as missing below
            } else {
                inBoth++;
                if (!cur.equals(gold)) changed.add(c.getKey());
            }
        }
        int missing = golden.size() - inBoth;
        if (missing > 0) {
            // Rare (a deleted class, another repository): find which golden atoms are gone
            Set<String> present = new HashSet<>(Math.max(16, current.size() * 2));
            for (Map.Entry<String, String> c : current.entrySet()) {
                if (c.getValue() != null) present.add(c.getKey());
            }
            for (String key : golden.keySet()) {
                if (!present.contains(key)) changed.add(key);
            }
        }
        return new Changed(changed, missing);
    }
}
