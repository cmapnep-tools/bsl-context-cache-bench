package com.github._1c_syntax.bsl.context.platform;

import com.github._1c_syntax.bsl.context.api.Context;
import com.github._1c_syntax.bsl.context.api.ContextEnum;
import com.github._1c_syntax.bsl.context.api.ContextName;
import com.github._1c_syntax.bsl.context.api.ContextType;
import com.github._1c_syntax.bsl.context.api.ContextQueryElement;
import com.github._1c_syntax.bsl.context.api.ContextQueryTable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;

/** Behavioral checks against root membership and the pinned model's lookup rules, without binding. */
final class FlatModelFacts {
    record Result(String summary, int failures) {}

    private final Map<String, Context> typeNames = new HashMap<>();
    private final IdentityHashMap<Context, Boolean> contexts = new IdentityHashMap<>();
    private final Map<String, Counts> counts = new TreeMap<>();
    private int failures, self, globalSelf, enEntries;

    static Result inspect(PlatformContextProvider platform, PlatformQueryContextProvider query) throws Exception {
        return new FlatModelFacts().check(platform, query);
    }

    private Result check(PlatformContextProvider platform, PlatformQueryContextProvider query) throws Exception {
        var all = platform.getContexts();
        var global = platform.getGlobalContext();
        check(!all.isEmpty() && global != null);
        for (var context : all) {
            check(contexts.put(context, true) == null && context != global);
            if (context instanceof ContextType || context instanceof ContextEnum) {
                typeNames.putIfAbsent(context.name().getName(), context);
                typeNames.putIfAbsent(context.name().getAlias(), context);
            }
        }
        var storage = field(platform, "storage");
        int contextHomonyms = indexes(all, Context::name, platform::getContextByName,
                platform::getContextsByName, storage, "contextsByNames", "allContextsByNames");
        int tableHomonyms = indexes(query.getTables(), ContextQueryTable::name, query::getTableByName,
                query::getTablesByName, query, "tablesByName", "tablesByNameAll");
        int elementHomonyms = indexes(query.getElements(), ContextQueryElement::name, query::getElementByName,
                null, query, "elementsByName", null);
        check(contextHomonyms > 0 && tableHomonyms > 0);

        for (var context : all) {
            if (!(context instanceof ContextType type)) continue;
            if (type instanceof PlatformContextCollection) {
                slots("collection.elements", type, "rawCollectionElementTypes", "collectionElementTypes", typeNames::get);
            }
            for (var property : type.properties()) property(type, property, "");
            for (var method : type.methods()) method(method, "");
            for (var event : type.events()) event(event, "");
            for (var constructor : type.constructors()) signature(constructor, "constructor.");
            for (var parameter : type.formParameters()) {
                slots("formParameter", parameter, "rawTypes", "types", typeNames::get);
            }
        }
        if (global != null) {
            for (var property : global.properties()) property(global, property, "global.");
            for (var method : global.methods()) method(method, "global.");
            for (var events : List.of(global.applicationEvents(), global.externalConnectionModuleEvents(),
                    global.sessionModuleEvents(), global.ordinaryApplicationEvents())) {
                for (var event : events) event(event, "global.");
            }
        }
        int fields = 0, parameters = 0;
        Function<String, Context> lookup = name -> platform.getContextByName(name).orElse(null);
        for (var table : query.getTables()) {
            fields += table.fields().size();
            parameters += table.parameters().size();
            for (var member : table.fields()) slots("query.field", member, "rawTypes", "types", lookup);
            for (var member : table.parameters()) slots("query.parameter", member, "rawTypes", "types", lookup);
        }
        for (var entry : ((Map<?, ?>) field(platform, "enAttachments")).entrySet()) {
            enEntries++;
            check(entry.getValue() != null && platform.getEnAttachments(entry.getKey()) == entry.getValue());
        }
        check(enEntries > 0 && self > 0 && fields > 0 && parameters > 0);
        for (var covered : List.of("global.property", "global.method.return", "global.event.parameter",
                "query.field", "query.parameter")) {
            check(counts.containsKey(covered) && counts.get(covered).slots > 0);
        }
        var summary = new StringBuilder("ROOTS contexts=").append(all.size()).append(" global=").append(global != null)
                .append(" tables=").append(query.getTables().size()).append(" elements=").append(query.getElements().size())
                .append(" fields=").append(fields).append(" parameters=").append(parameters)
                .append("\nINDEX homonyms contexts=").append(contextHomonyms).append(" tables=").append(tableHomonyms)
                .append(" elements=").append(elementHomonyms).append("\nIDENTITY propertySelf=").append(self)
                .append(" globalPropertySelf=").append(globalSelf).append(" enLookups=").append(enEntries).append('\n');
        counts.forEach((key, value) -> summary.append(key).append(' ').append(value).append('\n'));
        return new Result(summary.toString(), failures);
    }

