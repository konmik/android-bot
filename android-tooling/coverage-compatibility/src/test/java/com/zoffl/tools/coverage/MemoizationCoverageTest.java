package com.zoffl.tools.coverage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Set;
import org.jacoco.core.internal.analysis.filter.Filters;
import org.jacoco.core.internal.analysis.filter.IFilterContext;
import org.jacoco.core.internal.analysis.filter.IFilterOutput;
import org.jacoco.core.internal.analysis.filter.KotlinMemoizationFilter;
import org.jacoco.core.internal.analysis.filter.KotlinSMAP;
import org.jacoco.core.internal.analysis.filter.Replacements;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.Type;
import static org.junit.Assert.*;

public class MemoizationCoverageTest {
    @Test
    public void simplePropertyAccessorsDoNotCountAsExecutableSource() throws Exception {
        ClassNode type = fixtures("coverage/PropertyCases.class");
        for (String name : new String[] {"getCount", "isReady", "setReady", "getWide", "getText"}) {
            MethodNode accessor = method(type, name);
            assertTrue(name, instructions(type, accessor, false) > 0);
            assertEquals(name, 0, instructions(type, accessor, true));
        }
        ClassNode file = fixtures();
        assertEquals(0, instructions(file, method(file, "getTopLevelProperty"), true));
    }

    @Test
    public void propertyLogicAndOrdinaryMethodsRemainInCoverage() throws Exception {
        ClassNode type = fixtures("coverage/PropertyCases.class");
        for (String name : new String[] {"getDoubled", "setBounded", "getOther", "<init>"}) {
            MethodNode source = method(type, name);
            assertTrue(name, instructions(type, source, false) > 0);
            assertEquals(name, instructions(type, source, false), instructions(type, source, true));
        }
        assertEquals(2, remaining(type, method(type, "setBounded"), true));
    }

    @Test
    public void compilerMemoizationDoesNotAddSourceBranches() throws Exception {
        assertTrue(branches("memoized", false) > 0);
        assertEquals(0, branches("memoized", true));
    }

    @Test
    public void unstableDefaultMemoizationDoesNotAddSourceBranches() throws Exception {
        assertEquals(16, branches("memoizedDefault", false));
        assertEquals(0, branches("memoizedDefault", true));
    }

    @Test
    public void conditionalDefaultRememberKeyRetainsItsTwoSourceOutcomes() throws Exception {
        assertEquals(2, branches("defaultConditionalKey", true));
    }

    @Test
    public void conditionalDefaultRememberFactoryRetainsItsTwoSourceOutcomes() throws Exception {
        assertEquals(2, branches("defaultConditionalFactory", true));
    }

