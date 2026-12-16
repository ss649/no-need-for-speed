package com.verifier.horn;

import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.Fixedpoint;
import com.microsoft.z3.Params;
import com.microsoft.z3.Status;
import com.verifier.typestate.TypestateSpec;
import com.verifier.typestate.TypestateSpec.PlanTypestate;
import com.verifier.typestate.TypestateSpec.RecordTypestate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wrapper around Z3's Spacer (and optional BMC fallback) CHC engine,
 * with a schema-driven counterexample trace decoder.
 */
public class SpacerSolver {

    public enum Result {
        SAFE,       // UNSAT: error/bad state is unreachable
        RACE_FOUND, // SAT: error/bad state is reachable
        UNKNOWN
    }

    public record SolveOutcome(Result result, String engineUsed, String rawCertificate, List<String> traceLines) {}

    public record FoundCondition(ChcEncoder.Condition condition, SolveOutcome outcome) {}

    public record AllRacesOutcome(Result overallResult, List<FoundCondition> found) {}

    private static final Pattern INV_GROUND_PATTERN = Pattern.compile("\\(Inv((?:\\s+-?\\d+)+)\\)");

    public Result solveWithJavaApi(String smt2HornScript) {
        return solve(smt2HornScript, null, 30, false).result();
    }

    public SolveOutcome solve(ChcEncoder.EncodedProgram program) {
        return solve(program.smt2Script(), program, 30, false);
    }

    public SolveOutcome solve(ChcEncoder.EncodedProgram program, int timeoutSeconds, boolean bmcFallback) {
        return solve(program.smt2Script(), program, timeoutSeconds, bmcFallback);
    }

    /**
     * Enumerates all reachable conditions in {@code program}:
     * 1. Runs a fast combined query on {@code Bad}. If SAFE, returns immediately in 1 call.
     * 2. If RACE_FOUND, queries each individual {@code Bad_k} to collect every reachable race.
     */
    public AllRacesOutcome solveAll(
            ChcEncoder.EncodedProgram program,
            int timeoutSeconds,
            boolean bmcFallback
    ) {
        SolveOutcome combined = solve(program.smt2Script(), program, timeoutSeconds, bmcFallback);
        if (combined.result() == Result.SAFE) {
            return new AllRacesOutcome(Result.SAFE, List.of());
        }
        if (combined.result() == Result.UNKNOWN && program.conditions().isEmpty()) {
            return new AllRacesOutcome(Result.UNKNOWN, List.of());
        }

        List<FoundCondition> found = new ArrayList<>();
        for (ChcEncoder.Condition cond : program.conditions()) {
            String singleQuery = program.smt2ForQuery("Bad_" + cond.id());
            SolveOutcome single = solve(singleQuery, program, timeoutSeconds, bmcFallback);
            if (single.result() == Result.RACE_FOUND) {
                found.add(new FoundCondition(cond, single));
            }
        }
        if (!found.isEmpty()) {
            return new AllRacesOutcome(Result.RACE_FOUND, found);
        }
        return new AllRacesOutcome(combined.result(), List.of());
    }

    private SolveOutcome solve(
            String smt2HornScript,
            ChcEncoder.EncodedProgram program,
            int timeoutSeconds,
            boolean bmcFallback
    ) {
        SolveOutcome outcome = runEngine("spacer", smt2HornScript, program, timeoutSeconds);
        if (outcome.result() == Result.UNKNOWN && bmcFallback) {
            return runEngine("bmc", smt2HornScript, program, timeoutSeconds);
        }
        return outcome;
    }

    private SolveOutcome runEngine(
            String engine,
            String smt2HornScript,
            ChcEncoder.EncodedProgram program,
            int timeoutSeconds
    ) {
        Map<String, String> cfg = new HashMap<>();
        cfg.put("model", "true");
        if (timeoutSeconds > 0) {
            cfg.put("timeout", String.valueOf(timeoutSeconds * 1000L));
        }

        try (Context ctx = new Context(cfg)) {
            Fixedpoint fp = ctx.mkFixedpoint();
            Params params = ctx.mkParams();
            params.add("engine", engine);
            if (timeoutSeconds > 0) {
                params.add("timeout", timeoutSeconds * 1000);
            }
            fp.setParameters(params);

            var queries = fp.ParseString(smt2HornScript);
            if (queries.length == 0) {
                throw new IllegalArgumentException("No (query ...) found in Horn script.");
            }
            Status status = fp.query(queries[0]);
            Result result = switch (status) {
                case SATISFIABLE -> Result.RACE_FOUND;
                case UNSATISFIABLE -> Result.SAFE;
                default -> Result.UNKNOWN;
            };

            String cert = null;
            List<String> trace = List.of();
            if (result == Result.RACE_FOUND) {
                Expr<?> answer = fp.getAnswer();
                cert = answer != null ? answer.toString() : "";
                if (program != null) {
                    trace = decodeTrace(cert, program);
                }
            }
            return new SolveOutcome(result, engine, cert, trace);
        }
    }