    private void property(Context owner, Object property, String scope) throws Exception {
        var targets = slots(scope + "property", property, "rawTypes", "types", typeNames::get);
        slots(scope + "property.elements", property, "rawCollectionElementTypes", "collectionElementTypes", typeNames::get);
        for (var target : targets) {
            if (target != owner) continue;
            if (scope.isEmpty()) self++;
            else globalSelf++;
        }
    }

    private void method(Object method, String scope) throws Exception {
        slots(scope + "method.return", method, "rawReturnValues", "returnValues", typeNames::get);
        for (var sig : (List<?>) field(method, "signatures")) signature(sig, scope + "method.");
    }

    private void event(Object event, String scope) throws Exception {
        for (var sig : (List<?>) field(event, "signatures")) signature(sig, scope + "event.");
    }

    private void signature(Object signature, String scope) throws Exception {
        for (var parameter : (List<?>) field(signature, "parameters")) {
            slots(scope + "parameter", parameter, "rawTypes", "types", typeNames::get);
        }
    }

    private List<?> slots(String key, Object member, String rawField, String resolvedField,
                          Function<String, Context> lookup) throws Exception {
        var counter = counts.computeIfAbsent(key, k -> new Counts());
        counter.members++;
        var expected = new ArrayList<Context>();
        var raw = (List<?>) field(member, rawField);
        if (raw != null) {
            for (var name : raw) {
                counter.raw++;
                var target = lookup.apply((String) name);
                if (target != null) expected.add(target);
                else counter.unmatched++;
            }
        }
        var actual = (List<?>) field(member, resolvedField);
        counter.slots += actual.size();
        check(actual.size() == expected.size());
        for (int i = 0; i < actual.size(); i++) {
            var target = actual.get(i);
            if (target == null) counter.nulls++;
            if (contexts.containsKey(target)) counter.shared++;
            check(target != null && contexts.containsKey(target));
            check(i < expected.size() && target == expected.get(i));
        }
        return actual;
    }

    private <T> int indexes(List<T> values, Function<T, ContextName> name,
                            Function<String, Optional<T>> first, Function<String, List<T>> all,
                            Object indexOwner, String firstField, String allField) throws Exception {
        var buckets = new TreeMap<String, List<T>>(String.CASE_INSENSITIVE_ORDER);
        for (var value : values) {
            var names = name.apply(value);
            for (var key : new String[]{names.getName(), names.getAlias()}) {
                if (key == null || key.isBlank()) continue;
                var bucket = buckets.computeIfAbsent(key, k -> new ArrayList<>());
                // Model uses equals for bucket deduplication; comparisons below use identity.
                if (!bucket.contains(value)) bucket.add(value);
            }
        }
        check(((Map<?, ?>) field(indexOwner, firstField)).size() == buckets.size());
        if (all != null) check(((Map<?, ?>) field(indexOwner, allField)).size() == buckets.size());
        int homonyms = 0;
        for (var entry : buckets.entrySet()) {
            var bucket = entry.getValue();
            if (bucket.size() > 1) homonyms++;
            var key = entry.getKey();
            var folded = key.toLowerCase(Locale.ROOT);
            if (String.CASE_INSENSITIVE_ORDER.compare(key, folded) != 0) folded = key;
            for (var spelling : new String[]{key, folded}) {
                check(first.apply(spelling).orElse(null) == bucket.getFirst());
                if (all == null) continue;
                var actual = all.apply(spelling);
                check(actual.size() == bucket.size());
                for (int i = 0; i < Math.min(actual.size(), bucket.size()); i++) {
                    check(actual.get(i) == bucket.get(i));
                }
            }
        }
        return homonyms;
    }

    private static Object field(Object value, String name) throws ReflectiveOperationException {
        var field = value.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(value);
    }

    private void check(boolean valid) {
        if (!valid) failures++;
    }

    private static final class Counts {
        int members, raw, unmatched, slots, shared, nulls;

        @Override public String toString() {
            return "members=" + members + " raw=" + raw + " unmatched=" + unmatched + " slots=" + slots
                    + " shared=" + shared + " null=" + nulls;
        }
    }
}
