package leakscanner;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import javax.tools.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/**
 * Finds connections, statements and result sets that may never be closed.
 * Run (JDK 11+):  java LeakScanner.java <projectDir> [--csv=report.csv] [--acquire=getDb,openConn]
 *                                    [--close=DatabaseUtility.clear]
 */
public class LeakScanner {

    /** Order matters: most serious first. */
    enum Severity { HIGH, MEDIUM, LOW, REVIEW }

    /** Method name -> severity if the returned resource leaks. Add your own with --acquire. */
    static final Map<String, Severity> ACQUIRE = new HashMap<>();
    static {
        for (String m : new String[]{"getConnection", "getConn", "openConnection", "newConnection",
                "createConnection", "openSession", "openStatelessSession", "createSession",
                "createEntityManager", "createChannel", "borrowObject"}) ACQUIRE.put(m, Severity.HIGH);
        for (String m : new String[]{"createStatement", "prepareStatement", "prepareCall"})
            ACQUIRE.put(m, Severity.MEDIUM);
        for (String m : new String[]{"executeQuery", "getResultSet", "getGeneratedKeys"})
            ACQUIRE.put(m, Severity.LOW);
    }
    static final Set<String> ACQUIRE_CLASSES = new HashSet<>(Arrays.asList("Socket", "ServerSocket", "Jedis"));

    /** Extra closing methods from --close, as "method" or "Class.method". */
    static final Set<String> CLOSERS = new HashSet<>();

    static final class Finding {
        final Severity severity; final String file; final long line; final String method, code, problem;
        Finding(Severity s, String file, long line, String method, String code, String problem) {
            this.severity = s; this.file = file; this.line = line;
            this.method = method; this.code = code; this.problem = problem;
        }
    }

    /** How a local variable is treated inside the block that declares it. */
    static final class Usage extends TreeScanner<Void, Boolean> {
        final String name;
        boolean inTryResource, closedInFinally, closedElsewhere, returned, storedInField;
        final Set<String> fields;
        Usage(String name, Set<String> fields) { this.name = name; this.fields = fields; }

        private boolean isVar(Tree t) {
            return t instanceof IdentifierTree && ((IdentifierTree) t).getName().contentEquals(name);
        }

        @Override public Void visitTry(TryTree t, Boolean inFinally) {
            for (Tree r : t.getResources()) if (isVar(r)) inTryResource = true;
            scan(t.getResources(), inFinally);
            scan(t.getBlock(), inFinally);
            scan(t.getCatches(), inFinally);
            scan(t.getFinallyBlock(), true);
            return null;
        }

        @Override public Void visitMethodInvocation(MethodInvocationTree t, Boolean inFinally) {
            ExpressionTree select = t.getMethodSelect();
            String called = simpleName(select);
            boolean direct = select instanceof MemberSelectTree
                    && isVar(((MemberSelectTree) select).getExpression())
                    && (called.equals("close") || called.equals("disconnect"));
            // Helpers such as DbUtils.closeQuietly(conn) or releaseConnection(conn, ds)
            String full = select.toString();
            boolean named = called.matches("(?i)(close|release|return|free).*")
                    || CLOSERS.stream().anyMatch(c -> c.equals(called) || full.equals(c) || full.endsWith("." + c));
            boolean helper = named
                    && t.getArguments().stream().anyMatch(this::isVar);
            if (direct || helper) {
                if (Boolean.TRUE.equals(inFinally)) closedInFinally = true; else closedElsewhere = true;
            }
            return super.visitMethodInvocation(t, inFinally);
        }

        @Override public Void visitReturn(ReturnTree t, Boolean inFinally) {
            if (t.getExpression() != null && isVar(t.getExpression())) returned = true;
            return super.visitReturn(t, inFinally);
        }

        @Override public Void visitAssignment(AssignmentTree t, Boolean inFinally) {
            if (isVar(t.getExpression())) {
                ExpressionTree left = t.getVariable();
                if (left instanceof MemberSelectTree
                        || (left instanceof IdentifierTree && fields.contains(left.toString())))
                    storedInField = true;
            }
            return super.visitAssignment(t, inFinally);
        }
    }

    static String simpleName(Tree t) {
        if (t instanceof MemberSelectTree) return ((MemberSelectTree) t).getIdentifier().toString();
        if (t instanceof IdentifierTree) return ((IdentifierTree) t).getName().toString();
        if (t instanceof ParameterizedTypeTree) return simpleName(((ParameterizedTypeTree) t).getType());
        return "";
    }

