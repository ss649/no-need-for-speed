package com.verifier.cli;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Compiles `.java` source files or directories on the fly (with `-g` debug info
 * so SootUp preserves Java source line numbers) into a temporary directory.
 */
public final class SourceCompiler {

    public record CompiledInput(Path classesDir, List<String> discoveredClasses, boolean isTempDir) {}

    private static final Pattern PACKAGE_PATTERN =
            Pattern.compile("^\\s*package\\s+([a-zA-Z0-9_.]+)\\s*;", Pattern.MULTILINE);

    private SourceCompiler() {}

    public static CompiledInput prepare(Path input) throws IOException {
        if (!Files.exists(input)) {
            throw new IllegalArgumentException("Input path does not exist: " + input);
        }

        if (Files.isRegularFile(input)) {
            if (!input.toString().endsWith(".java")) {
                throw new IllegalArgumentException("Expected a .java file or directory, got: " + input);
            }
            Path sourceRoot = inferSourceRoot(input);
            Path outDir = Files.createTempDirectory("racecheck-classes-");
            compileFiles(List.of(input), sourceRoot, outDir);
            List<String> classes = List.of(inferClassName(input));
            return new CompiledInput(outDir, classes, true);
        }

        // Directory: check if it already holds .class files or .java sources
        List<Path> javaFiles;
        try (Stream<Path> walk = Files.walk(input)) {
            javaFiles = walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java")).toList();
        }
        if (javaFiles.isEmpty()) {
            List<String> classNames = collectClassNames(input);
            return new CompiledInput(input, classNames, false);
        }

        Path outDir = Files.createTempDirectory("racecheck-classes-");
        compileFiles(javaFiles, input, outDir);
        List<String> classNames = collectClassNames(outDir);
        return new CompiledInput(outDir, classNames, true);
    }

    private static void compileFiles(List<Path> files, Path sourcePath, Path outDir) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("No system JavaCompiler found (requires a JDK, not a JRE).");
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(files);
            List<String> options = List.of(
                    "-g",
                    "-d", outDir.toAbsolutePath().toString(),
                    "-sourcepath", sourcePath.toAbsolutePath().toString()
            );
            JavaCompiler.CompilationTask task = compiler.getTask(null, fm, diagnostics, options, null, units);
            boolean ok = Boolean.TRUE.equals(task.call());
            if (!ok) {
                StringBuilder err = new StringBuilder("Compilation failed:\n");
                for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
                    err.append("  ").append(d).append('\n');
                }
                throw new IllegalStateException(err.toString());
            }
        }
    }

    private static Path inferSourceRoot(Path javaFile) throws IOException {
        Path abs = javaFile.toAbsolutePath();
        String src = Files.readString(abs, StandardCharsets.UTF_8);
        Matcher m = PACKAGE_PATTERN.matcher(src);
        Path dir = abs.getParent();
        if (m.find()) {
            int segments = m.group(1).split("\\.").length;
            for (int i = 0; i < segments && dir.getParent() != null; i++) {
                dir = dir.getParent();
            }
        }
        return dir;
    }

    private static String inferClassName(Path javaFile) throws IOException {
        String fileName = javaFile.getFileName().toString();
        String simpleName = fileName.substring(0, fileName.length() - ".java".length());
        String src = Files.readString(javaFile, StandardCharsets.UTF_8);
        Matcher m = PACKAGE_PATTERN.matcher(src);
        if (m.find()) {
            return m.group(1) + "." + simpleName;
        }
        return simpleName;
    }

    private static List<String> collectClassNames(Path classesDir) throws IOException {
        List<String> names = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(classesDir)) {
            walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".class"))
                    .forEach(p -> {
                        String rel = classesDir.relativize(p).toString();
                        if (!rel.contains("$")) {
                            String fqn = rel.substring(0, rel.length() - ".class".length())
                                    .replace('/', '.').replace('\\', '.');
                            names.add(fqn);
                        }
                    });
        }
        names.sort(String::compareTo);
        return names;
    }
}
