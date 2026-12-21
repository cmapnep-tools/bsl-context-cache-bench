package com.github._1c_syntax.bsl.context.platform;

import java.util.*;

/** Autonomous counterexample for the Graph EXACT ordering audit; not part of the model build. */
public final class GraphOrderCheck {
    public static void main(String[] args) throws Exception {
        var linkedA = new LinkedHashMap<String, String>();
        linkedA.put("first", "1");
        linkedA.put("second", "2");
        var linkedB = new LinkedHashMap<String, String>();
        linkedB.put("second", "2");
        linkedB.put("first", "1");
        String exactLinkedA = Graph.auditValue(linkedA, false);
        String exactLinkedB = Graph.auditValue(linkedB, false);
        require(!exactLinkedA.equals(exactLinkedB), "LinkedHashMap order must change EXACT");
        require(Graph.auditValue(linkedA, false).equals(exactLinkedA), "EXACT LinkedHashMap must repeat");
        require(Graph.auditValue(linkedA, true).equals(Graph.auditValue(linkedB, true)),
                "SEMANTIC must remain order-insensitive");

        var hashA = new HashMap<String, String>();
        hashA.put("first", "1");
        hashA.put("second", "2");
        var hashB = new HashMap<String, String>();
        hashB.put("second", "2");
        hashB.put("first", "1");
        String exactHashA = Graph.auditValue(hashA, false);
        require(exactHashA.equals(Graph.auditValue(hashB, false)),
                "HashMap insertion order must not change EXACT");
        require(Graph.auditValue(hashA, false).equals(exactHashA), "EXACT HashMap must repeat");

        var access = new LinkedHashMap<String, String>(16, 0.75f, true);
        access.put("first", "1");
        access.put("second", "2");
        var before = new ArrayList<>(access.keySet());
        Graph.auditValue(access, false);
        Graph.auditValue(access, true);
        require(new ArrayList<>(access.keySet()).equals(before),
                "Audit traversal must not change access-order");

        var setA = new LinkedHashSet<>(List.of("a", "b"));
        var setB = new LinkedHashSet<>(List.of("b", "a"));
        require(!Graph.auditValue(setA, false).equals(Graph.auditValue(setB, false)),
                "LinkedHashSet order must change EXACT");
        require(Graph.auditValue(setA, true).equals(Graph.auditValue(setB, true)),
                "SEMANTIC set must remain order-insensitive");
        var hashSetA = new HashSet<>(List.of("a", "b"));
        var hashSetB = new HashSet<>(List.of("b", "a"));
        require(Graph.auditValue(hashSetA, false).equals(Graph.auditValue(hashSetB, false)),
                "HashSet EXACT must stay deterministic");
        System.out.println("GRAPH_ORDER_CHECK,OK");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
