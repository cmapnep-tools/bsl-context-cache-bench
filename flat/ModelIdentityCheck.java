package com.github._1c_syntax.bsl.context.platform;

import com.github._1c_syntax.bsl.context.api.AccessMode;
import com.github._1c_syntax.bsl.context.api.Context;
import com.github._1c_syntax.bsl.context.api.ContextName;
import com.github._1c_syntax.bsl.context.api.ContextProperty;
import com.github._1c_syntax.bsl.context.platform.internal.PlatformContextStorage;
import java.io.Serializable;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.objenesis.ObjenesisStd;

/** A small bound fixture using real model classes, rebuilt without binding a second time. */
public final class ModelIdentityCheck {
    private static final String TYPE = "Node";
    private static final String ALIAS = "Item";
    private static final String TABLE = "Nodes";
    private static final String DESCRIPTION = "An attachment keyed by object identity";

    record Roots(PlatformContextProvider platform, PlatformQueryContextProvider query) {}

    private ModelIdentityCheck() {}

    public static void main(String[] args) throws Exception {
        require(Runtime.version().version().equals(List.of(25, 0, 2)), "JDK must be 25.0.2");
        require(System.getProperty("java.class.path").equals(args[3]), "Unexpected JVM classpath");
        var model = Path.of(args[0]);
        for (var type : List.of(PlatformContextType.class, PlatformContextProperty.class,
                                PlatformContextProvider.class, PlatformContextStorage.class,
                                PlatformQueryContextProvider.class, PlatformQueryTable.class,
                                PlatformQueryTableField.class, ContextName.class, EnAttachments.class)) {
            checkOrigin(type, model);
            require(!Serializable.class.isAssignableFrom(type), type.getName() + " is Serializable");
            require(Arrays.stream(type.getDeclaredFields()).noneMatch(
                    f -> f.getName().equals("serialVersionUID")), type.getName() + " has a UID");
        }
        checkOrigin(ModelIdentityCheck.class, Path.of(args[1]));
        checkOrigin(ModelShells.class, Path.of(args[1]));
        checkOrigin(ObjenesisStd.class, Path.of(args[2]));
        require(PlatformContextType.class.isRecord(), "PlatformContextType is not a record");

        var original = seed();
        checkLinks(original);
        var queryTypes = new ArrayList<Context>();
        var restored = restore(original, queryTypes);
        checkLinks(restored);

        var type = platformType(restored);
        require(type != platformType(original) && type.properties().getFirst()
                != platformType(original).properties().getFirst(), "Reused original objects");
        var duplicate = newType(type.name(), type.properties());
        require(duplicate != type && duplicate.equals(type), "Invalid equal-but-distinct control");
        queryTypes.set(0, duplicate);
        var wrongTarget = queryType(restored);
        require(wrongTarget != type, "Lost identity not detected by reference comparison");
        require(restored.platform().getEnAttachments(wrongTarget) == EnAttachments.EMPTY,
                "Lost identity not detected by the provider's IdentityHashMap");
        queryTypes.set(0, type);
        checkLinks(restored);

        System.out.println("MODEL_ORIGIN_AND_CLASSPATH,OK");
        System.out.println("MODEL_IDENTITY_CHECK,OK (provider shells, record, cycle, sharing, negative control)");
    }

    static Roots seed() {
        var property = PlatformContextProperty.builder()
                .name(new ContextName("Parent", "Owner")).accessMode(AccessMode.READ)
                .description("").availabilities(List.of()).rawTypes(List.of(TYPE)).build();
        var type = newType(new ContextName(TYPE, ALIAS), List.of(property));
        var platform = new PlatformContextProvider(
                new PlatformContextStorage(new ArrayList<>(List.of(type))));
        platform.putDescriptionEn(type, DESCRIPTION);
        var field = PlatformQueryTableField.builder()
                .name(new ContextName("NodeField", "ItemField")).rawTypes(List.of(ALIAS)).build();
        var table = PlatformQueryTable.builder().name(new ContextName(TABLE, "Items"))
                .fields(List.of(field)).build();
        return new Roots(platform, new PlatformQueryContextProvider(platform, List.of(table), List.of()));
    }

