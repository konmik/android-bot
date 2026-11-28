package com.zoffl.tools.coverage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.commons.JSRInlinerAdapter;
import static org.junit.Assert.*;

public class CoreOverlayTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void overlayPreservesEveryStockEntryExceptTheFilterRegistry() throws Exception {
        Path output = temporary.getRoot().toPath().resolve("compatible.jar");
        CoreOverlay.create(Path.of(System.getProperty("jacocoOriginalCore")), output, Path.of(System.getProperty("coverageMainClasses")));
        try (JarFile original = new JarFile(System.getProperty("jacocoOriginalCore")); JarFile compatible = new JarFile(output.toFile())) {
            Set<String> originalNames = new HashSet<>();
            var entries = original.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                originalNames.add(entry.getName());
                assertNotNull(compatible.getJarEntry(entry.getName()));
                if (!entry.isDirectory() && !entry.getName().equals("org/jacoco/core/internal/analysis/filter/Filters.class")) {
                    try (var before = original.getInputStream(entry); var after = compatible.getInputStream(compatible.getJarEntry(entry.getName()))) {
                        assertArrayEquals(entry.getName(), before.readAllBytes(), after.readAllBytes());
                    }
                }
            }
            var added = compatible.entries();
            Set<String> additions = new HashSet<>();
            while (added.hasMoreElements()) {
                String name = added.nextElement().getName();
                if (!originalNames.contains(name)) additions.add(name);
            }
            assertEquals(Set.of("org/jacoco/core/internal/analysis/filter/KotlinMemoizationFilter.class"), additions);
        }
    }

    @Test
    public void anotherCoreArtifactIsRejectedBeforeAnOutputIsCreated() throws Exception {
        Path unexpected = temporary.newFile("unexpected.jar").toPath();
        Files.write(unexpected, new byte[] {1, 2, 3});
        Path output = temporary.getRoot().toPath().resolve("compatible.jar");
        assertThrows(IllegalArgumentException.class, () -> CoreOverlay.create(unexpected, output, temporary.getRoot().toPath()));
        assertFalse(Files.exists(output));
    }

    @Test
    public void publicAnalyzerUsesTheOverlayAndPreservesRealSourceConditions() throws Exception {
        Path output = temporary.getRoot().toPath().resolve("compatible.jar");
        CoreOverlay.create(Path.of(System.getProperty("jacocoOriginalCore")), output, Path.of(System.getProperty("coverageMainClasses")));
        URL[] libraries = { output.toUri().toURL(), location(ClassReader.class), location(ClassNode.class), location(JSRInlinerAdapter.class) };
        try (URLClassLoader loader = new URLClassLoader(libraries, ClassLoader.getPlatformClassLoader())) {
            Class<?> storeType = loader.loadClass("org.jacoco.core.data.ExecutionDataStore");
            Class<?> visitorType = loader.loadClass("org.jacoco.core.analysis.ICoverageVisitor");
            Class<?> builderType = loader.loadClass("org.jacoco.core.analysis.CoverageBuilder");
            Object builder = builderType.getConstructor().newInstance();
            Class<?> analyzerType = loader.loadClass("org.jacoco.core.analysis.Analyzer");
            Object analyzer = analyzerType.getConstructor(storeType, visitorType).newInstance(storeType.getConstructor().newInstance(), builder);
            Path fixture = Path.of(System.getProperty("composeFixtureClasses"), "coverage/ComposeCasesKt.class");
            analyzerType.getMethod("analyzeClass", byte[].class, String.class).invoke(analyzer, Files.readAllBytes(fixture), fixture.toString());
            Path properties = Path.of(System.getProperty("composeFixtureClasses"), "coverage/PropertyCases.class");
            analyzerType.getMethod("analyzeClass", byte[].class, String.class).invoke(analyzer, Files.readAllBytes(properties), properties.toString());
            Collection<?> classes = (Collection<?>) builderType.getMethod("getClasses").invoke(builder);
            Class<?> classType = loader.loadClass("org.jacoco.core.analysis.IClassCoverage");
            Class<?> methodType = loader.loadClass("org.jacoco.core.analysis.IMethodCoverage");
            Class<?> counterType = loader.loadClass("org.jacoco.core.analysis.ICounter");
            var expected = Map.of("memoized", 0, "conditionalKey", 2, "conditionalFactory", 2, "nullableValue", 2, "ordinary", 2);
            Set<String> checked = new HashSet<>();
            Set<String> propertyMethods = new HashSet<>();
            for (Object type : classes) for (Object method : (Collection<?>) classType.getMethod("getMethods").invoke(type)) {
                String name = (String) methodType.getMethod("getName").invoke(method);
                if ("coverage/PropertyCases".equals(classType.getMethod("getName").invoke(type))) propertyMethods.add(name);
                if (!expected.containsKey(name)) continue;
                Object counter = methodType.getMethod("getBranchCounter").invoke(method);
                assertEquals(name, expected.get(name), counterType.getMethod("getTotalCount").invoke(counter));
                checked.add(name);
            }
            assertEquals(expected.keySet(), checked);
            assertEquals(Set.of("<init>", "getDoubled", "setBounded", "getOther"), propertyMethods);
        }
    }

    private static URL location(Class<?> type) { return type.getProtectionDomain().getCodeSource().getLocation(); }

    @Test
    public void anUnknownRegistryShapeIsRejected() {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, "org/jacoco/core/internal/analysis/filter/Filters", null, "java/lang/Object", null);
        writer.visitEnd();
        assertThrows(IllegalArgumentException.class, () -> CoreOverlay.rewrite(writer.toByteArray()));
    }
}
