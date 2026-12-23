import com.github._1c_syntax.bsl.context.PlatformContextGrabber;
import com.github._1c_syntax.bsl.context.api.*;
import com.github._1c_syntax.bsl.context.platform.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/** Separate client: public getters only. Only counters and digests leave memory. */
public class Probe {
    public static void main(String[] args) throws Exception {
        var hbk = Path.of(args[0]);
        var root = Path.of(args[1]);
        var key = args[2]; // Provided by the caller, not computed by either snapshot reader.
        check(key.matches("[0-9a-f]{64}"), "External fingerprint grammar");
        var missing = root.resolve("no-hbk/shcntx_ru.hbk");
        check(Files.notExists(missing.getParent()), "Missing HBK directory");
        var snapshot = root.resolve("full.snap");
        var baseline = new ArrayList<Object>();
        for (String phase : List.of("A", "A2", "B", "C", "C2")) {
            System.out.println("start " + phase);
            var g = PlatformContextGrabber.fromHbk(phase.startsWith("C") ? missing : hbk,
                root.resolve("full-" + phase));
            switch (phase) {
                case "A", "A2" -> g.parse();
                case "B" -> {
                    try (var out = new BufferedOutputStream(Files.newOutputStream(snapshot,
                            StandardOpenOption.CREATE_NEW))) {
                        var err = g.parseAndWriteSnapshot(out, key);
                        if (err.isPresent()) throw new IOException("B expected Optional.empty", err.get());
                    }
                    var size = Files.size(snapshot);
                    check(size > 0, "Empty snapshot B");
                    System.out.println("B snapshotBytes=" + size + " Optional.empty=true");
                }
                case "C", "C2" -> {
                    try (var in = new BufferedInputStream(Files.newInputStream(snapshot))) {
                        g.readSnapshot(in, key);
                    }
                    check(Files.notExists(missing.getParent()), "Snapshot reader created HBK directory");
                }
            }
            new Walker((PlatformContextProvider) g.getProvider(), g.getQueryProvider(),
                new Tokens(phase, baseline)).run();
        }
        System.out.println("PASS: A = A2 = B = C = C2 (exact token equality)");
    }

    static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    enum Mark { NIL, NAME, SEQ, MAP, ABSENT, PRESENT, ENUM, REF, NODE }
    record Field(String name) {}

    static final class Tokens {
        final String phase;
        final List<Object> baseline;
        final boolean capture;
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        final byte[] scratch = new byte[8192];
        int pos;

        Tokens(String phase, List<Object> baseline) throws NoSuchAlgorithmException {
            this.phase = phase;
            this.baseline = baseline;
            capture = phase.equals("A");
        }

        void add(Object value, String scope, String field, int item) {
            if (capture) baseline.add(value);
            else if (pos >= baseline.size() || !baseline.get(pos).equals(value)) {
                var want = pos >= baseline.size() ? "<end>" : summary(baseline.get(pos));
                throw new AssertionError(phase + " first difference vs A: token#" + (pos + 1)
                    + " " + scope + "." + field + (item < 0 ? "" : "[" + item + "]")
                    + " A=" + want + " actual=" + summary(value));
            }
            pos++;
            switch (value) {
                case Field f -> { tag(1); text(f.name()); }
                case String s -> { tag(2); text(s); }
                case Integer i -> { tag(3); integer(i); }
                case Boolean b -> { tag(4); tag(b ? 1 : 0); }
                case Mark m -> { tag(5); tag(m.ordinal()); }
                default -> throw new AssertionError("Unexpected token");
            }
        }

        static String summary(Object value) {
            return value instanceof String s ? "<text UTF-16 length " + s.length() + ">" : value.toString();
        }

        void tag(int t) { digest.update((byte) t); }
        void integer(int n) { tag(n >>> 24); tag(n >>> 16); tag(n >>> 8); tag(n); }
        void text(String s) {
            integer(s.length());
            // Encode code units, not the replacement of an unpaired surrogate.
            for (int offset = 0; offset < s.length();) {
                int n = Math.min(s.length() - offset, scratch.length / 2);
                for (int i = 0; i < n; i++) {
                    char c = s.charAt(offset + i);
                    scratch[i * 2] = (byte) (c >>> 8);
                    scratch[i * 2 + 1] = (byte) c;
                }
                digest.update(scratch, 0, n * 2);
                offset += n;
            }
        }

