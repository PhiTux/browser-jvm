package browserjvm.session;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Classes and their members for the host. None of this runs the project's code. */
final class Describe {
    private Describe() {}

    static Map<String, Object> summary(Class<?> c) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", c.getName());
        out.put("kind", c.isAnnotation() ? "annotation" : c.isInterface() ? "interface"
            : c.isEnum() ? "enum" : c.isRecord() ? "record" : "class");
        out.put("modifiers", modifiers(c.getModifiers(), CLASS));
        out.put("superclass", c.getSuperclass() == null ? null : c.getSuperclass().getName());
        out.put("interfaces", Arrays.stream(c.getInterfaces()).map(Class::getName).toList());
        // Its main method, if it has none, is JavaFX's.
        if (isJavaFX(c) && !Modifier.isAbstract(c.getModifiers())) out.put("javafx", true);
        return out;
    }

    /** Whether it is a JavaFX application. */
    static boolean isJavaFX(Class<?> c) {
        for (Class<?> s = c; s != null; s = s.getSuperclass()) {
            if (s.getName().equals("javafx.application.Application")) return true;
        }
        return false;
    }

    static Map<String, Object> full(Class<?> c) {
        Map<String, Object> out = summary(c);
        List<Object> constructors = new ArrayList<>(), methods = new ArrayList<>(), fields = new ArrayList<>();
        for (Constructor<?> k : c.getDeclaredConstructors()) {
            if (!k.isSynthetic()) constructors.add(executable(k, c.getSimpleName()));
        }
        for (Method m : c.getDeclaredMethods()) {
            if (m.isSynthetic()) continue;
            Map<String, Object> method = executable(m, m.getName());
            method.put("returnType", m.getReturnType().getTypeName());
            method.put("genericReturnType", m.getGenericReturnType().getTypeName());
            methods.add(method);
        }
        for (Field f : c.getDeclaredFields()) if (!f.isSynthetic()) fields.add(field(f));
        out.put("constructors", constructors);
        out.put("methods", methods);
        out.put("fields", fields);
        return out;
    }

    static Map<String, Object> field(Field f) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", f.getName());
        out.put("type", f.getType().getTypeName());
        out.put("genericType", f.getGenericType().getTypeName());
        out.put("modifiers", modifiers(f.getModifiers(), FIELD));
        return out;
    }

    private static Map<String, Object> executable(Executable e, String name) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("signature", signature(e, name));
        out.put("modifiers", modifiers(e.getModifiers(), METHOD));
        out.put("varArgs", e.isVarArgs());
        List<Object> parameters = new ArrayList<>();
        for (Parameter p : e.getParameters()) {
            Map<String, Object> parameter = new LinkedHashMap<>();
            Type generic = p.getParameterizedType();
            parameter.put("name", p.isNamePresent() ? p.getName() : null);
            parameter.put("type", p.getType().getTypeName());
            parameter.put("genericType", generic.getTypeName());
            parameters.add(parameter);
        }
        out.put("parameters", parameters);
        return out;
    }

    /** name(type,type), with erased types: what construct and invoke take. */
    static String signature(Executable e, String name) {
        StringBuilder out = new StringBuilder(name).append('(');
        for (Class<?> p : e.getParameterTypes()) {
            if (out.charAt(out.length() - 1) != '(') out.append(',');
            out.append(p.getTypeName());
        }
        return out.append(')').toString();
    }

    // Some bits mean different things on classes, methods and fields, so
    // each has its own list.
    private static final Map<Integer, String> CLASS = new LinkedHashMap<>(), FIELD, METHOD;

    static {
        CLASS.put(Modifier.PUBLIC, "public");
        CLASS.put(Modifier.PROTECTED, "protected");
        CLASS.put(Modifier.PRIVATE, "private");
        CLASS.put(Modifier.ABSTRACT, "abstract");
        CLASS.put(Modifier.STATIC, "static");
        CLASS.put(Modifier.FINAL, "final");
        METHOD = new LinkedHashMap<>(CLASS);
        METHOD.put(Modifier.SYNCHRONIZED, "synchronized");
        METHOD.put(Modifier.NATIVE, "native");
        FIELD = new LinkedHashMap<>(CLASS);
        FIELD.put(Modifier.TRANSIENT, "transient");
        FIELD.put(Modifier.VOLATILE, "volatile");
    }

    private static List<String> modifiers(int bits, Map<Integer, String> names) {
        List<String> out = new ArrayList<>();
        names.forEach((bit, name) -> {
            if ((bits & bit) != 0) out.add(name);
        });
        return out;
    }
}
