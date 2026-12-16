package com.verifier.soot;

import com.verifier.harness.Harness;
import com.verifier.typestate.TypestateSpec.RecordTypestate;
import sootup.core.jimple.basic.Local;
import sootup.core.jimple.basic.Value;
import sootup.core.jimple.common.constant.IntConstant;
import sootup.core.jimple.common.expr.AbstractInstanceInvokeExpr;
import sootup.core.jimple.common.expr.JNewExpr;
import sootup.core.jimple.common.expr.JSpecialInvokeExpr;
import sootup.core.jimple.common.ref.JInstanceFieldRef;
import sootup.core.jimple.common.ref.JParameterRef;
import sootup.core.jimple.common.ref.JStaticFieldRef;
import sootup.core.jimple.common.stmt.JAssignStmt;
import sootup.core.jimple.common.stmt.JIdentityStmt;
import sootup.core.jimple.common.stmt.JInvokeStmt;
import sootup.core.jimple.common.stmt.Stmt;
import sootup.core.model.Body;
import sootup.core.model.SootClass;
import sootup.core.model.SootMethod;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Inspects a class's {@code main(String[])} method (if present) to extract
 * {@code new Runnable(...) + new Thread(...).start()} wiring and constructor
 * parameter-to-field lock bindings for each started thread.
 */
public final class MainWiringAnalyzer {

    private MainWiringAnalyzer() {}

    private record RunnableInit(String className, List<String> argOrigins, List<Integer> intArgs) {}

    public static Optional<Harness> tryBuildHarnessFromMain(SootUpAnalyzer analyzer, String className) {
        SootClass sc = analyzer.loadClass(className).orElse(null);
        if (sc == null) {
            return Optional.empty();
        }
        Optional<? extends SootMethod> mainOpt = sc.getMethods().stream()
                .filter(m -> m.getName().equals("main") && m.isStatic() && m.hasBody())
                .findFirst();
        if (mainOpt.isEmpty()) {
            return Optional.empty();
        }

        Body body = mainOpt.get().getBody();
        Map<String, String> localOrigin = new LinkedHashMap<>();
        Map<String, RunnableInit> runnableInits = new LinkedHashMap<>();
        Map<String, String> threadToRunnableLocal = new LinkedHashMap<>();
        List<Harness.ThreadSpec> startedThreads = new ArrayList<>();
        int objCounter = 0;

        for (Stmt stmt : body.getStmts()) {
            if (stmt instanceof JAssignStmt assign && assign.getLeftOp() instanceof Local lhs) {
                Value rhs = assign.getRightOp();
                if (rhs instanceof JNewExpr ne) {
                    String type = ne.getType().toString();
                    localOrigin.put(lhs.getName(), "main_" + simpleName(type) + "_" + (objCounter++));
                } else if (rhs instanceof Local rhsLoc) {
                    String orig = localOrigin.get(rhsLoc.getName());
                    if (orig != null) {
                        localOrigin.put(lhs.getName(), orig);
                    }
                } else if (rhs instanceof JStaticFieldRef sfr) {
                    String fieldClass = simpleName(sfr.getFieldSignature().getDeclClassType().toString());
                    String fieldName = sfr.getFieldSignature().getName();
                    localOrigin.put(lhs.getName(), fieldClass + "_" + fieldName);
                }
            } else if (stmt instanceof JInvokeStmt inv
                    && inv.getInvokeExpr() instanceof AbstractInstanceInvokeExpr inst) {
                String methodName = inst.getMethodSignature().getName();
                String declClass = inst.getMethodSignature().getDeclClassType().toString();
                String baseName = inst.getBase().getName();

                if (inst instanceof JSpecialInvokeExpr && methodName.equals("<init>")) {
                    if (declClass.equals("java.lang.Thread")) {
                        // Find the Runnable argument in Thread.<init>(Runnable, ...)
                        for (Value arg : inst.getArgs()) {
                            if (arg instanceof Local argLoc && runnableInits.containsKey(argLoc.getName())) {
                                threadToRunnableLocal.put(baseName, argLoc.getName());
                                break;
                            }
                        }
                    } else {
                        List<String> argOrigins = new ArrayList<>();
                        List<Integer> intArgs = new ArrayList<>();
                        for (Value arg : inst.getArgs()) {
                            if (arg instanceof Local argLoc) {
                                argOrigins.add(localOrigin.getOrDefault(argLoc.getName(), argLoc.getName()));
                                intArgs.add(null);
                            } else if (arg instanceof IntConstant ic) {
                                argOrigins.add(null);
                                intArgs.add(ic.getValue());
                            } else {
                                argOrigins.add(null);
                                intArgs.add(null);
                            }
                        }
                        runnableInits.put(baseName, new RunnableInit(declClass, argOrigins, intArgs));
                    }
                } else if (declClass.equals("java.lang.Thread") && methodName.equals("start")) {
                    String runnableLocal = threadToRunnableLocal.get(baseName);
                    RunnableInit init = runnableLocal != null ? runnableInits.get(runnableLocal) : null;
                    if (init != null) {
                        Map<String, String> overrides = new LinkedHashMap<>();
                        Map<String, Integer> intFields = new LinkedHashMap<>();
                        resolveConstructorFieldBindings(
                                analyzer, init.className(), init.argOrigins(), init.intArgs(), overrides, intFields);
                        String tName = "Thread-" + (char) ('A' + startedThreads.size());
                        startedThreads.add(new Harness.ThreadSpec(
                                tName, init.className(), intFields, overrides));
                    }
                }
            }
        }

        if (startedThreads.size() == 2) {
            return Optional.of(new Harness(
                    startedThreads, 0, RecordTypestate.UNINITIALIZED, new LinkedHashMap<>()));
        }
        return Optional.empty();
    }