        String finish() {
            check(pos == baseline.size(), phase + " first difference vs A: unexpected end at token#" + (pos + 1));
            return HexFormat.of().formatHex(digest.digest());
        }
    }

    static final class Walker {
        final PlatformContextProvider platform;
        final QueryContextProvider query;
        final Tokens tokens;
        final IdentityHashMap<Object, Integer> ids = new IdentityHashMap<>();
        final List<Object> nodes = new ArrayList<>();
        final List<String> origins = new ArrayList<>();
        final Map<Integer, Integer> typeUses = new LinkedHashMap<>();
        final Map<String, Integer> kinds = new LinkedHashMap<>();
        String scope = "roots";
        String field;
        int item = -1;
        int expanded, rootContexts, en, queryEn, typeRefs, queryTypeRefs, queryToRoot, shared;

        Walker(PlatformContextProvider platform, QueryContextProvider query, Tokens tokens) {
            this.platform = Objects.requireNonNull(platform);
            this.query = Objects.requireNonNull(query);
            this.tokens = tokens;
        }

        void emit(Object x) { tokens.add(x, scope, field, item); }
        void at(String name) {
            field = name;
            item = -1;
            emit(new Field(name));
        }
        void v(String name, Object x) { at(name); value(x); }

        void value(Object x) {
            switch (x) {
                case null -> emit(Mark.NIL);
                case String s -> emit(s);
                case Integer i -> emit(i);
                case Boolean b -> emit(b);
                case Enum<?> e -> {
                    emit(Mark.ENUM);
                    emit(e.name()); // The enclosing API field fixes the enum type.
                }
                case ContextName n -> {
                    emit(Mark.NAME);
                    value(n.getName());
                    value(n.getAlias());
                }
                case Optional<?> opt -> {
                    emit(opt.isPresent() ? Mark.PRESENT : Mark.ABSENT);
                    if (opt.isPresent()) value(opt.get());
                }
                case List<?> seq -> {
                    emit(Mark.SEQ);
                    emit(seq.size());
                    int old = item;
                    for (int i = 0; i < seq.size(); i++) {
                        item = i;
                        value(seq.get(i));
                    }
                    item = old;
                }
                case Map<?, ?> map -> {
                    emit(Mark.MAP);
                    emit(map.size());
                    int old = item;
                    item = 0;
                    for (var entry : map.entrySet()) {
                        value(entry.getKey());
                        value(entry.getValue());
                        item++;
                    }
                    item = old;
                }
                default -> ref(x);
            }
        }

        void ref(Object x) {
            var id = ids.get(x);
            if (id == null) {
                id = nodes.size() + 1;
                ids.put(x, id);
                nodes.add(x);
                origins.add(scope.startsWith("node#") ? scope.split(" ", 2)[0] + "." + field + "[" + item + "]"
                    : scope + "." + field + "[" + item + "]");
            }
            emit(Mark.REF);
            emit(id);
        }

        void types(String name, List<Context> list, boolean queryEdge) {
            v(name, list);
            if (list == null) return;
            for (var type : list) {
                if (type == null) continue;
                int id = ids.get(type);
                typeUses.merge(id, 1, Integer::sum);
                typeRefs++;
                if (queryEdge) {
                    queryTypeRefs++;
                    if (id <= rootContexts) queryToRoot++;
                }
            }
        }

