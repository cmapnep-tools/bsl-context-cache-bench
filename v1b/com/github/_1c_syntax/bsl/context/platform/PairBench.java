package com.github._1c_syntax.bsl.context.platform;

import com.github._1c_syntax.bsl.context.PlatformContextGrabber;
import com.github._1c_syntax.bsl.context.PlatformContextGrabber.BenchInput;
import com.github._1c_syntax.bsl.context.PlatformContextGrabber.BenchRaw;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.management.ManagementFactory;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Lab-only reconstruction from this run's own digest-pinned images. */
public final class PairBench {
    private static final int MAGIC = 0x44335331;
    private static final int FOOTER = 0x4433454E;
    private static final long LIMIT = 128L * 1024 * 1024;
    record Pair(PlatformContextProvider platform, PlatformQueryContextProvider query) {}
    private record Phase(String name, long ns) {}

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Throwable failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                System.err.print(cause.getClass().getName());
                if (cause.getStackTrace().length > 0 && cause.getStackTrace()[0].getClassName().equals(PairBench.class.getName()))
                    System.err.print(": " + cause.getMessage());
                System.err.println();
                for (var frame : cause.getStackTrace()) System.err.println("  at " + frame);
            }
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        require(args.length == 7, "Expected mode, strategy, HBK or -, image or -, SHA or -, secondary image or -, classes");
        String mode = args[0], strategy = args[1];
        boolean linked = strategy.equals("linked");
        require(linked || strategy.equals("prelink") || mode.equals("prep") && strategy.equals("both"), "Bad strategy");
        boolean hit = mode.equals("hit") || mode.equals("verify");
        require(hit == args[2].equals("-") && hit == Boolean.getBoolean("bench.noHbk"), "HBK guard configuration");
        assertSources(Path.of(args[6]));
        var image = args[3].equals("-") ? null : localImage(args[3]);
        System.out.println("PID," + ProcessHandle.current().pid());
        if (mode.equals("prep")) {
            prep(Path.of(args[2]), image, localImage(args[5]));
        } else if (mode.equals("verify")) {
            var bytes = read(image);
            verify(bytes, args[4]);
            Pair pair;
            if (linked) {
                pair = decodeLinked(bytes);
            } else {
                var raw = decodePrelink(bytes);
                require(java.util.Arrays.equals(bytes, encodePrelink(raw)), "Prelink re-encode mismatch");
                System.out.println("RAW_REENCODE,OK");
                pair = bind(raw);
            }
            audit(pair, linked);
        } else {
            // Return from measurement before GC: no parser, raw input, image bytes, stream or EN holder on this frame.
            var pair = measure(mode, linked, hit ? null : Path.of(args[2]), image, args[4]);
            reportPair("PROVIDER", pair);
            for (int i = 0; i < 3; i++) {
                System.gc();
                Thread.sleep(50);
            }
            var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            System.out.printf(Locale.ROOT, "HEAP,%d,%d,%d%n", heap.getUsed(), heap.getCommitted(), heap.getMax());
            reportPair("PROVIDER_AFTER_GC", pair);
            Reference.reachabilityFence(pair);
        }
        int entries = PlatformContextGrabber.benchHbkEntries();
        require(entries == (hit ? 0 : 4), "Unexpected HBK entry count");
        System.out.println("HBK_ENTRIES," + entries);
    }

    // Same phase boundaries for both formats. Exact-byte SHA verification is outside the measured sum.
    private static Pair measure(String mode, boolean linked, Path bin, Path image, String imageSha) throws Exception {
        var steps = new ArrayList<Phase>(5);
        Pair pair;
        if (mode.equals("hit")) {
            long start = System.nanoTime();
            var bytes = read(image);
            end(steps, "read", start);
            start = System.nanoTime();
            verify(bytes, imageSha);
            end(steps, "imageShaExcluded", start);
            start = System.nanoTime();
            if (linked) {
                pair = decodeLinked(bytes);
                end(steps, "decode", start);
            } else {
                var raw = decodePrelink(bytes);
                long next = end(steps, "decode", start);
                pair = bind(raw);
                end(steps, "bind", next);
            }
        } else {
            require(mode.equals("parse") || mode.equals("miss"), "Unknown mode");
            long start = System.nanoTime();
            var raw = PlatformContextGrabber.benchParse(bin);
            long next = end(steps, "parse", start);
            byte[] bytes = null;
            if (mode.equals("miss") && !linked) {
                bytes = encodePrelink(raw);
                next = end(steps, "encode", next);
            }
            pair = bind(raw);
            next = end(steps, "bind", next);
            if (mode.equals("miss")) {
                if (linked) {
                    bytes = encodeLinked(pair);
                    next = end(steps, "encode", next);
                }
                write(image, bytes);
                end(steps, "write", next);
            }
        }
        long total = 0;
        for (var phase : steps) {
            metric(phase.name(), phase.ns());
            if (!phase.name().equals("imageShaExcluded")) total += phase.ns();
        }
        metric("total", total);
        return pair;
    }

    private static void prep(Path bin, Path linkedImage, Path prelinkImage) throws Exception {
        var raw = PlatformContextGrabber.benchParse(bin);
        write(prelinkImage, encodePrelink(raw));
        var pair = bind(raw);
        write(linkedImage, encodeLinked(pair));
        audit(pair, true);
        fingerprint(pair, false);
    }

    private static Pair bind(BenchInput raw) {
        var grabber = PlatformContextGrabber.benchBind(raw);
        return new Pair((PlatformContextProvider) grabber.getProvider(),
            (PlatformQueryContextProvider) grabber.getQueryProvider());
    }

    private static byte[] encodePrelink(BenchInput raw) throws IOException {
        var buffer = new ByteArrayOutputStream();
        PrelinkSnapshotCodec.write(new PrelinkSnapshotCodec.Snapshot(
            new PrelinkSnapshotCodec.Parsed(raw.ru().contexts(), raw.ru().tables()),
            new PrelinkSnapshotCodec.Parsed(raw.en().contexts(), raw.en().tables()), raw.queryElements()), buffer);
        return buffer.toByteArray();
    }

    private static BenchInput decodePrelink(byte[] bytes) throws IOException {
        var raw = PrelinkSnapshotCodec.read(new ByteArrayInputStream(bytes));
        require(raw.en() != null, "Missing EN from prelink image");
        return new BenchInput(new BenchRaw(raw.main().contexts(), raw.main().queryTables()),
            new BenchRaw(raw.en().contexts(), raw.en().queryTables()), raw.queryElements());
    }

    private static byte[] encodeLinked(Pair pair) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var stream = new ObjectOutputStream(buffer)) {
            stream.writeInt(MAGIC);
            stream.writeInt(pair.platform().getContexts().size());
            stream.writeInt(pair.query().getTables().size());
            stream.writeInt(pair.query().getElements().size());
            stream.writeObject(new Object[] {pair.platform(), pair.query()});
            stream.writeInt(FOOTER);
        }
        return buffer.toByteArray();
    }

    private static Pair decodeLinked(byte[] bytes) throws IOException, ClassNotFoundException {
        try (var stream = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
            // The SHA is checked on these exact bytes before opening the stream.
            stream.setObjectInputFilter(ObjectInputFilter.Config.createFilter(
                "maxbytes=134217728;maxdepth=4096;maxrefs=10000000;maxarray=10000000"));
            require(stream.readInt() == MAGIC, "Wrong linked image magic");
            int lang = stream.readInt(), tables = stream.readInt(), elements = stream.readInt();
            var root = stream.readObject();
            require(root instanceof Object[] pair && pair.length == 2
                && pair[0] instanceof PlatformContextProvider && pair[1] instanceof PlatformQueryContextProvider,
                "Expected both provider roots");
            // Use one stream / one handle table. Do not repair or relink the graph.
            var pair = (Object[]) root;
            var platform = (PlatformContextProvider) pair[0];
            var query = (PlatformQueryContextProvider) pair[1];
            require(stream.readInt() == FOOTER && stream.read() == -1, "Incomplete linked image");
            require(platform.getContexts().size() == lang && query.getTables().size() == tables
                && query.getElements().size() == elements, "Different provider root counts");
            return new Pair(platform, query);
        }
    }

    private static Path localImage(String file) throws IOException {
        var root = Path.of("").toRealPath();
        var path = Path.of(file).toAbsolutePath().normalize();
        require(path.startsWith(root) && path.getParent().toRealPath().startsWith(root)
            && !Files.isSymbolicLink(path), "Image must be inside this fresh run");
        return path;
    }

    private static byte[] read(Path image) throws IOException {
        require(Files.isRegularFile(image, LinkOption.NOFOLLOW_LINKS) && Files.size(image) <= LIMIT, "Missing/large image");
        return Files.readAllBytes(image);
    }

    private static void verify(byte[] bytes, String sha) throws Exception {
        require(bytes.length <= LIMIT && sha.matches("[0-9a-f]{64}")
            && HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(sha), "Wrong writer SHA");
    }

    private static void write(Path path, byte[] bytes) throws IOException {
        require(bytes.length <= LIMIT && !Files.exists(path), "Oversized image or existing destination");
        var part = path.resolveSibling(path.getFileName() + ".part");
        try (var out = FileChannel.open(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            var buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) out.write(buffer);
            out.force(true);
        }
        Files.move(part, path, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void assertSources(Path root) throws Exception {
        for (var type : List.of(PairBench.class, PlatformContextGrabber.class, PrelinkSnapshotCodec.class,
            PrelinkSnapshotWire.class, PlatformContextType.class, PlatformContextProvider.class,
            PlatformQueryContextProvider.class, Graph.class,
            Class.forName("com.github._1c_syntax.bsl.context.platform.hbk.HbkTreeParser", false, PairBench.class.getClassLoader()),
            Class.forName("com.github._1c_syntax.bsl.context.platform.hbk.HtmlParser", false, PairBench.class.getClassLoader()))) {
            var path = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
            require(path.equals(root.toRealPath()), "Class came from outside common build: " + type.getName());
            System.out.println("CLASS_SOURCE," + type.getName() + "," + path);
        }
        require(!PlatformContextType.class.isRecord()
            && java.io.ObjectStreamClass.lookup(PlatformContextType.class).getSerialVersionUID() == 1,
            "Expected @Value and V1a UID");
    }

    private static void fingerprint(Pair pair, boolean exact) throws Exception {
        var graph = Graph.inspect(pair, false, !exact);
        require(graph.contains(" canonical=true "), "Noncanonical graph");
        System.out.println((exact ? "EXACT," : "SEMANTIC,") + graph);
    }

    private static void audit(Pair pair, boolean exact) throws Exception {
        fingerprint(pair, exact);
        var properties = Graph.properties(pair.platform()).split(" example=", 2)[0];
        var query = Graph.query(pair);
        require(!properties.contains("present=0 ") && properties.contains(" null=0 ")
            && query.contains(" null=0 lookupMismatch=0 tableIndexFailures=0"), "Unbound property/query slots");
        System.out.println("PROPERTIES," + properties);
        System.out.println("QUERY," + query);
        reportPair("PROVIDER", pair);
    }

    private static void reportPair(String label, Pair pair) {
        var platform = Objects.requireNonNull(pair.platform());
        var query = Objects.requireNonNull(pair.query());
        System.out.printf(Locale.ROOT, "%s,%d,%d,%d,%s%n", label, platform.getContexts().size(), query.getTables().size(),
            query.getElements().size(), platform.getGlobalContext() != null);
    }

    private static long end(List<Phase> steps, String name, long start) {
        long now = System.nanoTime();
        steps.add(new Phase(name, now - start));
        return now;
    }

    private static void metric(String name, long ns) {
        System.out.printf(Locale.ROOT, "METRIC,%s,%.6f%n", name, ns / 1e6);
    }

    private static void require(boolean condition, String msg) throws IOException {
        if (!condition) throw new IOException(msg);
    }
}
