package com.verifier;

import com.verifier.cli.SourceCompiler;
import com.verifier.harness.Harness;
import com.verifier.horn.ChcEncoder;
import com.verifier.horn.SpacerSolver;
import com.verifier.soot.SootUpAnalyzer;
import com.verifier.typestate.InvalidSpecException;
import com.verifier.typestate.SpecLoader;
import com.verifier.typestate.SpecValidator;
import com.verifier.typestate.TypestateSpec;
import sootup.core.model.SootMethod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * CLI entry point for the Typestate + Horn (Z3/Spacer) race-condition verifier.
 */
public class VerifierMain {

    private static final List<String> DEFAULT_DEMO_TARGETS = List.of(
            "com.dynamodb.dns.DnsEnactor",
            "com.dynamodb.dns.SafeDnsEnactor"
    );

    public static void main(String[] args) throws Exception {
        CliOptions opts = parseArgs(args);
        if (opts.help) {
            printUsage();
            return;
        }

        SourceCompiler.CompiledInput compiled = SourceCompiler.prepare(opts.inputPath);
        try {
            System.out.println("[Verifier] Input: " + opts.inputPath.toAbsolutePath()
                    + (compiled.isTempDir() ? " (compiled to " + compiled.classesDir() + ")" : ""));

            SootUpAnalyzer analyzer = new SootUpAnalyzer(compiled.classesDir());
            List<String> targets = resolveTargets(opts, compiled, analyzer);
            if (targets.isEmpty()) {
                System.err.println("[Verifier] No Runnable target classes found. Pass --target <fqcn>.");
                System.exit(2);
            }

            TypestateSpec spec;
            if (opts.specFile != null) {
                try {
                    SpecLoader.LoadedSpec loaded = SpecLoader.load(opts.specFile);
                    List<String> warnings = SpecValidator.validate(loaded, analyzer);
                    for (String w : warnings) {
                        System.err.println("[Verifier] WARNING (spec): " + w);
                    }
                    spec = new TypestateSpec(loaded);
                } catch (InvalidSpecException e) {
                    System.err.println("[Verifier] INVALID SPEC (" + opts.specFile + "): " + e.getMessage());
                    System.exit(3);
                    return;
                }
            } else {
                spec = new TypestateSpec();
            }
            ChcEncoder encoder = new ChcEncoder(analyzer, spec);
            SpacerSolver solver = new SpacerSolver();

            for (String targetSpec : targets) {
                System.out.println();
                System.out.println("========================================================================");
                System.out.println(" VERIFYING: " + targetSpec);
                System.out.println("========================================================================");

                Harness harness;
                if (targetSpec.contains("+")) {
                    String[] pair = targetSpec.split("\\+", 2);
                    harness = Harness.pair(pair[0].trim(), pair[1].trim());
                } else if (hasTargetVersionField(analyzer, targetSpec)) {
                    harness = Harness.dnsOutage(targetSpec);
                } else {
                    harness = com.verifier.soot.MainWiringAnalyzer
                            .tryBuildHarnessFromMain(analyzer, targetSpec)
                            .orElseGet(() -> Harness.twoThreads(targetSpec));
                }
                ChcEncoder.EncodedProgram encoded = encoder.encode(
                        harness, opts.checkMode, opts.maxConditions, opts.spuriousWakeups);

                String shortName = targetSpec.replace('+', '_');
                shortName = shortName.substring(shortName.lastIndexOf('.') + 1);
                Path outSmt = Path.of("target/generated-horn", shortName + ".smt2");
                SpacerSolver.writeSmt2(outSmt, encoded.smt2Script());
                System.out.println("[Verifier] Generated CHCs from Jimple -> " + outSmt);
                if (opts.maxConditions > 0 && encoded.totalConditionsDiscovered() > encoded.conditions().size()) {
                    System.out.println("[Verifier] Checked " + encoded.conditions().size()
                            + " of " + encoded.totalConditionsDiscovered()
                            + " candidate conditions (--max-conditions=" + opts.maxConditions + ")");
                } else {
                    System.out.println("[Verifier] Checking " + encoded.conditions().size() + " condition(s)");
                }

                if (opts.allRaces) {
                    SpacerSolver.AllRacesOutcome all =
                            solver.solveAll(encoded, opts.timeoutSeconds, opts.bmcFallback);
                    System.out.println("[Verifier] Solver result: " + all.overallResult());
                    if (all.overallResult() == SpacerSolver.Result.RACE_FOUND) {
                        System.out.println("[Verifier] Found " + all.found().size()
                                + " reachable race/deadlock condition(s):");
                        for (int idx = 0; idx < all.found().size(); idx++) {
                            SpacerSolver.FoundCondition fc = all.found().get(idx);
                            System.out.println();
                            System.out.println("  --- Race #" + (idx + 1) + " [" + fc.condition().kind() + "]: "
                                    + fc.condition().description() + " ---");
                            for (String line : fc.outcome().traceLines()) {
                                System.out.println(line);
                            }
                        }
                    } else if (all.overallResult() == SpacerSolver.Result.SAFE) {
                        System.out.println(
                                "[Verifier] SAFE: no typestate violation, deadlock, or data race reachable.");
                    } else {
                        System.out.println(
                                "[Verifier] UNKNOWN: solver timed out or could not decide within "
                                        + opts.timeoutSeconds + "s.");
                    }
                } else {
                    SpacerSolver.SolveOutcome outcome =
                            solver.solve(encoded, opts.timeoutSeconds, opts.bmcFallback);
                    System.out.println("[Verifier] Solver (" + outcome.engineUsed() + ") result: " + outcome.result());

                    switch (outcome.result()) {
                        case RACE_FOUND -> {
                            System.out.println("[Verifier] RACE CONDITION DETECTED! Counterexample interleaving:");
                            for (String line : outcome.traceLines()) {
                                System.out.println(line);
                            }
                        }
                        case SAFE -> System.out.println(
                                "[Verifier] SAFE: no typestate violation, deadlock, or data race reachable.");
                        default -> System.out.println(
                                "[Verifier] UNKNOWN: solver timed out or could not decide within "
                                        + opts.timeoutSeconds + "s.");
                    }
                }
            }
        } finally {
            if (compiled.isTempDir()) {
                deleteRecursively(compiled.classesDir());
            }
        }
    }

