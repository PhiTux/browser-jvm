package browserjvm.session;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConstantCaseLabelTree;
import com.sun.source.tree.ErroneousTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.Scope;
import com.sun.source.tree.SwitchExpressionTree;
import com.sun.source.tree.SwitchTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.tools.DiagnosticListener;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/**
 * What can be written at a place in a source that is still being typed: names, and the parameters
 * of the call around it. javac finds it out, from sources that need not compile.
 *
 * The word at the cursor is replaced by a marker, which is then looked for in the attributed tree.
 * Methods without the cursor lose their bodies before that: they take most of the time and say
 * nothing about it.
 */
final class Completer {
    private static final String MARKER = "$here$";
    private static final List<String> OPTIONS = List.of("-proc:none", "-parameters", "-Xlint:none");

    private final JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
    // Not the one of Compiler: this one is used on another thread.
    private final StandardJavaFileManager files = javac.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8);
    private final Pool pool = Pool.create();

    /** Sources as they came and without method bodies, by path. */
    private record Outline(String text, String outline) {}
    private final Map<String, Outline> outlines = new HashMap<>();

    Completer(List<File> libraries) throws IOException {
        files.setLocation(StandardLocation.CLASS_PATH, libraries);
    }

    // ---- names ---------------------------------------------------------------

    /**
     * The names that contain the word before offset, whatever the case, and fit there. context says what else does, for the host to
     * add: "expression" (JDK types, keywords), "new" and "type" (JDK types), "body" (of a class: JDK types,
     * modifiers), "annotation", "package", "member" (nothing) or "none".
     */
    Map<String, Object> complete(Map<String, String> sources, String file, int offset) {
        String text = sources.get(file);
        int start = offset, end = offset;
        while (start > 0 && Character.isJavaIdentifierPart(text.charAt(start - 1))) start--;
        while (end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) end++;
        String word = text.substring(start, offset).toLowerCase(Locale.ROOT);
        // Without the semicolon the next line would become part of this statement.
        boolean last = Mask.of(text).substring(end).lines().findFirst().orElse("").isBlank();
        Place place = new Place(sources, file, text.substring(0, start) + MARKER, last ? ";" : "", text.substring(end));
        Map<String, Object> out = place.analyze(here -> here == null ? null : here.names(word));
        // In places such as "return x" the semicolon helps, in "foo(x" it may hurt.
        if (out == null && last) {
            out = new Place(sources, file, text.substring(0, start) + MARKER, "", text.substring(end))
                .analyze(here -> here == null ? null : here.names(word));
        }
        if (out == null) out = new LinkedHashMap<>(Map.of("context", "none", "items", List.of()));
        out.put("start", start);
        return out;
    }

    /** The parameters of the call that offset is in the arguments of, or null. */
    Map<String, Object> parameters(Map<String, String> sources, String file, int offset) {
        String text = sources.get(file), code = Mask.of(text);
        // Back to the parenthesis that is still open, counting commas.
        int depth = 0, active = 0, open = offset - 1;
        for (;; open--) {
            if (open < 0) return null;
            char c = code.charAt(open);
            if (c == ')' || c == ']' || c == '}') depth++;
            else if (c == '[' || c == '{' || c == '(' && depth > 0) {
                if (--depth < 0) return null;
            } else if (c == '(') break;
            else if (c == ';' && depth == 0) return null;
            else if (c == ',' && depth == 0) active++;
        }
        // On to its end, if that is on the same line.
        int close = offset;
        for (depth = 0; close < code.length(); close++) {
            char c = code.charAt(close);
            if (c == '\n' || c == ';') break;
            if (c == '(') depth++;
            if (c == ')' && --depth < 0) break;
        }
        boolean closed = close < code.length() && code.charAt(close) == ')';
        String rest = text.substring(closed ? close + 1 : close);
        boolean last = rest.lines().findFirst().orElse("").isBlank();
        List<Object> signatures = new Place(sources, file, text.substring(0, open + 1) + MARKER, last ? ");" : ")", rest)
            .analyze(here -> here == null ? null : here.signatures());
        if (signatures == null || signatures.isEmpty()) return null;
        return Map.of("start", open + 1, "active", active, "signatures", signatures);
    }

    // ---- the place ---------------------------------------------------------

    /** A source with the marker in it, and the others of the project. */
    private final class Place {
        private final List<JavaFileObject> units = new ArrayList<>();
        private final int position;

        Place(Map<String, String> sources, String file, String before, String added, String after) {
            position = before.length() - MARKER.length();
            Map<String, String> missing = new LinkedHashMap<>();
            sources.forEach((path, text) -> {
                Outline known = outlines.get(path);
                if (!path.equals(file) && (known == null || !known.text.equals(text))) missing.put(path, text);
            });
            outlines.keySet().retainAll(sources.keySet());
            missing.put(file, before + added + after);
            Map<String, String> stripped = strip(missing, file, position);
            missing.forEach((path, text) -> outlines.put(path, new Outline(path.equals(file) ? "" : text, stripped.get(path))));
            units.add(new Compiler.Source(file, stripped.get(file)));
            sources.keySet().forEach(path -> {
                if (!path.equals(file)) units.add(new Compiler.Source(path, outlines.get(path).outline));
            });
        }

        /** Gives what the marker stands for to run, null if javac could make nothing of it. */
        <T> T analyze(Function<Here, T> run) {
            return pool.run(files, units, task -> {
                try {
                    CompilationUnitTree unit = null;
                    List<CompilationUnitTree> all = new ArrayList<>();
                    for (CompilationUnitTree u : task.parse()) {
                        if (unit == null) unit = u;
                        all.add(u);
                    }
                    task.analyze();
                    TreePath path = new Finder().scan(unit, null);
                    return run.apply(path == null ? null : new Here(task, path, all));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
        }
    }

    /** The sources with blanks for the bodies of methods, but of the one at position in file. */
    private Map<String, String> strip(Map<String, String> sources, String file, int position) {
        List<JavaFileObject> units = new ArrayList<>();
        sources.forEach((path, text) -> units.add(new Compiler.Source(path, text)));
        JavacTask task = (JavacTask) javac.getTask(null, files, d -> {}, OPTIONS, null, units);
        SourcePositions positions = Trees.instance(task).getSourcePositions();
        Map<String, String> out = new HashMap<>();
        try {
            for (CompilationUnitTree unit : task.parse()) {
                String path = unit.getSourceFile().getName().substring(1); // see Source.uri
                StringBuilder text = new StringBuilder(sources.get(path));
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitMethod(MethodTree method, Void unused) {
                        BlockTree body = method.getBody();
                        if (body == null) return null;
                        int start = (int) positions.getStartPosition(body), end = (int) positions.getEndPosition(body);
                        if (start < 0 || end <= start || end > text.length() || text.charAt(start) != '{') return null;
                        if (path.equals(file) && start < position && position <= end) return null;
                        for (int i = start + 1; i < (text.charAt(end - 1) == '}' ? end - 1 : end); i++) {
                            if (text.charAt(i) != '\n') text.setCharAt(i, ' ');
                        }
                        return null;
                    }
                }.scan(unit, null);
                out.put(path, text.toString());
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return out;
    }

    /** Finds the path to the marker, also where javac put the tree into an erroneous one. */
    private static final class Finder extends TreePathScanner<TreePath, Void> {
        private TreePath found(CharSequence name) {
            return MARKER.contentEquals(name) ? getCurrentPath() : null;
        }

        @Override
        public TreePath reduce(TreePath a, TreePath b) {
            return a != null ? a : b;
        }

        @Override
        public TreePath visitIdentifier(IdentifierTree tree, Void unused) {
            return found(tree.getName());
        }

        @Override
        public TreePath visitMemberSelect(MemberSelectTree tree, Void unused) {
            return reduce(found(tree.getIdentifier()), super.visitMemberSelect(tree, unused));
        }

        @Override
        public TreePath visitMemberReference(MemberReferenceTree tree, Void unused) {
            return reduce(found(tree.getName()), super.visitMemberReference(tree, unused));
        }

        @Override
        public TreePath visitErroneous(ErroneousTree tree, Void unused) {
            return scan(tree.getErrorTrees(), unused);
        }
    }

    // ---- what is there -------------------------------------------------------

    /** The marker in the attributed sources. */
    private static final class Here {
        private final JavacTask task;
        private final Trees trees;
        private final TreePath path;
        private final List<CompilationUnitTree> units;
        private final Scope scope;
        /** What the names have to contain, in lower case. */
        private String word = "";
        /** The classes the sources declare. */
        private final Set<Element> sources = new HashSet<>();
        private final Map<String, String> texts = new HashMap<>();
        /** By name, and for methods the types of the parameters: the nearest wins. */
        private final Map<String, Map<String, Object>> items = new LinkedHashMap<>();

        Here(JavacTask task, TreePath path, List<CompilationUnitTree> units) {
            this.task = task;
            this.trees = Trees.instance(task);
            this.path = path;
            this.units = units;
            this.scope = trees.getScope(path);
            for (CompilationUnitTree unit : units) {
                for (Tree tree : unit.getTypeDecls()) sources.add(trees.getElement(new TreePath(new TreePath(unit), tree)));
            }
        }

        private Tree parent() {
            TreePath p = path.getParentPath();
            while (p.getLeaf() instanceof ErroneousTree || p.getLeaf() instanceof ParameterizedTypeTree) p = p.getParentPath();
            return p.getLeaf();
        }

        Map<String, Object> names(String word) {
            this.word = word;
            String context = switch (path.getLeaf()) {
                case MemberSelectTree select -> {
                    selected(select.getExpression(), false);
                    yield "member";
                }
                case MemberReferenceTree reference -> {
                    selected(reference.getQualifierExpression(), true);
                    yield "member";
                }
                default -> identifier();
            };
            return new LinkedHashMap<>(Map.of("context", context, "items", new ArrayList<>(items.values())));
        }

        // ---- after a dot ----

        private void selected(ExpressionTree expression, boolean reference) {
            TreePath target = new TreePath(path, expression);
            Element element = trees.getElement(target);
            if (element instanceof PackageElement p) {
                ofPackage(p);
                return;
            }
            boolean onType = element instanceof TypeElement || element != null && element.getKind() == ElementKind.TYPE_PARAMETER;
            boolean isSuper = expression instanceof IdentifierTree id && id.getName().contentEquals("super");
            boolean isThis = expression instanceof IdentifierTree id && id.getName().contentEquals("this");
            TypeMirror type = trees.getTypeMirror(target);
            if (type == null) return;
            if (type.getKind() == TypeKind.ERROR || type.getKind() == TypeKind.PACKAGE) {
                // "java.util" is an unknown class at first sight.
                PackageElement p = task.getElements().getPackageElement(expression.toString());
                if (p != null) ofPackage(p);
                return;
            }
            boolean inImport = path.getParentPath().getLeaf() instanceof ImportTree;
            if (onType && !reference && !inImport) add("class", "keyword", 0);
            members(type, (member) -> {
                boolean isStatic = member.getModifiers().contains(Modifier.STATIC) || member instanceof TypeElement;
                if (reference) return member instanceof ExecutableElement;
                return isStatic == (onType && !isSuper && !isThis);
            });
            if (type instanceof ArrayType && !onType) add("length", "field", 0).put("type", "int");
            if (reference && onType) add("new", "keyword", 0);
        }

        private void ofPackage(PackageElement p) {
            String name = p.getQualifiedName().toString();
            for (Element e : p.getEnclosedElements()) {
                if (e instanceof TypeElement && e.getModifiers().contains(Modifier.PUBLIC)) add(e.getSimpleName().toString(), kind(e), 0);
            }
            // javac knows only the packages it has seen; the host completes the JDK's.
            for (CompilationUnitTree unit : units) {
                String other = unit.getPackageName() == null ? "" : unit.getPackageName().toString();
                if (other.startsWith(name + ".")) add(other.substring(name.length() + 1).split("\\.")[0], "package", 0);
            }
        }

        /** The members of type that can be used here, each as a member of that very type. */
        private void members(TypeMirror type, java.util.function.Predicate<Element> wanted) {
            if (type instanceof TypeVariable v) type = v.getUpperBound();
            if (type.getKind() == TypeKind.INTERSECTION) {
                for (TypeMirror t : task.getTypes().directSupertypes(type)) members(t, wanted);
                return;
            }
            if (type instanceof ArrayType) type = task.getElements().getTypeElement("java.lang.Object").asType();
            if (!(type instanceof DeclaredType declared)) return;
            for (Element member : task.getElements().getAllMembers((TypeElement) declared.asElement())) {
                if (!fits(member.getSimpleName().toString()) || !wanted.test(member) || !trees.isAccessible(scope, member, declared)) continue;
                add(member, declared, distance(declared, member.getEnclosingElement()));
            }
        }

        /** 0 for a member of the class itself, 1 for an inherited one, 2 for one of Object. */
        private static int distance(DeclaredType type, Element owner) {
            if (type.asElement().equals(owner)) return 0;
            return owner instanceof TypeElement t && t.getQualifiedName().contentEquals("java.lang.Object") ? 2 : 1;
        }

        // ---- a word of its own ----

        private String identifier() {
            Tree parent = parent();
            if (parent instanceof ImportTree) return "package";
            if (parent instanceof AnnotationTree a && a.getAnnotationType() == path.getLeaf()) return "annotation";
            if (parent instanceof ConstantCaseLabelTree || parent instanceof CaseTree) {
                if (constants()) return "member";
            }
            projectTypes();
            boolean inCode = false;
            // An instance's members are out of reach from static code.
            boolean isStatic = false;
            int depth = 0;
            TreePath inner = null;
            for (TreePath p = path; p != null; inner = p, p = p.getParentPath()) {
                switch (p.getLeaf()) {
                    case MethodTree m -> {
                        inCode |= inner != null && inner.getLeaf() == m.getBody();
                        isStatic |= m.getModifiers().getFlags().contains(Modifier.STATIC);
                    }
                    case BlockTree b -> {
                        inCode = true;
                        isStatic |= b.isStatic();
                    }
                    case LambdaExpressionTree l -> inCode = true;
                    case VariableTree v -> {
                        inCode |= inner != null && inner.getLeaf() == v.getInitializer();
                        isStatic |= p.getParentPath().getLeaf() instanceof ClassTree && v.getModifiers().getFlags().contains(Modifier.STATIC);
                    }
                    case ClassTree c -> {
                        if (inCode && trees.getElement(p) instanceof TypeElement type) {
                            boolean onlyStatic = isStatic;
                            int far = depth++;
                            for (Element member : task.getElements().getAllMembers(type)) {
                                if (!fits(member.getSimpleName().toString())) continue;
                                if (onlyStatic && !(member instanceof TypeElement) && !member.getModifiers().contains(Modifier.STATIC)) continue;
                                if (!trees.isAccessible(scope, member, (DeclaredType) type.asType())) continue;
                                add(member, (DeclaredType) type.asType(), far + 1 + distance((DeclaredType) type.asType(), member.getEnclosingElement()));
                            }
                        }
                        isStatic = c.getModifiers().getFlags().contains(Modifier.STATIC) || c.getKind() != Tree.Kind.CLASS;
                    }
                    default -> { }
                }
            }
            locals(inCode);
            boolean typeOnly = parent instanceof NewClassTree n && n.getIdentifier() != null && holds(n.getIdentifier())
                || parent instanceof ClassTree || parent instanceof MethodTree
                || parent instanceof VariableTree v && !inBlock() && v.getInitializer() != path.getLeaf();
            if (typeOnly || !inCode) {
                items.values().removeIf(item -> !Set.of("class", "interface", "enum", "record", "annotation", "typeParameter").contains(item.get("kind")));
            }
            if (parent instanceof NewClassTree n && n.getIdentifier() != null && holds(n.getIdentifier())) return "new";
if (!typeOnly) return inCode ? "expression" : "body";
            // The first word of a member may be its type or a modifier.
            boolean first = parent instanceof MethodTree m && m.getReturnType() != null && holds(m.getReturnType())
                || parent instanceof VariableTree && atMember()
                || parent instanceof ClassTree c && !c.getImplementsClause().contains(path.getLeaf()) && c.getExtendsClause() != path.getLeaf();
            return first ? "body" : "type";
        }

        private boolean holds(Tree tree) {
            for (TreePath p = path; p != null; p = p.getParentPath()) if (p.getLeaf() == tree) return true;
            return false;
        }

        private boolean inBlock() {
            for (TreePath p = path; p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof VariableTree) return p.getParentPath().getLeaf() instanceof BlockTree || p.getParentPath().getLeaf() instanceof CaseTree;
            }
            return false;
        }

        /** Whether the variable around the marker is a field. */
        private boolean atMember() {
            for (TreePath p = path; p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof VariableTree) return p.getParentPath().getLeaf() instanceof ClassTree;
            }
            return false;
        }

        /** The constants of the enum that is switched on. */
        private boolean constants() {
            for (TreePath p = path; p != null; p = p.getParentPath()) {
                ExpressionTree on = p.getLeaf() instanceof SwitchTree s ? s.getExpression()
                    : p.getLeaf() instanceof SwitchExpressionTree s ? s.getExpression() : null;
                if (on == null) continue;
                TypeMirror type = trees.getTypeMirror(new TreePath(p, on));
                if (!(type instanceof DeclaredType d) || d.asElement().getKind() != ElementKind.ENUM) return false;
                members(type, member -> member.getKind() == ElementKind.ENUM_CONSTANT);
                return true;
            }
            return false;
        }

        private void locals(boolean inCode) {
            if (!inCode) return;
            Map<String, Map<String, Object>> members = new LinkedHashMap<>(items);
            items.clear();
            for (Scope s = scope; s != null && s.getEnclosingClass() != null; s = s.getEnclosingScope()) {
                for (Element e : s.getLocalElements()) {
                    // Not for types from imports: asking for their kind would load them all.
                    boolean local = e instanceof VariableElement && !e.getKind().isField()
                        || e.getKind() == ElementKind.TYPE_PARAMETER;
                    if (local && !Set.of("this", "super", MARKER).contains(e.getSimpleName().toString())) add(e, null, 0);
                }
            }
            members.forEach(items::putIfAbsent);
        }

        private void projectTypes() {
            for (CompilationUnitTree unit : units) {
                String name = unit.getPackageName() == null ? "" : unit.getPackageName().toString();
                for (Tree tree : unit.getTypeDecls()) {
                    if (!(tree instanceof ClassTree c) || c.getSimpleName().isEmpty()) continue;
                    Map<String, Object> item = add(c.getSimpleName().toString(), switch (c.getKind()) {
                        case INTERFACE -> "interface";
                        case ENUM -> "enum";
                        case RECORD -> "record";
                        case ANNOTATION_TYPE -> "annotation";
                        default -> "class";
                    }, 0);
                    item.put("package", name);
                    if (c.getModifiers().getFlags().contains(Modifier.ABSTRACT)) item.put("abstract", true);
                }
            }
        }

        // ---- a call ----

        List<Object> signatures() {
            TreePath call = path.getParentPath();
            Tree argument = path.getLeaf();
            while (call != null && !(call.getLeaf() instanceof MethodInvocationTree m && m.getArguments().contains(argument))
                && !(call.getLeaf() instanceof NewClassTree n && n.getArguments().contains(argument))) {
                argument = call.getLeaf();
                call = call.getParentPath();
            }
            if (call == null) return null;
            List<Object> out = new ArrayList<>();
            if (call.getLeaf() instanceof NewClassTree n) {
                TypeMirror type = trees.getTypeMirror(new TreePath(call, n.getIdentifier()));
                if (type instanceof DeclaredType d) constructors(d, out);
                return out;
            }
            ExpressionTree select = ((MethodInvocationTree) call.getLeaf()).getMethodSelect();
            if (select instanceof MemberSelectTree s) {
                TypeMirror type = trees.getTypeMirror(new TreePath(new TreePath(call, select), s.getExpression()));
                if (type != null) methods(type, s.getIdentifier().toString(), out);
            } else if (select instanceof IdentifierTree id) {
                String name = id.getName().toString();
                for (TreePath p = call; p != null; p = p.getParentPath()) {
                    if (!(p.getLeaf() instanceof ClassTree) || !(trees.getElement(p) instanceof TypeElement type)) continue;
                    if (name.equals("this")) constructors((DeclaredType) type.asType(), out);
                    else if (name.equals("super")) {
                        if (type.getSuperclass() instanceof DeclaredType d) constructors(d, out);
                    } else methods(type.asType(), name, out);
                    if (!out.isEmpty() || name.equals("this") || name.equals("super")) break;
                }
            }
            return out;
        }

        private void constructors(DeclaredType type, List<Object> out) {
            for (Element e : type.asElement().getEnclosedElements()) {
                if (e.getKind() == ElementKind.CONSTRUCTOR && trees.isAccessible(scope, e, type)) out.add(describe(e, type));
            }
        }

        private void methods(TypeMirror type, String name, List<Object> out) {
            members(type, member -> member instanceof ExecutableElement && member.getSimpleName().contentEquals(name));
            out.addAll(items.values());
        }

        // ---- items ----

        private boolean fits(String name) {
            return word.isEmpty() || name.toLowerCase(Locale.ROOT).contains(word);
        }

        private Map<String, Object> add(String name, String kind, int distance) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("kind", kind);
            item.put("distance", distance);
            Map<String, Object> nearer = items.putIfAbsent(name, item);
            return nearer != null ? nearer : item;
        }

        private void add(Element e, DeclaredType type, int distance) {
            String name = e.getSimpleName().toString();
            if (e.getKind() == ElementKind.CONSTRUCTOR || !fits(name) || name.isEmpty() || name.contains(MARKER)) return;
            if (e.getKind() == ElementKind.STATIC_INIT || e.getKind() == ElementKind.INSTANCE_INIT) return;
            String key = name;
            if (e instanceof ExecutableElement m) {
                key += m.getParameters().stream().map(p -> task.getTypes().erasure(p.asType()).toString()).toList();
            }
            if (items.containsKey(key)) return;
            Map<String, Object> item = describe(e, type);
            item.put("distance", distance);
            items.put(key, item);
        }

        private Map<String, Object> describe(Element e, DeclaredType in) {
            Map<String, Object> item = new LinkedHashMap<>();
            Element owner = e.getEnclosingElement();
            item.put("name", (e.getKind() == ElementKind.CONSTRUCTOR ? owner : e).getSimpleName().toString());
            item.put("kind", kind(e));
            if (e instanceof ExecutableElement m) {
                TypeMirror seen = in == null ? m.asType() : task.getTypes().asMemberOf(in, m);
                ExecutableType type = seen instanceof ExecutableType x ? x : (ExecutableType) m.asType();
                if (e.getKind() != ElementKind.CONSTRUCTOR) item.put("type", text(type.getReturnType()));
                List<Object> parameters = new ArrayList<>();
                for (int i = 0; i < m.getParameters().size(); i++) {
                    Map<String, Object> parameter = new LinkedHashMap<>();
                    String name = m.getParameters().get(i).getSimpleName().toString();
                    // The JDK's classes do not all tell the names.
                    parameter.put("name", name.startsWith("arg") && name.length() > 3 && Character.isDigit(name.charAt(3)) ? null : name);
                    String t = text(type.getParameterTypes().get(i));
                    boolean open = m.isVarArgs() && i == m.getParameters().size() - 1 && t.endsWith("[]");
                    parameter.put("type", open ? t.substring(0, t.length() - 2) + "..." : t);
                    parameters.add(parameter);
                }
                item.put("parameters", parameters);
            } else if (e instanceof VariableElement) {
                item.put("type", text(in == null ? e.asType() : task.getTypes().asMemberOf(in, e)));
            }
            if (owner instanceof TypeElement t) item.put("owner", t.getSimpleName().toString());
            if (task.getElements().isDeprecated(e)) item.put("deprecated", true);
            // Only the project's own classes have a source to look into.
            TreePath declared = sources.contains(outermost(e)) ? trees.getPath(e) : null;
            String doc = declared == null ? null : trees.getDocComment(declared);
            if (doc != null) item.put("doc", doc.strip());
            return item;
        }

        private static Element outermost(Element e) {
            while (e.getEnclosingElement() != null && !(e.getEnclosingElement() instanceof PackageElement)) e = e.getEnclosingElement();
            return e;
        }

        private static String kind(Element e) {
            return switch (e.getKind()) {
                case METHOD -> "method";
                case CONSTRUCTOR -> "constructor";
                case FIELD -> "field";
                case ENUM_CONSTANT -> "constant";
                case CLASS -> "class";
                case INTERFACE -> "interface";
                case ENUM -> "enum";
                case RECORD -> "record";
                case ANNOTATION_TYPE -> "annotation";
                case TYPE_PARAMETER -> "typeParameter";
                case PACKAGE -> "package";
                default -> "variable";
            };
        }

        /** A type as one would write it: "Map<String,Integer>". */
        private String text(TypeMirror type) {
            return texts.computeIfAbsent(type.toString(), full -> {
                String text = full.indexOf('@') < 0 ? full : ANNOTATION.matcher(full).replaceAll("");
                return CAPTURE.matcher(PACKAGE.matcher(text).replaceAll("")).replaceAll("");
            });
        }

        private static final Pattern ANNOTATION = Pattern.compile("@[\\w.]+(\\([^)]*\\))?\\s*");
        private static final Pattern PACKAGE = Pattern.compile("\\b(?:[a-z_][\\w$]*\\.)+(?=\\p{Lu})");
        private static final Pattern CAPTURE = Pattern.compile("capture#\\d+ of ");
    }

    // ---- helpers -----------------------------------------------------------

    /** Code with blanks for comments and the content of strings. */
    static final class Mask {
        private Mask() {}

        static String of(String text) {
            StringBuilder out = new StringBuilder(text);
            int n = text.length();
            for (int i = 0; i < n;) {
                char c = text.charAt(i);
                int end;
                if (text.startsWith("//", i)) {
                    end = text.indexOf('\n', i);
                } else if (text.startsWith("/*", i)) {
                    end = text.indexOf("*/", i + 2);
                    if (end >= 0) end += 2;
                } else if (text.startsWith("\"\"\"", i)) {
                    end = text.indexOf("\"\"\"", i + 3);
                    if (end >= 0) end += 3;
                } else if (c == '"' || c == '\'') {
                    end = i + 1;
                    while (end < n && text.charAt(end) != c && text.charAt(end) != '\n') end += text.charAt(end) == '\\' ? 2 : 1;
                    end = Math.min(n, end < n && text.charAt(end) == c ? end + 1 : end);
                    for (int k = i + 1; k < end - 1; k++) out.setCharAt(k, '_');
                    i = end;
                    continue;
                } else {
                    i++;
                    continue;
                }
                if (end < 0) end = n;
                for (int k = i; k < end; k++) if (text.charAt(k) != '\n') out.setCharAt(k, ' ');
                i = end;
            }
            return out.toString();
        }
    }

    /**
     * Runs javac so that what it has read of the JDK serves the next time too, which is most of the
     * work. The class for that is one of jdk.compiler's own, as jshell uses it; it is reached by
     * reflection, and without it everything only takes longer.
     */
    private interface Pool {
        <T> T run(JavaFileManager files, List<JavaFileObject> units, Function<JavacTask, T> work);

        static Pool create() {
            try {
                Class<?> type = Class.forName("com.sun.tools.javac.api.JavacTaskPool");
                Class<?> worker = Class.forName("com.sun.tools.javac.api.JavacTaskPool$Worker");
                Object pool = type.getConstructor(int.class).newInstance(1);
                Method getTask = type.getMethod("getTask", java.io.Writer.class, JavaFileManager.class, DiagnosticListener.class,
                    Iterable.class, Iterable.class, Iterable.class, worker);
                return new Shared(pool, getTask, worker);
            } catch (ReflectiveOperationException e) {
                return new Fresh();
            }
        }
    }

    private static final class Fresh implements Pool {
        @Override
        public <T> T run(JavaFileManager files, List<JavaFileObject> units, Function<JavacTask, T> work) {
            return work.apply((JavacTask) ToolProvider.getSystemJavaCompiler().getTask(null, files, d -> {}, OPTIONS, null, units));
        }
    }

    private record Shared(Object pool, Method getTask, Class<?> worker) implements Pool {
        @Override
        @SuppressWarnings("unchecked")
        public <T> T run(JavaFileManager files, List<JavaFileObject> units, Function<JavacTask, T> work) {
            InvocationHandler handler = (proxy, method, args) -> work.apply((JavacTask) args[0]);
            Object it = Proxy.newProxyInstance(Completer.class.getClassLoader(), new Class<?>[] {worker}, handler);
            DiagnosticListener<JavaFileObject> ignore = d -> {};
            try {
                return (T) getTask.invoke(pool, null, files, ignore, OPTIONS, null, units, it);
            } catch (InvocationTargetException e) {
                if (e.getCause() instanceof RuntimeException r) throw r;
                if (e.getCause() instanceof Error r) throw r;
                throw new IllegalStateException(e.getCause());
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
