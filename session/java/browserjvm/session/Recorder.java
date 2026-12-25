package browserjvm.session;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Records a run of the project line by line, to go back and forth in it later.
 *
 * Before each line, the instrumented classes hand over the variables of their
 * method. The recorder follows what those of all active methods and the static
 * fields refer to, compares it with what it saw last, and notes the changes.
 * One thread is recorded, the one that a call runs on.
 *
 * The project's classes call the static members, so they are public. There is
 * one recording at a time.
 */
public final class Recorder {
    /** Whether a run is being recorded. The classes look before each line. */
    public static boolean on;
    private static Recorder current;
    /** Whether the thread that runs the call is to end at its next line. */
    private static boolean ending;

    /** Ends the project's code. Nothing is wrong with it. */
    private static final class Stop extends Error {
        private static final long serialVersionUID = 1;

        Stop() {
            super("stopped", null, false, false);
        }
    }

    record Limits(int steps, long millis, int values, int elements) {}

    private record Method(String className, String name, String file) {}
    private record Site(int method, int line, String[] names, String[] types) {}

    /** One call of a method. While it runs, its caller stays at the same step. */
    private static final class Frame {
        final int method, callerStep;
        final Frame caller;
        Object[] variables = {};
        int lastStep = -1;

        Frame(int method, Frame caller) {
            this.method = method;
            this.caller = caller;
            callerStep = caller == null ? -1 : caller.lastStep;
        }
    }

    private record Step(int site, Frame frame, int before, Object[] values, int out, int err) {}

    private enum Kind { ARRAY, OBJECT, LIST, MAP, TEXT, STATICS, OTHER }

    /** An object of the project: what was in it at first, and each change. */
    private static final class Obj {
        final int id;
        final Kind kind;
        final String type;
        final Field[] fields;
        Object target;
        int seen = -1;       // the step that last looked at it
        Object shadow;       // what was in it then: Object[] or a primitive array
        int length;          // and how much
        int firstStep, firstLength;
        Object[] first;
        int changes;
        int[] steps = {}, places = {}; // place -1: the length
        Object[] values = {};

        Obj(int id, Kind kind, String type, Object target, Field[] fields) {
            this.id = id;
            this.kind = kind;
            this.type = type;
            this.target = target;
            this.fields = fields;
        }

        void change(int step, int place, Object value) {
            if (changes == steps.length) {
                int n = Math.max(4, changes * 2);
                steps = Arrays.copyOf(steps, n);
                places = Arrays.copyOf(places, n);
                values = Arrays.copyOf(values, n);
            }
            steps[changes] = step;
            places[changes] = place;
            values[changes++] = value;
        }
    }

    // What the classes contain. Kept as long as they are loaded.
    private final Limits limits;
    private final ClassLoader loader;
    private final List<Method> methods = new ArrayList<>();
    private final List<Site> sites = new ArrayList<>();
    private final Map<Class<?>, Field[]> fields = new HashMap<>();

    // The run.
    private Thread thread;
    private String end;
    private boolean inside;
    private Frame[] stack = new Frame[64];
    private int depth;
    private final List<Step> steps = new ArrayList<>();
    private final Map<Object, Obj> objects = new IdentityHashMap<>();
    private final List<Obj> all = new ArrayList<>();
    private final Map<String, Obj> statics = new LinkedHashMap<>();
    private final ArrayDeque<Obj> work = new ArrayDeque<>();
    private long nanos;
    private int stored;
    private volatile int out, err;

    Recorder(Limits limits, ClassLoader loader) {
        this.limits = limits;
        this.loader = loader;
    }

    synchronized int addMethod(String className, String name, String file) {
        methods.add(new Method(className, name, file));
        return methods.size() - 1;
    }

    synchronized int addSite(int method, int line, String[] names, String[] types) {
        sites.add(new Site(method, line, names, types));
        return sites.size() - 1;
    }

