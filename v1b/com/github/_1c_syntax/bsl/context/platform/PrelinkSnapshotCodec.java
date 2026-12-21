package com.github._1c_syntax.bsl.context.platform;

import com.github._1c_syntax.bsl.context.api.AccessMode;
import com.github._1c_syntax.bsl.context.api.Availability;
import com.github._1c_syntax.bsl.context.api.Context;
import com.github._1c_syntax.bsl.context.api.ContextConstructor;
import com.github._1c_syntax.bsl.context.api.ContextEnumValue;
import com.github._1c_syntax.bsl.context.api.ContextEvent;
import com.github._1c_syntax.bsl.context.api.ContextFormParameter;
import com.github._1c_syntax.bsl.context.api.ContextMethod;
import com.github._1c_syntax.bsl.context.api.ContextMethodSignature;
import com.github._1c_syntax.bsl.context.api.ContextProperty;
import com.github._1c_syntax.bsl.context.api.ContextQueryElement;
import com.github._1c_syntax.bsl.context.api.ContextQueryParameter;
import com.github._1c_syntax.bsl.context.api.ContextQueryTable;
import com.github._1c_syntax.bsl.context.api.ContextQueryTableField;
import com.github._1c_syntax.bsl.context.api.ContextQueryTableParameter;
import com.github._1c_syntax.bsl.context.api.ContextSignatureParameter;
import com.github._1c_syntax.bsl.context.api.ContextType;
import com.github._1c_syntax.bsl.context.api.LanguageKeywordCategory;
import com.github._1c_syntax.bsl.context.api.LanguageKeywordSnippet;
import com.github._1c_syntax.bsl.context.api.QueryElementCategory;
import com.github._1c_syntax.bsl.context.api.QueryFunctionGroup;
import com.github._1c_syntax.bsl.context.platform.PrelinkSnapshotWire.In;
import com.github._1c_syntax.bsl.context.platform.PrelinkSnapshotWire.Out;
import com.github._1c_syntax.bsl.context.platform.primitive.ArbitraryType;
import com.github._1c_syntax.bsl.context.platform.primitive.PrimitivePlaceholderType;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/**
 * Format v2 payload: main contexts and tables, optional EN contexts and tables,
 * then query-language elements. Pairs of write/read methods define field order.
 * Only the context list is polymorphic; other lists have a fixed element schema.
 * Instances belong to one parse/restore and must not have been bound or merged.
 */
final class PrelinkSnapshotCodec {
    private static final int ARBITRARY = 1;
    private static final int PRIMITIVE = 2;
    private static final int KEYWORD = 3;
    private static final int GLOBAL = 4;
    private static final int TYPE = 5;
    private static final int COLLECTION = 6;
    private static final int ENUM = 7;

    // Explicit enum tables: positions are wire tags, not Java ordinals.
    private static final List<Availability> AVAILABILITIES = List.of(
        Availability.THIN_CLIENT, Availability.WEB_CLIENT, Availability.MOBILE_CLIENT,
        Availability.SERVER, Availability.THICK_CLIENT, Availability.EXTERNAL_CONNECTION,
        Availability.MOBILE_APPLICATION_CLIENT, Availability.MOBILE_APPLICATION_SERVER,
        Availability.MOBILE_STANDALONE_SERVER);
    private static final List<AccessMode> ACCESS_MODES = List.of(AccessMode.READ, AccessMode.READ_WRITE);
    private static final List<LanguageKeywordCategory> KEYWORD_CATEGORIES = List.of(
        LanguageKeywordCategory.LITERAL, LanguageKeywordCategory.STATEMENT, LanguageKeywordCategory.OPERATOR,
        LanguageKeywordCategory.DECLARATION, LanguageKeywordCategory.PRAGMA, LanguageKeywordCategory.ANNOTATION,
        LanguageKeywordCategory.PREPROCESSOR_INSTRUCTION);
    private static final List<QueryElementCategory> QUERY_CATEGORIES = List.of(
        QueryElementCategory.SECTION, QueryElementCategory.CLAUSE, QueryElementCategory.KEYWORD,
        QueryElementCategory.FUNCTION, QueryElementCategory.OPERATOR, QueryElementCategory.LITERAL,
        QueryElementCategory.ARTICLE);
    private static final List<QueryFunctionGroup> FUNCTION_GROUPS = List.of(
        QueryFunctionGroup.STRING, QueryFunctionGroup.DATE, QueryFunctionGroup.MATH,
        QueryFunctionGroup.AGGREGATE, QueryFunctionGroup.OTHER, QueryFunctionGroup.NONE);

