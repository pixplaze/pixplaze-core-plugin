package com.pixplaze.api.reflection;

import com.pixplaze.util.Types;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@SuppressWarnings("unused")
public class Reflection {

    private final Class<?> reflectedClass;
    private final Object reflectedObject;
    private final Map<String, Method> reflectedMethods;
    private final Map<String, Field> reflectedFields;
    private ReflectionDebug reflectionDebug;

    private Reflection(Class<?> reflectedClass, Object reflectedObject) {
        this.reflectedClass = reflectedClass;
        this.reflectedObject = reflectedObject;
        this.reflectedMethods = new HashMap<>();
        this.reflectedFields = new HashMap<>();
        this.reflectionDebug = null;
    }

    public static Reflection provide(String fullClassName, Object ... constructorParameters) {
        try {
            final var parameterTypes = Types.toObjectTypes(constructorParameters);
            final var reflectedClass = Class.forName(fullClassName);
            final var reflectedClassConstructor = reflectedClass.getDeclaredConstructor(parameterTypes);
            final var reflectedObject = reflectedClassConstructor.newInstance(constructorParameters);
            return new Reflection(reflectedClass, reflectedObject);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static <T> Reflection provide(ObjectProducer<T> objectProducer) {
        try {
            final var reflectedObject = objectProducer.produce();
            return new Reflection(reflectedObject.getClass(), reflectedObject);
        } catch (ClassNotFoundException |
                 InvocationTargetException |
                 NoSuchMethodException |
                 IllegalAccessException e) {
            throw new ReflectedApiException(e);
        }
    }

    public static Reflection wrap(Object reflectedObject) {
        return new Reflection(reflectedObject.getClass(), reflectedObject);
    }

    public <T> T call(String name, Object ... parameters) {
        try {
            final var parameterTypes = Types.toObjectTypes(parameters);
            return call(name, parameterTypes, parameters);
        } catch (ReflectedApiException e) { // TODO: оптимизировать вызов метода с дженериками
            final var genericParameterTypes = Types.toGenericObjectTypes(parameters);
            return call(name, genericParameterTypes, parameters);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings("unchecked")
    public <T> T call(String name, Class<?>[] parameterTypes, Object ... parameters) {
        try {
            final var key = buildMethodKey(name, parameterTypes);
            return ((T) getMethod(name, key, parameterTypes).invoke(reflectedObject, parameters));
        } catch (NoSuchMethodException e) {
            throw new ReflectedApiException(e);
        } catch (IllegalAccessException | InvocationTargetException e) {
            throw new RuntimeException(e);
        }
    }

    private Method getMethod(String name, String key, Class<?>[] parameterTypes) throws NoSuchMethodException {
        var reflectedMethod = reflectedMethods.get(key);

        if (Objects.nonNull(reflectedMethod)) {
            return reflectedMethod;
        }

        return addMethod(name, key, parameterTypes);
    }

    private Method addMethod(String name, String key, Class<?>[] parameterTypes) throws NoSuchMethodException {
        final var method = reflectedClass.getMethod(name, parameterTypes);

        method.setAccessible(true);
        reflectedMethods.put(key, method);

        return method;
    }

    private String buildMethodKey(String name, Class<?>[] parameterTypes) {
        final var stringTypes = Types.stringifyTypes(parameterTypes);
        return name + "(" + stringTypes + ")";
    }

    @SuppressWarnings("unchecked")
    public <T> T get(String name) {
        try {
            return (T) getField(name).get(reflectedObject);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new ReflectedApiException(e);
        }
    }

    public void set(String name, Object value) {
        try {
            final var field = getField(name);
            field.set(reflectedObject, value);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new ReflectedApiException(e);
        }
    }

    private Field getField(String name) throws NoSuchFieldException {
        var field = reflectedFields.get(name);

        if (Objects.nonNull(field)) {
            return field;
        }

        return addField(name);
    }

    private Field addField(String name) throws NoSuchFieldException {
        Field field;

        try {
            field = reflectedClass.getDeclaredField(name);
        } catch (NoSuchFieldException e) {
            field = inheritedField(name);
        }

        field.setAccessible(true);
        reflectedFields.put(name, field);

        return field;
    }

    /// The field declared by the nearest superclass that has it.
    private Field inheritedField(String name) throws NoSuchFieldException {
        for (Class<?> current = reflectedClass.getSuperclass(); current != null; current = current.getSuperclass()) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                // try the next superclass
            }
        }
        throw new NoSuchFieldException(name);
    }

    /// Reads a field found by declared type alone, ignoring the name; the declaring class nearest to the
    /// reflected one wins. Used when the runtime uses different mappings (e.g. Spigot obfuscation) where
    /// the field name differs.
    public <T> T getFieldByType(Class<?> type) {
        try {
            return (T) findField(type, null).get(reflectedObject);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new ReflectedApiException(e);
        }
    }

    /// Reads a field found by raw type and first generic type argument, ignoring the name; distinguishes
    /// e.g. a {@code Map<UUID, ?>} from a {@code Map<String, ?>} field.
    public <T> T getFieldByType(Class<?> rawType, Class<?> genericArgument) {
        try {
            return (T) findField(rawType, genericArgument).get(reflectedObject);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new ReflectedApiException(e);
        }
    }

    /// Writes a field found by declared type alone, ignoring the name; the declaring class nearest to the
    /// reflected one wins.
    public void setFieldByType(Class<?> type, Object value) {
        try {
            findField(type, null).set(reflectedObject, value);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new ReflectedApiException(e);
        }
    }

    /// Invokes a method found by return type and parameter types alone, ignoring the name; the declaring
    /// class nearest to the reflected one wins.
    public <T> T callBySignature(Class<?> returnType, Class<?>[] parameterTypes, Object... parameters) {
        try {
            return (T) findMethod(returnType, parameterTypes).invoke(reflectedObject, parameters);
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            throw new ReflectedApiException(e);
        }
    }

    /// The field declared by the nearest superclass whose type (and optional generic key) matches.
    private Field findField(Class<?> type, Class<?> genericArgument) throws NoSuchFieldException {
        final var key = structuralFieldKey(type, genericArgument);
        final var cached = reflectedFields.get(key);

        if (Objects.nonNull(cached)) {
            return cached;
        }

        Field found = null;

        for (Class<?> current = reflectedClass; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (matchesField(field, type, genericArgument)) {
                    found = field;
                    break;
                }
            }
            if (Objects.nonNull(found)) {
                break;
            }
        }

        if (Objects.isNull(found)) {
            throw new NoSuchFieldException(key);
        }

        found.setAccessible(true);
        reflectedFields.put(key, found);

        return found;
    }

    private boolean matchesField(Field field, Class<?> type, Class<?> genericArgument) {
        if (!field.getType().equals(type)) {
            return false;
        }
        if (Objects.isNull(genericArgument)) {
            return true;
        }
        if (!(field.getGenericType() instanceof ParameterizedType parameterized)) {
            return false;
        }
        final var arguments = parameterized.getActualTypeArguments();
        return arguments.length > 0 && genericArgument.equals(arguments[0]);
    }

    /// The method declared by the nearest superclass whose return and parameter types match.
    private Method findMethod(Class<?> returnType, Class<?>[] parameterTypes) throws NoSuchMethodException {
        final var key = structuralMethodKey(returnType, parameterTypes);
        final var cached = reflectedMethods.get(key);

        if (Objects.nonNull(cached)) {
            return cached;
        }

        Method found = null;

        for (Class<?> current = reflectedClass; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.getReturnType().equals(returnType)
                        && method.getParameterCount() == parameterTypes.length
                        && Arrays.equals(method.getParameterTypes(), parameterTypes)) {
                    found = method;
                    break;
                }
            }
            if (Objects.nonNull(found)) {
                break;
            }
        }

        if (Objects.isNull(found)) {
            throw new NoSuchMethodException(key);
        }

        found.setAccessible(true);
        reflectedMethods.put(key, found);

        return found;
    }

    private String structuralFieldKey(Class<?> type, Class<?> genericArgument) {
        return "field:" + type.getName() + (Objects.isNull(genericArgument) ? "" : "#" + genericArgument.getName());
    }

    private String structuralMethodKey(Class<?> returnType, Class<?>[] parameterTypes) {
        final var parameters = Arrays.stream(parameterTypes)
                .map(Class::getName)
                .collect(Collectors.joining(","));
        return "method:" + returnType.getName() + "(" + parameters + ")";
    }

    public Class<?> getReflectedClass() {
        return reflectedClass;
    }

    public Object getReflectedObject() {
        return reflectedObject;
    }

    @SuppressWarnings("unused")
    public ReflectionDebug debug() {
        if (Objects.isNull(reflectionDebug)) {
            reflectionDebug = new ReflectionDebug(this);
        }

        return reflectionDebug;
    }
}