    private static boolean hasTargetVersionField(SootUpAnalyzer analyzer, String className) {
        return analyzer.loadClass(className)
                .map(sc -> sc.getFields().stream().anyMatch(f -> f.getName().equals("targetVersion")))
                .orElse(false);
    }

    private static List<String> resolveTargets(
            CliOptions opts,
            SourceCompiler.CompiledInput compiled,
            SootUpAnalyzer analyzer
    ) {
        if (!opts.targets.isEmpty()) {
            return opts.targets;
        }
        // If user passed a single .java file, verify that class
        if (Files.isRegularFile(opts.inputPath)) {
            return compiled.discoveredClasses();
        }
        // Auto-discover Runnable classes (with concrete run() method) in compiled output
        List<String> runnables = new ArrayList<>();
        for (String cls : compiled.discoveredClasses()) {
            analyzer.loadClass(cls).ifPresent(sc -> {
                boolean hasRun = sc.getMethods().stream()
                        .anyMatch(m -> m.getName().equals("run") && m.hasBody() && m.getParameterCount() == 0);
                if (hasRun) {
                    runnables.add(cls);
                }
            });
        }
        if (!runnables.isEmpty()) {
            return runnables;
        }
        return DEFAULT_DEMO_TARGETS;
    }

    private record CliOptions(
            Path inputPath,
            List<String> targets,
            Path specFile,
            ChcEncoder.CheckMode checkMode,
            int maxConditions,
            boolean allRaces,
            boolean spuriousWakeups,
            int timeoutSeconds,
            boolean bmcFallback,
            boolean help
    ) {}

    private static CliOptions parseArgs(String[] args) {
        Path input = Path.of("../out");
        List<String> targets = new ArrayList<>();
        Path specFile = null;
        ChcEncoder.CheckMode checkMode = ChcEncoder.CheckMode.ALL;
        int maxConditions = 0;
        boolean allRaces = false;
        boolean spuriousWakeups = false;
        int timeout = 30;
        boolean bmcFallback = false;
        boolean help = false;
        boolean sawPositional = false;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "-h", "--help" -> help = true;
                case "--target" -> {
                    if (i + 1 >= args.length) throw new IllegalArgumentException("--target requires a value");
                    for (String t : args[++i].split(",")) {
                        if (!t.isBlank()) targets.add(t.trim());
                    }
                }
                case "--spec" -> {
                    if (i + 1 >= args.length) throw new IllegalArgumentException("--spec requires a file path");
                    specFile = Path.of(args[++i]);
                }
                case "--checks" -> {
                    if (i + 1 >= args.length) throw new IllegalArgumentException("--checks requires all|protocol|datarace");
                    checkMode = ChcEncoder.CheckMode.valueOf(args[++i].trim().toUpperCase());
                }
                case "--max-conditions" -> {
                    if (i + 1 >= args.length) throw new IllegalArgumentException("--max-conditions requires an integer");
                    maxConditions = Integer.parseInt(args[++i]);
                }
                case "--all-races" -> allRaces = true;
                case "--spurious-wakeups" -> spuriousWakeups = true;
                case "--timeout" -> {
                    if (i + 1 >= args.length) throw new IllegalArgumentException("--timeout requires seconds");
                    timeout = Integer.parseInt(args[++i]);
                }
                case "--bmc-fallback" -> bmcFallback = true;
                default -> {
                    if (a.startsWith("-")) {
                        throw new IllegalArgumentException("Unknown option: " + a);
                    }
                    if (!sawPositional) {
                        input = Path.of(a);
                        sawPositional = true;
                    } else {
                        for (String t : a.split(",")) {
                            if (!t.isBlank()) targets.add(t.trim());
                        }
                    }
                }
            }
        }
        return new CliOptions(input, targets, specFile, checkMode, maxConditions,
                allRaces, spuriousWakeups, timeout, bmcFallback, help);
    }

    private static void printUsage() {
        System.out.println("""
                Usage: racecheck [options] <File.java | sourceDir | classesDir>

                Options:
                  --target <spec,...>    Comma-separated Runnable FQCNs (use A+B to pair two classes)
                                         (default: auto-discovered Runnable classes)
                  --spec <file.spec>     External typestate protocol specification file
                  --checks <mode>        Checks to run: all (default), protocol, datarace
                  --max-conditions <N>   Hard cap on the number of conditions checked (0 = unlimited)
                  --all-races            Enumerate all reachable race/deadlock conditions, not just the first
                  --spurious-wakeups     Allow wait() to wake spuriously (catches missing while-loops)
                  --timeout <seconds>    Z3 solver timeout in seconds (default: 30)
                  --bmc-fallback         Retry with Z3 BMC if Spacer returns UNKNOWN
                  -h, --help             Show this help message
                """);
    }

    private static void deleteRecursively(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