    private static void resolveConstructorFieldBindings(
            SootUpAnalyzer analyzer,
            String runnableClass,
            List<String> argOrigins,
            List<Integer> intArgs,
            Map<String, String> overrides,
            Map<String, Integer> intFields) {
        SootClass sc = analyzer.loadClass(runnableClass).orElse(null);
        if (sc == null || argOrigins.isEmpty()) {
            return;
        }
        for (SootMethod m : sc.getMethods()) {
            if (!m.getName().equals("<init>") || !m.hasBody() || m.getParameterCount() != argOrigins.size()) {
                continue;
            }
            Body body = m.getBody();
            Map<String, Integer> localToParamIdx = new LinkedHashMap<>();
            for (Stmt stmt : body.getStmts()) {
                if (stmt instanceof JIdentityStmt id
                        && id.getRightOp() instanceof JParameterRef pr) {
                    Local lhs = id.getLeftOp();
                    localToParamIdx.put(lhs.getName(), pr.getIndex());
                } else if (stmt instanceof JAssignStmt assign) {
                    if (assign.getLeftOp() instanceof Local lhs && assign.getRightOp() instanceof Local rhs) {
                        Integer idx = localToParamIdx.get(rhs.getName());
                        if (idx != null) {
                            localToParamIdx.put(lhs.getName(), idx);
                        }
                    } else if (assign.getLeftOp() instanceof JInstanceFieldRef ifr
                            && assign.getRightOp() instanceof Local rhs) {
                        Integer idx = localToParamIdx.get(rhs.getName());
                        if (idx != null && idx < argOrigins.size()) {
                            String fieldName = ifr.getFieldSignature().getName();
                            if (argOrigins.get(idx) != null) {
                                overrides.put(simpleName(runnableClass) + "_" + fieldName, argOrigins.get(idx));
                            } else if (intArgs.get(idx) != null) {
                                intFields.put(fieldName, intArgs.get(idx));
                            }
                        }
                    }
                }
            }
            break;
        }
    }

    private static String simpleName(String fqn) {
        int lastDot = fqn.lastIndexOf('.');
        return lastDot >= 0 ? fqn.substring(lastDot + 1) : fqn;
    }
}