    private PrelinkSnapshotCodec() {
    }

    /** The context list transfers to storage, which removes the global context in place. */
    record Parsed(List<Context> contexts, List<ContextQueryTable> queryTables) {
    }

    record Snapshot(Parsed main, Parsed en, List<ContextQueryElement> queryElements) {
    }

    static void write(Snapshot snapshot, OutputStream destination) throws IOException {
        try {
            PrelinkSnapshotWire.write(destination, snapshot.en() != null, out -> {
                writeParsed(out, snapshot.main());
                if (snapshot.en() != null) {
                    writeParsed(out, snapshot.en());
                }
                out.list(snapshot.queryElements(), PrelinkSnapshotCodec::writeQueryElement);
            });
        } catch (NullPointerException | IllegalArgumentException e) {
            throw new IOException("Invalid prelink snapshot model", e);
        }
    }

    static Snapshot read(InputStream source) throws IOException {
        return PrelinkSnapshotWire.read(source, in -> {
            var main = readParsed(in);
            var en = in.hasEn() ? readParsed(in) : null;
            return new Snapshot(main, en, in.list(PrelinkSnapshotCodec::readQueryElement));
        });
    }

    private static void writeParsed(Out out, Parsed value) throws IOException {
        out.list(value.contexts(), PrelinkSnapshotCodec::writeContext);
        out.list(value.queryTables(), PrelinkSnapshotCodec::writeTable);
    }

    private static Parsed readParsed(In in) throws IOException {
        return new Parsed(in.mutableList(PrelinkSnapshotCodec::readContext),
            in.list(PrelinkSnapshotCodec::readTable));
    }

    private static void writeContext(Out out, Context value) throws IOException {
        switch (value) {
            case ArbitraryType v -> {
                requireExact(v, ArbitraryType.class);
                out.tag(ARBITRARY);
            }
            case PrimitivePlaceholderType v -> {
                out.tag(PRIMITIVE);
                out.name(v.name());
                out.text(v.description());
            }
            case PlatformLanguageKeyword v -> {
                requireExact(v, PlatformLanguageKeyword.class);
                out.tag(KEYWORD);
                writeKeyword(out, v);
            }
            case PlatformGlobalContext v -> {
                requireExact(v, PlatformGlobalContext.class);
                out.tag(GLOBAL);
                writeGlobal(out, v);
            }
            case PlatformContextType v -> {
                out.tag(TYPE);
                writeType(out, v);
            }
            case PlatformContextCollection v -> {
                requireExact(v, PlatformContextCollection.class);
                out.tag(COLLECTION);
                writeCollection(out, v);
            }
            case PlatformContextEnum v -> {
                requireExact(v, PlatformContextEnum.class);
                out.tag(ENUM);
                writeEnum(out, v);
            }
            default -> throw new IOException("Unsupported snapshot context: " + value.getClass().getName());
        }
    }

    private static Context readContext(In in) throws IOException {
        return switch (in.tag()) {
            case ARBITRARY -> new ArbitraryType();
            case PRIMITIVE -> new PrimitivePlaceholderType(in.name(), in.text());
            case KEYWORD -> readKeyword(in);
            case GLOBAL -> readGlobal(in);
            case TYPE -> readType(in);
            case COLLECTION -> readCollection(in);
            case ENUM -> readEnum(in);
            default -> throw new IOException("Unknown snapshot context tag");
        };
    }

