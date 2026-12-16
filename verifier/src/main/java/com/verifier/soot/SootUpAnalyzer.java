package com.verifier.soot;

import sootup.core.graph.StmtGraph;
import sootup.core.inputlocation.AnalysisInputLocation;
import sootup.core.jimple.common.stmt.Stmt;
import sootup.core.model.SootClass;
import sootup.core.model.SootMethod;
import sootup.core.types.ClassType;
import sootup.java.bytecode.inputlocation.JavaClassPathAnalysisInputLocation;
import sootup.java.core.JavaSootClass;
import sootup.java.core.JavaSootMethod;
import sootup.java.core.views.JavaView;

import java.nio.file.Path;
import java.util.Optional;

/**
 * Loads compiled Java bytecode using SootUp and exposes Jimple CFGs
 * for typestate and Constrained Horn Clause (CHC) extraction.
 */
public class SootUpAnalyzer {

    private final JavaView view;

    public SootUpAnalyzer(Path bytecodeDir) {
        AnalysisInputLocation inputLocation =
                new JavaClassPathAnalysisInputLocation(bytecodeDir.toAbsolutePath().toString());
        this.view = new JavaView(inputLocation);
    }

    public JavaView getView() {
        return view;
    }

    public Optional<JavaSootClass> loadClass(String fullyQualifiedName) {
        ClassType classType = view.getIdentifierFactory().getClassType(fullyQualifiedName);
        return view.getClass(classType);
    }

    /**
     * Prints the Jimple statements of the named concrete method(s) in a class.
     */
    public void dumpMethodBody(String fullyQualifiedName, String methodName) {
        Optional<JavaSootClass> optClass = loadClass(fullyQualifiedName);
        if (optClass.isEmpty()) {
            System.err.println("Class not found in SootUp view: " + fullyQualifiedName);
            return;
        }
        for (SootMethod method : optClass.get().getMethods()) {
            if (!method.getName().equals(methodName) || !method.hasBody()) {
                continue;
            }
            System.out.println("=== " + method.getSignature() + " ===");
            StmtGraph<?> cfg = method.getBody().getStmtGraph();
            for (Stmt stmt : cfg.getStmts()) {
                System.out.println("  " + stmt);
            }
        }
    }

    /**
     * Inspects a class and prints the Jimple statements of its concrete methods.
     */
    public void dumpMethodBodies(String fullyQualifiedName) {
        Optional<JavaSootClass> optClass = loadClass(fullyQualifiedName);
        if (optClass.isEmpty()) {
            System.err.println("Class not found in SootUp view: " + fullyQualifiedName);
            return;
        }
        SootClass sootClass = optClass.get();
        for (SootMethod method : sootClass.getMethods()) {
            if (!method.hasBody()) {
                continue;
            }
            System.out.println("=== " + method.getSignature() + " ===");
            StmtGraph<?> cfg = method.getBody().getStmtGraph();
            for (Stmt stmt : cfg.getStmts()) {
                System.out.println("  " + stmt);
            }
        }
    }
}
