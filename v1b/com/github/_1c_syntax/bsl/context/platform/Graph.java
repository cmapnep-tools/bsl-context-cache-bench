package com.github._1c_syntax.bsl.context.platform;

import com.github._1c_syntax.bsl.context.api.*;
import com.github._1c_syntax.bsl.context.platform.PlatformContextProperty;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/**
 * Audit language then query with a single identity table. Never compare fresh-parse hashes.
 * Differs from historical V1b: EXACT preserves the observable order of ordered maps/sets
 * (LinkedHashMap/SortedMap/LinkedHashSet/SortedSet) and never calls Map.get while traversing;
 * unordered maps/sets stay deterministically sorted. SEMANTIC semantics are unchanged.
 */
public final class Graph {
    private static final String MODEL = "com.github._1c_syntax.bsl.context.";
    private boolean semantic;
    private final Map<Object, Integer> ids = new IdentityHashMap<>();
    private final Set<Object> active = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<IdentityHashMap<?, ?>> identityMaps = new ArrayList<>();
    private final Set<String> missing = new TreeSet<>();
    private final Set<String> transients = new TreeSet<>();
    private final MessageDigest digest = MessageDigest.getInstance("SHA-256");
    private int identityEntries, detached, nulls, refs, cycles;

    private Graph() throws NoSuchAlgorithmException {}

    public static String inspect(PairBench.Pair p, boolean discovery, boolean semantic) throws Exception {
        var g = new Graph();
        g.semantic = semantic;
        g.token("language");
        g.visit(p.platform());
        g.token("query");
        g.visit(p.query());
        for (int i = 0; i < g.identityMaps.size(); i++) {
            var map = g.identityMaps.get(i);
            g.identityEntries += map.size();
            var entries = new ArrayList<>(map.entrySet());
            g.detached += (int) entries.stream().filter(e -> !g.ids.containsKey(e.getKey())).count();
            // If detached keys appear, continue traversal; explicitly mark the digest noncanonical.
            entries.sort(Comparator.comparingInt(e -> g.ids.getOrDefault(e.getKey(), Integer.MAX_VALUE)));
            for (var e : entries) {
                g.visit(e.getKey());
                g.visit(e.getValue());
            }
        }
        if (discovery) g.missing.forEach(name -> System.out.println("MISSING " + name));
        if (!g.transients.isEmpty() || (!discovery && !g.missing.isEmpty()))
            throw new IllegalStateException("Graph missing=" + g.missing + " transient=" + g.transients);
        return "nodes=" + g.ids.size() + " identityEntries=" + g.identityEntries + " detached=" + g.detached
                + " nulls=" + g.nulls + " refs=" + g.refs + " cycles=" + g.cycles
                + " canonical=" + (g.detached == 0) + " sha256=" + HexFormat.of().formatHex(g.digest.digest());
    }

    private void token(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        for (int shift = 24; shift >= 0; shift -= 8) digest.update((byte) (b.length >>> shift));
        digest.update(b);
    }

    private void visit(Object o) throws ReflectiveOperationException {
        if (o == null) { nulls++; token("null"); return; }
        Class<?> c = o.getClass();
        if (!(o instanceof Serializable)) missing.add(c.getName());
        if (o instanceof String || o instanceof Number || o instanceof Boolean || o instanceof Character) {
            token(c.getName()); token(o.toString()); return;
        }
        if (o instanceof Enum<?> e) { token(c.getName()); token(e.name()); return; }
        if (semantic && o instanceof List<?> list) {
            token("list"); token(Integer.toString(list.size()));
            for (var value : list) visit(value);
            return;
        }
        if (semantic && (o instanceof ContextName || o instanceof LanguageKeywordSnippet
                || o instanceof EnAttachments)) {
            token(c.getName());
            visitFields(o, c);
            return;
        }
        Integer prior = ids.putIfAbsent(o, ids.size());
        if (prior != null) {
            refs++;
            if (active.contains(o)) cycles++;
            token("ref"); token(prior.toString());
            return;
        }
        active.add(o);
        try {
            token(semantic && o instanceof Map<?, ?> && !(o instanceof IdentityHashMap<?, ?>)
                    && !(o instanceof SortedMap<?, ?>) ? "map" : c.getName());
            if (o instanceof IdentityHashMap<?, ?> m) {
                token(Integer.toString(m.size()));
                identityMaps.add(m);
            } else if (o instanceof Map<?, ?> m) {
                token(Integer.toString(m.size()));
                if (m instanceof SortedMap<?, ?> sorted) visit(sorted.comparator());
                var entries = new ArrayList<Map.Entry<?, ?>>(m.entrySet());
                for (var entry : entries) {
                    if (!(entry.getKey() instanceof String))
                        throw new IllegalStateException("Unexpected map key " + entry.getKey());
                }
                // EXACT keeps the observable order of ordered maps and never calls get() while
                // traversing (get() would reorder an access-order LinkedHashMap).
                if (semantic || !(m instanceof SequencedMap<?, ?>))
                    entries.sort(Comparator.comparing(e -> (String) e.getKey()));
                for (var entry : entries) { visit(entry.getKey()); visit(entry.getValue()); }
            } else if (o instanceof List<?> list) {
                token(Integer.toString(list.size()));
                for (var value : list) visit(value);
            } else if (o instanceof Set<?> set) {
                token(Integer.toString(set.size()));
                var values = new ArrayList<Object>(set);
                for (var value : values) {
                    if (!(value instanceof Enum<?>) && !(value instanceof String))
                        throw new IllegalStateException("Unexpected set value " + value);
                }
                // Same EXACT rule for ordered sets (LinkedHashSet/SortedSet); unordered sets stay sorted.
                if (semantic || !(set instanceof SequencedSet<?>))
                    values.sort(Comparator.comparing(Object::toString));
                for (var value : values) visit(value);
            } else if (o instanceof Comparator<?> && o == String.CASE_INSENSITIVE_ORDER) {
                token("String.CASE_INSENSITIVE_ORDER");
            } else if (c.isArray()) {
                int len = Array.getLength(o);
                token(Integer.toString(len));
                for (int i = 0; i < len; i++) visit(Array.get(o, i));
            } else if (c.getName().startsWith(MODEL)) {
                visitFields(o, c);
            } else throw new IllegalStateException("Unsupported graph leaf " + c.getName());
        } finally {
            active.remove(o);
        }
    }

