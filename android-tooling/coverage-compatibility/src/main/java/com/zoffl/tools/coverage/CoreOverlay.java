package com.zoffl.tools.coverage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

public final class CoreOverlay {
    private static final String CORE_HASH = "5d2db23c5d698e5645f47f07d1b6019ccd03e15cc933d60d1d4e798ac6bd1f84";
    private static final String FILTERS = "org/jacoco/core/internal/analysis/filter/Filters.class";
    private static final String ORIGINAL = "org/jacoco/core/internal/analysis/filter/KotlinComposeFilter";
    private static final String REPLACEMENT = "org/jacoco/core/internal/analysis/filter/KotlinMemoizationFilter";

    public static void main(String[] args) throws Exception {
        create(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]));
    }

    public static void create(Path original, Path output, Path classes) throws IOException, NoSuchAlgorithmException {
        byte[] bytes = Files.readAllBytes(original);
        StringBuilder hash = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) hash.append(String.format("%02x", value & 255));
        if (!CORE_HASH.contentEquals(hash)) throw new IllegalArgumentException("Expected the pinned JaCoCo 0.8.16 core artifact.");
        try (JarFile jar = new JarFile(original.toFile())) {
            byte[] registry = rewrite(jar.getInputStream(jar.getJarEntry(FILTERS)).readAllBytes());
            byte[] decorator = Files.readAllBytes(classes.resolve(REPLACEMENT + ".class"));
            Files.createDirectories(output.toAbsolutePath().getParent());
            try (JarOutputStream destination = new JarOutputStream(Files.newOutputStream(output))) {
                var entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    JarEntry copied = new JarEntry(entry.getName());
                    copied.setTime(0);
                    destination.putNextEntry(copied);
                    if (!entry.isDirectory()) {
                        if (FILTERS.equals(entry.getName())) destination.write(registry);
                        else try (var input = jar.getInputStream(entry)) { input.transferTo(destination); }
                    }
                    destination.closeEntry();
                }
                JarEntry added = new JarEntry(REPLACEMENT + ".class");
                added.setTime(0);
                destination.putNextEntry(added);
                destination.write(decorator);
                destination.closeEntry();
            }
        }
    }

    public static byte[] rewrite(byte[] registry) {
        ClassReader reader = new ClassReader(registry);
        if (!"org/jacoco/core/internal/analysis/filter/Filters".equals(reader.getClassName())) throw new IllegalArgumentException("Unexpected filter registry class.");
        ClassWriter writer = new ClassWriter(reader, 0);
        int[] replacements = new int[2];
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"allKotlinFilters".equals(name) || !"()Lorg/jacoco/core/internal/analysis/filter/IFilter;".equals(descriptor)) return target;
                return new MethodVisitor(Opcodes.ASM9, target) {
                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (opcode == Opcodes.NEW && ORIGINAL.equals(type)) { replacements[0]++; type = REPLACEMENT; }
                        super.visitTypeInsn(opcode, type);
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESPECIAL && ORIGINAL.equals(owner) && "<init>".equals(name) && "()V".equals(descriptor)) {
                            replacements[1]++;
                            owner = REPLACEMENT;
                        }
                        super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                    }
                };
            }
        }, 0);
        if (replacements[0] != 1 || replacements[1] != 1) throw new IllegalArgumentException("The pinned Kotlin Compose filter registry shape changed.");
        return writer.toByteArray();
    }
}
