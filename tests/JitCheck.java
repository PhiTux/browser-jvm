import java.lang.invoke.*;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/**
 * Prints what a lot of small methods give. jit_test.js runs it with the
 * interpreter alone and with compiled code, and compares the output.
 */
public class JitCheck {
    static final int ROUNDS = 60;
    static long hash;

    static void mix(long v) { hash = hash * 1000003 + v; }
    static void mix(double v) { mix(Double.doubleToLongBits(v)); }
    static void mix(Object v) { mix(v == null ? 7 : v.toString().hashCode()); }

    static final int[] INTS = { 0, 1, -1, 2, -2, 7, 31, 32, 33, 255, -128, 65535, 1 << 30, Integer.MAX_VALUE, Integer.MIN_VALUE, 123456789 };
    static final long[] LONGS = { 0, 1, -1, 5, 63, 64, 1L << 32, -(1L << 33), Long.MAX_VALUE, Long.MIN_VALUE, 1234567890123L, 0x80000000L };
    static final double[] DOUBLES = { 0.0, -0.0, 1, -1, 0.1, 1e10, -1e19, 1e300, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.MIN_VALUE, 2147483647.5, -2147483649.0 };

    // ---- numbers ----
    static int ints(int a, int b) {
        int r = a + b; r = r * 31 + (a - b); r = r * 31 + a * b;
        r = r * 31 + (a & b); r = r * 31 + (a | b); r = r * 31 + (a ^ b);
        r = r * 31 + (a << b); r = r * 31 + (a >> b); r = r * 31 + (a >>> b); r = r * 31 - a; r = r * 31 + ~b;
        r = r * 31 + (byte) a; r = r * 31 + (short) a; r = r * 31 + (char) b;
        if (b != 0) { r = r * 31 + a / b; r = r * 31 + a % b; }
        return r * 31 + a / 7 + a % 10 + a / -1;
    }
    static long longs(long a, long b, int s) {
        long r = a + b; r = r * 31 + (a - b); r = r * 31 + a * b;
        r = r * 31 + (a & b); r = r * 31 + (a | b); r = r * 31 + (a ^ b);
        r = r * 31 + (a << s); r = r * 31 + (a >> s); r = r * 31 + (a >>> s); r = r * 31 - a;
        if (b != 0) { r = r * 31 + a / b; r = r * 31 + a % b; }
        return r + (int) a + (a < b ? 3 : 4) + (a == b ? 5 : 6) + (a >= b ? 7 : 8) + a / 1000;
    }
    static double doubles(double a, double b) {
        double r = a + b; mix(r); r = a - b; mix(r); r = a * b; mix(r); r = a / b; mix(r); r = a % b; mix(r); r = -a; mix(r);
        mix((long) a); mix((int) a); mix((float) a); mix((int) (float) b); mix((long) (float) b);
        mix((a < b ? 1 : 0) + (a <= b ? 2 : 0) + (a > b ? 4 : 0) + (a >= b ? 8 : 0) + (a == b ? 16 : 0) + (a != b ? 32 : 0));
        mix((!(a < b) ? 1 : 0) + (!(a > b) ? 2 : 0));
        return Math.sqrt(a) + Math.abs(b);
    }
    static float floats(float a, float b) {
        mix(a + b); mix(a - b); mix(a * b); mix(a / b); mix(a % b); mix(-a);
        mix((a < b ? 1 : 0) + (a <= b ? 2 : 0) + (a > b ? 4 : 0) + (a >= b ? 8 : 0) + (a == b ? 16 : 0));
        return a * 0.5f + 1f + 2f;
    }
    static double conversions(int i, long l) {
        return (double) i + (double) l + (float) i + (float) l + (long) i;
    }
    static void numbers() {
        for (int a : INTS) for (int b : INTS) mix(ints(a, b));
        for (long a : LONGS) for (long b : LONGS) mix(longs(a, b, (int) b));
        for (double a : DOUBLES) for (double b : DOUBLES) { mix(doubles(a, b)); mix(floats((float) a, (float) b)); }
        for (int i : INTS) for (long l : LONGS) { mix(conversions(i, l)); mix(bits(i, l & 0x7fefffffffffffffL, i, l)); }
    }

