package com.github._1c_syntax.bsl.context.platform;

import static com.github._1c_syntax.bsl.context.platform.FlatSchema.*;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Lab snapshot of an already-bound graph. The decoder never calls a model binder. */
final class FlatSnapshotCodec {
    record Roots(PlatformContextProvider platform, PlatformQueryContextProvider query) {}

    private FlatSnapshotCodec() {}

    static void write(Path path, PlatformContextProvider platform, PlatformQueryContextProvider query)
            throws IOException {
        try {
            FlatWire.write(path, new Encoder().capture(Objects.requireNonNull(platform),
                                                       Objects.requireNonNull(query)));
        } catch (ReflectiveOperationException | RuntimeException ex) {
            throw new IOException("Cannot capture model graph", ex);
        }
    }

    static Roots read(Path path) throws IOException {
        var image = FlatWire.read(path);
        try {
            return new Decoder(image).restore();
        } catch (ReflectiveOperationException | RuntimeException ex) {
            throw new IOException("Cannot restore model graph", ex);
        }
    }

    private static final class Encoder {
        private final IdentityHashMap<Object, Integer> ids = new IdentityHashMap<>();
        private final ArrayList<Object> objects = new ArrayList<>();
        private final Map<String, Integer> pool = new HashMap<>();
        private final ArrayList<String> strings = new ArrayList<>();
        private int totalSlots;

        FlatWire.Image capture(PlatformContextProvider platform, PlatformQueryContextProvider query)
                throws IOException, ReflectiveOperationException {
            int platformId = id(platform);
            int queryId = id(query);
            var nodes = new ArrayList<FlatWire.Node>();
            nodes.add(null); // object ID 0
            // Iterative discovery: each object's ID exists before any outgoing edge is captured.
            for (int i = 0; i < objects.size(); i++) nodes.add(captureNode(objects.get(i)));
            return new FlatWire.Image(platformId, queryId, strings, nodes.toArray(FlatWire.Node[]::new));
        }

        private int id(Object value) throws IOException {
            if (value == null) return 0;
            Integer previous = ids.get(value);
            if (previous != null) return previous;
            int id = FlatWire.limit(objects.size() + 1, FlatWire.MAX_NODES, "node count");
            ids.put(value, id);
            objects.add(value);
            return id;
        }

        private int text(String value) throws IOException {
            Integer previous = pool.get(value);
            if (previous != null) return previous;
            FlatWire.limit(strings.size() + 1, FlatWire.MAX_STRINGS, "string count");
            int index = strings.size();
            pool.put(value, index);
            strings.add(value);
            return index;
        }

        private FlatWire.Node captureNode(Object value) throws IOException, ReflectiveOperationException {
            int tag = tag(value);
            int meta = 0;
            int[] slots = {};
            switch (tag) {
                case TEXT -> meta = text((String) value);
                case BOOLEAN -> {
                    if (value != Boolean.TRUE && value != Boolean.FALSE) {
                        throw new IOException("Unsupported noncanonical boxed boolean");
                    }
                    meta = value == Boolean.TRUE ? 1 : 0;
                }
                case EMPTY_LIST -> { }
                case ARRAY_LIST, IMMUTABLE_LIST, NULLABLE_IMMUTABLE_LIST -> slots = listSlots((List<?>) value);
                case SYNCHRONIZED_LIST -> {
                    synchronized (value) {
                        slots = listSlots((List<?>) value);
                    }
                }
                case TREE_MAP, LINKED_MAP, IDENTITY_MAP -> {
                    var map = (Map<?, ?>) value;
                    if (tag == TREE_MAP) {
                        var comparator = ((TreeMap<?, ?>) value).comparator();
                        if (comparator == String.CASE_INSENSITIVE_ORDER) meta = 1;
                        else if (comparator != null) throw new IOException("Unsupported tree comparator");
                    } else if (tag == LINKED_MAP) {
                        meta = accessOrdered((LinkedHashMap<?, ?>) value) ? 1 : 0;
                    }
                    FlatWire.limit(map.size(), FlatWire.MAX_CONTAINER_SLOTS / 2, "map size");
                    slots = containerSlots(map.size() * 2);
                    int i = 0;
                    for (var entry : map.entrySet()) {
                        requireMapKey(tag, entry.getKey());
                        slots[i++] = id(entry.getKey());
                        slots[i++] = id(entry.getValue());
                    }
                    if (i != slots.length) throw new IOException("Map changed during capture");
                }
                default -> {
                    var shape = shape(tag);
                    if (shape.constants() != null) {
                        meta = ((Enum<?>) value).ordinal();
                    } else {
                        var fields = shape.fields();
                        slots = slots(fields.length);
                        for (int i = 0; i < fields.length; i++) {
                            var field = fields[i];
                            if (field.getType() == int.class) slots[i] = field.getInt(value);
                            else if (field.getType() == boolean.class) slots[i] = field.getBoolean(value) ? 1 : 0;
                            else slots[i] = id(field.get(value));
                        }
                    }
                }
            }
            return new FlatWire.Node(tag, meta, slots);
        }