    private static void writeKeyword(Out out, PlatformLanguageKeyword value) throws IOException {
        out.name(value.name());
        out.choice(value.category(), KEYWORD_CATEGORIES);
        out.text(value.description());
        out.text(value.descriptionEn());
        out.text(value.snippet().ru());
        out.text(value.snippet().en());
        out.textMap(value.descriptionByParent());
        out.textMap(value.descriptionByParentEn());
    }

    private static PlatformLanguageKeyword readKeyword(In in) throws IOException {
        return PlatformLanguageKeyword.builder()
            .name(in.name()).category(in.choice(KEYWORD_CATEGORIES))
            .description(in.text()).descriptionEn(in.text())
            .snippet(new LanguageKeywordSnippet(in.text(), in.text()))
            .descriptionByParent(in.textMap()).descriptionByParentEn(in.textMap()).build();
    }

    private static void writeGlobal(Out out, PlatformGlobalContext value) throws IOException {
        out.list(value.methods(), PrelinkSnapshotCodec::writeMethod);
        out.list(value.properties(), PrelinkSnapshotCodec::writeProperty);
        out.list(value.externalConnectionModuleEvents(), PrelinkSnapshotCodec::writeEvent);
        out.list(value.sessionModuleEvents(), PrelinkSnapshotCodec::writeEvent);
        out.list(value.ordinaryApplicationEvents(), PrelinkSnapshotCodec::writeEvent);
        out.list(value.applicationEvents(), PrelinkSnapshotCodec::writeEvent);
        out.text(value.sinceVersion());
        out.text(value.deprecatedSinceVersion());
    }

    private static PlatformGlobalContext readGlobal(In in) throws IOException {
        return PlatformGlobalContext.builder()
            .methods(in.list(PrelinkSnapshotCodec::readMethod))
            .properties(in.list(PrelinkSnapshotCodec::readProperty))
            .externalConnectionModuleEvents(in.list(PrelinkSnapshotCodec::readEvent))
            .sessionModuleEvents(in.list(PrelinkSnapshotCodec::readEvent))
            .ordinaryApplicationEvents(in.list(PrelinkSnapshotCodec::readEvent))
            .applicationEvents(in.list(PrelinkSnapshotCodec::readEvent))
            .sinceVersion(in.text()).deprecatedSinceVersion(in.text()).build();
    }

    private static void writeType(Out out, PlatformContextType value) throws IOException {
        writeTypeMembers(out, value);
        out.list(value.formParameters(), PrelinkSnapshotCodec::writeFormParameter);
        out.text(value.pagePath());
    }

    private static PlatformContextType readType(In in) throws IOException {
        var name = in.name();
        var doc = readDoc(in);
        var members = readTypeMembers(in);
        return PlatformContextType.builder().name(name)
            .description(doc.description()).notes(doc.notes()).availabilities(doc.availabilities())
            .sinceVersion(doc.since()).deprecatedSinceVersion(doc.deprecated())
            .examples(doc.examples()).seeAlso(doc.seeAlso()).recommendedReplacements(doc.replacements())
            .methods(members.methods()).constructors(members.constructors())
            .events(members.events()).properties(members.properties())
            .formParameters(in.list(PrelinkSnapshotCodec::readFormParameter))
            .pagePath(in.text()).build();
    }

    private static void writeCollection(Out out, PlatformContextCollection value) throws IOException {
        requirePrelink(value.collectionElementTypes().isEmpty());
        writeTypeMembers(out, value);
        out.text(value.pagePath());
        out.texts(value.rawCollectionElementTypes());
        out.flag(value.supportsForEach());
        out.text(value.forEachDescription());
        out.flag(value.supportsIndexAccess());
        out.text(value.indexAccessDescription());
    }

