package com.github._1c_syntax.bsl.context.platform;

import java.lang.reflect.Array;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.SequencedSet;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;

/**
 * EXACT walk adapted from v1b Graph. Independent of the codec's schema, node IDs
 * and wire format. One identity table across both roots; EN keys must already
 * be reachable without following the identity index.
 */
final class FlatGraphAudit {
    private static final String MODEL = "com.github._1c_syntax.bsl.context.";
    private final Map<Object, Integer> ids = new IdentityHashMap<>();
    private final Set<Object> active = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<IdentityHashMap<?, ?>> identityMaps = new ArrayList<>();
    private final MessageDigest digest = MessageDigest.getInstance("SHA-256");
    private final Class<?> immutableLarge = List.of().getClass();
    private int identityEntries, nulls, refs, cycles;

    private FlatGraphAudit() throws NoSuchAlgorithmException {}

    static String exact(PlatformContextProvider platform, PlatformQueryContextProvider query) throws Exception {
        var audit = new FlatGraphAudit();
        audit.token("flat-exact-1");
        audit.token("language");
        audit.visit(platform);
        audit.token("query");
        audit.visit(query);
        // Check all keys against the primary walk, not against other EN attachments.
        var primary = new IdentityHashMap<>(audit.ids);
        for (int i = 0; i < audit.identityMaps.size(); i++) {
            var map = audit.identityMaps.get(i);
            audit.identityEntries += map.size();
            var entries = new ArrayList<>(map.entrySet());
            if (entries.stream().anyMatch(e -> !primary.containsKey(e.getKey()))) {
                throw new IllegalStateException("Detached identity key");
            }
            entries.sort(Comparator.comparingInt(e -> primary.get(e.getKey())));
            for (var entry : entries) {
                audit.visit(entry.getKey());
                audit.visit(entry.getValue());
            }
        }
        return "nodes=" + audit.ids.size() + " identityEntries=" + audit.identityEntries
                + " detached=0 nulls=" + audit.nulls + " refs=" + audit.refs + " cycles=" + audit.cycles
                + " sha256=" + HexFormat.of().formatHex(audit.digest.digest());
    }

    private void token(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        for (int shift = 24; shift >= 0; shift -= 8) digest.update((byte) (bytes.length >>> shift));
        digest.update(bytes);
    }

    private void visit(Object value) throws ReflectiveOperationException {
        if (value == null) {
            nulls++;
            token("null");
            return;
        }
        Integer prior = ids.putIfAbsent(value, ids.size());
        if (prior != null) {
            refs++;
            if (active.contains(value)) cycles++;
            token("ref");
            token(prior.toString());
            return;
        }
        Class<?> type = value.getClass();
        token(type.getName());
        active.add(value);
        try {
            if (value instanceof String || value instanceof Number || value instanceof Boolean
                    || value instanceof Character) {
                token(value.toString());
            } else if (value instanceof Enum<?> constant) {
                token(constant.name());
            } else if (value instanceof IdentityHashMap<?, ?> map) {
                token(Integer.toString(map.size()));
                identityMaps.add(map);
            } else if (value instanceof Map<?, ?> map) {
                visitMap(map);
            } else if (value instanceof List<?> list) {
                if (type == immutableLarge) {
                    // Same JDK class for List.of and Stream.toList; check observable null policy.
                    boolean acceptsNull;
                    try {
                        list.contains(null);
                        acceptsNull = true;
                    } catch (NullPointerException ex) {
                        acceptsNull = false;
                    }
                    token(Boolean.toString(acceptsNull));
                }
                token(Integer.toString(list.size()));
                for (var element : list) visit(element);
            } else if (value instanceof Set<?> set) {
                if (set instanceof SortedSet<?> sorted) visit(sorted.comparator());
                token(Integer.toString(set.size()));
                var elements = new ArrayList<>(set);
                for (var element : elements) {
                    if (!(element instanceof Enum<?>) && !(element instanceof String)) {
                        throw new IllegalStateException("Unexpected set element type");
                    }
                }
                if (!(set instanceof SequencedSet<?>)) {
                    elements.sort(Comparator.comparing(e -> e instanceof Enum<?> en
                            ? en.getDeclaringClass().getName() + ":" + en.name() : (String) e));
                }
                for (var element : elements) visit(element);
            } else if (value == String.CASE_INSENSITIVE_ORDER) {
                token("String.CASE_INSENSITIVE_ORDER");
            } else if (type.isArray()) {
                int length = Array.getLength(value);
                token(Integer.toString(length));
                for (int i = 0; i < length; i++) {
                    var element = Array.get(value, i);
                    if (type.getComponentType().isPrimitive()) token(element.toString());
                    else visit(element);
                }
            } else if (type.getName().startsWith(MODEL)) {
                visitFields(value);
            } else {
                throw new IllegalStateException("Unsupported graph leaf " + type.getName());
            }
        } finally {
            active.remove(value);
        }
    }

    private void visitMap(Map<?, ?> map) throws ReflectiveOperationException {
        token(Integer.toString(map.size()));
        if (map instanceof SortedMap<?, ?> sorted) visit(sorted.comparator());
        if (map instanceof LinkedHashMap<?, ?>) {
            var accessOrder = LinkedHashMap.class.getDeclaredField("accessOrder");
            accessOrder.setAccessible(true);
            token(Boolean.toString(accessOrder.getBoolean(map)));
        }
        var entries = new ArrayList<>(map.entrySet());
        for (var entry : entries) {
            if (entry.getKey() != null && !(entry.getKey() instanceof String)) {
                throw new IllegalStateException("Unexpected map key type");
            }
        }
        // Never get() a map entry: access-order maps would be mutated.
        if (!(map instanceof SequencedMap<?, ?>)) {
            entries.sort(Comparator.comparing(e -> (String) e.getKey(), Comparator.nullsFirst(
                    Comparator.naturalOrder())));
        }
        for (var entry : entries) {
            visit(entry.getKey());
            visit(entry.getValue());
        }
    }

    private void visitFields(Object value) throws ReflectiveOperationException {
        for (Class<?> type = value.getClass(); type != Object.class; type = type.getSuperclass()) {
            var fields = type.getDeclaredFields();
            Arrays.sort(fields, Comparator.comparing(f -> f.getName()));
            for (var field : fields) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                token(type.getName() + "." + field.getName());
                field.setAccessible(true);
                var member = field.get(value);
                // Primitive boxing by reflection does not represent an edge in the model.
                if (field.getType().isPrimitive()) token(member.toString());
                else visit(member);
            }
        }
    }
}