        private int[] containerSlots(int count) throws IOException {
            return slots(FlatWire.limit(count, FlatWire.MAX_CONTAINER_SLOTS, "container length"));
        }

        private int[] listSlots(List<?> list) throws IOException {
            var slots = containerSlots(list.size());
            int i = 0;
            for (var entry : list) slots[i++] = id(entry);
            if (i != slots.length) throw new IOException("List changed during capture");
            return slots;
        }

        private int[] slots(int count) throws IOException {
            totalSlots = FlatWire.limit(totalSlots + count, FlatWire.MAX_SLOTS, "total slot count");
            return new int[count];
        }

        @SuppressWarnings("unchecked")
        private static boolean accessOrdered(LinkedHashMap<?, ?> source) {
            // Probe a clone, including for empty maps. Never access a key on the source map.
            var copy = (LinkedHashMap<Object, Object>) source.clone();
            var first = new Object();
            var second = new Object();
            copy.put(first, first);
            copy.put(second, second);
            copy.get(first);
            return copy.lastEntry().getKey() == first;
        }
    }

    private static final class Decoder {
        private final FlatWire.Image image;
        private final FlatWire.Node[] nodes;
        private final Object[] objects;

        Decoder(FlatWire.Image image) {
            this.image = image;
            nodes = image.nodes();
            objects = new Object[nodes.length];
        }

        Roots restore() throws ReflectiveOperationException, IOException {
            checkReachable();
            for (int id = 1; id < nodes.length; id++) {
                var node = nodes[id];
                if (!late(node.tag())) objects[id] = allocate(node);
            }
            finishLate();
            checkCanonicalIds();
            for (int id = 1; id < nodes.length; id++) {
                var node = nodes[id];
                if (node.tag() >= PLATFORM) {
                    var shape = shape(node.tag());
                    if (shape.constructor() == null && shape.constants() == null) {
                        populateFields(shape.fields(), objects[id], node.slots());
                    }
                }
                if (node.tag() == ARRAY_LIST || node.tag() == SYNCHRONIZED_LIST) {
                    populateList(objects[id], node.slots());
                }
            }
            // Ordered maps only accept string keys; identity maps do not hash model state.
            for (int id = 1; id < nodes.length; id++) {
                var node = nodes[id];
                if (node.tag() == TREE_MAP || node.tag() == LINKED_MAP || node.tag() == IDENTITY_MAP) {
                    populateMap(node.tag(), objects[id], node.slots());
                }
            }
            return new Roots((PlatformContextProvider) objects[image.platform()],
                             (PlatformQueryContextProvider) objects[image.query()]);
        }

        private void checkReachable() throws IOException {
            var pending = new int[nodes.length - 1];
            var seen = new boolean[nodes.length];
            pending[0] = image.platform();
            pending[1] = image.query();
            seen[image.platform()] = true;
            seen[image.query()] = true;
            int size = 2;
            for (int i = 0; i < size; i++) {
                var node = nodes[pending[i]];
                for (int j = 0; j < node.slots().length; j++) {
                    if (!ref(node.tag(), j)) continue;
                    int child = node.slots()[j];
                    if (child != 0 && !seen[child]) {
                        seen[child] = true;
                        pending[size++] = child;
                    }
                }
            }
            if (size != pending.length) throw new IOException("Unreachable snapshot object");
        }

        private Object allocate(FlatWire.Node node) throws IOException {
            return switch (node.tag()) {
                // The pool shares UTF-8 bytes by value, not object IDs. Don't intern decoded strings.
                case TEXT -> new String(image.strings().get(node.meta()));
                case BOOLEAN -> Boolean.valueOf(node.meta() != 0);
                case EMPTY_LIST -> Collections.emptyList();
                case ARRAY_LIST -> new ArrayList<>(node.slots().length);
                // The pinned producer makes this wrapper over a private ArrayList, not a shared view.
                case SYNCHRONIZED_LIST -> Collections.synchronizedList(new ArrayList<>(node.slots().length));
                case TREE_MAP -> new TreeMap<String, Object>(
                        node.meta() == 1 ? String.CASE_INSENSITIVE_ORDER : null);
                case LINKED_MAP -> new LinkedHashMap<>(node.slots().length / 2, 0.75f, node.meta() == 1);
                case IDENTITY_MAP -> new IdentityHashMap<>(node.slots().length / 2);
                default -> {
                    var shape = shape(node.tag());
                    yield shape.constants() != null ? shape.constants()[node.meta()]
                            : ModelShells.allocate(shape.type());
                }
            };
        }

