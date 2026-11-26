import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.jetbrains.kotlin.cli.FrontendConfigurationKeysKt;
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles;
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.lexer.KtTokens;
import org.jetbrains.kotlin.psi.KtClass;
import org.jetbrains.kotlin.psi.KtPsiFactory;

final class CheckDataClassOverrides {
    public static void main(String[] args) throws IOException {
        var root = Path.of(args[0]);
        var disposable = Disposer.newDisposable();
        int violations = 0;
        try (var files = Files.walk(root.resolve("src"))) {
            var configuration = new CompilerConfiguration();
            FrontendConfigurationKeysKt.setExtensionsStorage(
                configuration, new CompilerPluginRegistrar.ExtensionStorage()
            );
            var environment = KotlinCoreEnvironment.createForProduction(
                disposable, configuration, EnvironmentConfigFiles.JVM_CONFIG_FILES
            );
            var factory = new KtPsiFactory(environment.getProject(), false);
            var kotlinFiles = files.filter(Files::isRegularFile).filter(CheckDataClassOverrides::isKotlin);
            for (var path : kotlinFiles.sorted().toList()) {
                violations += reportOverrides(root, path, factory);
            }
        } finally {
            Disposer.dispose(disposable);
        }
        if (violations > 0) {
            System.exit(1);
        }
        System.out.println("Data class override check passed.");
    }

    private static boolean isKotlin(Path path) {
        var name = path.getFileName().toString();
        return name.endsWith(".kt") || name.endsWith(".kts");
    }

    private static int reportOverrides(Path root, Path path, KtPsiFactory factory) throws IOException {
        var source = Files.readString(path).replace("\r\n", "\n").replace('\r', '\n');
        var file = factory.createFile(path.getFileName().toString(), source);
        var document = file.getViewProvider().getDocument();
        int violations = 0;
        for (var type : PsiTreeUtil.findChildrenOfType(file, KtClass.class)) {
            if (!type.isData()) {
                continue;
            }
            var members = Stream.concat(
                type.getPrimaryConstructorParameters().stream(), type.getDeclarations().stream()
            );
            for (var member : members.toList()) {
                var modifiers = member.getModifierList();
                var override = modifiers == null ? null : modifiers.getModifier(KtTokens.OVERRIDE_KEYWORD);
                if (override == null) {
                    continue;
                }
                int offset = override.getTextOffset();
                int line = document.getLineNumber(offset);
                int column = offset - document.getLineStartOffset(line) + 1;
                System.err.printf("%s:%d:%d: Keep override declarations out of data classes.%n",
                    root.relativize(path), line + 1, column);
                violations++;
            }
        }
        return violations;
    }
}
