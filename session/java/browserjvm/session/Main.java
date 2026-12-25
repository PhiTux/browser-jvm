package browserjvm.session;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * A JVM that stays up and carries out requests from web/session.js.
 *
 * Requests arrive on standard input and replies go to the file named by the
 * first argument, each as a big-endian u32 length and that much JSON:
 *
 *   request  { id, op, ... }
 *   reply    { id, result } or { id, error: { code, message, exception? } }
 *
 * The project's code runs on its own thread, one call at a time, so this
 * thread can answer while it runs. The second argument is a directory of
 * libraries, the third the project's directory, for resources.
 */
public final class Main {
    /** How long the project's threads get to end after an interrupt. */
    private static final long GRACE_MS = 200;
    /** And a JavaFX program, which has a stop method. */
    private static final long JAVAFX_MS = 1500;

    private final OutputStream control;
    private final List<File> libraries;
    private final File resources;
    private final PrintStream stdout = System.out, stderr = System.err;
    private final Compiler compiler = new Compiler();
    private final Values values = new Values();
    private final UserInput input = new UserInput();

    /** Every thread the project starts is in here, as is the one that runs it. */
    private final ThreadGroup projectThreads = new ThreadGroup("project");
    private final LinkedBlockingQueue<Runnable> jobs = new LinkedBlockingQueue<>();
    private final Thread runner = new Thread(projectThreads, () -> runAll(jobs), "main");
    private final LinkedBlockingQueue<Runnable> questions = new LinkedBlockingQueue<>();
    private final Thread answerer = new Thread(() -> runAll(questions), "completer");
    private Completer completer; // only used by the answerer
    private volatile boolean busy, stopping;
    private volatile boolean prepared; // JavaFX, for these classes
    private volatile ProjectLoader loader;
    private Recorder.Limits limits; // null: no recording

    private interface Job {
        Object run() throws Throwable;
    }

    /** What the project's code threw, as opposed to a failed request. */
    @SuppressWarnings("serial")
    private static final class Thrown extends Exception {
        Thrown(Throwable cause) {
            super(null, cause, false, false);
        }
    }

    private Main(OutputStream control, File libraries, File resources) {
        this.control = control;
        File[] jars = libraries.listFiles((dir, name) -> name.endsWith(".jar"));
        this.libraries = jars == null ? List.of() : Arrays.stream(jars).sorted().toList();
        this.resources = resources;
    }

    public static void main(String[] args) throws IOException {
        Main main = new Main(new FileOutputStream(args[0]), new File(args[1]), new File(args[2]));
        main.serve(new DataInputStream(new BufferedInputStream(new FileInputStream(FileDescriptor.in))));
    }