    private void visitFields(Object o, Class<?> c) throws ReflectiveOperationException {
        for (Class<?> t = c; t != Object.class; t = t.getSuperclass()) {
            Field[] fields = t.getDeclaredFields();
            Arrays.sort(fields, Comparator.comparing(Field::getName));
            for (var f : fields) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (Modifier.isTransient(f.getModifiers())) transients.add(t.getName() + "." + f.getName());
                token(t.getName() + "." + f.getName());
                f.setAccessible(true);
                visit(f.get(o));
            }
        }
    }

    /** Audit-only single-root digest for the standalone ordering counterexample. */
    static String auditValue(Object value, boolean semantic) throws Exception {
        var g = new Graph();
        g.semantic = semantic;
        g.token("language");
        g.visit(value);
        if (!g.transients.isEmpty() || !g.missing.isEmpty())
            throw new IllegalStateException("Graph missing=" + g.missing + " transient=" + g.transients);
        return "sha256=" + HexFormat.of().formatHex(g.digest.digest());
    }

    private static List<?> list(Object o, String name) throws ReflectiveOperationException {
        var f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (List<?>) f.get(o);
    }

    public static String properties(ContextProvider p) throws ReflectiveOperationException {
        int present = 0, holes = 0, self = 0;
        String example = "-";
        for (var c : p.getContexts()) {
            if (!(c instanceof ContextType type)) continue;
            for (var prop : type.properties()) {
                if (!(prop instanceof PlatformContextProperty)) continue;
                for (var target : list(prop, "types")) {
                    if (target == null) {
                        holes++;
                        if (holes == 1) example = "null:" + type.name() + "." + prop.name();
                    } else {
                        present++;
                        if (target == c) {
                            self++;
                            if (self == 1 && holes == 0) example = "self:" + type.name() + "." + prop.name();
                        }
                    }
                }
            }
        }
        return "propertyTypes present=" + present + " null=" + holes + " directSelf=" + self + " example=" + example;
    }

    public static String query(PairBench.Pair p) throws ReflectiveOperationException {
        var q = Objects.requireNonNull(p.query(), "Missing query provider");
        var contexts = Collections.newSetFromMap(new IdentityHashMap<Context, Boolean>());
        contexts.addAll(p.platform().getContexts());
        int fields = 0, parameters = 0, fieldSlots = 0, parameterSlots = 0;
        int raw = 0, unmatchedRaw = 0, slots = 0, shared = 0, nulls = 0, mismatch = 0, indexFailures = 0;
        for (var table : q.getTables()) {
            for (String name : new String[]{table.name().getName(), table.name().getAlias()}) {
                if (name == null || name.isBlank()) continue;
                if (q.getTablesByName(name).stream().noneMatch(t -> t == table)) indexFailures++;
            }
            fields += table.fields().size();
            parameters += table.parameters().size();
            var members = new ArrayList<Object>(table.fields());
            members.addAll(table.parameters());
            for (var member : members) {
                var expected = new ArrayList<Context>();
                for (var name : list(member, "rawTypes")) {
                    raw++;
                    var target = p.platform().getContextByName((String) name);
                    if (target.isPresent()) expected.add(target.get());
                    else unmatchedRaw++;
                }
                var actual = list(member, "types");
                if (member instanceof ContextQueryTableField) fieldSlots += actual.size();
                else parameterSlots += actual.size();
                if (expected.size() != actual.size()) mismatch++;
                for (int i = 0; i < actual.size(); i++) {
                    var target = actual.get(i);
                    slots++;
                    if (target == null) nulls++;
                    else if (contexts.contains(target)) shared++;
                    if (i >= expected.size() || target != expected.get(i)) mismatch++;
                }
            }
        }
        return "query tables=" + q.getTables().size() + " elements=" + q.getElements().size()
                + " fields=" + fields + " parameters=" + parameters + " raw=" + raw + " unmatchedRaw=" + unmatchedRaw
                + " slots=" + slots + " fieldSlots=" + fieldSlots + " parameterSlots=" + parameterSlots
                + " shared=" + shared + " null=" + nulls + " lookupMismatch=" + mismatch + " tableIndexFailures=" + indexFailures;
    }

}