    static final class Scanner extends TreePathScanner<Void, Void> {
        final CompilationUnitTree unit; final SourcePositions positions;
        final String file; final List<Finding> out;

        Scanner(CompilationUnitTree unit, SourcePositions positions, String file, List<Finding> out) {
            this.unit = unit; this.positions = positions; this.file = file; this.out = out;
        }

        @Override public Void visitMethodInvocation(MethodInvocationTree t, Void p) {
            String called = simpleName(t.getMethodSelect());
            Severity s = ACQUIRE.get(called);
            // getResource() is only a connection when it comes from a pool (e.g. JedisPool)
            if (s == null && called.equals("getResource")
                    && t.getMethodSelect().toString().toLowerCase().contains("pool")) s = Severity.HIGH;
            if (s != null) check(s);
            return super.visitMethodInvocation(t, p);
        }

        @Override public Void visitNewClass(NewClassTree t, Void p) {
            if (ACQUIRE_CLASSES.contains(simpleName(t.getIdentifier()))) check(Severity.HIGH);
            return super.visitNewClass(t, p);
        }

        /** Looks at where the newly opened resource goes. */
        private void check(Severity severity) {
            TreePath path = getCurrentPath();
            TreePath parent = path.getParentPath();
            while (parent.getLeaf() instanceof ParenthesizedTree || parent.getLeaf() instanceof TypeCastTree
                    || parent.getLeaf() instanceof ConditionalExpressionTree) {
                path = parent;
                parent = parent.getParentPath();
            }
            Tree use = parent.getLeaf();

            if (use instanceof VariableTree) {
                Tree owner = parent.getParentPath().getLeaf();
                if (owner instanceof TryTree && ((TryTree) owner).getResources().contains(use)) return;
                if (owner instanceof ClassTree) {
                    report(Severity.REVIEW, "Opened into a field; make sure the class closes it.");
                    return;
                }
                analyze(((VariableTree) use).getName().toString(), owner, severity);
            } else if (use instanceof AssignmentTree) {
                ExpressionTree left = ((AssignmentTree) use).getVariable();
                Tree scope = left instanceof IdentifierTree ? declaringScope(parent, left.toString()) : null;
                if (scope == null)
                    report(Severity.REVIEW, "Stored in a field or array; make sure something closes it.");
                else analyze(left.toString(), scope, severity);
            } else if (use instanceof ReturnTree || use instanceof LambdaExpressionTree) {
                report(Severity.REVIEW, "Returned to the caller; the caller must close it.");
            } else if (use instanceof MemberSelectTree) {
                String next = ((MemberSelectTree) use).getIdentifier().toString();
                if (!next.equals("close"))
                    report(severity, "Used inline (." + next + ") without a variable, so it cannot be closed.");
            } else if (use instanceof ExpressionStatementTree) {
                report(severity, "Result is thrown away and never closed.");
            } else {
                report(Severity.REVIEW, "Passed straight into another call; check that it gets closed there.");
            }
        }

        /** Finds the block that declares a local variable, or null if it is a field. */
        private Tree declaringScope(TreePath from, String name) {
            for (TreePath p = from; p != null; p = p.getParentPath()) {
                Tree t = p.getLeaf();
                if (t instanceof ClassTree) return null;
                List<? extends Tree> declared = Collections.emptyList();
                if (t instanceof BlockTree) declared = ((BlockTree) t).getStatements();
                else if (t instanceof MethodTree) declared = ((MethodTree) t).getParameters();
                else if (t instanceof ForLoopTree) declared = ((ForLoopTree) t).getInitializer();
                for (Tree d : declared)
                    if (d instanceof VariableTree && ((VariableTree) d).getName().contentEquals(name))
                        return t instanceof MethodTree ? ((MethodTree) t).getBody() : t;
            }
            return null;
        }

        private void analyze(String name, Tree scope, Severity severity) {
            Set<String> fields = new HashSet<>();
            for (TreePath p = getCurrentPath(); p != null; p = p.getParentPath())
                if (p.getLeaf() instanceof ClassTree)
                    for (Tree m : ((ClassTree) p.getLeaf()).getMembers())
                        if (m instanceof VariableTree) fields.add(((VariableTree) m).getName().toString());

            Usage u = new Usage(name, fields);
            u.scan(scope, false);
            if (u.inTryResource || u.closedInFinally) return;
            if (u.returned || u.storedInField)
                report(Severity.REVIEW, "'" + name + "' leaves this method; whoever receives it must close it.");
            else if (u.closedElsewhere)
                report(severity, "'" + name + "' is closed, but not in finally: an exception will skip close().");
            else
                report(severity, "'" + name + "' is never closed.");
        }