    private void serve(DataInputStream requests) throws IOException {
        load(Map.of());
        runner.setDaemon(true);
        runner.start();
        answerer.setDaemon(true);
        answerer.start();
        send(Map.of("event", "ready"));
        while (true) {
            byte[] frame;
            try {
                frame = new byte[requests.readInt()];
                requests.readFully(frame);
            } catch (EOFException e) {
                Runtime.getRuntime().halt(0);
                return;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> request = (Map<String, Object>) Json.parse(new String(frame, StandardCharsets.UTF_8));
            Object id = request.get("id");
            try {
                handle(id, request);
            } catch (Throwable t) {
                fail(id, t);
            }
        }
    }

    private void handle(Object id, Map<String, Object> q) throws Exception {
        switch ((String) q.get("op")) {
            case "compile" -> reply(id, compile(strings(q.get("sources")), q.get("options")));
            case "load" -> {
                idle();
                int threads = quiet();
                Map<String, byte[]> classes = new TreeMap<>();
                strings(q.get("classFiles")).forEach((name, data) -> classes.put(name, Base64.getDecoder().decode(data)));
                load(classes);
                reply(id, Map.of("threads", threads));
            }
            case "reset" -> {
                idle();
                int threads = quiet();
                load(loader.classes);
                reply(id, Map.of("threads", threads));
            }
            case "stop" -> reply(id, Map.of("threads", quiet()));
            case "record" -> {
                idle();
                int threads = quiet();
                limits = q.get("limits") instanceof Map<?, ?> l ? new Recorder.Limits(number(l, "steps"), number(l, "millis"),
                    number(l, "values"), number(l, "elements")) : null;
                load(loader.classes);
                reply(id, Map.of("threads", threads));
            }
            case "recording" -> reply(id, recorder().summary());
            case "step" -> reply(id, recorder().step(((Long) q.get("step")).intValue()));
            case "listClasses" -> {
                List<Object> classes = new ArrayList<>();
                for (String name : loader.classes.keySet()) classes.add(Describe.summary(find(name)));
                reply(id, classes);
            }
            case "describeClass" -> reply(id, Describe.full(find(q.get("class"))));
            case "construct" -> {
                Class<?> c = find(q.get("class"));
                List<?> args = (List<?>) q.get("args");
                Constructor<?> k = constructor(c, (String) q.get("signature"), args.size());
                Object[] converted = convert(args, k.getParameterTypes());
                run(id, () -> values.toHost(called(() -> k.newInstance(converted)), c));
            }
            case "invoke" -> {
                Object target = q.get("object") == null ? null : values.get(q.get("object"));
                Class<?> c = target == null ? find(q.get("class")) : target.getClass();
                List<?> args = (List<?>) q.get("args");
                if (target == null && Describe.isJavaFX(c) && isMain((String) q.get("method")) && !hasMain(c)) {
                    // What java does with such a class.
                    String[] converted = (String[]) convert(args, new Class<?>[] {String[].class})[0];
                    run(id, () -> values.toHost(called(() -> Class.forName("javafx.application.Application")
                        .getMethod("launch", Class.class, String[].class).invoke(null, c, converted)), void.class));
                    return;
                }
                Method m = method(c, (String) q.get("method"), args.size(), target == null);
                Object[] converted = convert(args, m.getParameterTypes());
                run(id, () -> values.toHost(called(() -> m.invoke(target, converted)), m.getReturnType()));
            }
            case "inspect" -> {
                Object object = values.get(q.get("object"));
                reply(id, inspect(object, ((Long) q.get("offset")).intValue(), ((Long) q.get("limit")).intValue()));
            }
            case "inspectClass" -> {
                // Reading a static field initializes the class.
                Class<?> c = find(q.get("class"));
                run(id, () -> {
                    List<Object> fields = new ArrayList<>();
                    addFields(fields, c, null);
                    return Map.of("type", c.getTypeName(), "fields", fields);
                });
            }
            case "release" -> reply(id, values.release(((Long) q.get("object")).intValue()));
            // On a thread of its own: it may take a while, and the project may be running.
            case "complete", "parameters" -> questions.add(() -> {
                try {
                    if (completer == null) completer = new Completer(libraries);
                    Map<String, String> sources = strings(q.get("sources"));
                    String file = (String) q.get("file");
                    int offset = ((Long) q.get("offset")).intValue();
                    if (!sources.containsKey(file) || offset < 0 || offset > sources.get(file).length()) {
                        throw Failure.badArgument("no such place in the sources");
                    }
                    reply(id, q.get("op").equals("complete") ? completer.complete(sources, file, offset)
                        : completer.parameters(sources, file, offset));
                } catch (Throwable t) {
                    fail(id, t);
                }
            });
            case "input" -> {
                input.push(Base64.getDecoder().decode((String) q.get("data")));
                reply(id, null);
            }
            case "endInput" -> {
                input.end();
                reply(id, null);
            }
            default -> throw Failure.badArgument("no such operation: " + q.get("op"));
        }
    }

    private static int number(Map<?, ?> map, String name) {
        return ((Long) map.get(name)).intValue();
    }

    private Recorder recorder() throws Failure {
        if (loader.recorder == null) throw Failure.badArgument("recording is off");
        return loader.recorder;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> strings(Object map) {
        return (Map<String, String>) map;
    }

    // ---- classes -----------------------------------------------------------

    @SuppressWarnings("unchecked")
    private Object compile(Map<String, String> sources, Object options) throws Exception {
        idle();
        Compiler.Result result = compiler.compile(sources, libraries, (List<String>) options);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", result.success());
        out.put("diagnostics", result.diagnostics());
        if (result.success()) {
            out.put("threads", quiet());
            load(result.classes());
            Map<String, Object> files = new LinkedHashMap<>();
            result.classes().forEach((name, bytes) -> files.put(name, Base64.getEncoder().encodeToString(bytes)));
            out.put("classFiles", files);
        }
        return out;
    }

    /** Starts over with these classes: objects and static state are gone. */
    private void load(Map<String, byte[]> classes) throws IOException {
        values.clear();
        ProjectLoader old = loader;
        List<File> path = new ArrayList<>(libraries);
        path.add(resources);
        loader = new ProjectLoader(classes, path, limits);
        runner.setContextClassLoader(loader);
        prepared = false;
        System.setIn(input);
        System.setOut(counted(stdout, 1));
        System.setErr(counted(stderr, 2));
        input.clear();
        if (old != null) old.close();
    }

    /** So that a recording can tell what had been printed at each step. */
    private PrintStream counted(PrintStream stream, int fd) {
        Recorder recorder = loader.recorder;
        if (recorder == null) return stream;
        return new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                stream.write(b);
                recorder.printed(fd, 1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
                stream.write(bytes, offset, length);
                stream.flush();
                recorder.printed(fd, length);
            }

            @Override
            public void flush() {
                stream.flush();
            }
        }, true, stream.charset());
    }

