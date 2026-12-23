import com.github._1c_syntax.bsl.context.PlatformContextGrabber;
import java.io.*;
import java.nio.file.*;
import java.util.Optional;

/** One JVM, one API mode, two executions with independent work directories. */
public class Bench {
    enum Mode { parse, fingerprint, write, read, fingerprint_read }

    record Sample(long nanos, String key, int contexts, int tables, long bytes) {
        String csv(int execution) {
            return execution + "," + nanos + "," + key + "," + contexts + "," + tables + "," + bytes;
        }
    }

    public static void main(String[] args) throws IOException {
        Mode mode = Mode.valueOf(args[0]);
        Path hbk = Path.of(args[1]);
        Path snapshot = Path.of(args[2]);
        Path work = Path.of(args[3]);
        String key = args[4];
        long expectedBytes = Long.parseLong(args[5]);
        check(key.matches("[0-9a-f]{64}") && expectedBytes > 0, "Invalid reference metadata");
        var first = measure(mode, hbk, snapshot, work.resolve("first"), key, expectedBytes);
        var second = measure(mode, hbk, snapshot, work.resolve("second"), key, expectedBytes);
        System.out.println(first.csv(1));
        System.out.println(second.csv(2));
    }

    static Sample measure(Mode mode, Path hbk, Path snapshot, Path work, String expectedKey,
                          long expectedBytes) throws IOException {
        var grabber = PlatformContextGrabber.fromHbk(hbk, work);
        var destination = work.resolve("written.snap");
        String actualKey = null;
        Optional<IOException> writeFailure = null;
        var start = System.nanoTime();
        switch (mode) {
            case parse -> grabber.parse();
            case fingerprint -> actualKey = grabber.snapshotFingerprint();
            case write -> {
                try (var out = new BufferedOutputStream(Files.newOutputStream(destination,
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                    writeFailure = grabber.parseAndWriteSnapshot(out, expectedKey);
                }
            }
            case read -> read(grabber, snapshot, expectedKey);
            case fingerprint_read -> {
                actualKey = grabber.snapshotFingerprint();
                read(grabber, snapshot, actualKey);
            }
        }
        var elapsed = System.nanoTime() - start;
        check(elapsed > 0, "Invalid elapsed time");
        if (mode == Mode.fingerprint || mode == Mode.fingerprint_read) {
            check(expectedKey.equals(actualKey), "Computed key differs");
        }
        if (mode == Mode.write && (writeFailure == null || writeFailure.isPresent())) {
            throw new IOException("Expected Optional.empty from write",
                writeFailure == null ? null : writeFailure.orElse(null));
        }
        long bytes = switch (mode) {
            case write -> Files.size(destination);
            case read, fingerprint_read -> Files.size(snapshot);
            default -> -1;
        };
        check(bytes == -1 || bytes == expectedBytes, "Unexpected snapshot bytes: " + bytes);
        int contexts = -1;
        int tables = -1;
        if (mode != Mode.fingerprint) {
            var provider = grabber.getProvider();
            var query = grabber.getQueryProvider();
            check(provider != null && query != null, "Missing provider");
            contexts = provider.getContexts().size();
            tables = query.getTables().size();
            check(contexts == 2496 && tables == 59, "Unexpected contexts/tables: " + contexts + "/" + tables);
        }
        String reportedKey = switch (mode) {
            case fingerprint, fingerprint_read -> actualKey;
            case write, read -> expectedKey;
            case parse -> "";
        };
        return new Sample(elapsed, reportedKey, contexts, tables, bytes);
    }

    static void read(PlatformContextGrabber grabber, Path snapshot, String key) throws IOException {
        try (var in = new BufferedInputStream(Files.newInputStream(snapshot))) {
            grabber.readSnapshot(in, key);
        }
    }

    static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
