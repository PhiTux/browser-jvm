package browserjvm.session;

import java.lang.reflect.Array;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Values as the host sees them, and the objects it holds by id. An object
 * has one id however often it is handed out, so the host can tell that two
 * references are the same object.
 */
final class Values {
    private final Map<Integer, Object> byId = new HashMap<>();
    private final Map<Object, Integer> ids = new IdentityHashMap<>();
    private int last; // never reused, so an old id can't name a new object

    synchronized void clear() {
        byId.clear();
        ids.clear();
    }

    synchronized boolean release(int id) {
        Object object = byId.remove(id);
        if (object == null) return false;
        ids.remove(object);
        return true;
    }

    synchronized Object get(Object id) throws Failure {
        Object object = id instanceof Long n ? byId.get(n.intValue()) : null;
        if (object == null) throw new Failure("no-such-object", "no object with id " + id);
        return object;
    }

    private synchronized int id(Object object) {
        Integer id = ids.get(object);
        if (id == null) {
            id = ++last;
            ids.put(object, id);
            byId.put(id, object);
        }
        return id;
    }

    /**
     * { type, value } for null, a String, a primitive or its box, otherwise
     * { type, id }. A long, NaN and the infinities are strings: a JavaScript
     * number or JSON can't hold them.
     */
    Map<String, Object> toHost(Object value, Class<?> declared) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", (value == null || declared.isPrimitive() ? declared : value.getClass()).getTypeName());
        if (declared == void.class) return out;
        switch (value) {
            case null -> out.put("value", null);
            case Boolean b -> out.put("value", b);
            case Long n -> out.put("value", n.toString());
            case Double d when !Double.isFinite(d) -> out.put("value", d.toString());
            case Float f when !Float.isFinite(f) -> out.put("value", f.toString());
            case Integer n -> out.put("value", n);
            case Short n -> out.put("value", n);
            case Byte n -> out.put("value", n);
            case Double n -> out.put("value", n);
            case Float n -> out.put("value", n);
            case Character c -> out.put("value", c.toString());
            case String s -> out.put("value", s);
            default -> {
                out.put("id", id(value));
                if (value.getClass().isArray()) out.put("length", Array.getLength(value));
            }
        }
        return out;
    }

    /** An argument from the host as a value of the parameter's type. */
    Object fromHost(Object value, Class<?> type) throws Failure {
        if (value == null) {
            if (type.isPrimitive()) throw mismatch("null", type);
            return null;
        }
        if (value instanceof Map<?, ?> ref) {
            Object object = get(ref.get("id"));
            if (!type.isInstance(object)) throw mismatch(object.getClass().getTypeName(), type);
            return object;
        }
        if (value instanceof List<?> items) {
            Class<?> element = type.isArray() ? type.getComponentType() : type == Object.class ? Object.class : null;
            if (element == null) throw mismatch("an array", type);
            Object array = Array.newInstance(element, items.size());
            for (int i = 0; i < items.size(); i++) Array.set(array, i, fromHost(items.get(i), element));
            return array;
        }
        if (value instanceof Boolean) {
            if (type == boolean.class || type.isInstance(value)) return value;
            throw mismatch(value.toString(), type);
        }
        if (value instanceof String s) {
            if (type.isInstance(s)) return s;
            if (type == char.class || type == Character.class) {
                if (s.length() == 1) return s.charAt(0);
                throw mismatch('"' + s + '"', type);
            }
            // Numbers as text: every long, NaN and the infinities.
            try {
                if (type == long.class || type == Long.class) return Long.valueOf(s);
                if (type == double.class || type == Double.class) return Double.valueOf(s);
                if (type == float.class || type == Float.class) return Float.valueOf(s);
            } catch (NumberFormatException e) {
                // Reported below.
            }
            throw mismatch('"' + s + '"', type);
        }
        Number n = (Number) value;
        if (type == double.class || type == Double.class) return n.doubleValue();
        if (type == float.class || type == Float.class) return n.floatValue();
        if (n instanceof Long whole) {
            long v = whole;
            if (type == long.class || type == Long.class) return v;
            if ((type == int.class || type.isAssignableFrom(Integer.class)) && v == (int) v) return (int) v;
            if ((type == short.class || type == Short.class) && v == (short) v) return (short) v;
            if ((type == byte.class || type == Byte.class) && v == (byte) v) return (byte) v;
            if (type.isAssignableFrom(Long.class)) return v;
        } else if (type.isAssignableFrom(Double.class)) return n;
        throw mismatch(value.toString(), type);
    }

    private static Failure mismatch(String value, Class<?> type) {
        return Failure.badArgument(value + " is not a value of type " + type.getTypeName());
    }
}
