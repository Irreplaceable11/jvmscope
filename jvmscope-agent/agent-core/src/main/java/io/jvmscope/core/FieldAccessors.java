package io.jvmscope.core;

import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Type;
import static net.bytebuddy.jar.asm.Opcodes.*;

/** Recognize only exact field reads and writes in the incoming bytecode. */
final class FieldAccessors extends ClassReader {
    private int instructionCount;

    private FieldAccessors(byte[] bytes) { super(bytes); }

    static Set<String> find(ClassFileLocator locator, String name) {
        try {
            ClassFileLocator.Resolution file = locator.locate(name);
            if (file.isResolved()) return new FieldAccessors(file.resolve()).scan();
        } catch (IOException | IllegalArgumentException ignored) {
            // When the original code cannot be inspected, keep timing its methods.
        }
        return Collections.emptySet();
    }

    @Override protected void readBytecodeInstructionOffset(int offset) {
        instructionCount++;
    }

    private Set<String> scan() {
        Set<String> accessors = new HashSet<>();
        accept(new ClassVisitor(ASM9) {
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exceptions) {
                int[] expected = pattern(access, name, desc);
                if (expected == null) return null;
                return new MethodVisitor(ASM9) {
                    int matches;
                    boolean handler;
                    @Override public void visitCode() { instructionCount = 0; }
                    @Override public void visitVarInsn(int opcode, int slot) { match(local(opcode, slot)); }
                    @Override public void visitFieldInsn(int opcode, String owner, String field, String type) { match(opcode); }
                    @Override public void visitInsn(int opcode) { match(opcode); }
                    @Override public void visitTryCatchBlock(Label start, Label end, Label catchAt, String type) { handler = true; }
                    private void match(int op) {
                        if (instructionCount <= expected.length && op == expected[instructionCount - 1]) matches++;
                    }
                    @Override public void visitEnd() {
                        // All instructions count, including branches, invocations and other unhandled opcodes.
                        if (!handler && matches == expected.length && instructionCount == expected.length)
                            accessors.add(name + desc);
                    }
                };
            }
        }, SKIP_DEBUG | SKIP_FRAMES);
        return accessors;
    }

    private static int[] pattern(int access, String name, String desc) {
        if ((access & (ACC_ABSTRACT | ACC_NATIVE | ACC_SYNCHRONIZED)) != 0) return null;
        boolean setter = propertyName(name, "set");
        boolean boolGetter = propertyName(name, "is");
        if (!setter && !boolGetter && !propertyName(name, "get")) return null;
        Type result = Type.getReturnType(desc);
        Type[] args = Type.getArgumentTypes(desc);
        boolean stat = (access & ACC_STATIC) != 0;
        int self = local(ALOAD, 0);
        if (!setter) {
            if (args.length != 0 || result.equals(Type.VOID_TYPE)) return null;
            if (boolGetter && !result.equals(Type.BOOLEAN_TYPE) && !"Ljava/lang/Boolean;".equals(result.getDescriptor())) return null;
            int ret = result.getOpcode(IRETURN);
            return stat ? new int[]{GETSTATIC, ret} : new int[]{self, GETFIELD, ret};
        }
        if (args.length != 1) return null;
        int arg = local(args[0].getOpcode(ILOAD), stat ? 0 : 1);
        if (result.equals(Type.VOID_TYPE))
            return stat ? new int[]{arg, PUTSTATIC, RETURN} : new int[]{self, arg, PUTFIELD, RETURN};
        if (!stat && result.getSort() == Type.OBJECT)
            return new int[]{self, arg, PUTFIELD, self, ARETURN};
        return null;
    }

    private static boolean propertyName(String name, String prefix) {
        return name.startsWith(prefix) && name.length() > prefix.length() && Character.isUpperCase(name.charAt(prefix.length()));
    }

    // Distinguish loading the receiver from loading an argument of the same type.
    private static int local(int opcode, int slot) { return opcode + 256 * (slot + 1); }
}
