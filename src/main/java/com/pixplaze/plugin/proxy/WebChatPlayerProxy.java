package com.pixplaze.plugin.proxy;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.function.BiFunction;

public class WebChatPlayerProxy implements InvocationHandler {
    private final UUID uuid;
    private final String name;
    private String displayName;

    public WebChatPlayerProxy(UUID uuid, String name) {
        this.uuid = uuid;
        this.name = name;
        this.displayName = name;
    }

    record ProxyOutcome(boolean success, Object value) {
        public static ProxyOutcome success(Object value) { return new ProxyOutcome(true, value); }
        public static ProxyOutcome fail() { return new ProxyOutcome(false, null); }
    }

    public static Player create(UUID uuid, String name) {
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                new WebChatPlayerProxy(uuid, name)
        );
    }

    public static boolean isProxied(Player player) {
        return player instanceof Proxy;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws UnsupportedOperationException {
        List<BiFunction<Method, Object[], ProxyOutcome>> handlers = List.of(this::tryOnRealPlayer, this::tryOnCollection, this::tryOnProxyPlayer);

        handlers.forEach(handler -> handler.apply(method, args));

        for (var handler : handlers) {
            final var result = handler.apply(method, args);
            if (result.success()) return result.value();
        }

        throw new UnsupportedOperationException(
                "Method " + method.getDeclaringClass().getSimpleName() +
                "#" + method.getName() + "() " +
                "is not implemented at WebChatPlayer! " +
                "This representation of Player is only intended for receiving messages from Pixplaze."
        );
    }

    private ProxyOutcome tryOnCollection(Method method, Object[] args) {
        final var returnType = method.getReturnType();
        if (returnType.equals(List.class)) {
            return ProxyOutcome.success(Collections.emptyList());
        }
        if (returnType.equals(Set.class)) {
            return ProxyOutcome.success(Collections.emptySet());
        }
        if (returnType.equals(Collection.class)) {
            return ProxyOutcome.success(Collections.emptyList());
        }
        if (returnType.equals(Map.class)) {
            return ProxyOutcome.success(Collections.emptyMap());
        }
        if (returnType.isArray()) {
            return ProxyOutcome.success(java.lang.reflect.Array.newInstance(returnType.getComponentType(), 0));
        }

        return ProxyOutcome.fail();
    }
    
    private ProxyOutcome tryOnRealPlayer(Method method, Object[] args) {
        try {
            final var realPlayer = Bukkit.getPlayer(uuid);
            if (realPlayer != null && realPlayer.isOnline()) {
                return ProxyOutcome.success(method.invoke(realPlayer, args));
            }
        } catch (Exception ignored) {}

        return ProxyOutcome.fail();
    }
    
    private ProxyOutcome tryOnProxyPlayer(Method method, Object[] args) {
        try {
            final var result = switch (method.getName()) {
                case "getName" -> name;
                case "getUniqueId" -> uuid;
                case "getDisplayName" -> displayName;
                case "setDisplayName" -> {
                    this.displayName = (String) args[0];
                    yield null;
                }
                case "isOnline" -> true;
                case "getServer" -> Bukkit.getServer();
                case "getLocation" -> Bukkit.getWorlds().get(0).getSpawnLocation();
                case "hasPermission" -> {
                    // Эмулируем проверку прав через консоль
                    if (args[0] instanceof String perm) {
                        yield Bukkit.getConsoleSender().hasPermission(perm);
                    }
                    yield false;
                }
                case "equals" -> {
                    if (args[0] == null) yield false;
                    // Если это тоже прокси, Java может вызвать метод у него, поэтому проверяем базовые свойства
                    yield args[0] instanceof Player && ((Player) args[0]).getUniqueId().equals(uuid);
                }
                case "hashCode" -> uuid.hashCode();
                case "toString" -> "WebChatPlayer{name='" + name + "', uuid=" + uuid + "}";
                default -> throw new IllegalStateException();
            };
            return ProxyOutcome.success(result);
        } catch (Exception ignore) {}

        return ProxyOutcome.fail();
    }
}
