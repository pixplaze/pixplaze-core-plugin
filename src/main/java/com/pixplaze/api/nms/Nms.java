package com.pixplaze.api.nms;

import com.pixplaze.api.reflection.Reflection;
import com.pixplaze.api.reflection.ReflectedApiException;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/// Reflective access to NMS and authlib.
public final class Nms {

    private static final Class<?> GAME_PROFILE = load("com.mojang.authlib.GameProfile");
    private static final Class<?> MINECRAFT_SERVER = load("net.minecraft.server.MinecraftServer");
    private static final Class<?> PLAYER_LIST = load("net.minecraft.server.players.PlayerList");

    private Nms() {}

    private static Class<?> load(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException e) {
            throw new ReflectedApiException(e);
        }
    }

    /// The NMS handle of a CraftBukkit object.
    public static Object handle(Object craftObject) {
        return Reflection.wrap(craftObject).call("getHandle");
    }

    /// Reads a field of an NMS object.
    public static <T> T field(Object nmsObject, String name) {
        return Reflection.wrap(nmsObject).get(name);
    }

    /// Writes a field of an NMS object.
    public static void setField(Object nmsObject, String name, Object value) {
        Reflection.wrap(nmsObject).set(name, value);
    }

    /// Invokes a method of an NMS object.
    public static <T> T invoke(Object nmsObject, String name, Object... arguments) {
        return Reflection.wrap(nmsObject).call(name, arguments);
    }

    /// Reads a field by name, falling back to a structural search by declared type when the name is absent
    /// (obfuscated runtimes rename NMS fields).
    private static Object fieldOrByType(Object target, String name, Class<?> type) {
        final var reflection = Reflection.wrap(target);
        try {
            return reflection.get(name);
        } catch (ReflectedApiException e) {
            return reflection.getFieldByType(type);
        }
    }

    /// Writes a field by name, falling back to a structural search by declared type.
    private static void setFieldOrByType(Object target, String name, Class<?> type, Object value) {
        final var reflection = Reflection.wrap(target);
        try {
            reflection.set(name, value);
        } catch (ReflectedApiException e) {
            reflection.setFieldByType(type, value);
        }
    }

    /// Reads a Map field by name, falling back to a structural search by raw type and generic key.
    private static <T> T fieldOrByGeneric(Object target, String name, Class<?> rawType, Class<?> genericKey) {
        final var reflection = Reflection.wrap(target);
        try {
            return reflection.get(name);
        } catch (ReflectedApiException e) {
            return reflection.getFieldByType(rawType, genericKey);
        }
    }

    /// Invokes a method by name, falling back to a structural search by return and parameter types.
    private static Object callOrBySignature(Object target, String name, Class<?> returnType, Class<?>[] parameterTypes, Object... parameters) {
        final var reflection = Reflection.wrap(target);
        try {
            return reflection.call(name, parameters);
        } catch (ReflectedApiException e) {
            return reflection.callBySignature(returnType, parameterTypes, parameters);
        }
    }

    /// Renames a player by replacing their authlib GameProfile and re-syncing the client.
    public static void setPlayerName(Player player, String name) {
        setPlayerIdentity(player, name, player.getUniqueId());
    }

    /// Applies a new name and UUID to a player in game: swaps the authlib GameProfile, moves the entity UUID
    /// and re-indexes the server player list, so the player stays reachable under the new identity. Names and
    /// signatures are resolved by their Mojang name first and then structurally by type, so obfuscated
    /// runtimes (Spigot) work too.
    public static void setPlayerIdentity(Player player, String name, UUID id) {
        final Object nmsPlayer = handle(player);
        final Object oldProfile = fieldOrByType(nmsPlayer, "gameProfile", GAME_PROFILE);
        final String oldName = player.getName();
        final UUID oldId = player.getUniqueId();
        setFieldOrByType(nmsPlayer, "gameProfile", GAME_PROFILE, renamedProfile(oldProfile, name, id));
        callOrBySignature(nmsPlayer, "setUUID", void.class, new Class<?>[]{UUID.class}, id);
        reindex(nmsPlayer, oldId, oldName, id, name);
        resync(player);
    }

    /// Moves the player between the name and UUID indexes of the server player list.
    private static void reindex(Object nmsPlayer, UUID oldId, String oldName, UUID id, String name) {
        final Object server = fieldOrByType(nmsPlayer, "server", MINECRAFT_SERVER);
        final Object playerList = callOrBySignature(server, "getPlayerList", PLAYER_LIST, new Class<?>[0]);
        final Map<UUID, Object> byUuid = fieldOrByGeneric(playerList, "playersByUUID", Map.class, UUID.class);
        final Map<String, Object> byName = fieldOrByGeneric(playerList, "playersByName", Map.class, String.class);
        byUuid.remove(oldId);
        byUuid.put(id, nmsPlayer);
        byName.remove(oldName.toLowerCase(Locale.ROOT));
        byName.put(name.toLowerCase(Locale.ROOT), nmsPlayer);
        rekeyEntityLookup(nmsPlayer, oldId, id);
    }

    /// Paper-only: re-keys the moonrise entity lookup so the renamed entity is removed cleanly on quit and a
    /// second duplicate does not collide on the old UUID. Absent on Spigot, where ChunkMap is keyed by int id.
    private static void rekeyEntityLookup(Object nmsPlayer, UUID oldId, UUID id) {
        try {
            final Object lookup = invoke(invoke(nmsPlayer, "level"), "moonrise$getEntityLookup");
            final Map<UUID, Object> byUuid = field(lookup, "entityByUUID");
            byUuid.remove(oldId);
            byUuid.put(id, nmsPlayer);
        } catch (ReflectedApiException e) {
            // no moonrise entity lookup on this runtime
        }
    }

    /// Re-sends the player to the client so the new nickname becomes visible.
    public static void resync(Player player) {
        try {
            final Method refreshPlayer = player.getClass().getDeclaredMethod("refreshPlayer");
            refreshPlayer.setAccessible(true);
            refreshPlayer.invoke(player);
        } catch (ReflectiveOperationException e) {
            player.spigot().respawn();
        }
    }

    /// A copy of the authlib GameProfile with the given name and UUID, keeping properties.
    private static Object renamedProfile(Object profile, String name, UUID id) {
        try {
            final Class<?> profileClass = profile.getClass();
            final Object properties = access(profile, "properties", "getProperties");
            try {
                final Class<?> propertyMapClass = Class.forName("com.mojang.authlib.properties.PropertyMap");
                return profileClass.getConstructor(UUID.class, String.class, propertyMapClass)
                        .newInstance(id, name, properties);
            } catch (NoSuchMethodException | ClassNotFoundException e) {
                final Object renamed = profileClass.getConstructor(UUID.class, String.class).newInstance(id, name);
                setProperties(renamed, properties); // authlib 6 has no properties constructor
                return renamed;
            }
        } catch (ReflectiveOperationException e) {
            throw new ReflectedApiException(e);
        }
    }

    /// Writes the properties into the final field of a GameProfile built without them.
    private static void setProperties(Object profile, Object properties) throws ReflectiveOperationException {
        final Field propertiesField = profile.getClass().getDeclaredField("properties");
        propertiesField.setAccessible(true);
        propertiesField.set(profile, properties);
    }

    /// Invokes the first zero-argument method present on the target.
    private static Object access(Object target, String... methodNames) throws NoSuchMethodException {
        for (final String methodName : methodNames) {
            try {
                return target.getClass().getMethod(methodName).invoke(target);
            } catch (NoSuchMethodException e) {
                // try the next known name
            } catch (IllegalAccessException | InvocationTargetException e) {
                throw new ReflectedApiException(e);
            }
        }
        throw new NoSuchMethodException(String.join(", ", methodNames));
    }
}