        void run() {
            var contexts = platform.getContexts();
            var tables = query.getTables();
            var elements = query.getElements();
            var global = platform.getGlobalContext();
            v("getContexts", contexts);
            rootContexts = nodes.size();
            v("getGlobalContext", global);
            v("getTables", tables);
            v("getElements", elements);
            expand(); // Finish both providers' graph before probing index results.

            var c = lookups("context", contexts.stream().map(Context::name).toList(),
                platform::getContextByName, platform::getContextsByName);
            var t = lookups("table", tables.stream().map(ContextQueryTable::name).toList(),
                query::getTableByName, query::getTablesByName);
            var e = lookups("element", elements.stream().map(ContextQueryElement::name).toList(),
                query::getElementByName, null);
            scope = "elementCategories";
            for (var category : QueryElementCategory.values()) {
                v("category", category);
                v("getElements", query.getElements(category));
            }
            expand();
            shared = (int) typeUses.values().stream().filter(n -> n > 1).count();
            check(!contexts.isEmpty() && global != null && en > 0, "Missing platform/global/EN coverage");
            check(!tables.isEmpty() && !elements.isEmpty() && queryEn > 0, "Missing query/EN coverage");
            check(shared > 0 && queryToRoot > 0, "Missing shared type/cross-provider coverage");
            check(c.homonyms > 0 && t.homonyms > 0 && c.aliasHits > 0 && t.aliasHits > 0
                && e.aliasHits > 0, "Missing relevant homonym or EN alias coverage");
            String digest = tokens.finish();
            System.out.printf("%s tokens=%d sha256=%s nodes=%d contexts=%d global=true tables=%d elements=%d"
                + " ENattachments=%d queryENnodes=%d typeRefs=%d sharedTypeIds=%d queryTypeRefs=%d"
                + " queryToPlatformRoots=%d%n", tokens.phase, tokens.pos, digest, nodes.size(),
                contexts.size(), tables.size(), elements.size(), en, queryEn, typeRefs, shared,
                queryTypeRefs, queryToRoot);
            System.out.println("  lookups context=" + c + " table=" + t + " element=" + e);
            System.out.println("  nodesByKind=" + kinds);
        }

        record LookupCounts(int keys, int homonyms, int aliasHits) {}

        LookupCounts lookups(String space, List<ContextName> names,
                             java.util.function.Function<String, Optional<?>> one,
                             java.util.function.Function<String, List<?>> all) {
            var keys = new LinkedHashSet<String>();
            var distinctAliases = new LinkedHashSet<String>();
            for (var name : names) {
                if (name == null) continue;
                var primary = name.getName();
                var alias = name.getAlias();
                if (primary != null) keys.add(primary);
                if (alias != null) keys.add(alias);
                if (alias != null && !alias.isBlank() && !alias.equalsIgnoreCase(primary)) {
                    distinctAliases.add(alias);
                }
                for (var spelling : new String[]{primary, alias}) {
                    if (spelling != null) {
                        keys.add(spelling.toLowerCase(Locale.ROOT));
                        keys.add(spelling.toUpperCase(Locale.ROOT));
                    }
                }
            }
            keys.add("");
            keys.add(" ");
            keys.add("<probe-absent:5acdd66e>");
            scope = "lookup." + space;
            int homonyms = 0, aliasHits = 0, i = 0;
            for (var key : keys) {
                scope = "lookup." + space + "#" + i++;
                v("key", key);
                var first = one.apply(key);
                v("getByName", first);
                if (first.isPresent() && distinctAliases.contains(key)) aliasHits++;
                if (all != null) {
                    var hits = all.apply(key);
                    v("getAllByName", hits);
                    if (hits.size() > 1) homonyms++;
                }
            }
            return new LookupCounts(keys.size(), homonyms, aliasHits);
        }

