package com.github._1c_syntax.bsl.context.platform;

import com.github._1c_syntax.bsl.context.platform.internal.PlatformContextStorage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.springframework.objenesis.ObjenesisStd;

/** Read-only entry point, with no writer/parser/merge/bind linkage. */
final class FlatRealVerify {
    public static void main(String[] args) throws Exception {
        if (args.length != 6) throw new IllegalArgumentException("Expected image, SHA, summary and three class origins");
        var snapshot = Path.of(args[0]);
        var expected = Files.readString(Path.of(args[2]));
        var model = Path.of(args[3]).toRealPath();
        var checks = Path.of(args[4]).toRealPath();
        var spring = Path.of(args[5]).toRealPath();
        for (var type : List.of(PlatformContextProvider.class, PlatformQueryContextProvider.class,
                PlatformContextStorage.class, PlatformContextType.class)) assertOrigin(type, model);
        for (var type : List.of(FlatRealVerify.class, FlatSnapshotCodec.class, FlatWire.class,
                FlatSchema.class, FlatGraphAudit.class, FlatModelFacts.class, ModelShells.class)) assertOrigin(type, checks);
        assertOrigin(ObjenesisStd.class, spring);
        if (!PlatformContextType.class.isRecord()) throw new IllegalStateException("Expected stock model record");

        System.out.println("PID=" + ProcessHandle.current().pid());
        checkSha(snapshot, args[1]);
        var roots = FlatSnapshotCodec.read(snapshot);
        checkSha(snapshot, args[1]);
        System.out.println("DECODE=OK SHA=" + args[1]);
        var exact = FlatGraphAudit.exact(roots.platform(), roots.query());
        var facts = FlatModelFacts.inspect(roots.platform(), roots.query());
        int newline = expected.indexOf('\n');
        if (newline < 0) throw new IllegalStateException("Incomplete reference summary");
        boolean exactMatch = expected.substring(0, newline).equals(exact);
        boolean factsMatch = expected.substring(newline + 1).equals(facts.summary());
        System.out.println("READER_EXACT " + exact + "\n" + facts.summary() + "FACT_FAILURES=" + facts.failures());
        System.out.println("EXACT_MATCH=" + exactMatch + " SUMMARY_MATCH=" + factsMatch);
        if (!exactMatch || !factsMatch || facts.failures() != 0) System.exit(3);
    }

    private static void assertOrigin(Class<?> type, Path expected) throws Exception {
        var actual = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        if (!actual.equals(expected)) throw new IllegalStateException("Unexpected origin of " + type.getName());
        System.out.println("CLASS_SOURCE " + type.getName() + " " + actual);
    }

    private static void checkSha(Path snapshot, String expected) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(snapshot)) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = in.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(expected)) throw new IllegalStateException("Snapshot SHA mismatch");
    }
}
