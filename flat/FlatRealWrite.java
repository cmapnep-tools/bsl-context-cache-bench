package com.github._1c_syntax.bsl.context.platform;

import com.github._1c_syntax.bsl.context.PlatformContextGrabber;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Writer-only entry point: only this JVM receives an HBK path. */
final class FlatRealWrite {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected HBK directory and output directory");
        var bin = Path.of(args[0]);
        var out = Path.of(args[1]);
        var grabber = new PlatformContextGrabber(bin.resolve("shcntx_ru.hbk"), out);
        grabber.parseBilingual(bin.resolve("shcntx_root.hbk"));
        var platform = (PlatformContextProvider) grabber.getProvider();
        var query = (PlatformQueryContextProvider) grabber.getQueryProvider();
        System.out.println("PID=" + ProcessHandle.current().pid());
        var before = FlatGraphAudit.exact(platform, query);
        var facts = FlatModelFacts.inspect(platform, query);
        System.out.println("WRITER_EXACT " + before + "\n" + facts.summary() + "FACT_FAILURES=" + facts.failures());
        if (facts.failures() != 0) throw new IllegalStateException("Writer model invariant failures");
        var image = out.resolve("real.flat");
        FlatSnapshotCodec.write(image, platform, query);
        var after = FlatGraphAudit.exact(platform, query);
        if (!before.equals(after)) throw new IllegalStateException("Writer changed the input graph");
        Files.writeString(out.resolve("expected.txt"), before + "\n" + facts.summary(), StandardOpenOption.CREATE_NEW);
        mutateSelfEdge(image, out.resolve("changed-self.flat"));
    }

    private static void mutateSelfEdge(Path original, Path changed) throws Exception {
        var image = FlatWire.read(original);
        var nodes = image.nodes();
        int storage = ref(nodes[image.platform()], "storage");
        var contexts = nodes[ref(nodes[storage], "contexts")].slots();
        for (int owner : contexts) {
            var type = nodes[owner];
            if (FlatSchema.shape(type.tag()).type() != PlatformContextType.class
                    && FlatSchema.shape(type.tag()).type() != PlatformContextCollection.class) continue;
            for (int property : nodes[ref(type, "properties")].slots()) {
                int listId = ref(nodes[property], "types");
                var ids = nodes[listId].slots();
                for (int slot = 0; slot < ids.length; slot++) {
                    if (ids[slot] != owner) continue;
                    var name = name(image, type);
                    for (int target : contexts) {
                        if (target == owner || nodes[target].tag() != type.tag()) continue;
                        var replacement = name(image, nodes[target]);
                        if (name.equalsIgnoreCase(replacement)) continue;
                        ids[slot] = target;
                        FlatWire.write(changed, image);
                        System.out.printf("MUTATION property=%s propertyId=%d listId=%d slot=%d old=%d new=%d class=%s %s -> %s%n",
                                name(image, nodes[property]), property, listId, slot, owner, target,
                                FlatSchema.shape(type.tag()).type().getSimpleName(), name, replacement);
                        return;
                    }
                }
            }
        }
        throw new IllegalStateException("No same-class replacement for a real self edge");
    }

    private static String name(FlatWire.Image image, FlatWire.Node node) throws Exception {
        var name = image.nodes()[ref(node, "name")];
        var text = image.nodes()[ref(name, "name")];
        return image.strings().get(text.meta());
    }

    private static int ref(FlatWire.Node node, String name) throws Exception {
        var fields = FlatSchema.shape(node.tag()).fields();
        for (int i = 0; i < fields.length; i++) {
            if (fields[i].getName().equals(name)) return node.slots()[i];
        }
        throw new IllegalStateException("Missing mutation field " + name);
    }
}
