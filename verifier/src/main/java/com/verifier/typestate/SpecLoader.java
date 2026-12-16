package com.verifier.typestate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Loads external typestate protocol specifications ({@code --spec <file>}) so
 * domain-specific state machines can be checked without modifying verifier code.
 */
public final class SpecLoader {

    public record CustomGlobal(String name, String initExpr, int line) {}

    public record CustomBadRule(String expr, int line) {}

    public record CustomContract(
            String classFqn,
            String methodName,
            int line,
            String precondition,
            String preconditionDesc,
            Map<String, String> updates,
            String resultExpr,
            boolean writesSharedState
    ) {}

    public record LoadedSpec(
            Set<String> trackedTypes,
            List<CustomGlobal> globals,
            List<CustomBadRule> badRules,
            List<CustomContract> contracts
    ) {}

    private SpecLoader() {}

    public static LoadedSpec load(Path specFile) throws IOException {
        if (!Files.exists(specFile)) {
            throw new InvalidSpecException("Spec file does not exist: " + specFile);
        }
        List<String> lines = Files.readAllLines(specFile, StandardCharsets.UTF_8);
        Set<String> trackedTypes = new LinkedHashSet<>();
        List<CustomGlobal> globals = new ArrayList<>();
        List<CustomBadRule> badRules = new ArrayList<>();
        List<CustomContract> contracts = new ArrayList<>();

        String curClass = null;
        String curMethod = null;
        int curLine = 0;
        String curPre = null;
        String curPreDesc = null;
        Map<String, String> curUpdates = new LinkedHashMap<>();
        String curResult = null;
        boolean curWrites = true;

        for (int i = 0; i < lines.size(); i++) {
            int lineNo = i + 1;
            String raw = lines.get(i).trim();
            if (raw.isEmpty() || raw.startsWith("#") || raw.startsWith(";")) {
                continue;
            }
            if (raw.startsWith("[contract ") && raw.endsWith("]")) {
                if (curClass != null) {
                    contracts.add(new CustomContract(curClass, curMethod, curLine, curPre, curPreDesc,
                            curUpdates, curResult, curWrites));
                }
                String target = raw.substring("[contract ".length(), raw.length() - 1).trim();
                int hash = target.indexOf('#');
                if (hash <= 0 || hash == target.length() - 1) {
                    throw new InvalidSpecException("Line " + lineNo + ": invalid contract header: " + raw);
                }
                curClass = target.substring(0, hash).trim();
                curMethod = target.substring(hash + 1).trim();
                curLine = lineNo;
                curPre = null;
                curPreDesc = null;
                curUpdates = new LinkedHashMap<>();
                curResult = null;
                curWrites = true;
            } else if (curClass == null) {
                if (raw.startsWith("tracked ")) {
                    trackedTypes.add(raw.substring("tracked ".length()).trim());
                } else if (raw.startsWith("global ")) {
                    String rest = raw.substring("global ".length()).trim();
                    int eq = rest.indexOf('=');
                    if (eq <= 0) {
                        throw new InvalidSpecException("Line " + lineNo + ": expected 'global <name> = <init>'");
                    }
                    globals.add(new CustomGlobal(
                            rest.substring(0, eq).trim(),
                            rest.substring(eq + 1).trim(),
                            lineNo));
                } else if (raw.startsWith("bad ")) {
                    badRules.add(new CustomBadRule(raw.substring("bad ".length()).trim(), lineNo));
                } else {
                    throw new InvalidSpecException("Line " + lineNo + ": unknown directive: " + raw);
                }
            } else {
                if (raw.startsWith("pre ")) {
                    String rest = raw.substring("pre ".length()).trim();
                    int q1 = rest.indexOf('"');
                    if (q1 >= 0 && rest.endsWith("\"") && rest.length() > q1 + 1) {
                        curPre = rest.substring(0, q1).trim();
                        curPreDesc = rest.substring(q1 + 1, rest.length() - 1);
                    } else {
                        curPre = rest;
                        curPreDesc = curClass + "." + curMethod + " precondition violated";
                    }
                } else if (raw.startsWith("update ")) {
                    String rest = raw.substring("update ".length()).trim();
                    int eq = rest.indexOf('=');
                    if (eq <= 0) {
                        throw new InvalidSpecException("Line " + lineNo + ": expected 'update <var> = <expr>'");
                    }
                    curUpdates.put(rest.substring(0, eq).trim(), rest.substring(eq + 1).trim());
                } else if (raw.startsWith("result ")) {
                    curResult = raw.substring("result ".length()).trim();
                } else if (raw.startsWith("writes ")) {
                    curWrites = Boolean.parseBoolean(raw.substring("writes ".length()).trim());
                } else {
                    throw new InvalidSpecException("Line " + lineNo + ": unknown contract directive: " + raw);
                }
            }
        }
        if (curClass != null) {
            contracts.add(new CustomContract(curClass, curMethod, curLine, curPre, curPreDesc,
                    curUpdates, curResult, curWrites));
        }

        return new LoadedSpec(trackedTypes, globals, badRules, contracts);
    }
}