    /** The calling thread is about to run the project's code. */
    synchronized void begin() {
        steps.clear();
        all.clear();
        statics.clear();
        depth = stored = out = err = 0;
        nanos = 0;
        end = null;
        thread = Thread.currentThread();
        ending = false;
        current = this;
        on = true;
    }

    /** It has done so. */
    synchronized void finish() {
        if (end == null) stop("finished");
        ending = on = false;
        thread = null;
    }

    /**
     * Ends the call at its next line, also if it is no longer recorded. So an
     * endless loop does not cost the JVM, and what was recorded stays.
     */
    synchronized void interrupt() {
        if (thread != null) ending = on = true;
    }

    private void stop(String why) {
        on = false;
        end = why;
        // Only what was recorded has to stay.
        for (Obj o : all) {
            o.target = null;
            o.shadow = null;
        }
        objects.clear();
        work.clear();
        for (Step s : steps) s.frame.variables = null;
        Arrays.fill(stack, null);
        depth = 0;
    }

    void printed(int fd, int bytes) {
        if (fd == 1) out += bytes;
        else err += bytes;
    }

    // ---- called by the project's classes --------------------------------------

    /** A method begins. Gives what it has to pass to line. */
    public static int enter(int method) {
        return on && !ending ? current.entered(method) : 0;
    }

    /** A line is about to run. */
    public static void line(int site, int depth, Object[] values) {
        if (ending && Thread.currentThread() == current.thread && !current.inside) throw new Stop();
        if (on && depth > 0) current.reached(site, depth, values);
    }

    /** A method returns. After an exception, the next line that runs tells. */
    public static void leave(int depth) {
        if (on && !ending && depth > 0) current.left(depth);
    }

    private void left(int at) {
        if (Thread.currentThread() != thread || inside) return;
        while (depth >= at) stack[--depth] = null;
    }

    private int entered(int method) {
        // Inside: a class of the project may be in a collection of the library.
        if (Thread.currentThread() != thread || inside) return 0;
        if (depth == stack.length) stack = Arrays.copyOf(stack, 2 * depth);
        stack[depth] = new Frame(method, depth == 0 ? null : stack[depth - 1]);
        return ++depth;
    }

    private synchronized void reached(int site, int at, Object[] values) {
        if (!on || ending || Thread.currentThread() != thread || inside) return;
        inside = true;
        long start = System.nanoTime();
        try {
            while (depth > at) stack[--depth] = null; // they have ended
            Frame frame = stack[at - 1];
            int step = steps.size();
            frame.variables = values;
            Object[] encoded = new Object[values.length];
            for (int i = 0; i < values.length; i++) encoded[i] = encode(values[i], step);
            addStatics(frame.method);
            look(step);
            steps.add(new Step(site, frame, frame.lastStep, encoded, out, err));
            frame.lastStep = step;
            stored += 8 + values.length;
        } finally {
            inside = false;
            nanos += System.nanoTime() - start;
        }
        if (steps.size() >= limits.steps) stop("steps");
        else if (nanos > limits.millis * 1_000_000) stop("time");
        else if (stored > limits.values) stop("values");
    }

    // ---- looking at the objects -------------------------------------------------

    private void addStatics(int method) {
        String name = methods.get(method).className;
        if (statics.containsKey(name)) return;
        statics.put(name, null);
        try {
            // It runs, so this does not initialize it.
            Class<?> c = Class.forName(name, false, loader);
            Field[] own = Arrays.stream(c.getDeclaredFields()).filter((f) -> Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()
                && !(Modifier.isFinal(f.getModifiers()) && (f.getType().isPrimitive() || f.getType() == String.class))
                && f.trySetAccessible()).toArray(Field[]::new);
            if (own.length > 0) statics.put(name, add(new Obj(all.size(), Kind.STATICS, name, c, own)));
        } catch (ClassNotFoundException | LinkageError e) {
            // Without its static fields.
        }
    }

    private Obj add(Obj o) {
        all.add(o);
        return o;
    }

