package com.github._1c_syntax.bsl.context.platform;

import com.github._1c_syntax.bsl.context.api.AccessMode;
import com.github._1c_syntax.bsl.context.api.Context;
import com.github._1c_syntax.bsl.context.api.ContextName;
import com.github._1c_syntax.bsl.context.api.LanguageKeywordCategory;
import com.github._1c_syntax.bsl.context.platform.internal.PlatformContextStorage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Stream;

/** Separate writer, reader and malformed-input entry points for the small public fixture. */
public final class FlatCodecCheck {
    private static final String EQUAL_KEY = "Attachment on the equal, distinct key";
    private static final String TEXT = "Exemple \u00e0 partager \ud83d\udcda";

    private FlatCodecCheck() {}

    public static void main(String[] args) throws Exception {
        var path = Path.of(args[1]);
        switch (args[0]) {
            case "write" -> write(path);
            case "read" -> check(FlatSnapshotCodec.read(path));
            case "reject" -> reject(path, args[2]);
            default -> throw new IllegalArgumentException("Expected write, read or reject");
        }
        System.out.println("FLAT_" + args[0].toUpperCase(java.util.Locale.ROOT) + ",OK,pid="
                           + ProcessHandle.current().pid());
    }

    private static void write(Path path) throws Exception {
        var seed = ModelIdentityCheck.seed();
        ModelIdentityCheck.checkLinks(seed);
        var type = (PlatformContextType) seed.platform().getContexts().getFirst();
        var property = (PlatformContextProperty) type.properties().getFirst();
        var table = seed.query().getTables().getFirst();
        set(get(seed.platform(), "storage"), "contexts",
                Collections.synchronizedList(new ArrayList<>(seed.platform().getContexts())));
        var text = new String(TEXT);
        var examples = List.of(text, new String(TEXT), text);
        set(property, "examples", examples);
        set(property, "seeAlso", Collections.emptyList());
        set(property, "rawCollectionElementTypes", Stream.of("one", null, "two").toList());
        set(table, "examples", examples);
        set(table, "correspondence", Boolean.TRUE);
        var equal = ModelIdentityCheck.newType(type.name(), type.properties());
        require(equal != type && equal.equals(type), "Broken equal-key fixture");
        seed.platform().putEnAttachments(equal, new EnAttachments(
                EQUAL_KEY, "", "", examples, List.of(), "", ""));
        require(seed.platform().getEnAttachments(equal).examples() == examples, "Broken shared-list fixture");
        var keyword = PlatformLanguageKeyword.builder().name(new ContextName("Word", "Keyword"))
                .category(LanguageKeywordCategory.STATEMENT).description("").build();
        var descriptions = new LinkedHashMap<String, String>(4, .75f, true);
        descriptions.put("second", "B");
        descriptions.put("first", "A");
        set(keyword, "descriptionByParent", descriptions);
        seed.platform().putDescriptionEn(keyword, "Ordered map witness");
        var parameter = PlatformQueryParameter.builder().position(73).optional(true).build();
        seed.platform().putDescriptionEn(parameter, "Primitive fields witness");
        FlatSnapshotCodec.write(path, seed.platform(), seed.query());
    }

