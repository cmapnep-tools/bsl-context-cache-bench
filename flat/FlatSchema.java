package com.github._1c_syntax.bsl.context.platform;

import com.github._1c_syntax.bsl.context.api.AccessMode;
import com.github._1c_syntax.bsl.context.api.Availability;
import com.github._1c_syntax.bsl.context.api.ContextName;
import com.github._1c_syntax.bsl.context.api.LanguageKeywordCategory;
import com.github._1c_syntax.bsl.context.api.LanguageKeywordSnippet;
import com.github._1c_syntax.bsl.context.api.QueryElementCategory;
import com.github._1c_syntax.bsl.context.api.QueryFunctionGroup;
import com.github._1c_syntax.bsl.context.platform.internal.PlatformContextStorage;
import com.github._1c_syntax.bsl.context.platform.primitive.ArbitraryType;
import com.github._1c_syntax.bsl.context.platform.primitive.PrimitivePlaceholderType;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/** Closed tag and field order for the pinned model. No names are read from the snapshot. */
final class FlatSchema {
    // Bump when tag assignments, fields/types, enums or collection semantics change.
    static final int ID = 1;
    static final int TEXT = 1;
    static final int BOOLEAN = 2;
    static final int ARRAY_LIST = 3;
    static final int IMMUTABLE_LIST = 4;
    static final int NULLABLE_IMMUTABLE_LIST = 5;
    static final int EMPTY_LIST = 6;
    static final int TREE_MAP = 7;
    static final int LINKED_MAP = 8;
    static final int IDENTITY_MAP = 9;
    static final int SYNCHRONIZED_LIST = 10;
    static final int PLATFORM = 32;
    static final int QUERY = 33;

    private static final Class<?> SMALL_LIST = List.of(1).getClass();
    private static final Class<?> LARGE_LIST = List.of().getClass();
    private static final Class<?> LEGACY_EMPTY_LIST = Collections.emptyList().getClass();
    private static final Class<?> SYNCHRONIZED_RANDOM_LIST =
            Collections.synchronizedList(new ArrayList<>()).getClass();
    private static final Shape[] BY_TAG = new Shape[64];
    private static final Map<Class<?>, Shape> BY_CLASS = new HashMap<>();

    static {
        model(PLATFORM, PlatformContextProvider.class, "storage enAttachments");
        model(QUERY, PlatformQueryContextProvider.class,
                "tables elements tablesByName tablesByNameAll elementsByName");
        model(34, PlatformContextStorage.class,
                "contexts globalContext contextsByNames allContextsByNames");
        model(35, ContextName.class, "name alias");
        model(36, PlatformContextType.class, """
                name methods constructors events properties formParameters description notes availabilities
                sinceVersion deprecatedSinceVersion examples seeAlso recommendedReplacements pagePath""");
        model(37, PlatformContextProperty.class, """
                name accessMode availabilities description sinceVersion deprecatedSinceVersion recommendedReplacements
                notes seeAlso examples types rawTypes rawCollectionElementTypes collectionElementTypes""");
        model(38, PlatformContextCollection.class, """
                name methods constructors events properties description notes availabilities sinceVersion
                deprecatedSinceVersion examples seeAlso recommendedReplacements pagePath rawCollectionElementTypes
                collectionElementTypes supportsForEach forEachDescription supportsIndexAccess indexAccessDescription""");
        model(39, PlatformContextConstructor.class, """
                name parameters description sinceVersion deprecatedSinceVersion syntaxText
                recommendedReplacements examples seeAlso""");
        model(40, PlatformContextEnum.class, """
                name values valueType description notes availabilities sinceVersion deprecatedSinceVersion
                examples seeAlso recommendedReplacements pagePath""");
        model(41, PlatformContextEnumValue.class,
                "name description sinceVersion deprecatedSinceVersion recommendedReplacements");
        model(42, PlatformContextEvent.class, """
                name signatures description availabilities sinceVersion deprecatedSinceVersion
                recommendedReplacements notes examples seeAlso""");
        model(43, PlatformContextFormParameter.class, """
                name description key sinceVersion deprecatedSinceVersion recommendedReplacements rawTypes seeAlso types""");
        model(44, PlatformContextMethod.class, """
                name signatures returnValues description availabilities sinceVersion deprecatedSinceVersion
                returnValueDescription notes examples seeAlso recommendedReplacements async rawReturnValues""");
        model(45, PlatformContextMethodSignature.class, "name parameters description syntaxText");
        model(46, PlatformContextSignatureParameter.class,
                "name isRequired types description defaultValue variadic rawTypes");
        model(47, PlatformGlobalContext.class, """
                name methods externalConnectionModuleEvents sessionModuleEvents ordinaryApplicationEvents
                applicationEvents properties sinceVersion deprecatedSinceVersion""");
        model(48, PlatformLanguageKeyword.class,
                "name category description snippet descriptionEn descriptionByParent descriptionByParentEn");
        model(49, LanguageKeywordSnippet.class, "ru en");
        model(50, EnAttachments.class,
                "description returnValueDescription notes examples seeAlso forEachDescription indexAccessDescription");
        model(51, PlatformQueryElement.class, """
                name category description examples descriptionEn examplesEn seeAlso seeAlsoEn functionGroup parent
                children syntaxRule parameters pagePath""");
        model(52, PlatformQueryParameter.class, "position description descriptionEn types optional");
        model(53, PlatformQueryTable.class,
                "name fields parameters correspondence syntaxText description descriptionEn examples examplesEn pagePath");
        model(54, PlatformQueryTableField.class, "name description descriptionEn notes rawTypes types pagePath");
        model(55, PlatformQueryTableParameter.class, "name description descriptionEn required rawTypes types pagePath");
        model(56, ArbitraryType.class, "");
        model(57, PrimitivePlaceholderType.class, "name description");
        model(58, AccessMode.class, "");
        model(59, Availability.class, "");
        model(60, LanguageKeywordCategory.class, "");
        model(61, QueryElementCategory.class, "");
        model(62, QueryFunctionGroup.class, "");
    }

