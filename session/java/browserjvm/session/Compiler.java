package browserjvm.session;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/** javac, from sources in memory to class files in memory. */
final class Compiler {
    record Result(boolean success, List<Object> diagnostics, Map<String, byte[]> classes) {}

    private final JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
    // Kept between compilations: it has indexed the JDK's modules.
    private final StandardJavaFileManager files =
        javac.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8);

    /** sources: path to text. path: the libraries. */
    Result compile(Map<String, String> sources, List<File> path, List<String> options) throws IOException, Failure {
        files.setLocation(StandardLocation.CLASS_PATH, path);
        List<Source> units = new ArrayList<>();
        sources.forEach((name, text) -> units.add(new Source(name, text)));
        // -parameters and -g: names for describeClass and lines for traces.
        List<String> args = new ArrayList<>(List.of("-g", "-parameters", "-proc:none"));
        args.addAll(options);

        DiagnosticCollector<JavaFileObject> found = new DiagnosticCollector<>();
        Output output = new Output(files);
        boolean success;
        try {
            success = units.isEmpty() || javac.getTask(null, output, found, args, null, units).call();
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw Failure.badArgument(e.getMessage());
        }

        List<Object> diagnostics = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> d : found.getDiagnostics()) diagnostics.add(describe(d));
        Map<String, byte[]> classes = new TreeMap<>();
        output.classes.forEach((name, bytes) -> classes.put(name, bytes.toByteArray()));
        return new Result(success, diagnostics, classes);
    }

    private static Map<String, Object> describe(Diagnostic<? extends JavaFileObject> d) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", switch (d.getKind()) {
            case ERROR -> "error";
            case WARNING, MANDATORY_WARNING -> "warning";
            default -> "note";
        });
        out.put("file", d.getSource() instanceof Source s ? s.path : null);
        boolean placed = d.getPosition() != Diagnostic.NOPOS;
        out.put("line", placed ? d.getLineNumber() : null);
        out.put("column", placed ? d.getColumnNumber() : null);
        out.put("start", placed ? d.getStartPosition() : null);
        out.put("end", placed ? d.getEndPosition() : null);
        out.put("code", d.getCode());
        out.put("message", d.getMessage(Locale.ENGLISH));
        return out;
    }

    private static final class Source extends SimpleJavaFileObject {
        final String path;
        private final String text;

        Source(String path, String text) {
            super(uri(path), Kind.SOURCE);
            this.path = path;
            this.text = text;
        }

        private static URI uri(String path) {
            try {
                return new URI("string", null, "/" + path, null);
            } catch (java.net.URISyntaxException e) {
                throw new IllegalArgumentException(e);
            }
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return text;
        }
    }

    private static final class Output extends ForwardingJavaFileManager<JavaFileManager> {
        final Map<String, ByteArrayOutputStream> classes = new LinkedHashMap<>();

        Output(JavaFileManager files) {
            super(files);
        }

        @Override
        public JavaFileObject getJavaFileForOutput(Location location, String name, JavaFileObject.Kind kind, FileObject sibling) {
            return new SimpleJavaFileObject(URI.create("memory:/" + name.replace('.', '/') + kind.extension), kind) {
                @Override
                public OutputStream openOutputStream() {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    classes.put(name, bytes);
                    return bytes;
                }
            };
        }
    }
}