    @Test
    public void unknownUnstableMaskLeavesItsBranchUnchanged() throws Exception {
        ClassNode type = fixtures();
        MethodNode method = method(type, "memoizedDefault");
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction.getOpcode() == Opcodes.IXOR) {
                ((IntInsnNode) instruction.getPrevious()).operand = 7;
                assertEquals(2, remaining(type, method, true));
                return;
            }
        }
        fail("The compiler fixture must contain the unstable mask.");
    }

    @Test
    public void conditionalRememberKeyRetainsItsTwoOutcomes() throws Exception {
        assertEquals(2, branches("conditionalKey", true));
    }

    @Test
    public void conditionalRememberFactoryRetainsItsTwoOutcomes() throws Exception {
        assertEquals(2, branches("conditionalFactory", true));
    }

    @Test
    public void nullableSourceConditionRetainsItsTwoOutcomes() throws Exception {
        assertEquals(2, branches("nullableValue", true));
    }

    @Test
    public void nonComposeSourceConditionIsUnchanged() throws Exception {
        assertEquals(2, branches("ordinary", false));
        assertEquals(2, branches("ordinary", true));
    }

    @Test
    public void unknownLocalMetadataKeepsTheUnrecognizedBranches() throws Exception {
        ClassNode type = fixtures();
        MethodNode method = method(type, "memoized");
        method.localVariables.clear();
        assertEquals(remaining(type, method, false), remaining(type, method, true));
    }

    @Test
    public void compilerDefaultSelectionDoesNotAddSourceBranches() throws Exception {
        assertEquals(8, branches("dynamicDefault", false));
        assertEquals(0, branches("dynamicDefault", true));
    }

    @Test
    public void conditionalDefaultExpressionRetainsItsTwoSourceOutcomes() throws Exception {
        assertEquals(10, branches("conditionalDefault", false));
        assertEquals(2, branches("conditionalDefault", true));
    }

    @Test
    public void nullableDefaultBodyRetainsItsTwoSourceOutcomes() throws Exception {
        assertEquals(4, branches("nullableDefault", false));
        assertEquals(2, branches("nullableDefault", true));
    }

    @Test
    public void sourceBitTestRetainsItsTwoOutcomes() throws Exception {
        assertEquals(10, branches("defaultNamedSource", false));
        assertEquals(2, branches("defaultNamedSource", true));
    }

    @Test
    public void wideSourceParametersKeepTheirOwnComparison() throws Exception {
        assertEquals(10, branches("wideParameterDefault", false));
        assertEquals(2, branches("wideParameterDefault", true));
    }

    @Test
    public void defaultFactoryCallbackRetainsItsTwoSourceOutcomes() throws Exception {
        ClassNode type = fixtures();
        MethodNode method = type.methods.stream().filter(candidate -> candidate.name.startsWith("factoryDefault$")
                && remaining(type, candidate, false) == 2).findFirst().orElseThrow();
        assertEquals(2, remaining(type, method, true));
        assertEquals(0, branches("factoryDefault", true));
    }

    @Test
    public void manyParameterLayoutRetainsItsBranches() throws Exception {
        assertEquals(branches("manyParameters", false), branches("manyParameters", true));
    }

    @Test
    public void missingKotlinMetadataRetainsDefaultBranches() throws Exception {
        ClassNode type = fixtures();
        type.visibleAnnotations.removeIf(annotation -> "Lkotlin/Metadata;".equals(annotation.desc));
        assertEquals(8, remaining(type, method(type, "dynamicDefault"), true));
    }

    @Test
    public void missingComposableMetadataRetainsDefaultBranches() throws Exception {
        ClassNode type = fixtures();
        MethodNode method = method(type, "dynamicDefault");
        method.invisibleAnnotations.clear();
        assertUnchanged(type, method);
    }

    @Test
    public void missingLocalMetadataRetainsDefaultBranches() throws Exception {
        ClassNode type = fixtures();
        MethodNode method = method(type, "dynamicDefault");
        method.localVariables.clear();
        assertUnchanged(type, method);
    }

    @Test
    public void unknownChangedParameterRetainsDefaultBranches() throws Exception {
        ClassNode type = fixtures();
        MethodNode method = method(type, "dynamicDefault");
        method.localVariables.stream().filter(local -> "$changed".equals(local.name)).forEach(local -> local.name = "unknownChanged");
        assertUnchanged(type, method);
    }

    @Test
    public void exposedDefaultParameterRetainsDefaultBranches() throws Exception {
        ClassNode type = fixtures();
        MethodNode method = method(type, "dynamicDefault");
        LocalVariableNode first = method.localVariables.get(0);
        method.localVariables.add(new LocalVariableNode("userDefault", "I", null, first.start, first.end,
                Type.getArgumentTypes(method.desc).length - 1));
        assertUnchanged(type, method);
    }

    @Test
    public void sourceParameterNamesDoNotSelectGeneratedBranches() throws Exception {
        ClassNode type = fixtures();
        MethodNode method = method(type, "defaultNamedSource");
        LocalVariableNode source = method.localVariables.stream().filter(local -> "sourceDefault".equals(local.name)).findFirst().orElseThrow();
        source.name = "$default";
        assertEquals(2, remaining(type, method, true));
        source.name = "$changed";
        assertEquals(2, remaining(type, method, true));
    }

    @Test
    public void interfaceDefaultCompatibilityForwardersHaveNoSourceInstructions() throws Exception {
        ClassNode type = fixtures("coverage/DefaultArgumentOperations$DefaultImpls.class");
        for (String name : new String[] {"read$default", "close$default"}) {
            MethodNode method = method(type, name);
            assertTrue(instructions(type, method, false) > 0);
            assertEquals(0, instructions(type, method, true));
        }
    }

    @Test
    public void interfaceDefaultExpressionKeepsItsSourceInstructionsAndCondition() throws Exception {
        ClassNode type = fixtures("coverage/DefaultArgumentOperations.class");
        MethodNode method = method(type, "read$default");
        assertTrue(instructions(type, method, true) > 0);
        assertEquals(instructions(type, method, false), instructions(type, method, true));
        assertEquals(2, remaining(type, method, true));
    }

    @Test
    public void compatibilityMethodsWithAdditionalOperationsRemainCounted() throws Exception {
        ClassNode type = fixtures("coverage/DefaultArgumentOperations$DefaultImpls.class");
        MethodNode method = method(type, "read$default");
        method.instructions.insertBefore(method.instructions.getFirst(), new MethodInsnNode(
                Opcodes.INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false));
        method.instructions.insertBefore(method.instructions.getFirst().getNext(), new InsnNode(Opcodes.POP2));
        assertTrue(instructions(type, method, true) > 0);
        assertEquals(instructions(type, method, false), instructions(type, method, true));
    }

    @Test
    public void kotlin25ExhaustiveSealedWhenIgnoresUnreachableElseBranch() throws Exception {
        ClassNode type = fixtures("coverage/Kotlin25CasesKt.class");
        MethodNode method = method(type, "exhaustiveSealedWhen");
        assertEquals(4, remaining(type, method, false));
        assertEquals(2, remaining(type, method, true));
    }

    @Test
    public void kotlin25ExhaustiveEnumWhenReplacesSwitchDefaultBranch() throws Exception {
        ClassNode type = fixtures("coverage/Kotlin25CasesKt.class");
        MethodNode method = method(type, "exhaustiveEnumWhen");
        assertEquals(0, replacedSwitchBranches(type, method, false));
        assertEquals(1, replacedSwitchBranches(type, method, true));
    }

    @Test
    public void kotlin25CoroutineLambdaRetainsOnlySourceBranches() throws Exception {
        for (String name : new String[] {
            "coverage/Kotlin25CasesKt$singleSuspendBlock$1.class",
            "coverage/Kotlin25CasesKt$multiSuspendBlock$1.class",
            "coverage/Kotlin25CasesKt$immediateSuspendBlock$1.class"
        }) {
            ClassNode type = fixtures(name);
            MethodNode invokeSuspend = method(type, "invokeSuspend");
            assertEquals(name, 2, remaining(type, invokeSuspend, true));
        }
        ClassNode multi = fixtures("coverage/Kotlin25CasesKt$multiSuspendBlock$1.class");
        MethodNode multiInvoke = method(multi, "invokeSuspend");
        assertTrue(remaining(multi, multiInvoke, false) > 2);
    }

    @Test
    public void serializablePureDataConstructorsHaveNoExecutableSource() throws Exception {
        ClassNode plain = fixtures("coverage/PureDataHolder.class");
        for (MethodNode ctor : plain.methods) {
            if (!"<init>".equals(ctor.name)) continue;
            assertTrue(instructions(plain, ctor, true) > 0);
        }
        ClassNode serializable = fixtures("coverage/PureDataHolder.class");
        serializable.visibleAnnotations.add(new AnnotationNode("Lkotlinx/serialization/Serializable;"));
        int checked = 0;
        for (MethodNode ctor : serializable.methods) {
            if (!"<init>".equals(ctor.name)) continue;
            assertTrue(instructions(serializable, ctor, false) > 0);
            assertEquals(0, instructions(serializable, ctor, true));
            checked++;
        }
        assertEquals(2, checked);
    }

    @Test
    public void serializableConstructorsWithLogicRemainCounted() throws Exception {
        ClassNode validated = fixtures("coverage/ValidatedDataHolder.class");
        validated.visibleAnnotations.add(new AnnotationNode("Lkotlinx/serialization/Serializable;"));
        MethodNode ctor = method(validated, "<init>");
        assertTrue(instructions(validated, ctor, true) > 0);
        assertEquals(instructions(validated, ctor, false), instructions(validated, ctor, true));
        assertEquals(2, remaining(validated, ctor, true));
    }

    private static int replacedSwitchBranches(ClassNode type, MethodNode method, boolean compatible) {
        int[] count = {0};
        IFilterOutput output = new IFilterOutput() {
            public void ignore(AbstractInsnNode from, AbstractInsnNode to) { }
            public void merge(AbstractInsnNode first, AbstractInsnNode second) { }
            public void replaceBranches(AbstractInsnNode source, Replacements replacements) { count[0]++; }
        };
        IFilterContext context = context(type);
        Filters.all().filter(method, context, output);
        if (compatible) new KotlinMemoizationFilter().filter(method, context, output);
        return count[0];
    }

    private static void assertUnchanged(ClassNode type, MethodNode method) {
        assertEquals(remaining(type, method, false), remaining(type, method, true));
    }

    private int branches(String name, boolean compatible) throws Exception {
        ClassNode type = fixtures();
        return remaining(type, method(type, name), compatible);
    }

    private static ClassNode fixtures() throws Exception {
        return fixtures("coverage/ComposeCasesKt.class");
    }

    private static ClassNode fixtures(String path) throws Exception {
        ClassNode type = new ClassNode();
        new ClassReader(Files.readAllBytes(Path.of(System.getProperty("composeFixtureClasses"), path))).accept(type, 0);
        return type;
    }

    private static MethodNode method(ClassNode type, String name) {
        return type.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
    }

    public static int remaining(ClassNode type, MethodNode method, boolean compatible) {
        Set<AbstractInsnNode> ignored = ignored(type, method, compatible);
        int branches = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof JumpInsnNode && instruction.getOpcode() != Opcodes.GOTO && !ignored.contains(instruction)) branches += 2;
        }
        return branches;
    }

    private static int instructions(ClassNode type, MethodNode method, boolean compatible) {
        Set<AbstractInsnNode> ignored = ignored(type, method, compatible);
        int count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction.getOpcode() >= 0 && !ignored.contains(instruction)) count++;
        }
        return count;
    }

    private static Set<AbstractInsnNode> ignored(ClassNode type, MethodNode method, boolean compatible) {
        Set<AbstractInsnNode> ignored = Collections.newSetFromMap(new IdentityHashMap<>());
        IFilterOutput output = new IFilterOutput() {
            public void ignore(AbstractInsnNode from, AbstractInsnNode to) {
                for (AbstractInsnNode instruction = from; instruction != null; instruction = instruction.getNext()) {
                    ignored.add(instruction);
                    if (instruction == to) return;
                }
            }
            public void merge(AbstractInsnNode first, AbstractInsnNode second) { }
            public void replaceBranches(AbstractInsnNode source, Replacements replacements) { }
        };
        IFilterContext context = context(type);
        Filters.all().filter(method, context, output);
        if (compatible) new KotlinMemoizationFilter().filter(method, context, output);
        return ignored;
    }

    private static IFilterContext context(ClassNode type) {
        return new IFilterContext() {
            public String getClassName() { return type.name; }
            public String getSuperClassName() { return type.superName; }
            public int getClassAccess() { return type.access; }
            public String getSourceFileName() { return type.sourceFile; }
            public KotlinSMAP getKotlinSMAP() { return type.sourceDebug == null ? null : new KotlinSMAP(type.sourceFile, type.sourceDebug); }
            public Set<String> getClassAttributes() { return Set.of(); }
            public Set<String> getClassAnnotations() {
                Set<String> annotations = new HashSet<>();
                if (type.visibleAnnotations != null) for (AnnotationNode annotation : type.visibleAnnotations) annotations.add(annotation.desc);
                if (type.invisibleAnnotations != null) for (AnnotationNode annotation : type.invisibleAnnotations) annotations.add(annotation.desc);
                return annotations;
            }
        };
    }
}