    private FlatSchema() {}

    static Shape shape(int tag) throws IOException {
        if (tag < PLATFORM || tag >= BY_TAG.length || BY_TAG[tag] == null) {
            throw new IOException("Unknown node tag: " + tag);
        }
        return BY_TAG[tag];
    }

    static int tag(Object value) throws IOException {
        var type = value.getClass();
        if (type == String.class) return TEXT;
        if (type == Boolean.class) return BOOLEAN;
        if (type == ArrayList.class) return ARRAY_LIST;
        if (type == SYNCHRONIZED_RANDOM_LIST) return SYNCHRONIZED_LIST;
        if (type == TreeMap.class) return TREE_MAP;
        if (type == LinkedHashMap.class) return LINKED_MAP;
        if (type == IdentityHashMap.class) return IDENTITY_MAP;
        if (type == LEGACY_EMPTY_LIST) return EMPTY_LIST;
        if (type == SMALL_LIST) return IMMUTABLE_LIST;
        if (type == LARGE_LIST) {
            var list = (List<?>) value;
            // JDK ListN is shared by List.of and Stream.toList, with different null policies.
            if (list.stream().anyMatch(x -> x == null) || List.copyOf(list) != list) {
                return NULLABLE_IMMUTABLE_LIST;
            }
            return IMMUTABLE_LIST;
        }
        var shape = BY_CLASS.get(value instanceof Enum<?> e ? e.getDeclaringClass() : type);
        if (shape != null) return shape.tag();
        throw new IOException("Unsupported snapshot class: " + type.getName());
    }

    static boolean late(int tag) {
        return tag == IMMUTABLE_LIST || tag == NULLABLE_IMMUTABLE_LIST
                || tag >= PLATFORM && BY_TAG[tag].constructor() != null;
    }

    static boolean ref(int tag, int slot) {
        return tag < PLATFORM || !BY_TAG[tag].fields()[slot].getType().isPrimitive();
    }

    static List<?> frozen(int tag, Object[] elements) {
        return tag == IMMUTABLE_LIST ? List.of(elements) : Stream.of(elements).toList();
    }

    private static void model(int tag, Class<?> type, String names) {
        try {
            var ordered = names.isBlank() ? new String[0] : names.strip().split("\\s+");
            var fields = new Field[ordered.length];
            Constructor<?> constructor = null;
            Object[] constants = type.getEnumConstants();
            if (constants == null) {
                for (var base = type.getSuperclass(); base != Object.class && base != Record.class;
                     base = base.getSuperclass()) {
                    if (instanceCount(base) != 0) {
                        throw new IllegalStateException("Unregistered inherited fields: " + base.getName());
                    }
                }
                if (instanceCount(type) != ordered.length) {
                    throw new IllegalStateException("Field count mismatch: " + type.getName());
                }
                if (Set.copyOf(Arrays.asList(ordered)).size() != ordered.length) {
                    throw new IllegalStateException("Duplicate field name: " + type.getName());
                }
                for (int i = 0; i < fields.length; i++) {
                    var field = type.isRecord() ? type.getDeclaredField(ordered[i])
                            : ModelShells.instanceField(type, ordered[i]);
                    if (type.isRecord()) field.setAccessible(true); // read only
                    var fieldType = field.getType();
                    if (fieldType.isPrimitive() && fieldType != int.class && fieldType != boolean.class) {
                        throw new IllegalStateException("Unsupported primitive field: " + field);
                    }
                    fields[i] = field;
                }
                if (type.isRecord()) {
                    var components = type.getRecordComponents();
                    if (components.length != fields.length) {
                        throw new IllegalStateException("Record shape mismatch: " + type.getName());
                    }
                    var parameterTypes = new Class<?>[fields.length];
                    for (int i = 0; i < fields.length; i++) {
                        if (!components[i].getName().equals(fields[i].getName())) {
                            throw new IllegalStateException("Record component order mismatch: " + type.getName());
                        }
                        parameterTypes[i] = components[i].getType();
                    }
                    constructor = type.getDeclaredConstructor(parameterTypes);
                }
            }
            BY_TAG[tag] = new Shape(tag, type, fields, constructor, constants);
            BY_CLASS.put(type, BY_TAG[tag]);
        } catch (ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private static long instanceCount(Class<?> type) {
        return Arrays.stream(type.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers())).count();
    }

    record Shape(int tag, Class<?> type, Field[] fields, Constructor<?> constructor,
                 Object[] constants) {}
}