    static long bits(int i, long l, float f, double d) {
        return Float.floatToRawIntBits(f) + Float.floatToRawIntBits(Float.intBitsToFloat(i)) * 3L + Double.doubleToRawLongBits(d) + Double.doubleToRawLongBits(Double.longBitsToDouble(l)) * 7;
    }

    // ---- control flow ----
    static int dense(int i) {
        switch (i) { case 0: return 5; case 1: i += 3; case 2: i *= 2; break; case 3: return -1; case 5: i = 9; break; case 6: case 7: i--; break; default: i = 77; }
        return i;
    }
    static int sparse(int i) {
        switch (i) { case -1000: return 1; case -5: return 2; case 0: return 3; case 17: return 4; case 999: return 5; case 100000: return 6;
            case Integer.MAX_VALUE: return 7; case Integer.MIN_VALUE: return 8; default: return 9; }
    }
    static int text(String s) {
        return switch (s) { case "a" -> 1; case "bb" -> 2; case "Aa", "BB" -> 3; default -> 4; };
    }
    static int nested(int n) {
        int r = 0;
        outer:
        for (int i = 0; i < n; i++) {
            for (int j = 0; ; j++) {
                if (j > i) continue outer;
                if ((i ^ j) == 5) break;
                if (r > 100000) break outer;
                r += i * j + 1;
                switch (j & 3) { case 0: continue; case 1: r++; break; case 2: if (i == 7) continue outer; default: r ^= 3; }
            }
            r += 2;
            do { r--; } while (r % 3 != 0);
        }
        return r;
    }
    static int loopSwitch(int n) {
        int state = 0, r = 0;
        while (n > 0) {
            switch (state) {
                case 0: state = 2; r += 1; break;
                case 1: state = 3; r *= 3; n--; continue;
                case 2: state = 1; r ^= 0x55; break;
                case 3: state = 4; if ((n & 1) == 0) return -r; break;
                default: state = 0; n -= 2;
            }
            r++;
        }
        return r;
    }
    static boolean conditions(int a, Object o, boolean b) {
        return a > 0 && o != null || !b && a <= -3 || (o == null ? b : a != 0) && (a < 9 ^ b) || a >= 100;
    }
    static void control() {
        for (int i = -2; i < 10; i++) { mix(dense(i)); mix(nested(i * 3)); mix(loopSwitch(i)); }
        for (int i : new int[] { -1000, -5, 0, 17, 999, 100000, Integer.MAX_VALUE, Integer.MIN_VALUE, 4 }) mix(sparse(i));
        for (String s : new String[] { "a", "bb", "Aa", "BB", "C#", "" }) mix(text(s));
        for (int i = -5; i < 12; i += 3) for (int k = 0; k < 4; k++) mix(conditions(i, k > 1 ? "" : null, (k & 1) == 0) ? 1 : 0);
    }