    /** A value for the recording: null, a String, a box, or an Obj, which is to be looked at. */
    private Object encode(Object value, int step) {
        if (value == null || value instanceof String || value instanceof Integer || value instanceof Boolean
            || value instanceof Double || value instanceof Character || value instanceof Long || value instanceof Float
            || value instanceof Byte || value instanceof Short) return value;
        Obj o = objects.get(value);
        if (o == null) objects.put(value, o = add(describe(value)));
        visit(o, step);
        return o;
    }

    private void visit(Obj o, int step) {
        if (o.seen == step) return;
        o.seen = step;
        work.add(o);
    }

    private Obj describe(Object value) {
        Class<?> c = value.getClass();
        int id = all.size();
        if (c.isArray()) return new Obj(id, Kind.ARRAY, c.getTypeName(), value, null);
        if (value instanceof Enum<?>) return new Obj(id, Kind.TEXT, c.getTypeName(), value, null);
        if (c.isHidden()) return new Obj(id, Kind.OTHER, "lambda", value, null);
        String name = c.getName();
        if (c.getClassLoader() == loader) return new Obj(id, Kind.OBJECT, name, value, fields.computeIfAbsent(c, this::fieldsOf));
        if (name.startsWith("java.util.")) {
            if (value instanceof Collection<?>) return new Obj(id, Kind.LIST, name, value, null);
            if (value instanceof Map<?, ?>) return new Obj(id, Kind.MAP, name, value, null);
        }
        boolean text = value instanceof CharSequence || value instanceof Number || value instanceof Class<?>
            || name.startsWith("java.time.") || name.startsWith("java.util.Optional") || name.equals("java.util.UUID");
        return new Obj(id, text && name.startsWith("java.") ? Kind.TEXT : Kind.OTHER, name, value, null);
    }