        void expand() {
            while (expanded < nodes.size()) {
                int index = expanded++;
                Object x = nodes.get(index);
                scope = "node#" + (index + 1) + " from " + origins.get(index);
                at("id");
                emit(Mark.NODE);
                emit(index + 1);
                switch (x) {
                    case Context c -> context(c);
                    case ContextProperty p -> {
                        kind("property"); v("name", p.name()); v("accessMode", p.accessMode());
                        v("availabilities", p.availabilities()); types("types", p.types(), false);
                        types("collectionElementTypes", p.collectionElementTypes(), false);
                        text(p.description(), p.sinceVersion(), p.deprecatedSinceVersion(), p.recommendedReplacements());
                        doc(p.notes(), p.examples(), p.seeAlso()); v("isGeneric", p.isGeneric());
                    }
                    case ContextMethod m -> {
                        kind("method"); v("name", m.name()); v("hasReturnValue", m.hasReturnValue());
                        types("returnValues", m.returnValues(), false); v("signatures", m.signatures());
                        v("availabilities", m.availabilities()); v("isGeneric", m.isGeneric());
                        v("isAsync", m.isAsync()); v("returnValueDescription", m.returnValueDescription());
                        text(m.description(), m.sinceVersion(), m.deprecatedSinceVersion(), m.recommendedReplacements());
                        doc(m.notes(), m.examples(), m.seeAlso());
                    }
                    case ContextEvent e -> {
                        kind("event"); v("name", e.name()); v("signatures", e.signatures());
                        v("availabilities", e.availabilities()); v("isGeneric", e.isGeneric());
                        text(e.description(), e.sinceVersion(), e.deprecatedSinceVersion(), e.recommendedReplacements());
                        doc(e.notes(), e.examples(), e.seeAlso());
                    }
                    case ContextConstructor c -> {
                        kind("constructor"); v("name", c.name()); v("parameters", c.parameters());
                        text(c.description(), c.sinceVersion(), c.deprecatedSinceVersion(), c.recommendedReplacements());
                        v("syntaxText", c.syntaxText()); v("examples", c.examples()); v("seeAlso", c.seeAlso());
                    }
                    case ContextMethodSignature s -> {
                        kind("signature"); v("name", s.name()); v("parameters", s.parameters());
                        v("description", s.description()); v("syntaxText", s.syntaxText());
                    }
                    case ContextSignatureParameter p -> {
                        kind("signatureParameter"); v("name", p.name()); v("isRequired", p.isRequired());
                        types("types", p.types(), false); v("description", p.description());
                        v("defaultValue", p.defaultValue()); v("isVariadic", p.isVariadic());
                    }
                    case ContextFormParameter p -> {
                        kind("formParameter"); v("name", p.name()); types("types", p.types(), false);
                        v("isKey", p.isKey()); v("seeAlso", p.seeAlso());
                        text(p.description(), p.sinceVersion(), p.deprecatedSinceVersion(), p.recommendedReplacements());
                    }
                    case ContextEnumValue e -> {
                        kind("enumValue"); v("name", e.name()); v("isGeneric", e.isGeneric());
                        text(e.description(), e.sinceVersion(), e.deprecatedSinceVersion(), e.recommendedReplacements());
                    }
                    case LanguageKeywordSnippet s -> {
                        kind("keywordSnippet"); v("ru", s.ru()); v("en", s.en()); v("isEmpty", s.isEmpty());
                    }
                    case EnAttachments a -> {
                        kind("ENattachment"); v("description", a.description()); v("notes", a.notes());
                        v("returnValueDescription", a.returnValueDescription());
                        v("examples", a.examples()); v("seeAlso", a.seeAlso());
                        v("forEachDescription", a.forEachDescription());
                        v("indexAccessDescription", a.indexAccessDescription()); v("isEmpty", a.isEmpty());
                    }
                    case ContextQueryTable t -> {
                        kind("queryTable"); v("name", t.name()); v("fields", t.fields()); v("parameters", t.parameters());
                        v("correspondence", t.correspondence()); v("syntaxText", t.syntaxText());
                        v("isGeneric", t.isGeneric()); v("typeParameters", t.typeParameters());
                        v("examples", t.examples()); v("examplesEn", t.examplesEn());
                        if (nonempty(t.examplesEn()) && !hasText(t.descriptionEn())) queryEn++;
                        queryText(t.description(), t.descriptionEn());
                        if (t instanceof PlatformQueryTable p) v("pagePath", p.pagePath());
                    }
                    case ContextQueryTableField f -> {
                        kind("queryField"); v("name", f.name()); types("types", f.types(), true);
                        queryText(f.description(), f.descriptionEn()); v("notes", f.notes()); v("isGeneric", f.isGeneric());
                        if (f instanceof PlatformQueryTableField p) v("pagePath", p.pagePath());
                    }
                    case ContextQueryTableParameter p -> {
                        kind("queryTableParameter"); v("name", p.name()); types("types", p.types(), true);
                        queryText(p.description(), p.descriptionEn()); v("isRequired", p.isRequired());
                        if (p instanceof PlatformQueryTableParameter pp) v("pagePath", pp.pagePath());
                    }
                    case ContextQueryElement e -> {
                        kind("queryElement"); v("name", e.name()); v("category", e.category());
                        v("functionGroup", e.functionGroup()); v("parent", e.parent()); v("children", e.children());
                        v("syntaxRule", e.syntaxRule()); v("parameters", e.parameters());
                        v("examples", e.examples()); v("examplesEn", e.examplesEn());
                        v("seeAlso", e.seeAlso()); v("seeAlsoEn", e.seeAlsoEn());
                        if ((nonempty(e.examplesEn()) || nonempty(e.seeAlsoEn())) && !hasText(e.descriptionEn())) queryEn++;
                        queryText(e.description(), e.descriptionEn());
                        if (e instanceof PlatformQueryElement p) v("pagePath", p.pagePath());
                    }
                    case ContextQueryParameter p -> {
                        kind("queryParameter"); v("position", p.position());
                        queryText(p.description(), p.descriptionEn()); v("types", p.types());
                        v("isOptional", p.isOptional());
                    }
                    default -> throw new AssertionError("Unhandled graph node at " + scope);
                }
                if (!(x instanceof EnAttachments)) {
                    var a = platform.getEnAttachments(x);
                    if (!a.isEmpty()) en++;
                    v("getEnAttachments", a);
                    v("getDescriptionEn", platform.getDescriptionEn(x));
                }
            }
        }