    // ---- fields, arrays ----
    static class Fields {
        boolean z; byte b; char c; short s; int i; long l; float f; double d; Object o;
        volatile boolean vz; volatile byte vb; volatile char vc; volatile short vs; volatile int vi; volatile long vl; volatile float vf; volatile double vd; volatile Object vo;
        static boolean sz; static byte sb; static char sc; static short ss; static int si; static long sl; static float sf; static double sd; static Object so;
        int getI() { return i; }
        long getL() { return l; }
        byte getB() { return b; }
        Object getO() { return o; }
        void set(int x) {
            z = x > 3; b = (byte) x; c = (char) x; s = (short) x; i = x; l = x * 5L; f = x / 3f; d = x / 7.0; o = this;
            vz = z; vb = b; vc = c; vs = s; vi = i; vl = l; vf = f; vd = d; vo = o;
            sz = vz; sb = vb; sc = vc; ss = vs; si = vi; sl = vl; sf = vf; sd = vd; so = vo;
            i++; l += 3; b += 7; d *= 2; c++;
            sl++; si += i; sd -= 1;
        }
        long sum() {
            return (z ? 1 : 0) + b + c + s + i + l + (long) f + (long) d + (o == this ? 1 : 0) + (vz ? 1 : 0) + vb + vc + vs + vi + vl + (long) vf + (long) vd
                + (sz ? 1 : 0) + sb + sc + ss + si + sl + (long) sf + (long) sd + (so == vo ? 5 : 6) + getI() + getL() + getB() + (getO() == this ? 1 : 0);
        }
    }
    static int post(int[] a, int i) { a[i++] += i; a[i] = a[i - 1]++ + ++a[i]; return i + a[i]; }
    static long arrays(int n) {
        boolean[] z = new boolean[n]; byte[] b = new byte[n]; char[] c = new char[n]; short[] s = new short[n]; int[] i = new int[n];
        long[] l = new long[n]; float[] f = new float[n]; double[] d = new double[n]; Object[] o = new Object[n]; String[] t = new String[n]; int[][] m = new int[n][3];
        for (int k = 0; k < n; k++) {
            z[k] = (k & 1) == 0; b[k] = (byte) (k * 77); c[k] = (char) (k * 7777); s[k] = (short) (k * 7777); i[k] = k * 999999; l[k] = k * 99999999999L;
            f[k] = k / 3f; d[k] = k / 3.0; o[k] = t; t[k] = "s" + k; m[k][k % 3] = k; o[k / 2] = t[k]; l[k] <<= 1; b[k] ^= 5;
        }
        long r = post(i, 0);
        for (int k = n - 1; k >= 0; k--) r = r * 31 + (z[k] ? 1 : 0) + b[k] + c[k] + s[k] + i[k] + l[k] + (long) (f[k] * 100) + (long) (d[k] * 100) + (o[k] == t ? 1 : 2) + t[k].length() + m[k][1] + m[k].length;
        long[][] big = new long[2][n]; big[1][0]--;
        return r + big[1][0];
    }
    static void memory() {
        Fields f = new Fields();
        for (int i = -3; i < 12; i++) { f.set(i * 100); mix(f.sum()); mix(arrays(i & 7 | 2)); }
    }

    // ---- calls, types ----
    interface Shape { double area(); default String label() { return "shape " + (int) area(); } }
    interface Named { String name(); }
    record Circle(double r) implements Shape, Named { public double area() { return 3 * r * r; } public String name() { return "circle"; } }
    record Box(double a, double b) implements Shape { public double area() { return a * b; } public String label() { return "box"; } }
    static final class Cube implements Shape, Named { public double area() { return 6; } public String name() { return "cube"; } }
    static abstract class Animal { int n; Animal(int n) { this.n = n; } abstract int noise(int a, long b, double c); int twice() { return noise(n, n, n) * 2; } }
    static class Dog extends Animal { Dog() { super(3); } int noise(int a, long b, double c) { return (int) (a + b * 2 + c * 3); } }
    static class Puppy extends Dog { int noise(int a, long b, double c) { return super.noise(a, b, c) + 1; } int twice() { return super.twice() + 5; } }
    static long many(int a, long b, float c, double d, Object e, byte f, char g, long h, int i, double j) {
        return a + b * 2 + (long) (c * 3) + (long) (d * 4) + e.hashCode() + f + g + h * 5 + i * 6 + (long) j;
    }
    static int fib(int n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }
    static String types(Object o) {
        String r = "";
        if (o instanceof Shape s) r += s.label();
        if (o instanceof Named n) r += n.name();
        if (o instanceof Object[]) r += "array";
        if (o instanceof int[] i) r += i.length;
        if (o instanceof Integer i && i > 3) r += i;
        if (o instanceof Cube) r += "!";
        if (o instanceof Comparable) r += "<";
        if (o instanceof Dog d) r += d.twice() + ":" + ((Animal) d).noise(1, 2, 3);
        return r;
    }
    static String shape(Object o) {
        return switch (o) { case null -> "null"; case Circle(double r) when r > 1 -> "C" + r; case Box(var a, var b) -> "B" + a + b; case String s -> s; default -> o.getClass().getSimpleName(); };
    }
    static void calls() {
        Object[] all = { new Circle(2), new Circle(1), new Box(2, 3), new Cube(), new Object[1], new String[0], new int[4], 7, 2, "text", new Dog(), new Puppy(), null };
        for (Object o : all) { mix(types(o)); mix(shape(o)); }
        mix(many(1, 2, 3, 4, "x", (byte) 5, 'c', 8, 9, 10));
        mix(fib(11));
        int base = all.length;
        IntBinaryOperator add = (a, b) -> a + b * base;
        Function<Object, String> f = String::valueOf;
        Supplier<List<Integer>> s = ArrayList::new;
        List<Integer> list = s.get();
        for (int i = 0; i < 20; i++) list.add(add.applyAsInt(i, 3) % 11);
        Collections.sort(list);
        list.sort(Comparator.comparing((Integer x) -> -x).thenComparing(x -> x));
        mix(f.apply(list));
        mix(list.stream().filter(x -> x % 2 == 0).mapToInt(x -> x * x).sum());
        Map<String, Integer> map = new HashMap<>();
        for (int i = 0; i < 40; i++) map.merge("k" + i % 7, i, Integer::sum);
        mix(new TreeMap<>(map));
        mix(String.format("%5d|%-6s|%.3f|%x", base, "ab", 3.14159, 255));
    }