    private Class<?> find(Object name) throws Failure {
        try {
            return Class.forName((String) name, false, loader);
        } catch (ClassNotFoundException e) {
            throw new Failure("no-such-class", "no class " + name);
        }
    }

    /** By signature, "Name(int,java.lang.String)", or if null by argument count. */
    private static Constructor<?> constructor(Class<?> c, String signature, int count) throws Failure {
        if (Modifier.isAbstract(c.getModifiers())) throw Failure.badArgument(c.getTypeName() + " is abstract");
        if (c.isEnum()) throw Failure.badArgument(c.getTypeName() + " is an enum");
        Constructor<?> found = null;
        for (Constructor<?> k : c.getDeclaredConstructors()) {
            if (k.isSynthetic()) continue;
            if (signature != null ? !Describe.signature(k, c.getSimpleName()).equals(signature)
                : k.getParameterCount() != count) continue;
            if (found != null) throw Failure.badArgument("more than one constructor with " + count + " parameters: give its signature");
            found = k;
        }
        if (found == null || !found.trySetAccessible()) {
            throw new Failure("no-such-member", "no constructor " + (signature != null ? signature
                : "with " + count + " parameters") + " in " + c.getTypeName());
        }
        return found;
    }

    /** By signature, "name(int,java.lang.String)", or by name and argument count. */
    private static Method method(Class<?> c, String wanted, int count, boolean isStatic) throws Failure {
        boolean exact = wanted.indexOf('(') >= 0;
        Set<Class<?>> types = new LinkedHashSet<>();
        for (Class<?> s = c; s != null; s = s.getSuperclass()) types.add(s);
        for (Class<?> s = c; s != null; s = s.getSuperclass()) addInterfaces(types, s);
        if (c.isInterface()) types.add(Object.class);
        // The nearest declaration of each signature that can be called.
        Map<String, Method> found = new LinkedHashMap<>();
        for (Class<?> type : types) {
            for (Method m : type.getDeclaredMethods()) {
                if (m.isSynthetic() || isStatic && !Modifier.isStatic(m.getModifiers())) continue;
                String signature = Describe.signature(m, m.getName());
                if (exact ? !signature.equals(wanted) : !m.getName().equals(wanted) || m.getParameterCount() != count) continue;
                if (!found.containsKey(signature) && m.trySetAccessible()) found.put(signature, m);
            }
        }
        if (found.isEmpty()) {
            throw new Failure("no-such-member", "no " + (isStatic ? "static " : "") + "method " + wanted
                + (exact ? "" : " with " + count + " parameters") + " in " + c.getTypeName());
        }
        if (found.size() > 1) throw Failure.badArgument("more than one method fits " + wanted + ": " + String.join(", ", found.keySet()));
        return found.values().iterator().next();
    }

    private static boolean isMain(String method) {
        return method.equals("main") || method.equals("main(java.lang.String[])");
    }

    private static boolean hasMain(Class<?> c) {
        for (Class<?> s = c; s != null; s = s.getSuperclass()) {
            for (Method m : s.getDeclaredMethods()) {
                if (m.getName().equals("main") && Modifier.isStatic(m.getModifiers())) return true;
            }
        }
        return false;
    }

