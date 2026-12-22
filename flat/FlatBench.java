package com.github._1c_syntax.bsl.context.platform;

import com.github._1c_syntax.bsl.context.PlatformContextGrabber;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.ref.Reference;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.springframework.objenesis.ObjenesisStd;

/** Fresh process, local images only. The hit classpath cannot link the parser. */
final class FlatBench {
    private static final long IMAGE_LIMIT = 256L * 1024 * 1024;
    private static final String GRABBER = "com/github/_1c_syntax/bsl/context/PlatformContextGrabber.class";

    public static void main(String[] args) throws Exception {
        require(args.length == 7, "Expected mode, HBK or -, image or -, SHA or -, model, checks, spring");
        String mode = args[0];
        boolean hit = mode.equals("hit"), miss = mode.equals("miss");
        require(hit || miss || mode.equals("parse"), "Unknown mode");
        require(hit == args[1].equals("-") && hit == Boolean.getBoolean("bench.noHbk")
                && hit != args[3].equals("-") && (hit || miss) != args[2].equals("-"),
                "Unexpected input for mode");
        var loader = FlatBench.class.getClassLoader();
        var parser = FlatBench.class.getName().replace('.', '/') + "$Parser.class";
        require(hit == (loader.getResource(GRABBER) == null)
                && hit == (loader.getResource(parser) == null), "Wrong parser boundary");
        var model = Path.of(args[4]).toRealPath();
        var checks = Path.of(args[5]).toRealPath();
        for (var type : List.of(PlatformContextType.class, PlatformContextProvider.class,
                                PlatformQueryContextProvider.class)) source(type, model);
        for (var type : List.of(FlatBench.class, FlatSnapshotCodec.class, FlatWire.class,
                                FlatSchema.class, ModelShells.class)) source(type, checks);
        source(ObjenesisStd.class, Path.of(args[6]).toRealPath());
        require(PlatformContextType.class.isRecord(), "Expected the original record model");
        var image = hit || miss ? localImage(args[2]) : null;
        System.out.println("PID," + ProcessHandle.current().pid());

        // The helper returns only the two roots; no parser state, bytes or wire objects
        // stay on the stack during GC. This is the same heap boundary as PairBench.
        var roots = measure(mode, hit ? null : Path.of(args[1]), image, args[3]);
        report("PROVIDER", roots);
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(50);
        }
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        System.out.printf(Locale.ROOT, "HEAP,%d,%d,%d%n", heap.getUsed(), heap.getCommitted(), heap.getMax());
        report("PROVIDER_AFTER_GC", roots);
        Reference.reachabilityFence(roots);
        System.out.println("HBK_ENTRIES," + (hit ? "0" : "unmeasured"));
    }

    private static FlatSnapshotCodec.Roots measure(String mode, Path bin, Path image, String sha) throws Exception {
        long start, total;
        FlatSnapshotCodec.Roots roots;
        if (mode.equals("hit")) {
            start = System.nanoTime();
            verify(image, sha);
            long excluded = System.nanoTime() - start;
            start = System.nanoTime();
            roots = FlatSnapshotCodec.read(image);
            total = System.nanoTime() - start;
            metric("readDecode", total);
            metric("imageShaExcluded", excluded);
        } else {
            var work = Path.of(System.getProperty("java.io.tmpdir"));
            start = System.nanoTime();
            roots = Parser.parseBind(bin, work);
            long next = System.nanoTime();
            total = next - start;
            long encodeWrite = 0;
            if (mode.equals("miss")) {
                write(image, roots);
                encodeWrite = System.nanoTime() - next;
            }
            metric("parseBind", total);
            if (mode.equals("miss")) metric("encodeWrite", encodeWrite);
            total += encodeWrite;
        }
        metric("total", total);
        return roots;
    }

    // Excluded from the hit classpath, leaving no compiled entry point into the stock parser.
    private static final class Parser {
        static FlatSnapshotCodec.Roots parseBind(Path bin, Path work) throws IOException {
            var grabber = new PlatformContextGrabber(bin.resolve("shcntx_ru.hbk"), work);
            grabber.parseBilingual(bin.resolve("shcntx_root.hbk"));
            return new FlatSnapshotCodec.Roots((PlatformContextProvider) grabber.getProvider(),
                (PlatformQueryContextProvider) grabber.getQueryProvider());
        }
    }

    private static Path localImage(String file) throws IOException {
        var run = Path.of("").toRealPath();
        var path = Path.of(file).toAbsolutePath().normalize();
        require(path.startsWith(run) && path.getParent().toRealPath().startsWith(run)
                && !Files.isSymbolicLink(path), "Image must be inside this fresh run");
        return path;
    }

    private static void verify(Path image, String sha) throws Exception {
        require(Files.isRegularFile(image, LinkOption.NOFOLLOW_LINKS) && Files.size(image) <= IMAGE_LIMIT
                && sha.matches("[0-9a-f]{64}"), "Missing/large image or invalid SHA");
        var digest = MessageDigest.getInstance("SHA-256");
        try (var in = new DigestInputStream(Files.newInputStream(image), digest)) {
            require(in.transferTo(java.io.OutputStream.nullOutputStream()) <= IMAGE_LIMIT, "Large image");
        }
        require(HexFormat.of().formatHex(digest.digest()).equals(sha), "Wrong writer SHA");
    }

    private static void write(Path path, FlatSnapshotCodec.Roots roots) throws IOException {
        require(!Files.exists(path), "Existing destination");
        var part = path.resolveSibling(path.getFileName() + ".part");
        FlatSnapshotCodec.write(part, roots.platform(), roots.query());
        try (var channel = FileChannel.open(part, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        Files.move(part, path, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void source(Class<?> type, Path expected) throws Exception {
        var actual = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        require(actual.equals(expected), "Unexpected class source: " + type.getName());
        System.out.println("CLASS_SOURCE," + type.getName() + "," + actual);
    }

    private static void report(String label, FlatSnapshotCodec.Roots roots) {
        System.out.printf(Locale.ROOT, "%s,%d,%d,%d,%s%n", label, roots.platform().getContexts().size(),
            roots.query().getTables().size(), roots.query().getElements().size(),
            roots.platform().getGlobalContext() != null);
    }

    private static void metric(String name, long ns) {
        System.out.printf(Locale.ROOT, "METRIC,%s,%.6f%n", name, ns / 1e6);
    }

    private static void require(boolean condition, String reason) throws IOException {
        if (!condition) throw new IOException(reason);
    }
}