    private static PlatformContextCollection readCollection(In in) throws IOException {
        var name = in.name();
        var doc = readDoc(in);
        var members = readTypeMembers(in);
        return PlatformContextCollection.builder().name(name)
            .description(doc.description()).notes(doc.notes()).availabilities(doc.availabilities())
            .sinceVersion(doc.since()).deprecatedSinceVersion(doc.deprecated())
            .examples(doc.examples()).seeAlso(doc.seeAlso()).recommendedReplacements(doc.replacements())
            .methods(members.methods()).constructors(members.constructors())
            .events(members.events()).properties(members.properties())
            .pagePath(in.text()).rawCollectionElementTypes(in.texts())
            .supportsForEach(in.flag()).forEachDescription(in.text())
            .supportsIndexAccess(in.flag()).indexAccessDescription(in.text()).build();
    }

    private static void writeTypeMembers(Out out, ContextType value) throws IOException {
        out.name(value.name());
        writeDoc(out, value.description(), value.notes(), value.availabilities(), value.sinceVersion(),
            value.deprecatedSinceVersion(), value.examples(), value.seeAlso(), value.recommendedReplacements());
        out.list(value.methods(), PrelinkSnapshotCodec::writeMethod);
        out.list(value.constructors(), PrelinkSnapshotCodec::writeConstructor);
        out.list(value.events(), PrelinkSnapshotCodec::writeEvent);
        out.list(value.properties(), PrelinkSnapshotCodec::writeProperty);
    }

    private record Members(List<ContextMethod> methods, List<ContextConstructor> constructors,
                           List<ContextEvent> events, List<ContextProperty> properties) {
    }

    private static Members readTypeMembers(In in) throws IOException {
        return new Members(in.list(PrelinkSnapshotCodec::readMethod), in.list(PrelinkSnapshotCodec::readConstructor),
            in.list(PrelinkSnapshotCodec::readEvent), in.list(PrelinkSnapshotCodec::readProperty));
    }

    private static void writeEnum(Out out, PlatformContextEnum value) throws IOException {
        out.name(value.name());
        writeDoc(out, value.description(), value.notes(), value.availabilities(), value.sinceVersion(),
            value.deprecatedSinceVersion(), value.examples(), value.seeAlso(), value.recommendedReplacements());
        out.optionalName(value.valueType().orElse(null));
        out.list(value.values(), PrelinkSnapshotCodec::writeEnumValue);
        out.text(value.pagePath());
    }

    private static PlatformContextEnum readEnum(In in) throws IOException {
        var name = in.name();
        var doc = readDoc(in);
        return PlatformContextEnum.builder().name(name)
            .description(doc.description()).notes(doc.notes()).availabilities(doc.availabilities())
            .sinceVersion(doc.since()).deprecatedSinceVersion(doc.deprecated())
            .examples(doc.examples()).seeAlso(doc.seeAlso()).recommendedReplacements(doc.replacements())
            .valueType(in.optionalName()).values(in.list(PrelinkSnapshotCodec::readEnumValue))
            .pagePath(in.text()).build();
    }

    private static void writeEnumValue(Out out, ContextEnumValue value) throws IOException {
        requireExact(value, PlatformContextEnumValue.class);
        out.name(value.name());
        out.text(value.description());
        out.text(value.sinceVersion());
        out.text(value.deprecatedSinceVersion());
        out.texts(value.recommendedReplacements());
    }

    private static PlatformContextEnumValue readEnumValue(In in) throws IOException {
        return new PlatformContextEnumValue(in.name(), in.text(), in.text(), in.text(), in.texts());
    }

    private static void writeMethod(Out out, ContextMethod item) throws IOException {
        requireExact(item, PlatformContextMethod.class);
        var value = (PlatformContextMethod) item;
        requirePrelink(value.returnValues().isEmpty());
        out.name(value.name());
        writeDoc(out, value.description(), value.notes(), value.availabilities(), value.sinceVersion(),
            value.deprecatedSinceVersion(), value.examples(), value.seeAlso(), value.recommendedReplacements());
        out.list(value.signatures(), PrelinkSnapshotCodec::writeSignature);
        out.texts(value.rawReturnValues());
        out.text(value.returnValueDescription());
        out.flag(value.isAsync());
    }

