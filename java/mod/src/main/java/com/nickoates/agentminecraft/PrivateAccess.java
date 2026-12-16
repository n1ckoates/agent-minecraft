package com.nickoates.agentminecraft;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Private members read reflectively, resolved up front and checked together. A failed lookup is
 * recorded against the feature that needs it, so {@link #require} can report every gap at once.
 * After a successful check, a null read is genuine state, never a missing member.
 */
public final class PrivateAccess {
    /** Starts every line of a failed check, so launchers can find it in the client log. */
    public static final String PREFIX = "AGENT_MINECRAFT_ACCESS:";

    private final Map<String, List<String>> problems = new LinkedHashMap<>();

    /** A nested class that cannot be named from outside, or null after recording a problem. */
    public Class<?> nested(String feature, Class<?> outer, String simpleName) {
        String name = outer.getName() + "$" + simpleName;
        try {
            return Class.forName(name, false, outer.getClassLoader());
        } catch (ClassNotFoundException | LinkageError missing) {
            problem(feature, "class " + name + ": not found");
            return null;
        }
    }

    /** A declared field whose type must be assignable to {@code type}. */
    public Member field(String feature, Class<?> owner, String name, Class<?> type) {
        if (owner == null) return new Member(feature, name, "field ?." + name, null);
        String label = "field " + owner.getName() + "." + name;
        try {
            Field field = owner.getDeclaredField(name);
            if (!type.isAssignableFrom(field.getType())) {
                problem(
                        feature,
                        label
                                + ": expected "
                                + type.getName()
                                + ", found "
                                + field.getType().getName());
                return new Member(feature, name, label, null);
            }
            field.setAccessible(true);
            return new Member(feature, name, label, field);
        } catch (NoSuchFieldException missing) {
            problem(feature, label + ": not found");
        } catch (RuntimeException denied) {
            problem(feature, label + ": " + denied);
        }
        return new Member(feature, name, label, null);
    }

    /** A declared method whose return type must be assignable to {@code returns}. */
    public Member method(
            String feature, Class<?> owner, String name, Class<?> returns, Class<?>... parameters) {
        String label = "method " + owner.getName() + "." + name + signature(parameters);
        try {
            Method method = owner.getDeclaredMethod(name, parameters);
            if (!returns.isAssignableFrom(method.getReturnType())) {
                problem(
                        feature,
                        label
                                + ": expected "
                                + returns.getName()
                                + ", returns "
                                + method.getReturnType().getName());
                return new Member(feature, name, label, null);
            }
            method.setAccessible(true);
            return new Member(feature, name, label, method);
        } catch (NoSuchMethodException missing) {
            problem(feature, label + ": not found");
        } catch (RuntimeException denied) {
            problem(feature, label + ": " + denied);
        }
        return new Member(feature, name, label, null);
    }

    /** Problems grouped by feature, in declaration order. Empty when everything resolved. */
    public Map<String, List<String>> problems() {
        return problems;
    }

    /** The prefixed report for a failed check, or null when everything resolved. */
    public String report(String version) {
        if (problems.isEmpty()) return null;
        int count = problems.values().stream().mapToInt(List::size).sum();
        StringBuilder out = new StringBuilder();
        line(
                out,
                "Minecraft "
                        + version
                        + " lacks "
                        + count
                        + (count == 1 ? " private member" : " private members")
                        + " used by agent-minecraft. Affected features:");
        problems.forEach((feature, members) -> {
            line(out, "  " + feature);
            for (String member : members) line(out, "    " + member);
        });
        return out.toString();
    }

    /** Prints the report to stderr and throws when anything failed to resolve. */
    public void require(String version) {
        String report = report(version);
        if (report == null) return;
        System.err.print(report);
        System.err.flush();
        throw new IllegalStateException(report);
    }

    private void problem(String feature, String detail) {
        problems.computeIfAbsent(feature, f -> new ArrayList<>()).add(detail);
    }

    private static void line(StringBuilder out, String text) {
        out.append(PREFIX).append(' ').append(text).append('\n');
    }

    private static String signature(Class<?>[] parameters) {
        List<String> names = new ArrayList<>();
        for (Class<?> p : parameters) names.add(p.getName());
        return "(" + String.join(", ", names) + ")";
    }

    /**
     * One resolved field or method. Reading an unresolved member throws instead of returning null.
     */
    public static final class Member {
        private final String feature;
        private final String name;
        private final String label;
        private final AccessibleObject target;

        private Member(String feature, String name, String label, AccessibleObject target) {
            this.feature = feature;
            this.name = name;
            this.label = label;
            this.target = target;
        }

        public String name() {
            return name;
        }

        public boolean resolved() {
            return target != null;
        }

        /** The field's value, or null for a null owner or a genuinely null value. */
        public Object get(Object owner) {
            if (owner == null) return null;
            if (!(target instanceof Field field)) throw unavailable();
            try {
                return field.get(owner);
            } catch (IllegalAccessException denied) {
                throw new IllegalStateException(label + " is not accessible", denied);
            }
        }

        /** The method's result, or null for a null owner. Exceptions from the method propagate. */
        public Object invoke(Object owner, Object... arguments) {
            if (owner == null) return null;
            if (!(target instanceof Method method)) throw unavailable();
            try {
                return method.invoke(owner, arguments);
            } catch (IllegalAccessException denied) {
                throw new IllegalStateException(label + " is not accessible", denied);
            } catch (InvocationTargetException thrown) {
                if (thrown.getCause() instanceof RuntimeException e) throw e;
                if (thrown.getCause() instanceof Error e) throw e;
                throw new IllegalStateException(label + " failed", thrown.getCause());
            }
        }

        private IllegalStateException unavailable() {
            return new IllegalStateException(
                    label
                            + " is unavailable, so "
                            + feature
                            + " cannot be read. See "
                            + PREFIX
                            + " in the client log.");
        }

        @Override
        public String toString() {
            return label;
        }
    }
}
