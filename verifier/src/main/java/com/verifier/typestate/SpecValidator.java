package com.verifier.typestate;

import com.microsoft.z3.Context;
import com.microsoft.z3.Solver;
import com.microsoft.z3.Status;
import com.verifier.soot.SootUpAnalyzer;
import sootup.core.model.SootMethod;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validates a loaded {@link SpecLoader.LoadedSpec} against the compiled bytecode
 * in {@link SootUpAnalyzer} before CHC encoding, rejecting typos, undeclared
 * globals, out-of-range {@code $argN} placeholders, and malformed SMT expressions.
 */
public final class SpecValidator {

    private static final Pattern ARG_PATTERN = Pattern.compile("\\$arg(\\d+)");
    private static final Pattern GLOBAL_TOKEN = Pattern.compile("\\bg_[a-zA-Z0-9_]+\\b");

    private SpecValidator() {}

    /**
     * Validates {@code spec} and returns any non-fatal warnings.
     * Throws {@link InvalidSpecException} on any fatal spec error.
     */
    public static List<String> validate(SpecLoader.LoadedSpec spec, SootUpAnalyzer analyzer) {
        List<String> warnings = new ArrayList<>();
        Set<String> declaredGlobals = new LinkedHashSet<>();

        for (SpecLoader.CustomGlobal g : spec.globals()) {
            if (!g.name().startsWith("g_")) {
                throw new InvalidSpecException("Line " + g.line()
                        + ": global name must start with 'g_': " + g.name());
            }
            if (!declaredGlobals.add(g.name())) {
                throw new InvalidSpecException("Line " + g.line()
                        + ": duplicate global declaration: " + g.name());
            }
            checkBalancedSmt(g.initExpr(), g.line(), "global " + g.name());
        }

        for (SpecLoader.CustomBadRule b : spec.badRules()) {
            checkBalancedSmt(b.expr(), b.line(), "bad rule");
            checkDeclaredGlobals(b.expr(), declaredGlobals, b.line());
        }

        for (SpecLoader.CustomContract cc : spec.contracts()) {
            var optCls = analyzer.loadClass(cc.classFqn());
            if (optCls.isEmpty()) {
                throw new InvalidSpecException("Line " + cc.line()
                        + ": contract class not found in bytecode: " + cc.classFqn());
            }
            var matching = optCls.get().getMethods().stream()
                    .filter(m -> m.getName().equals(cc.methodName()))
                    .toList();
            if (matching.isEmpty()) {
                throw new InvalidSpecException("Line " + cc.line()
                        + ": method '" + cc.methodName() + "' not found on class " + cc.classFqn());
            }
            int maxParams = matching.stream().mapToInt(SootMethod::getParameterCount).max().orElse(0);

            if (cc.precondition() != null) {
                checkBalancedSmt(cc.precondition(), cc.line(), "precondition of " + cc.methodName());
                checkDeclaredGlobals(cc.precondition(), declaredGlobals, cc.line());
                checkArgBounds(cc.precondition(), maxParams, cc.line(), cc.classFqn() + "#" + cc.methodName());
            }
            for (var entry : cc.updates().entrySet()) {
                if (!declaredGlobals.contains(entry.getKey())) {
                    throw new InvalidSpecException("Line " + cc.line()
                            + ": update targets undeclared global '" + entry.getKey() + "'");
                }
                checkBalancedSmt(entry.getValue(), cc.line(), "update of " + entry.getKey());
                checkDeclaredGlobals(entry.getValue(), declaredGlobals, cc.line());
                checkArgBounds(entry.getValue(), maxParams, cc.line(), cc.classFqn() + "#" + cc.methodName());
            }
            if (cc.resultExpr() != null) {
                checkBalancedSmt(cc.resultExpr(), cc.line(), "result of " + cc.methodName());
                checkDeclaredGlobals(cc.resultExpr(), declaredGlobals, cc.line());
                checkArgBounds(cc.resultExpr(), maxParams, cc.line(), cc.classFqn() + "#" + cc.methodName());
            }
        }

        // Semantic sanity check: warn if any bad rule is already satisfied in the initial state
        for (SpecLoader.CustomBadRule b : spec.badRules()) {
            if (isSatAtInit(spec.globals(), b.expr())) {
                warnings.add("Line " + b.line() + ": bad rule '" + b.expr()
                        + "' is already violated in the initial state!");
            }
        }

        return warnings;
    }

    private static void checkBalancedSmt(String expr, int line, String context) {
        if (expr == null || expr.isBlank()) {
            throw new InvalidSpecException("Line " + line + ": empty SMT expression in " + context);
        }
        int depth = 0;
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth < 0) {
                    throw new InvalidSpecException("Line " + line
                            + ": unexpected ')' in " + context + ": " + expr);
                }
            }
        }
        if (depth != 0) {
            throw new InvalidSpecException("Line " + line
                    + ": unclosed '(' in " + context + ": " + expr);
        }
    }

    private static void checkDeclaredGlobals(String expr, Set<String> declaredGlobals, int line) {
        Matcher m = GLOBAL_TOKEN.matcher(expr);
        while (m.find()) {
            String tok = m.group();
            if (!declaredGlobals.contains(tok)) {
                throw new InvalidSpecException("Line " + line
                        + ": reference to undeclared global '" + tok + "' in: " + expr);
            }
        }
    }

    private static void checkArgBounds(String expr, int maxParams, int line, String methodSig) {
        Matcher m = ARG_PATTERN.matcher(expr);
        while (m.find()) {
            int idx = Integer.parseInt(m.group(1));
            if (idx >= maxParams) {
                throw new InvalidSpecException("Line " + line
                        + ": placeholder $arg" + idx + " out of bounds for " + methodSig
                        + " (method has " + maxParams + " parameter(s))");
            }
        }
    }

    private static boolean isSatAtInit(List<SpecLoader.CustomGlobal> globals, String badExpr) {
        StringBuilder smt = new StringBuilder();
        for (SpecLoader.CustomGlobal g : globals) {
            smt.append("(declare-const ").append(g.name()).append(" Int)\n");
            smt.append("(assert (= ").append(g.name()).append(' ').append(g.initExpr()).append("))\n");
        }
        smt.append("(assert ").append(badExpr).append(")\n");
        try (Context ctx = new Context()) {
            Solver s = ctx.mkSolver();
            var assertions = ctx.parseSMTLIB2String(smt.toString(), null, null, null, null);
            s.add(assertions);
            return s.check() == Status.SATISFIABLE;
        } catch (Exception e) {
            throw new InvalidSpecException("Invalid SMT-LIB2 syntax in bad rule '" + badExpr + "': " + e.getMessage());
        }
    }
}