    private static PlatformContextMethod readMethod(In in) throws IOException {
        var name = in.name();
        var doc = readDoc(in);
        return PlatformContextMethod.builder().name(name)
            .description(doc.description()).notes(doc.notes()).availabilities(doc.availabilities())
            .sinceVersion(doc.since()).deprecatedSinceVersion(doc.deprecated())
            .examples(doc.examples()).seeAlso(doc.seeAlso()).recommendedReplacements(doc.replacements())
            .signatures(in.list(PrelinkSnapshotCodec::readSignature)).rawReturnValues(in.texts())
            .returnValueDescription(in.text()).async(in.flag()).build();
    }

    private static void writeEvent(Out out, ContextEvent value) throws IOException {
        requireExact(value, PlatformContextEvent.class);
        out.name(value.name());
        writeDoc(out, value.description(), value.notes(), value.availabilities(), value.sinceVersion(),
            value.deprecatedSinceVersion(), value.examples(), value.seeAlso(), value.recommendedReplacements());
        out.list(value.signatures(), PrelinkSnapshotCodec::writeSignature);
    }

    private static PlatformContextEvent readEvent(In in) throws IOException {
        var name = in.name();
        var doc = readDoc(in);
        return PlatformContextEvent.builder().name(name)
            .description(doc.description()).notes(doc.notes()).availabilities(doc.availabilities())
            .sinceVersion(doc.since()).deprecatedSinceVersion(doc.deprecated())
            .examples(doc.examples()).seeAlso(doc.seeAlso()).recommendedReplacements(doc.replacements())
            .signatures(in.list(PrelinkSnapshotCodec::readSignature)).build();
    }

    private static void writeProperty(Out out, ContextProperty item) throws IOException {
        requireExact(item, PlatformContextProperty.class);
        var value = (PlatformContextProperty) item;
        requirePrelink(value.types().isEmpty() && value.collectionElementTypes().isEmpty());
        out.name(value.name());
        writeDoc(out, value.description(), value.notes(), value.availabilities(), value.sinceVersion(),
            value.deprecatedSinceVersion(), value.examples(), value.seeAlso(), value.recommendedReplacements());
        out.choice(value.accessMode(), ACCESS_MODES);
        out.texts(value.rawTypes());
        out.texts(value.rawCollectionElementTypes());
    }

    private static PlatformContextProperty readProperty(In in) throws IOException {
        var name = in.name();
        var doc = readDoc(in);
        return PlatformContextProperty.builder().name(name)
            .description(doc.description()).notes(doc.notes()).availabilities(doc.availabilities())
            .sinceVersion(doc.since()).deprecatedSinceVersion(doc.deprecated())
            .examples(doc.examples()).seeAlso(doc.seeAlso()).recommendedReplacements(doc.replacements())
            .accessMode(in.choice(ACCESS_MODES)).rawTypes(in.texts()).rawCollectionElementTypes(in.texts()).build();
    }

    private static void writeFormParameter(Out out, ContextFormParameter item) throws IOException {
        requireExact(item, PlatformContextFormParameter.class);
        var value = (PlatformContextFormParameter) item;
        requirePrelink(value.types().isEmpty());
        out.name(value.name());
        out.text(value.description());
        out.flag(value.isKey());
        out.text(value.sinceVersion());
        out.text(value.deprecatedSinceVersion());
        out.texts(value.recommendedReplacements());
        out.texts(value.seeAlso());
        out.texts(value.rawTypes());
    }

    private static PlatformContextFormParameter readFormParameter(In in) throws IOException {
        return PlatformContextFormParameter.builder()
            .name(in.name()).description(in.text()).key(in.flag())
            .sinceVersion(in.text()).deprecatedSinceVersion(in.text())
            .recommendedReplacements(in.texts()).seeAlso(in.texts()).rawTypes(in.texts()).build();
    }

    private static void writeConstructor(Out out, ContextConstructor value) throws IOException {
        requireExact(value, PlatformContextConstructor.class);
        out.name(value.name());
        out.text(value.description());
        out.text(value.sinceVersion());
        out.text(value.deprecatedSinceVersion());
        out.text(value.syntaxText());
        out.texts(value.recommendedReplacements());
        out.texts(value.examples());
        out.texts(value.seeAlso());
        out.list(value.parameters(), PrelinkSnapshotCodec::writeSignatureParameter);
    }