    /**
     * Schema-driven counterexample decoder: maps each ground {@code (Inv ...)} state
     * using {@code program.invParamNames()} and {@code program.threads()} without
     * assuming fixed tuple indices.
     */
    private List<String> decodeTrace(String cert, ChcEncoder.EncodedProgram program) {
        List<String> paramNames = program.invParamNames();
        int expectedLen = paramNames.size();

        List<long[]> states = new ArrayList<>();
        Matcher m = INV_GROUND_PATTERN.matcher(cert);
        while (m.find()) {
            String[] parts = m.group(1).trim().split("\\s+");
            if (parts.length != expectedLen) {
                continue;
            }
            long[] vals = new long[expectedLen];
            for (int i = 0; i < expectedLen; i++) {
                vals[i] = Long.parseLong(parts[i]);
            }
            if (states.isEmpty() || !Arrays.equals(states.get(states.size() - 1), vals)) {
                states.add(vals);
            }
        }

        int firstThreadIdx = program.threads().isEmpty()
                ? expectedLen
                : program.threads().get(0).pcParamIndex();

        List<String> lines = new ArrayList<>();
        for (int step = 0; step < states.size(); step++) {
            long[] s = states.get(step);

            // Format global variables generically by parameter name
            List<String> globalParts = new ArrayList<>();
            for (int i = 0; i < firstThreadIdx; i++) {
                String formatted = formatGlobal(paramNames.get(i), s[i]);
                if (formatted != null) {
                    globalParts.add(formatted);
                }
            }

            // Format each thread's PC, source line / action, and symbolic fields
            List<String> threadParts = new ArrayList<>();
            List<ChcEncoder.ThreadInfo> threads = program.threads();
            for (int t = 0; t < threads.size(); t++) {
                ChcEncoder.ThreadInfo ti = threads.get(t);
                int pcIdx = ti.pcParamIndex();
                int nextThreadIdx = (t + 1 < threads.size()) ? threads.get(t + 1).pcParamIndex() : expectedLen;
                int pc = (int) s[pcIdx];

                List<String> fieldParts = new ArrayList<>();
                String fieldPrefix = "t" + ti.index() + "_f_";
                for (int j = pcIdx + 1; j < nextThreadIdx; j++) {
                    String pName = paramNames.get(j);
                    if (pName.startsWith(fieldPrefix)) {
                        fieldParts.add(pName.substring(fieldPrefix.length()) + "=" + s[j]);
                    }
                }
                String fieldsStr = fieldParts.isEmpty() ? "" : "(" + String.join(", ", fieldParts) + ")";
                String action = ti.pcDescriptions().getOrDefault(pc, "pc=" + pc);
                threadParts.add(ti.name() + fieldsStr + " @ pc=" + pc + " [" + action + "]");
            }

            lines.add(String.format("  [step %d] State(%s) || %s",
                    step,
                    String.join(", ", globalParts),
                    String.join(" | ", threadParts)));
        }
        return lines;
    }

    private static String formatGlobal(String name, long val) {
        if (name.equals(TypestateSpec.Globals.ACTIVE_VER)) {
            return "active=v" + val;
        }
        if (name.equals(TypestateSpec.Globals.HEALTH)) {
            return "health=" + RecordTypestate.nameOf(val);
        }
        if (name.equals(TypestateSpec.Globals.REGRESSED)) {
            return val == 1 ? "REGRESSED" : null;
        }
        if (name.startsWith("g_plan") && name.endsWith("_state")) {
            String ver = name.substring("g_plan".length(), name.length() - "_state".length());
            return "p" + ver + "=" + PlanTypestate.nameOf(val);
        }
        String shortName = name.startsWith("g_") ? name.substring(2) : name;
        return shortName + "=" + val;
    }

    public String solveWithCli(Path smt2File, String z3Binary) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(z3Binary, smt2File.toAbsolutePath().toString());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.waitFor();
        return output;
    }

    public static void writeSmt2(Path output, String content) throws IOException {
        if (output.getParent() != null) {
            Files.createDirectories(output.getParent());
        }
        Files.writeString(output, content, StandardCharsets.UTF_8);
    }
}