    private static void addInterfaces(Set<Class<?>> types, Class<?> c) {
        for (Class<?> i : c.getInterfaces()) {
            types.add(i);
            addInterfaces(types, i);
        }
    }

    private Object[] convert(List<?> args, Class<?>[] types) throws Failure {
        if (args.size() != types.length) {
            throw Failure.badArgument("expected " + types.length + " arguments, got " + args.size());
        }
        Object[] out = new Object[types.length];
        for (int i = 0; i < out.length; i++) out[i] = values.fromHost(args.get(i), types[i]);
        return out;
    }

    // ---- inspection --------------------------------------------------------

    private Object inspect(Object object, int offset, int limit) throws Failure {
        Map<String, Object> out = values.toHost(object, object.getClass());
        if (object.getClass().isArray()) {
            Class<?> element = object.getClass().getComponentType();
            if (offset < 0 || limit < 0) throw Failure.badArgument("negative offset or limit");
            List<Object> elements = new ArrayList<>();
            int length = Array.getLength(object);
            for (int i = offset; i < length && elements.size() < limit; i++) {
                elements.add(values.toHost(Array.get(object, i), element));
            }
            out.put("offset", offset);
            out.put("elements", elements);
            return out;
        }
        List<Object> fields = new ArrayList<>();
        for (Class<?> c = object.getClass(); c != null; c = c.getSuperclass()) addFields(fields, c, object);
        out.put("fields", fields);
        return out;
    }

    /** The fields c declares: the object's, or without one the static ones. */
    private void addFields(List<Object> fields, Class<?> c, Object object) {
        for (Field f : c.getDeclaredFields()) {
            boolean isStatic = Modifier.isStatic(f.getModifiers());
            if (f.isSynthetic() || object == null && !isStatic) continue;
            Map<String, Object> field = Describe.field(f);
            field.put("declaringClass", c.getTypeName());
            // The JDK keeps some of its own fields to itself.
            Map<String, Object> value = null;
            try {
                if (f.trySetAccessible()) value = values.toHost(f.get(object), f.getType());
            } catch (IllegalAccessException e) {
                // Left null.
            }
            field.put("value", value);
            fields.add(field);
        }
    }

    // ---- running the project's code -----------------------------------------

    private void idle() throws Failure {
        if (busy) throw new Failure("busy", "the project is still running");
    }

    private void run(Object id, Job job) throws Failure {
        idle();
        busy = true;
        input.begin();
        stopping = false;
        jobs.add(() -> {
            Object result = null;
            Throwable thrown = null;
            try {
                if (!prepared) {
                    prepared = true;
                    JavaFX.prepare(loader.classes.values());
                }
                Recorder recorder = loader.recorder;
                if (recorder != null) recorder.begin();
                try {
                    result = job.run();
                } finally {
                    if (recorder != null) recorder.finish();
                }
            } catch (Throwable t) {
                thrown = t;
            }
            boolean stopped = stopping;
            Thread.interrupted();
            String message;
            try {
                message = stopped ? error(id, new Failure("stopped", "stopped"))
                    : thrown != null ? error(id, thrown) : result(id, result);
            } catch (Throwable t) {
                message = error(id, new Failure("error", t.toString()));
            }
            busy = false;
            sendText(message);
        });
    }

    private static void runAll(LinkedBlockingQueue<Runnable> jobs) {
        while (true) {
            try {
                jobs.take().run();
            } catch (InterruptedException e) {
                // Meant for a call that had just ended.
            }
        }
    }

    private static Object called(Job call) throws Throwable {
        try {
            return call.run();
        } catch (InvocationTargetException e) {
            throw new Thrown(e.getCause());
        } catch (LinkageError e) { // class initialization, or a class missing
            throw new Thrown(e);
        }
    }