    // ---- exceptions ----
    static int fail(int kind, int[] a, Object o, int n) {
        switch (kind) {
            case 0: return a[n];
            case 1: a[-1 - n] = 3; return 1;
            case 2: return n / (n - n);
            case 3: return ((String) o).length();
            case 4: return o.hashCode();
            case 5: throw new IllegalStateException("five");
            case 6: ((Object[]) (Object) new String[2])[n & 1] = o; return 2;
            case 7: return new int[-1 - n].length;
            case 8: return (int) (5L % (n - n));
            case 9: synchronized (o) { throw new RuntimeException("in monitor"); }
            case 10: return deep(30 + n);
            default: return kind;
        }
    }
    static int deep(int n) { if (n == 0) throw new UnsupportedOperationException(); return deep(n - 1) + 1; }
    static int caught(int kind) {
        int r = kind, k = 5;
        try {
            r += 100; k = 6;
            r += fail(kind, new int[2], kind == 4 || kind == 9 && r == 0 ? null : 3, 2);
            k = 7;
        } catch (ArithmeticException | ClassCastException e) {
            r += k; mix(e.getMessage() == null ? "" : e.getMessage().split("\\(")[0]); lines(e);
        } catch (RuntimeException e) {
            r *= k; mix(e.toString()); lines(e);
        } finally {
            r++;
        }
        return r;
    }
    static void lines(Throwable t) {
        for (StackTraceElement e : t.getStackTrace()) if (e.getClassName().startsWith("JitCheck")) mix(e.getMethodName() + e.getLineNumber());
    }
    static int endless(int n) { return endless(n + 1) + 1; }
    static void exceptions() { for (int i = 0; i < 12; i++) mix(caught(i)); }

    // ---- monitors ----
    static int count;
    static synchronized int locked(int n) { count += n; return n == 0 ? count : locked(n - 1); }
    synchronized long instance(long a) { if (a == 13) throw new RuntimeException("13"); return a * 2; }
    static int blocks(Object a, Object b, int n) {
        int r = 0;
        for (int i = 0; i < n; i++) synchronized (a) { r += i; synchronized (b) { r ^= 5; if (i == 7) continue; synchronized (a) { r++; if (r > 5000) return r; } } }
        return r;
    }
    static void monitors() {
        JitCheck c = new JitCheck();
        for (int i = 10; i < 16; i++) try { mix(c.instance(i)); } catch (RuntimeException e) { mix(e.getMessage()); }
        if (Thread.holdsLock(c)) mix(-99);
        mix(locked(5)); mix(blocks("a", c, 12)); mix(blocks(c, c, 9));
        if (Thread.holdsLock(c) || Thread.holdsLock("a")) mix(-98);
    }