    private static void check(FlatSnapshotCodec.Roots roots) throws Exception {
        // No seed construction, second snapshot read or source graph on the reader path.
        ModelIdentityCheck.checkLinks(new ModelIdentityCheck.Roots(roots.platform(), roots.query()));
        var type = (PlatformContextType) roots.platform().getContexts().getFirst();
        var property = (PlatformContextProperty) type.properties().getFirst();
        var table = roots.query().getTables().getFirst();
        require(property.accessMode() == AccessMode.READ, "Enum constant was not preserved");
        require(table.correspondence().orElseThrow(), "Boxed boolean was not preserved");
        require(get(table, "descriptionEn") == null, "Null field was not preserved");
        require(get(property, "types").getClass() == ArrayList.class, "Mutable list kind was lost");
        require(get(property, "seeAlso") == Collections.emptyList(), "Legacy empty list kind was lost");
        var nullable = (List<?>) get(property, "rawCollectionElementTypes");
        require(nullable.getClass() == Stream.of(1).toList().getClass()
                && nullable.equals(Arrays.asList("one", null, "two")), "Nullable list kind or contents lost");

        var attachments = (IdentityHashMap<?, ?>) get(roots.platform(), "enAttachments");
        var equal = attachments.keySet().stream().filter(k -> k != type && type.equals(k)).findFirst().orElseThrow();
        require(roots.platform().getDescriptionEn(equal).equals(EQUAL_KEY), "Equal identity keys collapsed");
        var immutable = (List<?>) get(property, "examples");
        require(immutable.getClass() == List.of(1, 2, 3).getClass()
                && immutable == get(table, "examples")
                && immutable == roots.platform().getEnAttachments(equal).examples(),
                "Immutable list identity was lost across roots or by the record constructor");
        require(immutable.equals(List.of(TEXT, TEXT, TEXT)) && immutable.get(0) == immutable.get(2)
                && immutable.get(0) != immutable.get(1), "UTF-8 pool merged distinct string IDs");

        var storage = (PlatformContextStorage) get(roots.platform(), "storage");
        require(get(storage, "contexts").getClass() == Collections.synchronizedList(new ArrayList<>()).getClass(),
                "Synchronized storage list kind was lost");
        var index = (TreeMap<?, ?>) get(storage, "contextsByNames");
        require(index.comparator() == String.CASE_INSENSITIVE_ORDER
                && new ArrayList<>(index.keySet()).equals(List.of("Item", "Node")), "Tree index semantics lost");
        var alien = ModelIdentityCheck.newType(type.name(), type.properties());
        require(alien != type && alien.equals(type) && !attachments.containsKey(alien)
                && roots.platform().getEnAttachments(alien) == EnAttachments.EMPTY,
                "False positive on a value-equal foreign identity key");
        checkForeignQueryReference(roots, type, alien);

        var keyword = (PlatformLanguageKeyword) attachments.keySet().stream()
                .filter(PlatformLanguageKeyword.class::isInstance).findFirst().orElseThrow();
        var ordered = (LinkedHashMap<?, ?>) get(keyword, "descriptionByParent");
        require(new ArrayList<>(ordered.keySet()).equals(List.of("second", "first")), "Map order was lost");
        require(ordered.get("second").equals("B") && ordered.lastEntry().getKey().equals("second"),
                "Access order was lost");
        var parameter = (PlatformQueryParameter) attachments.keySet().stream()
                .filter(PlatformQueryParameter.class::isInstance).findFirst().orElseThrow();
        require(parameter.position() == 73 && parameter.isOptional(), "Primitive fields were not preserved");
    }

    @SuppressWarnings("unchecked")
    private static void checkForeignQueryReference(FlatSnapshotCodec.Roots roots, Context type, Context alien)
            throws ReflectiveOperationException {
        var field = roots.query().getTables().getFirst().fields().getFirst();
        var types = (List<Context>) get(field, "types");
        types.set(0, alien);
        try {
            var actual = field.types().getFirst();
            require(actual.equals(type) && actual != type
                    && roots.platform().getEnAttachments(actual) == EnAttachments.EMPTY,
                    "A value-equal foreign query target was mistaken for the restored shared target");
        } finally {
            types.set(0, type);
        }
    }

    private static void reject(Path path, String reason) throws Exception {
        try {
            FlatSnapshotCodec.read(path);
        } catch (IOException ex) {
            require(ex.getMessage().contains(reason), "Wrong rejection: " + ex);
            System.out.println("REJECTED," + ex.getMessage());
            return;
        }
        throw new AssertionError("Malformed snapshot was accepted: " + path.getFileName());
    }

    private static void set(Object value, String name, Object fieldValue) throws ReflectiveOperationException {
        ModelShells.set(value, value.getClass(), name, fieldValue);
    }

    private static Object get(Object value, String name) throws ReflectiveOperationException {
        return ModelShells.instanceField(value.getClass(), name).get(value);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
