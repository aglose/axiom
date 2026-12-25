package dev.axiom.agent;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * JDK calls that ask the file system something and were not recorded up to v0.11.0. The path is
 * always the first of {@code arguments} values on the stack, a receiver included, one slot each.
 */
record FileCall(Kind kind, int arguments) {

    enum Kind {
        /** Is it there, a file, a directory, a link. */
        TYPE,
        /** How long, how old: tracked by content. Also reads that v0.11.0 missed. */
        STAT,
        /** Something a hash of the content does not hold. */
        MODE,
        READ,
        /** Two paths. */
        COMPARE,
        /** The second argument says whether it reads. */
        OPEN,
        /** Names in one directory; in all below it. {@code find} and {@code walkFileTree} stay a taint. */
        DIR, TREE
    }

    static FileCall of(String owner, String name, String desc) {
        Kind kind = switch (owner) {
            case "java/io/File" -> switch (name) {
                case "exists", "isFile", "isDirectory", "isHidden", "canRead", "canWrite" -> Kind.TYPE;
                case "length", "lastModified" -> Kind.STAT;
                case "canExecute" -> Kind.MODE;
                case "list", "listFiles" -> Kind.DIR;
                default -> null;
            };
            case "java/nio/file/Files" -> !desc.startsWith("(Ljava/nio/file/Path;") ? null : switch (name) {
                case "exists", "notExists", "isDirectory", "isRegularFile", "isReadable", "isWritable", "isHidden",
                        "isSymbolicLink", "readSymbolicLink" -> Kind.TYPE;
                case "size", "getLastModifiedTime", "readAttributes", "getAttribute", "copy" -> Kind.STAT;
                case "isExecutable" -> Kind.MODE;
                case "mismatch" -> Kind.COMPARE;
                case "newByteChannel" -> Kind.OPEN;
                case "list", "newDirectoryStream" -> Kind.DIR;
                case "walk" -> Kind.TREE;
                default -> null;
            };
            case "java/nio/channels/FileChannel", "java/nio/channels/AsynchronousFileChannel" ->
                "open".equals(name) ? Kind.OPEN : null;
            case "java/io/RandomAccessFile" -> "<init>".equals(name) ? Kind.OPEN : null;
            case "java/util/Scanner" -> "<init>".equals(name) && (desc.startsWith("(Ljava/io/File;")
                    || desc.startsWith("(Ljava/nio/file/Path;")) ? Kind.READ : null;
            default -> null;
        };
        if (kind == null) return null;
        int arguments = Type.getArgumentTypes(desc).length + ("java/io/File".equals(owner) ? 1 : 0);
        return new FileCall(kind, arguments);
    }

    /** The arguments of a lambda's bootstrap method, with a reference such as {@code File::isFile} led through its probe. */
    static Object[] withProbes(Handle bootstrap, Object[] arguments, String probes) {
        if (!"java/lang/invoke/LambdaMetafactory".equals(bootstrap.getOwner()) || !"metafactory".equals(bootstrap.getName())
                || arguments.length < 2 || !(arguments[1] instanceof Handle method)) {
            return arguments;
        }
        boolean file = "java/io/File".equals(method.getOwner()) && method.getDesc().startsWith("()");
        boolean probed = switch (method.getName()) {
            case "exists", "isFile", "isDirectory", "isHidden", "canRead", "canWrite", "listFiles" -> file;
            case "isReadable", "isSymbolicLink" -> "java/nio/file/Files".equals(method.getOwner());
            case "list" -> file || "java/nio/file/Files".equals(method.getOwner());
            default -> false;
        };
        if (!probed) return arguments;
        Object[] changed = arguments.clone();
        changed[1] = new Handle(Opcodes.H_INVOKESTATIC, probes, method.getName(),
                file ? "(Ljava/io/File;" + method.getDesc().substring(1) : method.getDesc(), false);
        return changed;
    }
}
