package org.jacoco.core.internal.analysis.filter;

import java.util.List;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

public final class KotlinMemoizationFilter implements IFilter {
    private final IFilter compose = new KotlinComposeFilter();

    @Override
    public void filter(MethodNode method, IFilterContext context, IFilterOutput output) {
        compose.filter(method, context, output);
        if (!context.getClassAnnotations().contains(Filters.KOTLIN_METADATA_DESC)) return;
        if (propertyAccessor(method, context) || defaultForwarder(method, context)) {
            output.ignore(method.instructions.getFirst(), method.instructions.getLast());
            return;
        }
        if (!composable(method.invisibleAnnotations) || method.localVariables == null) return;
        filterDefaultArguments(method, output);
        for (LocalVariableNode invalid : method.localVariables) {
            if ((!invalid.name.startsWith("invalid\\") && !invalid.name.startsWith("invalid$iv")) || !"Z".equals(invalid.desc)) continue;
            AbstractInsnNode store = previous(invalid.start);
            if (!(store instanceof VarInsnNode) || store.getOpcode() != Opcodes.ISTORE
                    || ((VarInsnNode) store).var != invalid.index || !cacheScope(method, invalid)) continue;
            AbstractInsnNode marker = rememberMarker(store);
            if (marker == null) continue;
            for (AbstractInsnNode instruction = marker.getNext(); instruction != store; instruction = instruction.getNext()) {
                if (instruction instanceof JumpInsnNode && generatedCondition(method, (JumpInsnNode) instruction)) {
                    output.ignore(instruction, instruction);
                }
            }
        }
    }

    private static boolean propertyAccessor(MethodNode method, IFilterContext context) {
        Type[] arguments = Type.getArgumentTypes(method.desc);
        Type result = Type.getReturnType(method.desc);
        boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
        AbstractInsnNode instruction = method.instructions.getFirst();
        while (instruction != null && instruction.getOpcode() < 0) instruction = instruction.getNext();
        if (!isStatic) {
            if (!loaded(instruction, Opcodes.ALOAD, 0)) return false;
            instruction = next(instruction);
        }
        boolean getter = arguments.length == 0 && !Type.VOID_TYPE.equals(result)
                && (method.name.startsWith("get") || method.name.startsWith("is"));
        boolean setter = arguments.length == 1 && Type.VOID_TYPE.equals(result) && method.name.startsWith("set");
        if (!getter && !setter) return false;
        if (setter) {
            if (!loaded(instruction, arguments[0].getOpcode(Opcodes.ILOAD), isStatic ? 0 : 1)) return false;
            instruction = next(instruction);
        }
        if (!(instruction instanceof FieldInsnNode)) return false;
        FieldInsnNode field = (FieldInsnNode) instruction;
        int opcode = getter ? (isStatic ? Opcodes.GETSTATIC : Opcodes.GETFIELD) : (isStatic ? Opcodes.PUTSTATIC : Opcodes.PUTFIELD);
        if (field.getOpcode() != opcode || !context.getClassName().equals(field.owner)) return false;
        String suffix = Character.toUpperCase(field.name.charAt(0)) + field.name.substring(1);
        boolean booleanName = field.name.startsWith("is") && field.name.length() > 2 && Character.isUpperCase(field.name.charAt(2));
        String expected = getter ? (booleanName ? field.name : "get" + suffix) : "set" + (booleanName ? field.name.substring(2) : suffix);
        if (!method.name.equals(expected) || !field.desc.equals((getter ? result : arguments[0]).getDescriptor())) return false;
        instruction = next(instruction);
        return instruction != null && instruction.getOpcode() == result.getOpcode(Opcodes.IRETURN) && next(instruction) == null;
    }