    private static Roots restore(Roots original, List<Context> queryTypes) throws Exception {
        var oldType = platformType(original);
        var oldProperty = (PlatformContextProperty) oldType.properties().getFirst();
        var oldTable = (PlatformQueryTable) original.query().getTables().getFirst();
        var oldField = (PlatformQueryTableField) oldTable.fields().getFirst();
        var platform = ModelShells.allocate(PlatformContextProvider.class);
        var query = ModelShells.allocate(PlatformQueryContextProvider.class);
        var storage = ModelShells.allocate(PlatformContextStorage.class);
        var property = ModelShells.allocate(PlatformContextProperty.class);
        var field = ModelShells.allocate(PlatformQueryTableField.class);
        var table = ModelShells.allocate(PlatformQueryTable.class);
        requireBlank(platform);
        requireBlank(query);
        requireBlank(property);

        // The record may hold a not-yet-filled property; its own fields are never written.
        var type = newType(copyName(oldType.name()), List.of(property));
        require(type.description().isEmpty(), "Record constructor did not normalize null");
        copyFixtureFields(oldProperty, property, Map.of(
                "types", new ArrayList<>(List.of(type)), "collectionElementTypes", new ArrayList<>()));
        queryTypes.add(type);
        copyFixtureFields(oldField, field, Map.of("types", queryTypes));
        copyFixtureFields(oldTable, table, Map.of("fields", List.of(field)));

        ModelShells.set(storage, PlatformContextStorage.class, "contexts", List.of(type));
        ModelShells.set(storage, PlatformContextStorage.class, "contextsByNames", index(type.name(), type));
        ModelShells.set(storage, PlatformContextStorage.class, "allContextsByNames",
                        index(type.name(), List.of(type)));
        var attachments = new IdentityHashMap<Object, EnAttachments>();
        attachments.put(type, EnAttachments.ofDescription(original.platform().getDescriptionEn(oldType)));
        ModelShells.set(platform, PlatformContextProvider.class, "storage", storage);
        ModelShells.set(platform, PlatformContextProvider.class, "enAttachments", attachments);

        ModelShells.set(query, PlatformQueryContextProvider.class, "tables", List.of(table));
        ModelShells.set(query, PlatformQueryContextProvider.class, "elements", List.of());
        ModelShells.set(query, PlatformQueryContextProvider.class, "tablesByName", index(table.name(), table));
        ModelShells.set(query, PlatformQueryContextProvider.class, "tablesByNameAll",
                        index(table.name(), List.of(table)));
        ModelShells.set(query, PlatformQueryContextProvider.class, "elementsByName",
                        new TreeMap<>(String.CASE_INSENSITIVE_ORDER));
        return new Roots(platform, query);
    }

    /** Fixture-only copying: references with identity are supplied explicitly. */
    private static void copyFixtureFields(Object source, Object shell, Map<String, ?> links)
            throws ReflectiveOperationException {
        var owner = source.getClass();
        for (var declared : owner.getDeclaredFields()) {
            if (Modifier.isStatic(declared.getModifiers())) {
                continue;
            }
            var name = declared.getName();
            var field = ModelShells.instanceField(owner, name);
            field.set(shell, links.containsKey(name) ? links.get(name) : copyLeaf(field.get(source)));
        }
    }

    private static Object copyLeaf(Object value) {
        if (value == null || value instanceof String || value instanceof Enum<?> || value instanceof Boolean) {
            return value;
        }
        if (value instanceof ContextName name) {
            return copyName(name);
        }
        if (value instanceof List<?> list && list.stream().allMatch(
                x -> x instanceof String || x instanceof Enum<?>)) {
            return List.copyOf(list);
        }
        throw new AssertionError("Unexpected implicit fixture reference: " + value.getClass().getName());
    }

    private static ContextName copyName(ContextName name) {
        return new ContextName(name.getName(), name.getAlias());
    }

    static PlatformContextType newType(ContextName name, List<ContextProperty> properties) {
        return new PlatformContextType(name, List.of(), List.of(), List.of(), properties, null,
                null, null, null, null, null, null, null, null, null);
    }

    private static <T> Map<String, T> index(ContextName name, T value) {
        var result = new TreeMap<String, T>(String.CASE_INSENSITIVE_ORDER);
        result.put(name.getName(), value);
        result.put(name.getAlias(), value);
        return result;
    }

    private static PlatformContextType platformType(Roots roots) {
        return (PlatformContextType) roots.platform().getContextByName("item").orElseThrow();
    }

    private static Context queryType(Roots roots) {
        return only(roots.query().getTableByName("items").orElseThrow().fields().getFirst().types());
    }

    static void checkLinks(Roots roots) {
        var type = platformType(roots);
        require(only(roots.platform().getContexts()) == type, "Platform index lost identity");
        require(only(roots.platform().getContextsByName(TYPE)) == type, "Platform multi-index lost identity");
        require(only(only(type.properties()).types()) == type, "Property self-cycle lost identity");
        require(only(roots.query().getTables()) == only(roots.query().getTablesByName(TABLE)),
                "Query multi-index lost identity");
        var shared = queryType(roots);
        require(shared == type, "Type shared across providers lost identity");
        require(roots.platform().getDescriptionEn(shared).equals(DESCRIPTION),
                "Shared type does not resolve its identity-keyed attachment");
    }

    private static <T> T only(List<T> values) {
        require(values.size() == 1, "Expected exactly one fixture entry");
        return values.getFirst();
    }

    private static void requireBlank(Object shell) throws ReflectiveOperationException {
        var owner = shell.getClass();
        for (var field : owner.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                require(ModelShells.instanceField(owner, field.getName()).get(shell) == null,
                        "Unexpected initialized field: " + field);
            }
        }
    }

    private static void checkOrigin(Class<?> type, Path expected) throws Exception {
        var location = type.getProtectionDomain().getCodeSource().getLocation();
        require(Path.of(location.toURI()).toRealPath().equals(expected.toRealPath()),
                "Unexpected code source for " + type.getName() + ": " + location);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