    // ---- garbage collection ----
    static class Node { Node left, right; int v; Object[] data; Node(int d) { v = d; if (d > 0) { left = new Node(d - 1); data = new Object[] { left, new int[d], "n" + d }; right = new Node(d - 1); } } int sum() { return v + (left == null ? 0 : left.sum() + right.sum() + ((int[]) data[1]).length + data[2].toString().length()); } }
    static Object[] old = new Object[64];
    // Short arrays are allocated in compiled code.
    static int shortArrays(int n) {
        byte[] b = new byte[n]; char[] c = new char[n / 2 + 1]; int[] i = new int[n % 40]; long[] l = new long[n % 70]; Object[] o = new Object[n % 9]; String[][] s = new String[n % 5][]; double[] one = new double[1];
        int r = b.length + c.length * 3 + i.length * 5 + l.length * 7 + o.length * 11 + s.length * 13 + b.getClass().hashCode() * 0;
        for (byte x : b) r += x; for (char x : c) r += x; for (int x : i) r += x; for (long x : l) r += (int) x; for (Object x : o) r += x == null ? 1 : 1000;
        if (n > 0) { b[n - 1] = 3; c[n / 2] = 'x'; } if (l.length > 0) l[l.length - 1] = -1; if (o.length > 0) o[o.length - 1] = s; one[0] = n;
        try { int[] none = new int[5 - n]; r += none.length; } catch (NegativeArraySizeException e) { r += e.getMessage().hashCode(); }
        return r + (o.length > 0 ? ((String[][]) o[o.length - 1]).length : 0) + (int) one[0] + o.getClass().getName().length() + s.getClass().getName().length();
    }
    static void garbage(int round) {
        for (int n = 0; n < 1100; n += n < 80 ? 1 : 37) mix(shortArrays(n));
        Node n = new Node(6);
        old[round & 63] = n;
        if (round % 8 == 0) System.gc();
        Object kept = new int[round + 1];
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 50; i++) { b.append(i).append(new String("x")); old[(i * 7) & 63] = i % 5 == 0 ? new Node(2) : old[i]; }
        mix(b); mix(((int[]) kept).length); mix(n.sum());
        for (Object o : old) if (o instanceof Node x) mix(x.sum());
    }

    // ---- atomics ----
    static final class Cell { volatile int i; volatile long l; volatile Object o; short s; byte b; char c; double d; float f; }
    static final VarHandle CELL_I, CELL_L, CELL_O, LONGS_IN_BYTES = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);
    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            CELL_I = l.findVarHandle(Cell.class, "i", int.class); CELL_L = l.findVarHandle(Cell.class, "l", long.class); CELL_O = l.findVarHandle(Cell.class, "o", Object.class);
        } catch (ReflectiveOperationException e) { throw new Error(e); }
    }
    static void atomics() {
        AtomicInteger i = new AtomicInteger(3); AtomicLong l = new AtomicLong(4); AtomicReference<Object> r = new AtomicReference<>("r"); AtomicBoolean b = new AtomicBoolean();
        AtomicReferenceArray<String> a = new AtomicReferenceArray<>(4); AtomicLongArray n = new AtomicLongArray(3); ConcurrentHashMap<Object, Object> m = new ConcurrentHashMap<>();
        Cell c = new Cell(); byte[] bytes = new byte[24];
        for (int k = 0; k < 12; k++) {
            mix(i.getAndAdd(k)); mix(i.compareAndSet(k, 5) ? 1 : 2); mix(i.compareAndSet(i.get(), k * 3) ? 1 : 2); mix(l.incrementAndGet()); mix(l.compareAndSet(5, 1L << 40) ? 1 : 2); mix(l.updateAndGet(x -> x * 3));
            mix(r.compareAndSet("r", new String("n" + k)) ? 1 : 2); mix(r.getAndSet("r")); mix(b.getAndSet(k % 3 == 0) ? 1 : 2); mix(a.compareAndSet(k & 3, null, "a" + k) ? 1 : 2); mix(a.get(k & 3)); mix(n.addAndGet(k % 3, k));
            m.put("m" + k % 5, k); m.computeIfAbsent(k, x -> "v" + x); mix(new TreeMap<>(Map.copyOf(m).entrySet().stream().collect(java.util.stream.Collectors.toMap(e -> e.getKey().toString(), Map.Entry::getValue))));
            mix((int) CELL_I.getAndAdd(c, k)); mix(CELL_L.compareAndSet(c, 0L, -7L) ? 1 : 2); mix((long) CELL_L.getAcquire(c)); CELL_O.setRelease(c, "o" + k); mix((Object) CELL_O.getVolatile(c)); LONGS_IN_BYTES.set(bytes, k, 0x1122334455667788L * k); mix((long) LONGS_IN_BYTES.get(bytes, k + 1));
            mix(c.getClass().getName()); mix(Thread.currentThread().getName()); mix(Arrays.hashCode(bytes));
        }
    }

    // ---- threads ----
    static int shared; static volatile int turns; static final Object LOCK = new Object();
    static int busy(int n) { int r = 1; for (int i = 0; i < n; i++) r = r * 31 + i; return r; }
    static void threads() throws Exception {
        Thread[] all = new Thread[4];
        long[] results = new long[4];
        for (int t = 0; t < 4; t++) {
            int id = t;
            all[t] = new Thread(() -> {
                for (int i = 0; i < 3000; i++) { synchronized (LOCK) { shared++; } results[id] = results[id] * 31 + busy(20) + new Node(2).sum(); }
                synchronized (LOCK) { turns++; LOCK.notifyAll(); }
            });
            all[t].start();
        }
        synchronized (LOCK) { while (turns < 4) LOCK.wait(); }
        for (int i = 0; i < 20; i++) System.gc();
        for (Thread t : all) t.join();
        mix(shared);
        for (long r : results) mix(r);
    }

    // ---- loops that are entered once ----
    static double loops(int n) {
        long a = 1; double b = 0; float c = 1; Object o = "start"; int[] seen = new int[16];
        for (int i = 0; i < n; i++) {
            a = a * 6364136223846793005L + i; b += (a >>> 40) / 3.0; c = c * 0.999f + i; seen[(int) (a >>> 60)]++;
            if ((i & 1023) == 0) o = o.hashCode() + "x" + i;
            if (i == n - 3) try { seen[i | 16]++; } catch (ArrayIndexOutOfBoundsException e) { a ^= e.getMessage().length(); }
        }
        mix(a); mix(c); mix(o); mix(Arrays.toString(seen));
        return b;
    }

    // ---- small methods that go into their callers ----
    static class Shade {
        int value; byte tiny; boolean flag; char sign; short part; long wide; double real; Object any; int[] data = { 3, 1, 4, 1, 5 };
        static int count; Shade next;
        Shade(int v) { value = v; tiny = (byte) v; flag = (v & 3) == 1; sign = (char) v; part = (short) v; wide = v * 0x100000001L; real = v / 8.0; any = v % 5 == 0 ? null : "s" + v; }
        int get() { return value; }
        int high() { return get() >> 16 & 255; }
        int low() { return get() & 255; }
        int sum(int a, long b, double c) { return (int) (a * b + c) + low() - high(); }
        byte cut(int v) { return (byte) v; }
        char letter(int v) { return (char) (v + sign); }
        boolean both(boolean o) { return flag && o; }
        long widen(long w) { long r = w; r += wide; r ^= value; return r; }
        double pick(double d) { return d > real ? d : real; }
        int limit(int v) { if (v < 0) return 0; if (v > 255) return 255; return v; }
        int steps(int v) { int a = v; a += 3; int b = a * 2; a = b - v; b++; return a * 31 + b; }
        int at(int i) { if (i < 0) throw new IllegalArgumentException("negative " + i); return data[i]; }
        int part(int a, int b) { return a / b + a % b; }
        String text() { return (String) any; }
        void put(int v) { value = v; }
        void put2(int v, Object o) { any = o; value = v; count++; }
        void store(int i, int v) { data[i] = v; }
        int bump() { return count++; }
        void late(Shade o) { value++; o.value++; }
        int deep(int v) { return v > 3 ? next.low() + v : next.next.get() - v; }
        Object same(Object o) { return o; }
        static int zero(Shade s) { return s == null ? -1 : s.value; }
        static int read(Shade s) { return s.value; }
    }
    static class Darker extends Shade {
        Darker(int v) { super(v); }
        int get() { return value / 2; }
        int limit(int v) { return super.limit(v) - 1; }
        void put(int v) { super.put(v + 1); }
    }
    static int[] few = new int[3];
    static int small(Shade s, int i) {
        int r = s.low() + s.high() * 3 + s.sum(i, i * 5L, i / 3.0) + s.cut(i * 77) + s.letter(i) + (s.both(i % 2 == 0) ? 9 : 4);
        r = r * 31 + (int) s.widen(i) + (int) s.pick(i) + s.limit(i * 9 - 200) + s.steps(i);
        s.put(s.value + 1); s.put2(s.value ^ i, i % 2 == 0 ? "e" + i : null); s.store(i % 5, r);
        r = r * 31 + s.bump() + s.at(i % 5) + s.deep(i % 7) + Shade.zero(i % 3 == 0 ? null : s) + s.part(r, i + 1);
        // What is on the stack and in locals has to survive a garbage collection in one of the calls.
        Object mine = "m" + i;
        r += mix2(s.same(mine), s.text(), new int[20], s.same(s)) + s.low();
        return r + mine.hashCode();
    }
    static int mix2(Object a, Object b, int[] c, Object d) { return a.hashCode() + (b == null ? 1 : b.hashCode()) + c.length + ((Shade) d).get(); }
    static int failing(Shade s, int i) {
        int done = 0;
        try {
            done = 1; if (i % 11 == 3) Shade.read(null);
            done = 2; s.at(i % 11 - 1);
            done = 3; s.part(5, i % 7);
            done = 4; s.late(i % 5 == 1 ? null : s);
            done = 5; s.store(i % 6, i);
            done = 6; if (i % 13 == 1) s.put2(1, s.same(3)); s.text();
            done = 7;
        } catch (RuntimeException e) { lines(e); s.any = null; }
        return done * 100 + s.value;
    }
    static void inlined() {
        Shade a = new Shade(0x123456), b = new Darker(0x654321), c = new Shade(77);
        a.next = b; b.next = c; c.next = a;
        for (int i = 0; i < 300; i++) {
            mix(small(i % 3 == 0 ? a : i % 3 == 1 ? b : c, i));
            mix(failing(i % 2 == 0 ? a : b, i));
        }
        mix(a.value + b.value + Shade.count);
        Shade.count = 0;
    }

    // What a call reaches: remembered classes that change, and Object's,
    // default and private methods through an interface.
    interface Face { int area(int k); default int twice(int k) { return 2 * area(k) + own(); } private int own() { return hashCode() & 3; } }
    interface Label { String name(); }
    static class Square implements Face, Label {
        public int area(int k) { return k * k; }
        public String name() { return "square"; }
        public int hashCode() { return 5; }
        public String toString() { return name() + area(2); }
    }
    static class Strip extends Square { public int area(int k) { return super.area(k) / 2; } public int twice(int k) { return area(k) - 1; } }
    record Dot(int x) implements Face, Label { public int area(int k) { return x / k; } public String name() { return "dot" + x; } }
    static int ask(Face s, int k) { return s.area(k) + s.twice(k) * 3 + s.hashCode() + s.toString().length() + ((Label) s).name().length(); }
    static class Tree {
        Tree left, right; int value;
        Tree(int value) { this.value = value; }
        void add(int v) {
            if (v < value) { if (left == null) left = make(v); else left.add(v); }
            else if (right == null) right = make(v); else right.add(v);
        }
        Tree make(int v) { return v % 3 == 0 ? new Leafy(v) : new Tree(v); }
        long sum(int depth) { return value * (long) depth + (left == null ? 0 : left.sum(depth + 1)) + (right == null ? 0 : right.sum(depth + 1)); }
    }
    static class Leafy extends Tree {
        Leafy(int v) { super(v); }
        long sum(int depth) { return super.sum(depth) ^ 1; }
        void add(int v) { if (v == value) throw new IllegalStateException("again " + v); super.add(v); }
    }
    static void targets() {
        Face[] shapes = { new Square(), new Square(), new Strip(), new Dot(9), k -> k + 1, null };
        for (int i = 0; i < 240; i++) {
            // First one class for long, then all of them.
            Face s = shapes[i < 100 ? 0 : i % shapes.length];
            try { mix(s instanceof Label ? ask(s, i % 7) : s.area(i) + s.twice(i) - 2 * s.area(i) - (s.hashCode() & 3)); }
            catch (RuntimeException e) { lines(e); }
        }
        Tree tree = new Tree(500);
        for (int i = 1; i < 200; i++) try { tree.add(i * 611 % 1009 / (i % 50 == 0 ? 2 : 1)); } catch (IllegalStateException e) { mix(e.getMessage()); }
        mix(tree.sum(1));
    }

    static Object source(int i) {
        return switch (i % 8) {
            case 0 -> new int[] { 1, 2, 3, 4, 5, 6 }; case 1 -> new long[] { 1L << 40, 2, 3, 4, 5, 6 };
            case 2 -> new byte[] { 1, 2, 3, 4, 5, 6 }; case 3 -> new String[] { "a", "b", "c", "d", "e", "f" };
            case 4 -> new Object[] { "a", "b", 3, "d", "e", "f" }; case 5 -> new char[] { 1, 2, 3, 4, 5, 6 };
            case 6 -> "no array"; default -> null;
        };
    }
    static void copies() {
        for (int i = 0; i < 64; i++) for (int k = 0; k < 6; k++) {
            Object from = source(i), to = k == 5 ? from : source(i / 8);
            int at = i % 5 - (k == 1 ? 1 : 0), into = i % 3, count = k == 2 ? 7 : k == 3 ? -1 : k == 4 ? 0 : 3;
            try { System.arraycopy(from, at, to, into, count); mix(1); }
            catch (RuntimeException e) { mix(e.toString()); }
            if (to instanceof Object[] a) for (Object o : a) mix(o);
            if (to instanceof int[] a) for (int v : a) mix(v);
            if (to instanceof long[] a) for (long v : a) mix(v);
            if (to instanceof byte[] a) for (byte v : a) mix(v);
        }
        // References that only an old array holds.
        Object[] old = new Object[2000], young = new Object[200];
        for (int i = 0; i < 10; i++) {
            for (int j = 0; j < 200; j++) young[j] = "n" + i * j;
            System.arraycopy(young, 0, old, i * 200, 200);
        }
        for (int i = 0; i < 40; i++) garbageLeft += new byte[100000].length;
        for (Object o : old) mix(o);
    }
    static long garbageLeft;

    // Classes that come and go, called where others were before.
    static class Guest implements Face { public int area(int k) { return k + 1; } public int hashCode() { return 1; } }
    static int visit(Face s, int n) { int r = 0; for (int i = 0; i < n; i++) r += s.area(i) + s.twice(i); return r; }
    static void guests() throws Exception {
        byte[] code;
        try (var in = JitCheck.class.getResourceAsStream("JitCheck$Guest.class")) { code = in.readAllBytes(); }
        for (int i = 0; i < 60; i++) {
            Class<?> c = java.lang.invoke.MethodHandles.lookup().defineHiddenClass(code, true).lookupClass();
            var made = c.getDeclaredConstructor(); made.setAccessible(true);
            mix(visit((Face) made.newInstance(), 200));
            if (i % 5 == 4) System.gc();
        }
    }

    // One long loop: it leaves its code for a better one, more than once.
    static long lasting() {
        long a = 1, b = 7; double c = 0.5; int[] some = new int[64];
        for (int i = 0; i < 20000000; i++) { a = a * 31 + i; b ^= a >>> 7; if ((i & 1023) == 0) c += b % 100; some[i & 63] += (int) a; }
        long r = a ^ b ^ Double.doubleToLongBits(c);
        for (int v : some) r = r * 31 + v;
        return r;
    }

    static void part(String name) { System.out.println(name + " " + Long.toHexString(hash)); hash = 1; }

    public static void main(String[] args) throws Exception {
        hash = 1;
        for (int i = 0; i < ROUNDS / 4; i++) numbers();      part("numbers");
        for (int i = 0; i < ROUNDS; i++) control();          part("control");
        for (int i = 0; i < ROUNDS; i++) memory();           part("memory");
        for (int i = 0; i < ROUNDS; i++) calls();            part("calls");
        for (int i = 0; i < ROUNDS; i++) exceptions();       part("exceptions");
        for (int i = 0; i < ROUNDS; i++) monitors();         part("monitors");
        for (int i = 0; i < ROUNDS; i++) garbage(i);         part("garbage");
        for (int i = 0; i < ROUNDS; i++) atomics();          part("atomics");
        threads();                                           part("threads");
        mix(loops(30000));                                   part("loops");
        for (int i = 0; i < ROUNDS / 2; i++) inlined();      part("inlined");
        for (int i = 0; i < ROUNDS / 2; i++) targets();      part("targets");
        for (int i = 0; i < ROUNDS / 4; i++) copies();       part("copies");
        guests();                                            part("guests");
        mix(lasting());                                      part("lasting");
        for (int i = 0; i < 2; i++) try { endless(0); } catch (StackOverflowError e) { mix("overflow"); }
        part("overflow");
    }
}
