import java.nio.file.*;
import java.util.*;
import org.springframework.asm.*;
import static org.springframework.asm.Opcodes.*;

/** Lab-only Serializable/UID marking for the fixed V1b common model. */
public final class Transform {
    private static final String PREFIX = "com/github/_1c_syntax/bsl/context/";
    // v0.10.2 PrimitiveType is stateless with an implicit public no-arg constructor.
    private static final String PRIMITIVE_BASE = PREFIX + "platform/primitive/PrimitiveType";
    private static final String RECORD = "java/lang/Record";
    private static final String OBJECT = "java/lang/Object";
    private static final List<String> MODEL = List.of(
            PREFIX + "api/ContextName",
            PREFIX + "api/LanguageKeywordSnippet",
            PREFIX + "platform/EnAttachments",
            PREFIX + "platform/PlatformContextCollection",
            PREFIX + "platform/PlatformContextConstructor",
            PREFIX + "platform/PlatformContextEnum",
            PREFIX + "platform/PlatformContextEnumValue",
            PREFIX + "platform/PlatformContextEvent",
            PREFIX + "platform/PlatformContextFormParameter",
            PREFIX + "platform/PlatformContextMethod",
            PREFIX + "platform/PlatformContextMethodSignature",
            PREFIX + "platform/PlatformContextProperty",
            PREFIX + "platform/PlatformContextProvider",
            PREFIX + "platform/PlatformContextSignatureParameter",
            PREFIX + "platform/PlatformContextType",
            PREFIX + "platform/PlatformGlobalContext",
            PREFIX + "platform/PlatformLanguageKeyword",
            PREFIX + "platform/PlatformQueryContextProvider",
            PREFIX + "platform/PlatformQueryElement",
            PREFIX + "platform/PlatformQueryParameter",
            PREFIX + "platform/PlatformQueryTable",
            PREFIX + "platform/PlatformQueryTableField",
            PREFIX + "platform/PlatformQueryTableParameter",
            PREFIX + "platform/internal/PlatformContextStorage",
            PREFIX + "platform/primitive/ArbitraryType",
            PREFIX + "platform/primitive/PrimitivePlaceholderType");

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected classes directory");
        var root = Path.of(args[0]);
        for (String name : MODEL) {
            var file = root.resolve(name + ".class");
            var reader = new ClassReader(Files.readAllBytes(file));
            if (!reader.getClassName().equals(name))
                throw new IllegalStateException("Unexpected class: " + reader.getClassName());
            var output = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            reader.accept(new ClassVisitor(ASM9, output) {
                @Override
                public void visit(int version, int access, String n, String signature, String parent, String[] interfaces) {
                    if (!name.startsWith(PREFIX)
                            || (access & (ACC_ENUM | ACC_INTERFACE)) != 0
                            || Arrays.asList(interfaces).contains("java/io/Serializable")
                            || !(parent.equals(OBJECT) || parent.equals(RECORD) || parent.equals(PRIMITIVE_BASE)))
                        throw new IllegalStateException("Unsupported model class or superclass: " + n);
                    interfaces = Arrays.copyOf(interfaces, interfaces.length + 1);
                    interfaces[interfaces.length - 1] = "java/io/Serializable";
                    if (signature != null) signature += "Ljava/io/Serializable;";
                    super.visit(version, access, n, signature, parent, interfaces);
                }

                @Override
                public FieldVisitor visitField(int access, String n, String d, String sig, Object value) {
                    if (n.equals("serialVersionUID")) throw new IllegalStateException(name + " already has UID");
                    return super.visitField(access, n, d, sig, value);
                }

                @Override
                public void visitEnd() {
                    super.visitField(ACC_PRIVATE | ACC_STATIC | ACC_FINAL,
                            "serialVersionUID", "J", null, 1L).visitEnd();
                    super.visitEnd();
                }
            }, 0);
            Files.write(file, output.toByteArray());
            System.out.println("SERIALIZABLE " + name);
        }
    }
}