    private static PlatformContextConstructor readConstructor(In in) throws IOException {
        return PlatformContextConstructor.builder()
            .name(in.name()).description(in.text()).sinceVersion(in.text()).deprecatedSinceVersion(in.text())
            .syntaxText(in.text()).recommendedReplacements(in.texts()).examples(in.texts()).seeAlso(in.texts())
            .parameters(in.list(PrelinkSnapshotCodec::readSignatureParameter)).build();
    }

    private static void writeSignature(Out out, ContextMethodSignature value) throws IOException {
        requireExact(value, PlatformContextMethodSignature.class);
        out.name(value.name());
        out.text(value.description());
        out.text(value.syntaxText());
        out.list(value.parameters(), PrelinkSnapshotCodec::writeSignatureParameter);
    }

    private static PlatformContextMethodSignature readSignature(In in) throws IOException {
        return PlatformContextMethodSignature.builder()
            .name(in.name()).description(in.text()).syntaxText(in.text())
            .parameters(in.list(PrelinkSnapshotCodec::readSignatureParameter)).build();
    }

    private static void writeSignatureParameter(Out out, ContextSignatureParameter item) throws IOException {
        requireExact(item, PlatformContextSignatureParameter.class);
        var value = (PlatformContextSignatureParameter) item;
        requirePrelink(value.types().isEmpty());
        out.name(value.name());
        out.text(value.description());
        out.flag(value.isRequired());
        out.text(value.defaultValue());
        out.flag(value.isVariadic());
        out.texts(value.rawTypes());
    }

    private static PlatformContextSignatureParameter readSignatureParameter(In in) throws IOException {
        return PlatformContextSignatureParameter.builder()
            .name(in.name()).description(in.text()).isRequired(in.flag())
            .defaultValue(in.text()).variadic(in.flag()).rawTypes(in.texts()).build();
    }

    private static void writeTable(Out out, ContextQueryTable item) throws IOException {
        requireExact(item, PlatformQueryTable.class);
        var value = (PlatformQueryTable) item;
        requirePrelink(value.descriptionEn().isEmpty() && value.examplesEn().isEmpty());
        out.name(value.name());
        out.tag(value.correspondence().map(flag -> flag ? 2 : 1).orElse(0));
        out.text(value.syntaxText());
        out.text(value.description());
        out.texts(value.examples());
        out.text(value.pagePath());
        out.list(value.fields(), PrelinkSnapshotCodec::writeTableField);
        out.list(value.parameters(), PrelinkSnapshotCodec::writeTableParameter);
    }

    private static PlatformQueryTable readTable(In in) throws IOException {
        var name = in.name();
        Boolean correspondence = switch (in.tag()) {
            case 0 -> null;
            case 1 -> false;
            case 2 -> true;
            default -> throw new IOException("Invalid snapshot correspondence tag");
        };
        return PlatformQueryTable.builder().name(name).correspondence(correspondence)
            .syntaxText(in.text()).description(in.text()).examples(in.texts()).pagePath(in.text())
            .fields(in.list(PrelinkSnapshotCodec::readTableField))
            .parameters(in.list(PrelinkSnapshotCodec::readTableParameter)).build();
    }

    private static void writeTableField(Out out, ContextQueryTableField item) throws IOException {
        requireExact(item, PlatformQueryTableField.class);
        var value = (PlatformQueryTableField) item;
        requirePrelink(value.types().isEmpty() && value.descriptionEn().isEmpty());
        out.name(value.name());
        out.text(value.description());
        out.text(value.notes());
        out.text(value.pagePath());
        out.texts(value.rawTypes());
    }

    private static PlatformQueryTableField readTableField(In in) throws IOException {
        return PlatformQueryTableField.builder().name(in.name()).description(in.text()).notes(in.text())
            .pagePath(in.text()).rawTypes(in.texts()).build();
    }

