package dev.axiom.agent;

import java.util.HashMap;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Probes for calls Groovy decides on at run time. {@code file.text} and {@code System.getenv("X")} are compiled
 * to a call site that holds a name and hands the receiver to Groovy, so none of the JDK calls
 * {@link AxiomClassTransformer} looks for are in the class. The receiver, the name and the first
 * argument go to {@code AxiomProbes.recordGroovyCall}, which records what the Java call would have.
 */
final class GroovyCalls extends ClassVisitor {

    private static final String PROBES = "dev/axiom/boot/AxiomProbes";
    private static final String CALL_SITE = "org/codehaus/groovy/runtime/callsite/CallSite";
    private static volatile boolean groovyLoaded;

    private final String className;
    private final Map<String, Integer> locals = new HashMap<>();

    /** @param next adds the other probes */
    GroovyCalls(ClassVisitor next, ClassReader cr) {
        super(Opcodes.ASM9, next);
        className = cr.getClassName();
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] thrown) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMaxs(int maxStack, int maxLocals) {
                        locals.put(name + desc, maxLocals);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }

    static void sawClass(String className) {
        if (!groovyLoaded && className.startsWith("groovy/lang/")) groovyLoaded = true;
    }

    /** A class Groovy generated at run time to make one call faster. */
    static boolean isMadeByGroovy(ClassReader cr) {
        String parent = cr.getSuperName();
        return parent != null && parent.startsWith("org/codehaus/groovy/runtime/callsite/");
    }

    /** Whether the Groovy compiler wrote the class. Costs a lookup of the interfaces when no test uses Groovy. */
    static boolean isGroovy(ClassReader cr) {
        for (String type : cr.getInterfaces()) if (type.startsWith("groovy/lang/")) return true;
        if ("groovy/lang/Closure".equals(cr.getSuperName())) return true;
        if (!groovyLoaded) return false;
        // The helper of a trait, or an interface with a default method
        char[] buf = new char[cr.getMaxStringLength()];
        for (int i = 1; i < cr.getItemCount(); i++) {
            int at = cr.getItem(i);
            if (at != 0 && cr.readByte(at - 1) == 7 && cr.readUTF8(at, buf).startsWith("org/codehaus/groovy/")) return true;
        }
        return false;
    }

    @Override
    public MethodVisitor visitMethod(int access, String method, String methodDesc, String signature, String[] thrown) {
        MethodVisitor next = super.visitMethod(access, method, methodDesc, signature, thrown);
        String site = className + "#" + method;
        int free = locals.getOrDefault(method + methodDesc, 0);
        return new MethodVisitor(Opcodes.ASM9, next) {
            @Override
            public void visitLdcInsn(Object value) {
                super.visitLdcInsn(value);
                // `RateTable.LIMIT`, `RateTable.of(1)`: the class is a constant, and what it is asked is not in the bytecode
                if (value instanceof Type type && type.getSort() == Type.OBJECT) {
                    super.visitInsn(Opcodes.DUP);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES, "recordGroovyClass", "(Ljava/lang/Class;)V", false);
                }
            }

            @Override
            public void visitInvokeDynamicInsn(String kind, String desc, Handle bootstrap, Object... arguments) {
                if (bootstrap.getOwner().startsWith("org/codehaus/groovy/vmplugin/") && !"cast".equals(kind)) {
                    String name = "init".equals(kind) ? "<init>"
                            : arguments.length > 0 && arguments[0] instanceof String s ? s : null;
                    probe(Type.getArgumentTypes(desc), -1, 0, -1, name, 1, false);
                }
                super.visitInvokeDynamicInsn(kind, desc, bootstrap, arguments);
            }

            @Override
            public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean onInterface) {
                Type[] arguments = Type.getArgumentTypes(desc);
                if (CALL_SITE.equals(owner) && (name.startsWith("call") || name.endsWith("Property"))) {
                    // Groovy 3: the receiver of the Java call is the call site, which knows the name
                    Type[] all = new Type[arguments.length + 1];
                    all[0] = Type.getObjectType(owner);
                    System.arraycopy(arguments, 0, all, 1, arguments.length);
                    probe(all, 0, 1, -1, name.startsWith("callConstructor") ? "<init>" : null, 2, false);
                } else if (opcode == Opcodes.INVOKESTATIC && (owner.startsWith("org/codehaus/groovy/runtime/")
                        || owner.startsWith("org/spockframework/runtime/"))) {
                    // Names made at run time, `list*.text`, and what Spock turns `expect: file.exists()` into
                    for (int i = 0; i + 1 < arguments.length; i++) {
                        if (arguments[i].getSort() == Type.OBJECT && !isString(arguments[i]) && isString(arguments[i + 1])
                                && !"org/spockframework/runtime/ValueRecorder".equals(arguments[i].getInternalName())) {
                            probe(arguments, -1, i, i + 1, null, i + 2, name.contains("Spread"));
                            break;
                        }
                    }
                }
                if ("getMethodPointer".equals(name) && "org/codehaus/groovy/runtime/ScriptBytecodeAdapter".equals(owner)) {
                    // `Files.&readString`, `File::exists`: whoever gets it calls it later, with a file no probe sees
                    super.visitInsn(Opcodes.DUP2);
                    super.visitLdcInsn(site);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES, "recordGroovyPointer",
                            "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)V", false);
                }
                super.visitMethodInsn(opcode, owner, name, desc, onInterface);
            }

            /** Moves the arguments to locals past the method's own, which no stack map frame names, and back. */
            private void probe(Type[] arguments, int callSite, int receiver, int nameAt, String name, int first, boolean spread) {
                if (receiver >= arguments.length || !isReference(arguments[receiver])) return;
                int[] at = new int[arguments.length];
                int local = free;
                for (int i = 0; i < arguments.length; i++) {
                    at[i] = local;
                    local += arguments[i].getSize();
                }
                for (int i = arguments.length - 1; i >= 0; i--) {
                    super.visitVarInsn(arguments[i].getOpcode(Opcodes.ISTORE), at[i]);
                }
                super.visitVarInsn(Opcodes.ALOAD, at[receiver]);
                if (name != null) super.visitLdcInsn(name);
                else if (nameAt >= 0) super.visitVarInsn(Opcodes.ALOAD, at[nameAt]);
                else if (callSite >= 0) super.visitVarInsn(Opcodes.ALOAD, at[callSite]);
                else super.visitInsn(Opcodes.ACONST_NULL);
                if (first < arguments.length && isReference(arguments[first])) super.visitVarInsn(Opcodes.ALOAD, at[first]);
                else super.visitInsn(Opcodes.ACONST_NULL);
                super.visitInsn(spread ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                super.visitLdcInsn(site);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, PROBES, "recordGroovyCall",
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;ZLjava/lang/String;)V", false);
                for (int i = 0; i < arguments.length; i++) {
                    super.visitVarInsn(arguments[i].getOpcode(Opcodes.ILOAD), at[i]);
                }
            }
        };
    }

    private static boolean isReference(Type type) {
        return type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY;
    }

    private static boolean isString(Type type) {
        return "Ljava/lang/String;".equals(type.getDescriptor());
    }
}