    private Field[] fieldsOf(Class<?> type) {
        List<Field> found = new ArrayList<>();
        for (Class<?> c = type; c != null && c.getClassLoader() == loader; c = c.getSuperclass()) {
            List<Field> own = new ArrayList<>();
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic() && f.trySetAccessible()) own.add(f);
            }
            found.addAll(0, own);
        }
        return found.toArray(Field[]::new);
    }

    private void look(int step) {
        for (int i = 0; i < depth; i++) {
            for (Object v : stack[i].variables) if (v != null) encode(v, step);
        }
        for (Obj o : statics.values()) if (o != null) visit(o, step);
        for (Obj o; (o = work.poll()) != null; ) {
            try {
                refresh(o, step);
            } catch (RuntimeException e) {
                // Another thread is changing it. The next step looks again.
            }
        }
    }

    private void refresh(Obj o, int step) {
        Object now;
        int length;
        switch (o.kind) {
            case ARRAY -> {
                now = o.target;
                length = Array.getLength(now);
            }
            case OBJECT, STATICS -> {
                Object[] values = new Object[length = o.fields.length];
                Object object = o.kind == Kind.STATICS ? null : o.target;
                try {
                    for (int i = 0; i < length; i++) values[i] = o.fields[i].get(object);
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
                now = values;
            }
            case LIST -> now = ((Collection<?>) o.target).toArray();
            case MAP -> {
                List<Object> entries = new ArrayList<>();
                ((Map<?, ?>) o.target).forEach((k, v) -> {
                    entries.add(k);
                    entries.add(v);
                });
                now = entries.toArray();
            }
            case TEXT -> {
                if (o.shadow != null && (o.target instanceof Enum<?> || o.target instanceof Class<?>)) return;
                now = new Object[] {o.target instanceof Enum<?> e ? e.name() : o.target.toString()};
            }
            default -> now = new Object[0];
        }
        length = Array.getLength(now);
        int count = Math.min(length, limits.elements);
        if (o.shadow == null) {
            o.firstStep = step;
            o.firstLength = o.length = length;
            o.shadow = copy(now, count);
            o.first = new Object[count];
            for (int i = 0; i < count; i++) {
                Object value = now instanceof Object[] values ? values[i] : Array.get(now, i);
                o.first[i] = encode(value, step);
            }
            stored += 8 + count;
            return;
        }
        if (length != o.length) {
            o.change(step, -1, length);
            o.length = length;
            stored += 2;
        }
        if (Array.getLength(o.shadow) < count) o.shadow = copy(o.shadow, count);
        if (now instanceof Object[] values) {
            Object[] shadow = (Object[]) o.shadow;
            for (int i = 0; i < count; i++) {
                Object value = values[i];
                if (value == null && shadow[i] == null) continue;
                Object encoded = encode(value, step);
                if (value == shadow[i] || encoded == value && value != null && value.equals(shadow[i])) continue;
                shadow[i] = value;
                o.change(step, i, encoded);
                stored += 2;
            }
        } else {
            for (int i = 0; (i = mismatch(now, o.shadow, i, count)) < count; i++) {
                Object value = Array.get(now, i);
                Array.set(o.shadow, i, value);
                o.change(step, i, value);
                stored += 2;
            }
        }
    }

    private static Object copy(Object array, int count) {
        Object copy = Array.newInstance(array instanceof Object[] ? Object.class : array.getClass().getComponentType(), count);
        System.arraycopy(array, 0, copy, 0, Math.min(count, Array.getLength(array)));
        return copy;
    }

    private static int mismatch(Object a, Object b, int from, int to) {
        int at = switch (a) {
            case int[] x -> Arrays.mismatch(x, from, to, (int[]) b, from, to);
            case double[] x -> Arrays.mismatch(x, from, to, (double[]) b, from, to);
            case char[] x -> Arrays.mismatch(x, from, to, (char[]) b, from, to);
            case boolean[] x -> Arrays.mismatch(x, from, to, (boolean[]) b, from, to);
            case long[] x -> Arrays.mismatch(x, from, to, (long[]) b, from, to);
            case byte[] x -> Arrays.mismatch(x, from, to, (byte[]) b, from, to);
            case float[] x -> Arrays.mismatch(x, from, to, (float[]) b, from, to);
            case short[] x -> Arrays.mismatch(x, from, to, (short[]) b, from, to);
            default -> throw new IllegalArgumentException();
        };
        return at < 0 ? to : from + at;
    }

    // ---- for the host -------------------------------------------------------------

    /**
     * { steps, end, millis, files, file, line, depth }: the last three with
     * one number for each step, file as an index into files.
     */
    synchronized Map<String, Object> summary() {
        List<Object> files = new ArrayList<>();
        List<Object> file = new ArrayList<>(), line = new ArrayList<>(), depths = new ArrayList<>();
        Map<Frame, Integer> known = new IdentityHashMap<>();
        for (Step s : steps) {
            Site site = sites.get(s.site);
            String name = methods.get(site.method).file;
            int index = files.indexOf(name);
            if (index < 0) {
                index = files.size();
                files.add(name);
            }
            file.add(index);
            line.add(site.line);
            Frame f = s.frame;
            Integer d = known.get(f);
            if (d == null) known.put(f, d = f.caller == null ? 1 : known.getOrDefault(f.caller, 0) + 1);
            depths.add(d);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("steps", steps.size());
        result.put("end", end);
        result.put("millis", nanos / 1_000_000);
        result.put("files", files);
        result.put("file", file);
        result.put("line", line);
        result.put("depth", depths);
        return result;
    }

    /** What there was before a step ran. */
    synchronized Map<String, Object> step(int n) throws Failure {
        if (n < 0 || n >= steps.size()) throw Failure.badArgument("no step " + n);
        Step step = steps.get(n);
        Map<Integer, Object> seen = new LinkedHashMap<>();
        ArrayDeque<Obj> todo = new ArrayDeque<>();
        List<Object> frames = new ArrayList<>();
        Frame frame = step.frame;
        for (int at = n; frame != null; at = frame.callerStep, frame = frame.caller) {
            // A caller without a line yet: it is the call of super() that led here.
            if (at < 0) continue;
            Step s = steps.get(at);
            Site site = sites.get(s.site);
            Method m = methods.get(site.method);
            Step before = s.before < 0 ? null : steps.get(s.before);
            List<Object> variables = new ArrayList<>();
            for (int i = 0; i < s.values.length; i++) {
                Map<String, Object> v = variable(site.names[i], site.types[i], s.values[i], todo);
                if (at == n) v.put("changed", before == null || changed(before, site.names[i], s.values[i]));
                variables.add(v);
            }
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("class", m.className);
            f.put("method", m.name);
            f.put("file", m.file);
            f.put("line", site.line);
            f.put("variables", variables);
            frames.add(f);
        }
        List<Object> classes = new ArrayList<>();
        for (Obj o : statics.values()) {
            if (o == null || o.first == null || o.firstStep > n) continue;
            Map<String, Object> c = contents(o, n, todo);
            classes.add(c);
        }
        for (Obj o; (o = todo.poll()) != null; ) {
            if (!seen.containsKey(o.id)) {
                seen.put(o.id, null);
                seen.put(o.id, contents(o, n, todo));
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("step", n);
        result.put("frames", frames);
        result.put("statics", classes);
        Map<String, Object> byId = new LinkedHashMap<>();
        seen.forEach((id, o) -> byId.put(id.toString(), o));
        result.put("objects", byId);
        result.put("output", List.of(step.out, step.err));
        return result;
    }

    private boolean changed(Step before, String name, Object value) {
        String[] names = sites.get(before.site).names;
        for (int i = 0; i < names.length; i++) {
            if (names[i].equals(name)) return !(value == null ? before.values[i] == null : value.equals(before.values[i]));
        }
        return true;
    }

    private Map<String, Object> contents(Obj o, int n, ArrayDeque<Obj> todo) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", o.type);
        result.put("kind", o.kind.name().toLowerCase(java.util.Locale.ROOT));
        if (o.first == null || o.kind == Kind.OTHER) return result;
        Object[] values = o.first.clone();
        int length = o.firstLength;
        List<Object> places = new ArrayList<>();
        for (int i = 0; i < o.changes && o.steps[i] <= n; i++) {
            int place = o.places[i];
            if (place < 0) length = (Integer) o.values[i];
            else {
                if (place >= values.length) values = Arrays.copyOf(values, Math.max(place + 1, 2 * values.length));
                values[place] = o.values[i];
                if (o.steps[i] == n) places.add(place);
            }
        }
        int count = Math.min(length, limits.elements);
        if (values.length < count) values = Arrays.copyOf(values, count);
        if (o.kind == Kind.TEXT) {
            result.put("text", values[0]);
        } else if (o.fields != null) {
            List<Object> list = new ArrayList<>();
            for (int i = 0; i < o.fields.length; i++) {
                Map<String, Object> v = variable(o.fields[i].getName(), o.fields[i].getType().getSimpleName(), values[i], todo);
                v.put("changed", places.contains(i));
                list.add(v);
            }
            result.put("fields", list);
        } else {
            List<Object> list = new ArrayList<>();
            for (int i = 0; i < count; i++) list.add(value(values[i], todo));
            result.put("length", o.kind == Kind.MAP ? length / 2 : length);
            result.put("elements", list); // of a map: key, value, key, ...
            result.put("changed", places);
        }
        return result;
    }

    private static Map<String, Object> variable(String name, String type, Object value, ArrayDeque<Obj> todo) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("declared", type);
        out.putAll(value(value, todo));
        return out;
    }

    /** { type, value }, as Values.toHost has it, or { id } for one of the step's objects. */
    private static Map<String, Object> value(Object value, ArrayDeque<Obj> todo) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (value != null && !(value instanceof Obj)) out.put("type", value.getClass().getName());
        switch (value) {
            case Obj o -> {
                todo.add(o);
                out.put("id", o.id);
            }
            case Long n -> out.put("value", n.toString());
            case Double d when !Double.isFinite(d) -> out.put("value", d.toString());
            case Float f when !Float.isFinite(f) -> out.put("value", f.toString());
            case Character c -> out.put("value", c.toString());
            case null, default -> out.put("value", value);
        }
        return out;
    }
}