    /**
     * Closes the project's windows, interrupts its threads and waits for them to end. Returns how
     * many did not: only ending the JVM stops those.
     */
    private int quiet() {
        if (busy) {
            stopping = true;
            if (loader.recorder != null) loader.recorder.interrupt();
        }
        Thread javafx = Windows.close(GRACE_MS);
        int left;
        long end = System.nanoTime() + (javafx != null ? JAVAFX_MS : GRACE_MS) * 1_000_000;
        while ((left = running(javafx)) > 0 && System.nanoTime() < end) {
            // Again each time: AWT starts another event thread if events are left.
            for (Thread t : threads(javafx)) t.interrupt();
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                break;
            }
        }
        return left;
    }

    private int running(Thread javafx) {
        int count = busy || javafx != null && javafx.isAlive() ? 1 : 0;
        for (Thread t : threads(javafx)) if (t != runner && !t.getName().equals(Windows.JAVAFX_THREAD)) count++;
        return count;
    }

    /**
     * The project's threads. JavaFX's own are among them if a thread of the
     * project started them, but they serve the next one too; its event thread
     * only counts as long as something waits for it.
     */
    private List<Thread> threads(Thread javafx) {
        Thread[] threads = new Thread[projectThreads.activeCount() + 16];
        int n = projectThreads.enumerate(threads);
        List<Thread> out = new ArrayList<>();
        for (Thread t : Arrays.asList(threads).subList(0, n)) {
            if (t.getName().equals(Windows.JAVAFX_THREAD) ? javafx != null && javafx.isAlive() : !isIdlePool(t)) out.add(t);
        }
        return out;
    }

    /** A thread of javafx.concurrent.Service that has nothing to do. It ends a second later. */
    private static boolean isIdlePool(Thread t) {
        ThreadGroup group = t.getThreadGroup();
        return group != null && group.getName().equals("javafx concurrent thread pool")
            && Arrays.stream(t.getStackTrace()).anyMatch((f) -> f.getMethodName().equals("getTask"));
    }

    // ---- replies -------------------------------------------------------------

    private void reply(Object id, Object result) {
        sendText(result(id, result));
    }

    private void fail(Object id, Throwable t) {
        sendText(error(id, t));
    }

    private static String result(Object id, Object result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("result", result);
        return Json.write(out);
    }

    private static String error(Object id, Throwable t) {
        Map<String, Object> error = new LinkedHashMap<>();
        if (t instanceof Failure f) {
            error.put("code", f.code);
            error.put("message", f.getMessage());
        } else if (t instanceof Thrown thrown) {
            error.put("code", "exception");
            error.put("message", thrown.getCause().toString());
            error.put("exception", describe(thrown.getCause()));
        } else {
            error.put("code", "error");
            error.put("message", t.toString());
        }
        return Json.write(Map.of("id", id, "error", error));
    }

    private static Map<String, Object> describe(Throwable t) {
        // Without the frames of this class and of reflection below the project's.
        Set<Throwable> seen = new LinkedHashSet<>();
        for (Throwable c = t; c != null && seen.add(c); c = c.getCause()) {
            StackTraceElement[] trace = c.getStackTrace();
            int n = trace.length;
            for (int i = n - 1; i >= 0 && isOurs(trace[i].getClassName()); i--) n = i;
            c.setStackTrace(Arrays.copyOf(trace, n));
        }
        StringWriter text = new StringWriter();
        t.printStackTrace(new PrintWriter(text, true));
        List<Object> frames = new ArrayList<>();
        for (StackTraceElement e : t.getStackTrace()) {
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("class", e.getClassName());
            frame.put("method", e.getMethodName());
            frame.put("file", e.getFileName());
            frame.put("line", e.getLineNumber() > 0 ? e.getLineNumber() : null);
            frames.add(frame);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", t.getClass().getTypeName());
        out.put("message", t.getMessage());
        out.put("frames", frames);
        out.put("trace", text.toString());
        return out;
    }

    private static boolean isOurs(String className) {
        return className.startsWith("browserjvm.session.") || className.startsWith("jdk.internal.reflect.")
            || className.startsWith("java.lang.reflect.") || className.startsWith("java.lang.invoke.")
            || className.equals("java.lang.Thread");
    }

    private void send(Object message) {
        sendText(Json.write(message));
    }

    private void sendText(String message) {
        // What the project printed comes before the reply.
        stdout.flush();
        stderr.flush();
        byte[] json = message.getBytes(StandardCharsets.UTF_8);
        byte[] frame = ByteBuffer.allocate(4 + json.length).putInt(json.length).put(json).array();
        synchronized (control) {
            try {
                control.write(frame);
            } catch (IOException e) {
                Runtime.getRuntime().halt(1);
            }
        }
    }
}