        void kind(String kind) {
            // Locate a mismatch by public kind, stable graph ID and first incoming edge.
            scope += " " + kind;
            v("nodeKind", kind);
            kinds.merge(kind, 1, Integer::sum);
        }

        void context(Context c) {
            kind("context." + c.kind());
            v("name", c.name()); v("kind", c.kind()); v("isGeneric", c.isGeneric());
            v("typeParameters", c.typeParameters()); v("familyCore", c.familyCore());
            v("availabilities", c.availabilities());
            text(c.description(), c.sinceVersion(), c.deprecatedSinceVersion(), c.recommendedReplacements());
            doc(c.notes(), c.examples(), c.seeAlso());
            if (c instanceof ContextType t) {
                v("methods", t.methods()); v("properties", t.properties()); v("events", t.events());
                v("constructors", t.constructors()); v("formParameters", t.formParameters());
            }
            if (c instanceof ContextCollection t) {
                types("collectionElementTypes", t.collectionElementTypes(), false);
                v("supportsForEach", t.supportsForEach()); v("forEachDescription", t.forEachDescription());
                v("supportsIndexAccess", t.supportsIndexAccess()); v("indexAccessDescription", t.indexAccessDescription());
            }
            if (c instanceof ContextEnum e) {
                v("values", e.values()); v("valueType", e.valueType());
            }
            if (c instanceof ContextLanguageKeyword k) {
                v("category", k.category()); v("snippet", k.snippet());
            }
            if (c instanceof PlatformLanguageKeyword k) {
                v("keywordDescriptionEn", k.descriptionEn());
                v("descriptionByParent", k.descriptionByParent()); v("descriptionByParentEn", k.descriptionByParentEn());
            }
            if (c instanceof PlatformGlobalContext g) {
                v("methods", g.methods()); v("properties", g.properties());
                v("applicationEvents", g.applicationEvents());
                v("externalConnectionModuleEvents", g.externalConnectionModuleEvents());
                v("sessionModuleEvents", g.sessionModuleEvents());
                v("ordinaryApplicationEvents", g.ordinaryApplicationEvents());
            }
            if (c instanceof PlatformContextCollection t) v("pagePath", t.pagePath());
            if (c instanceof PlatformContextType t) v("pagePath", t.pagePath());
            if (c instanceof PlatformContextEnum e) v("pagePath", e.pagePath());
        }

        void text(String description, String since, String deprecated, List<String> replacements) {
            v("description", description); v("sinceVersion", since);
            v("deprecatedSinceVersion", deprecated); v("recommendedReplacements", replacements);
        }
        void doc(String notes, List<String> examples, List<String> seeAlso) {
            v("notes", notes); v("examples", examples); v("seeAlso", seeAlso);
        }
        void queryText(String ru, String enText) {
            v("description", ru); v("descriptionEn", enText);
            if (hasText(enText)) queryEn++;
        }
        boolean hasText(String s) { return s != null && !s.isEmpty(); }
        boolean nonempty(List<?> list) { return list != null && !list.isEmpty(); }
    }
}
