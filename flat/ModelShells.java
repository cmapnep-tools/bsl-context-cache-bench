package com.github._1c_syntax.bsl.context.platform;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Objects;
import org.springframework.objenesis.ObjenesisStd;

/** Allocate and fill ordinary model objects on the restoring thread before publication. */
final class ModelShells {
    private static final ObjenesisStd OBJENESIS = new ObjenesisStd();
    private static final String MODEL_PACKAGE = "com.github._1c_syntax.bsl.context.";

    private ModelShells() {}

    static <T> T allocate(Class<T> type) {
        requireOrdinaryModelClass(type);
        if (Modifier.isAbstract(type.getModifiers())) {
            throw new IllegalArgumentException("Cannot allocate " + type.getName());
        }
        return OBJENESIS.newInstance(type);
    }

    static Field instanceField(Class<?> owner, String name) throws ReflectiveOperationException {
        requireOrdinaryModelClass(owner);
        var field = owner.getDeclaredField(name);
        if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
            throw new IllegalArgumentException("Not a model instance field: " + field);
        }
        field.setAccessible(true);
        return field;
    }

    static void set(Object shell, Class<?> owner, String name, Object value)
            throws ReflectiveOperationException {
        requireOrdinaryModelClass(shell.getClass());
        instanceField(owner, name).set(shell, value);
    }

    private static void requireOrdinaryModelClass(Class<?> type) {
        if (type.isRecord() || type.isArray() || type.isInterface()
                || Enum.class.isAssignableFrom(type) || type.isHidden()
                || !type.getName().startsWith(MODEL_PACKAGE)
                || !Objects.equals(type.getProtectionDomain().getCodeSource(),
                                   PlatformContextType.class.getProtectionDomain().getCodeSource())) {
            throw new IllegalArgumentException("Not an ordinary model class: " + type.getName());
        }
    }
}