        private void finishLate() throws IOException, ReflectiveOperationException {
            var stack = new int[nodes.length];
            var cursor = new int[nodes.length];
            var active = new boolean[nodes.length];
            for (int id = 1; id < nodes.length; id++) {
                if (objects[id] != null) continue;
                int depth = 1;
                stack[0] = id;
                cursor[0] = 0;
                active[id] = true;
                while (depth > 0) {
                    int top = depth - 1;
                    int current = stack[top];
                    var node = nodes[current];
                    if (cursor[top] == node.slots().length) {
                        objects[current] = constructLate(node);
                        active[current] = false;
                        depth--;
                        continue;
                    }
                    int slot = cursor[top]++;
                    if (!ref(node.tag(), slot)) continue;
                    int child = node.slots()[slot];
                    if (child == 0 || objects[child] != null) continue;
                    if (active[child]) throw new IOException("Cycle among constructor-only snapshot nodes");
                    active[child] = true;
                    stack[depth] = child;
                    cursor[depth++] = 0;
                }
            }
        }

        private Object constructLate(FlatWire.Node node) throws ReflectiveOperationException, IOException {
            var slots = node.slots();
            var args = new Object[slots.length];
            if (node.tag() == IMMUTABLE_LIST || node.tag() == NULLABLE_IMMUTABLE_LIST) {
                for (int i = 0; i < args.length; i++) args[i] = objects[slots[i]];
                return frozen(node.tag(), args);
            }
            var shape = shape(node.tag());
            var fields = shape.fields();
            for (int i = 0; i < fields.length; i++) {
                if (fields[i].getType() == int.class) args[i] = slots[i];
                else if (fields[i].getType() == boolean.class) args[i] = slots[i] != 0;
                else args[i] = objects[slots[i]];
            }
            var result = shape.constructor().newInstance(args);
            // A record constructor may normalize inputs; don't silently replace an encoded edge.
            for (int i = 0; i < fields.length; i++) {
                var actual = fields[i].get(result);
                if (ref(node.tag(), i) ? actual != args[i] : !actual.equals(args[i])) {
                    throw new IOException("Record changed snapshot component: " + fields[i]);
                }
            }
            return result;
        }

        private void checkCanonicalIds() throws IOException {
            var seen = new IdentityHashMap<Object, Boolean>();
            for (int id = 1; id < nodes.length; id++) {
                var node = nodes[id];
                int tag = node.tag();
                if (tag == BOOLEAN || tag == EMPTY_LIST
                        || (tag == IMMUTABLE_LIST || tag == NULLABLE_IMMUTABLE_LIST) && node.slots().length == 0
                        || tag >= PLATFORM && shape(tag).constants() != null) {
                    if (seen.put(objects[id], Boolean.TRUE) != null) {
                        throw new IOException("Multiple object IDs for one canonical value");
                    }
                }
            }
        }

        private void populateFields(Field[] fields, Object target, int[] slots) throws IllegalAccessException {
            for (int i = 0; i < fields.length; i++) {
                var field = fields[i];
                if (field.getType() == int.class) field.setInt(target, slots[i]);
                else if (field.getType() == boolean.class) field.setBoolean(target, slots[i] != 0);
                else field.set(target, objects[slots[i]]);
            }
        }

        @SuppressWarnings("unchecked")
        private void populateList(Object target, int[] slots) {
            var list = (List<Object>) target;
            for (int id : slots) list.add(objects[id]);
        }

        @SuppressWarnings("unchecked")
        private void populateMap(int tag, Object target, int[] slots) throws IOException {
            var map = (Map<Object, Object>) target;
            for (int i = 0; i < slots.length; i += 2) {
                var key = objects[slots[i]];
                requireMapKey(tag, key);
                map.put(key, objects[slots[i + 1]]);
                if (map.size() != i / 2 + 1) throw new IOException("Duplicate snapshot map key");
            }
        }
    }

    private static void requireMapKey(int tag, Object key) throws IOException {
        if (tag != IDENTITY_MAP && !(key instanceof String) && (key != null || tag == TREE_MAP)) {
            throw new IOException("Unsupported ordered snapshot map key");
        }
    }
}