        private void report(Severity severity, String problem) {
            long pos = positions.getStartPosition(unit, getCurrentPath().getLeaf());
            long line = unit.getLineMap().getLineNumber(pos);
            String method = "(class body)";
            for (TreePath p = getCurrentPath(); p != null; p = p.getParentPath())
                if (p.getLeaf() instanceof MethodTree) {
                    method = ((MethodTree) p.getLeaf()).getName().toString();
                    break;
                }
            String code = getCurrentPath().getLeaf().toString().replaceAll("\\s+", " ");
            if (code.length() > 80) code = code.substring(0, 77) + "...";
            out.add(new Finding(severity, file, line, method, code, problem));
        }
    }

    static List<File> javaFiles(Path root) throws IOException {
        List<File> files = new ArrayList<>();
        Set<String> skip = new HashSet<>(Arrays.asList("target", "build", "out", ".git", "node_modules"));
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                boolean skipped = !dir.equals(root) && dir.getFileName() != null
                        && skip.contains(dir.getFileName().toString())
                        && !dir.toString().contains("src" + File.separator); // a package may be named "build"
                return skipped ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                if (f.toString().endsWith(".java")) files.add(f.toFile());
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(files);
        return files;
    }

    static String csv(String s) { return "\"" + s.replace("\"", "\"\"") + "\""; }

    public static void main(String[] args) throws IOException {
        Path root = null, csvFile = null;
        for (String a : args) {
            if (a.startsWith("--csv=")) csvFile = Paths.get(a.substring(6));
            else if (a.startsWith("--acquire="))
                for (String m : a.substring(10).split(",")) ACQUIRE.put(m.trim(), Severity.HIGH);
            else if (a.startsWith("--close="))
                for (String m : a.substring(8).split(",")) CLOSERS.add(m.trim());
            else root = Paths.get(a);
        }
        if (root == null || !Files.exists(root)) {
            System.err.println("Usage: java LeakScanner.java <projectDir> [--csv=report.csv] [--acquire=m1,m2] [--close=Class.method,m2]");
            System.exit(2);
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            System.err.println("No compiler found. Run this with a JDK, not a JRE.");
            System.exit(2);
        }
        List<File> files = javaFiles(root);
        if (files.isEmpty()) {
            System.err.println("No .java files found under " + root);
            System.exit(2);
        }

        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        List<Finding> findings = new ArrayList<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            // Parse only: your project's libraries are not needed
            JavacTask task = (JavacTask) compiler.getTask(null, fm, diagnostics,
                    Arrays.asList("-proc:none"), null, fm.getJavaFileObjectsFromFiles(files));
            SourcePositions positions = Trees.instance(task).getSourcePositions();
            for (CompilationUnitTree unit : task.parse()) {
                String file = unit.getSourceFile().getName();
                new Scanner(unit, positions, file, findings).scan(unit, null);
            }
        }
        findings.sort(Comparator.<Finding, Severity>comparing(f -> f.severity)
                .thenComparing(f -> f.file).thenComparingLong(f -> f.line));

        for (Finding f : findings)
            System.out.printf("[%s] %s:%d  %s()%n    %s%n    -> %s%n%n",
                    f.severity, f.file, f.line, f.method, f.code, f.problem);

        Set<String> broken = new TreeSet<>();
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics())
            if (d.getKind() == Diagnostic.Kind.ERROR && d.getSource() != null) broken.add(d.getSource().getName());
        for (String b : broken) System.out.println("WARNING: could not fully parse " + b + " (check it by hand)");

        Map<Severity, Integer> totals = new EnumMap<>(Severity.class);
        for (Finding f : findings) totals.merge(f.severity, 1, Integer::sum);
        System.out.println("Scanned " + files.size() + " files. Findings: " + findings.size() + " " + totals);

        if (csvFile != null) {
            List<String> rows = new ArrayList<>();
            rows.add("severity,file,line,method,code,problem");
            for (Finding f : findings)
                rows.add(String.join(",", f.severity.name(), csv(f.file), String.valueOf(f.line),
                        csv(f.method), csv(f.code), csv(f.problem)));
            Files.write(csvFile, rows, StandardCharsets.UTF_8);
            System.out.println("CSV report written to " + csvFile);
        }
        System.exit(findings.stream().anyMatch(f -> f.severity != Severity.REVIEW) ? 1 : 0);
    }
}