import com.github._1c_syntax.bsl.context.PlatformContextGrabber;
import java.io.*;
import java.nio.file.*;

public class Smoke {
    public static void main(String[] args) throws IOException {
        var root = Path.of(args[1]);
        var source = PlatformContextGrabber.fromHbk(Path.of(args[0]), root.resolve("smoke-write"));
        var key = source.snapshotFingerprint();
        if (!key.matches("[0-9a-f]{64}")) throw new AssertionError("Fingerprint grammar");
        var file = root.resolve("smoke.snap");
        try (var out = new BufferedOutputStream(Files.newOutputStream(file, StandardOpenOption.CREATE_NEW))) {
            var failure = source.parseAndWriteSnapshot(out, key);
            if (failure.isPresent()) throw new IOException("Expected Optional.empty", failure.get());
        }
        var size = Files.size(file);
        if (size <= 0) throw new AssertionError("Empty snapshot");
        var missing = root.resolve("no-hbk/shcntx_ru.hbk");
        if (!Files.notExists(missing.getParent())) throw new AssertionError("Missing-path precondition");
        var target = PlatformContextGrabber.fromHbk(missing, root.resolve("smoke-read"));
        try (var in = new BufferedInputStream(Files.newInputStream(file))) {
            target.readSnapshot(in, key);
        }
        if (source.getProvider() == null || source.getQueryProvider() == null ||
            target.getProvider() == null || target.getQueryProvider() == null ||
            !Files.notExists(missing.getParent())) throw new AssertionError("Providers or missing path");
        System.out.printf("smoke PASS Optional.empty bytes=%d key=%s readWithoutHBK=true%n", size, key);
    }
}