    private static void writeTableParameter(Out out, ContextQueryTableParameter item) throws IOException {
        requireExact(item, PlatformQueryTableParameter.class);
        var value = (PlatformQueryTableParameter) item;
        requirePrelink(value.types().isEmpty() && value.descriptionEn().isEmpty());
        out.name(value.name());
        out.text(value.description());
        out.flag(value.isRequired());
        out.text(value.pagePath());
        out.texts(value.rawTypes());
    }

    private static PlatformQueryTableParameter readTableParameter(In in) throws IOException {
        return PlatformQueryTableParameter.builder().name(in.name()).description(in.text()).required(in.flag())
            .pagePath(in.text()).rawTypes(in.texts()).build();
    }

    private static void writeQueryElement(Out out, ContextQueryElement item) throws IOException {
        requireExact(item, PlatformQueryElement.class);
        var value = (PlatformQueryElement) item;
        out.name(value.name());
        out.choice(value.category(), QUERY_CATEGORIES);
        out.choice(value.functionGroup(), FUNCTION_GROUPS);
        out.optionalName(value.parent());
        out.list(value.children(), Out::name);
        out.text(value.syntaxRule());
        out.text(value.description());
        out.text(value.descriptionEn());
        out.texts(value.examples());
        out.texts(value.examplesEn());
        out.texts(value.seeAlso());
        out.texts(value.seeAlsoEn());
        out.text(value.pagePath());
        out.list(value.parameters(), PrelinkSnapshotCodec::writeQueryParameter);
    }

    private static PlatformQueryElement readQueryElement(In in) throws IOException {
        return PlatformQueryElement.builder().name(in.name()).category(in.choice(QUERY_CATEGORIES))
            .functionGroup(in.choice(FUNCTION_GROUPS)).parent(in.optionalName())
            .children(in.list(2 * Integer.BYTES, In::name))
            .syntaxRule(in.text()).description(in.text()).descriptionEn(in.text())
            .examples(in.texts()).examplesEn(in.texts()).seeAlso(in.texts()).seeAlsoEn(in.texts())
            .pagePath(in.text()).parameters(in.list(PrelinkSnapshotCodec::readQueryParameter)).build();
    }

    private static void writeQueryParameter(Out out, ContextQueryParameter item) throws IOException {
        requireExact(item, PlatformQueryParameter.class);
        var value = (PlatformQueryParameter) item;
        out.number(value.position());
        out.text(value.description());
        out.optionalText(value.rawDescriptionEn());
        out.texts(value.types());
        out.flag(value.isOptional());
    }

    private static PlatformQueryParameter readQueryParameter(In in) throws IOException {
        return PlatformQueryParameter.builder().position(in.number()).description(in.text())
            .descriptionEn(in.optionalText()).types(in.texts()).optional(in.flag()).build();
    }

    private record Doc(String description, String notes, List<Availability> availabilities,
                       String since, String deprecated, List<String> examples,
                       List<String> seeAlso, List<String> replacements) {
    }

    private static void writeDoc(Out out, String description, String notes, List<Availability> availabilities,
                                 String since, String deprecated, List<String> examples,
                                 List<String> seeAlso, List<String> replacements) throws IOException {
        out.text(description);
        out.text(notes);
        out.list(availabilities, (wire, value) -> wire.choice(value, AVAILABILITIES));
        out.text(since);
        out.text(deprecated);
        out.texts(examples);
        out.texts(seeAlso);
        out.texts(replacements);
    }

    private static Doc readDoc(In in) throws IOException {
        return new Doc(in.text(), in.text(), in.list(wire -> wire.choice(AVAILABILITIES)),
            in.text(), in.text(), in.texts(), in.texts(), in.texts());
    }

    private static void requireExact(Object value, Class<?> expected) throws IOException {
        if (value == null || value.getClass() != expected) {
            throw new IOException("Expected snapshot model type " + expected.getSimpleName());
        }
    }

    private static void requirePrelink(boolean prelink) throws IOException {
        if (!prelink) {
            throw new IOException("Cannot write an already linked or merged snapshot");
        }
    }
}