    private static boolean defaultForwarder(MethodNode method, IFilterContext context) {
        if (!context.getClassName().endsWith("$DefaultImpls") || !method.name.endsWith("$default")
                || (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC)) != (Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC)) return false;
        String owner = context.getClassName().substring(0, context.getClassName().length() - "$DefaultImpls".length());
        Type[] arguments = Type.getArgumentTypes(method.desc);
        if (arguments.length == 0 || !Type.getObjectType(owner).equals(arguments[0])) return false;
        AbstractInsnNode instruction = method.instructions.getFirst();
        while (instruction != null && instruction.getOpcode() < 0) instruction = instruction.getNext();
        int slot = 0;
        for (Type argument : arguments) {
            if (!loaded(instruction, argument.getOpcode(Opcodes.ILOAD), slot)) return false;
            slot += argument.getSize();
            instruction = next(instruction);
        }
        if (!(instruction instanceof MethodInsnNode)) return false;
        MethodInsnNode call = (MethodInsnNode) instruction;
        if (call.getOpcode() != Opcodes.INVOKESTATIC || !call.itf || !owner.equals(call.owner)
                || !method.name.equals(call.name) || !method.desc.equals(call.desc)) return false;
        instruction = next(call);
        return instruction != null && instruction.getOpcode() == Type.getReturnType(method.desc).getOpcode(Opcodes.IRETURN)
                && next(instruction) == null;
    }

    private static void filterDefaultArguments(MethodNode method, IFilterOutput output) {
        if ((method.access & Opcodes.ACC_STATIC) == 0 || !Type.VOID_TYPE.equals(Type.getReturnType(method.desc))) return;
        Type[] arguments = Type.getArgumentTypes(method.desc);
        if (arguments.length < 4 || arguments.length > 13) return;
        int parameters = arguments.length - 3;
        int composer = 0;
        for (int index = 0; index < parameters; index++) {
            if ("Landroidx/compose/runtime/Composer;".equals(arguments[index].getDescriptor())) return;
            composer += arguments[index].getSize();
        }
        if (!"Landroidx/compose/runtime/Composer;".equals(arguments[parameters].getDescriptor())
                || !Type.INT_TYPE.equals(arguments[parameters + 1]) || !Type.INT_TYPE.equals(arguments[parameters + 2])) return;
        int changed = composer + 1;
        int defaults = composer + 2;
        if (method.localVariables.stream().noneMatch(local -> local.index == changed
                && "$changed".equals(local.name) && "I".equals(local.desc))
                || method.localVariables.stream().anyMatch(local -> local.index == defaults)) return;
        for (AbstractInsnNode instruction : method.instructions) {
            if (!(instruction instanceof JumpInsnNode) || instruction.getOpcode() != Opcodes.IFEQ) continue;
            AbstractInsnNode operand = previous(instruction);
            if (operand != null && operand.getOpcode() == Opcodes.IAND) {
                AbstractInsnNode bit = previous(operand);
                Integer value = integer(bit);
                if (value != null && Integer.bitCount(value) == 1 && Integer.numberOfTrailingZeros(value) < parameters
                        && loaded(previous(bit), Opcodes.ILOAD, defaults)) output.ignore(instruction, instruction);
            }
            if (!(operand instanceof MethodInsnNode)) continue;
            MethodInsnNode call = (MethodInsnNode) operand;
            if (!"androidx/compose/runtime/Composer".equals(call.owner)
                    || !"getDefaultsInvalid".equals(call.name) || !"()Z".equals(call.desc)) continue;
            AbstractInsnNode receiver = previous(call);
            AbstractInsnNode changedJump = previous(receiver);
            AbstractInsnNode and = previous(changedJump);
            AbstractInsnNode bit = previous(and);
            AbstractInsnNode load = previous(bit);
            if (!loaded(receiver, Opcodes.ALOAD, composer) || !(changedJump instanceof JumpInsnNode)
                    || changedJump.getOpcode() != Opcodes.IFEQ
                    || next(((JumpInsnNode) changedJump).label) != next(instruction)
                    || and == null || and.getOpcode() != Opcodes.IAND || !Integer.valueOf(1).equals(integer(bit))
                    || !loaded(load, Opcodes.ILOAD, changed)) continue;
            MethodInsnNode preceding = precedingCall(load);
            if (preceding != null && "androidx/compose/runtime/ComposerKt".equals(preceding.owner)
                    && "sourceInformation".equals(preceding.name)) preceding = precedingCall(preceding);
            if (preceding != null && "androidx/compose/runtime/Composer".equals(preceding.owner)
                    && "startDefaults".equals(preceding.name) && "()V".equals(preceding.desc)) {
                output.ignore(changedJump, changedJump);
                output.ignore(instruction, instruction);
            }
        }
    }

    private static boolean loaded(AbstractInsnNode instruction, int opcode, int slot) {
        return instruction instanceof VarInsnNode && instruction.getOpcode() == opcode && ((VarInsnNode) instruction).var == slot;
    }

    private static MethodInsnNode precedingCall(AbstractInsnNode instruction) {
        for (AbstractInsnNode previous = previous(instruction); previous != null; previous = previous(previous)) {
            if (previous instanceof MethodInsnNode) return (MethodInsnNode) previous;
        }
        return null;
    }

    private static AbstractInsnNode next(AbstractInsnNode instruction) {
        if (instruction == null) return null;
        AbstractInsnNode result = instruction.getNext();
        while (result != null && result.getOpcode() < 0) result = result.getNext();
        return result;
    }

    private static boolean composable(List<AnnotationNode> annotations) {
        return annotations != null && annotations.stream().anyMatch(a -> "Landroidx/compose/runtime/Composable;".equals(a.desc));
    }

    private static boolean cacheScope(MethodNode method, LocalVariableNode invalid) {
        int start = method.instructions.indexOf(invalid.start);
        for (LocalVariableNode local : method.localVariables) {
            int distance = method.instructions.indexOf(local.start) - start;
            if (local.name.startsWith("$i$f$cache") && "I".equals(local.desc)
                    && local.end == invalid.end && distance >= 0 && distance <= 6) return true;
        }
        return false;
    }

    private static AbstractInsnNode rememberMarker(AbstractInsnNode store) {
        for (AbstractInsnNode instruction = store.getPrevious(); instruction != null; instruction = instruction.getPrevious()) {
            if (!(instruction instanceof MethodInsnNode)) continue;
            MethodInsnNode call = (MethodInsnNode) instruction;
            if (!"androidx/compose/runtime/ComposerKt".equals(call.owner)) continue;
            if ("sourceInformationMarkerEnd".equals(call.name)) return null;
            if ("sourceInformationMarkerStart".equals(call.name)
                    && "(Landroidx/compose/runtime/Composer;ILjava/lang/String;)V".equals(call.desc)) {
                AbstractInsnNode text = previous(call);
                return text instanceof LdcInsnNode && ((LdcInsnNode) text).cst instanceof String
                        && ((String) ((LdcInsnNode) text).cst).startsWith("CC(remember)") ? call : null;
            }
        }
        return null;
    }

    private static boolean generatedCondition(MethodNode method, JumpInsnNode jump) {
        AbstractInsnNode operand = previous(jump);
        if (jump.getOpcode() == Opcodes.IFEQ || jump.getOpcode() == Opcodes.IFNE) {
            if (operand instanceof MethodInsnNode) {
                MethodInsnNode call = (MethodInsnNode) operand;
                return "androidx/compose/runtime/Composer".equals(call.owner)
                        && ("changed".equals(call.name) || "changedInstance".equals(call.name))
                        && call.desc.endsWith(")Z");
            }
            return flagMask(method, operand, jump, null);
        }
        if (jump.getOpcode() == Opcodes.IF_ICMPLE || jump.getOpcode() == Opcodes.IF_ICMPGT) {
            Integer compared = integer(operand);
            AbstractInsnNode xor = previous(operand);
            if (compared == null || xor == null || xor.getOpcode() != Opcodes.IXOR) return false;
            AbstractInsnNode toggled = previous(xor);
            Integer value = integer(toggled);
            if (value == null || compared <= 0 || value != compared + compared / 2) return false;
            return flagMask(method, previous(toggled), jump, compared, 7);
        }
        if (jump.getOpcode() != Opcodes.IF_ICMPEQ && jump.getOpcode() != Opcodes.IF_ICMPNE) return false;
        return integer(operand) != null && flagMask(method, previous(operand), jump, integer(operand));
    }

    private static boolean flagMask(MethodNode method, AbstractInsnNode instruction, JumpInsnNode jump, Integer compared) {
        return flagMask(method, instruction, jump, compared, 0);
    }

    private static boolean flagMask(MethodNode method, AbstractInsnNode instruction, JumpInsnNode jump, Integer compared, int requiredMask) {
        if (instruction == null || instruction.getOpcode() != Opcodes.IAND) return false;
        AbstractInsnNode mask = previous(instruction);
        AbstractInsnNode load = previous(mask);
        Integer bits = integer(mask);
        if (bits == null || bits <= 0 || !(load instanceof VarInsnNode) || load.getOpcode() != Opcodes.ILOAD) return false;
        int shift = Integer.numberOfTrailingZeros(bits);
        if (compared == null) {
            if ((bits >>> shift) != 1 || shift % 3 != 0) return false;
        } else if (((bits >>> shift) != 7 && (bits >>> shift) != 3)
                || requiredMask != 0 && (bits >>> shift) != requiredMask
                || shift % 3 != 1 || compared != (2 << shift)) return false;
        int position = method.instructions.indexOf(jump);
        for (LocalVariableNode local : method.localVariables) {
            if (local.index == ((VarInsnNode) load).var && "I".equals(local.desc)
                    && (local.name.startsWith("$changed") || local.name.startsWith("$dirty"))
                    && method.instructions.indexOf(local.start) <= position
                    && position < method.instructions.indexOf(local.end)) return true;
        }
        return false;
    }

    private static Integer integer(AbstractInsnNode instruction) {
        if (instruction == null) return null;
        int opcode = instruction.getOpcode();
        if (opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5) return opcode - Opcodes.ICONST_0;
        if (instruction instanceof IntInsnNode && (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH)) return ((IntInsnNode) instruction).operand;
        if (instruction instanceof LdcInsnNode && ((LdcInsnNode) instruction).cst instanceof Integer) return (Integer) ((LdcInsnNode) instruction).cst;
        return null;
    }

    private static AbstractInsnNode previous(AbstractInsnNode instruction) {
        if (instruction == null) return null;
        AbstractInsnNode result = instruction.getPrevious();
        while (result != null && result.getOpcode() < 0) result = result.getPrevious();
        return result;
    }
}
