package com.pixplaze.api.nms;

import com.pixplaze.api.reflection.Reflection;
import com.pixplaze.api.reflection.ReflectedApiException;
import io.netty.channel.Channel;
import io.netty.channel.ChannelPipeline;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;

/// Reflective access to NMS and authlib.
public final class Nms {

    private static final Class<?> GAME_PROFILE = load("com.mojang.authlib.GameProfile");
    private static final Class<?> MINECRAFT_SERVER = load("net.minecraft.server.MinecraftServer");
    private static final Class<?> PLAYER_LIST = load("net.minecraft.server.players.PlayerList");
    private static final Class<?> COMMON_LISTENER = load("net.minecraft.server.network.ServerCommonPacketListenerImpl");
    /// One of the two connection types exists per runtime: Spigot keeps NetworkManager, Paper renamed it Connection.
    private static final Class<?> NETWORK_MANAGER = loadOrNull("net.minecraft.network.NetworkManager");
    private static final Class<?> CONNECTION = loadOrNull("net.minecraft.network.Connection");
    /// Level types differ per runtime: Paper Level, Spigot World.
    private static final Class<?> LEVEL = loadOrNull("net.minecraft.world.level.Level");
    private static final Class<?> WORLD = loadOrNull("net.minecraft.world.level.World");
    /// Chunk-provider and chunk-map types differ per runtime.
    private static final Class<?> CHUNK_PROVIDER = loadOrNull("net.minecraft.server.level.ChunkProviderServer");
    private static final Class<?> CHUNK_CACHE = loadOrNull("net.minecraft.server.level.ServerChunkCache");
    private static final Class<?> PLAYER_CHUNK_MAP = loadOrNull("net.minecraft.server.level.PlayerChunkMap");
    private static final Class<?> CHUNK_MAP = loadOrNull("net.minecraft.server.level.ChunkMap");
    /// Connection-listener types differ per runtime.
    private static final Class<?> SERVER_CONNECTION_LISTENER = loadOrNull("net.minecraft.server.network.ServerConnectionListener");
    private static final Class<?> SERVER_CONNECTION = loadOrNull("net.minecraft.server.network.ServerConnection");
    private static final Class<?> INT_2_OBJECT_MAP = loadOrNull("it.unimi.dsi.fastutil.ints.Int2ObjectMap");
    private static final String FILTER_NAME = "pixplaze-outbound-filter";

    private Nms() {}

    private static Class<?> load(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException e) {
            throw new ReflectedApiException(e);
        }
    }

    private static Class<?> loadOrNull(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException e) {
            return null;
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
        refreshTabList(nmsPlayer, id);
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

    /// Re-sends the player's tab-list entry so every client shows the new name. The client keeps
    /// the profile it first saw for a UUID (putIfAbsent), so the stale entry is removed first and
    /// a fresh one added; both packets exist on every runtime and pass the outbound filter.
    /// Best effort — a missing method only leaves the tab list stale, the rename itself stands.
    private static void refreshTabList(Object nmsPlayer, UUID id) {
        try {
            final Object server = fieldOrByType(nmsPlayer, "server", MINECRAFT_SERVER);
            final Object playerList = callOrBySignature(server, "getPlayerList", PLAYER_LIST, new Class<?>[0]);
            final Class<?> packetClass = loadOrNull("net.minecraft.network.protocol.Packet");
            if (packetClass == null) {
                return;
            }
            final Class<?> removeClass = loadOrNull("net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket");
            if (removeClass != null) {
                final Object removePacket = removeClass.getConstructor(List.class).newInstance(List.of(id));
                callOrBySignature(playerList, "broadcastAll", void.class, new Class<?>[]{packetClass}, removePacket);
            }
            final Class<?> updateClass = loadOrNull("net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket");
            if (updateClass != null) {
                final Object updatePacket = callStaticBySignature(updateClass, updateClass,
                        new Class<?>[]{Collection.class}, List.of(nmsPlayer));
                callOrBySignature(playerList, "broadcastAll", void.class, new Class<?>[]{packetClass}, updatePacket);
            }
        } catch (ReflectiveOperationException | ReflectedApiException e) {
            // the tab list keeps the stale name; nothing else to repair here
        }
    }

    /// Invokes a static method by its return and parameter types, for runtimes that rename methods
    /// away from the Mojang names (Spigot obfuscates them).
    private static Object callStaticBySignature(Class<?> type, Class<?> returnType, Class<?>[] parameterTypes, Object... parameters) {
        for (final Method method : type.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers())
                    && method.getReturnType() == returnType
                    && java.util.Arrays.equals(method.getParameterTypes(), parameterTypes)) {
                method.setAccessible(true);
                try {
                    return method.invoke(null, parameters);
                } catch (IllegalAccessException | InvocationTargetException e) {
                    throw new ReflectedApiException(e);
                }
            }
        }
        throw new ReflectedApiException(new NoSuchMethodException(type.getName()));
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

    /// Installs the outbound packet filter on the player's connection; idempotent.
    public static void installFilter(Player player) {
        installFilterOn(channel(handle(player)));
    }

    /// Removes the outbound packet filter from the player's connection.
    public static void removeFilter(Player player) {
        final ChannelPipeline pipeline = channel(handle(player)).pipeline();
        if (pipeline.get(FILTER_NAME) != null) {
            pipeline.remove(FILTER_NAME);
        }
    }

    /// Installs the filter on the connection matching a pre-login address, so the login packet and
    /// the first teleport are hidden too; false when no connection matched (the freeze-time install
    /// is the safety net).
    public static boolean installFilterFor(InetAddress address) {
        try {
            final Object server = MinecraftServer.produce(Nms.class);
            final Object listener = fieldAssignable(server, SERVER_CONNECTION_LISTENER, SERVER_CONNECTION);
            final List<Object> connections = new ArrayList<>();
            collectFields(listener, List.class, connections);
            collectFields(listener, Queue.class, connections);
            for (final Object connection : connections) {
                final Channel channel = (Channel) fieldAssignable(connection, Channel.class);
                if (matchesAddress(channel, address)) {
                    installFilterOn(channel);
                    return true;
                }
            }
            return false;
        } catch (ReflectedApiException | ReflectiveOperationException e) {
            return false;
        }
    }

    /// Re-sends the world to the client after the filter is removed: chunks, entities, inventory
    /// and the real position.
    public static void resyncWorld(Player player) {
        final Object nmsPlayer = handle(player);
        final Object chunkMap = chunkMap(nmsPlayer);
        final Class<?>[] playerParam = {nmsPlayer.getClass()};
        // Chunks: drop and re-add the player to the chunk tracking so the view is recomputed and re-sent.
        callUpdatePlayerStatus(chunkMap, playerParam, nmsPlayer, false);
        callUpdatePlayerStatus(chunkMap, playerParam, nmsPlayer, true);
        // Entities: the frozen client is already in seenBy, so remove-then-update re-sends each one.
        final Object entityMap = fieldOrByType(chunkMap, "entityMap", INT_2_OBJECT_MAP);
        final Collection<?> trackers = Reflection.wrap(entityMap).call("values");
        for (final Object tracker : trackers) {
            resyncEntity(tracker, playerParam, nmsPlayer);
        }
        // Inventory and the real position.
        player.updateInventory();
        player.teleport(player.getLocation());
    }

    /// The netty channel of a player's connection, resolved structurally across runtimes.
    private static Channel channel(Object nmsPlayer) {
        final Object listener = fieldAssignable(nmsPlayer, COMMON_LISTENER);
        final Object networkManager = fieldAssignable(listener, NETWORK_MANAGER, CONNECTION);
        return (Channel) fieldAssignable(networkManager, Channel.class);
    }

    private static void installFilterOn(Channel channel) {
        final ChannelPipeline pipeline = channel.pipeline();
        if (pipeline.get(FILTER_NAME) == null) {
            pipeline.addLast(FILTER_NAME, OutboundPacketFilter.INSTANCE);
        }
    }

    private static boolean matchesAddress(Channel channel, InetAddress address) {
        final var remote = channel.remoteAddress();
        return remote instanceof InetSocketAddress remoteAddress
                && remoteAddress.getAddress() != null
                && remoteAddress.getAddress().equals(address);
    }

    /// The chunk map of the player's level: PlayerChunkMap on Spigot, ChunkMap on Paper.
    private static Object chunkMap(Object nmsPlayer) {
        final Object level = fieldAssignable(nmsPlayer, LEVEL, WORLD);
        final Object provider = fieldAssignable(level, CHUNK_PROVIDER, CHUNK_CACHE);
        return fieldAssignable(provider, PLAYER_CHUNK_MAP, CHUNK_MAP);
    }

    private static void callUpdatePlayerStatus(Object chunkMap, Class<?>[] playerParam, Object nmsPlayer, boolean track) {
        final Class<?>[] types = withBoolean(playerParam);
        try {
            callDeclared(chunkMap, "updatePlayerStatus", types, nmsPlayer, track);
        } catch (ReflectedApiException e) {
            callDeclared(chunkMap, "a", types, nmsPlayer, track); // Spigot obfuscated name
        }
    }

    private static void resyncEntity(Object tracker, Class<?>[] playerParam, Object nmsPlayer) {
        try {
            callDeclared(tracker, "removePlayer", playerParam, nmsPlayer);
            callDeclared(tracker, "updatePlayer", playerParam, nmsPlayer);
        } catch (ReflectedApiException e) {
            callDeclared(tracker, "a", playerParam, nmsPlayer); // Spigot: remove from seenBy
            callDeclared(tracker, "b", playerParam, nmsPlayer); // Spigot: re-send to seenBy
        }
    }

    /// The first field (nearest class first) whose type is assignable to any candidate.
    private static Object fieldAssignable(Object target, Class<?>... candidates) {
        for (Class<?> current = target.getClass(); current != null && current != Object.class; current = current.getSuperclass()) {
            for (final Field field : current.getDeclaredFields()) {
                for (final Class<?> candidate : candidates) {
                    if (candidate != null && candidate.isAssignableFrom(field.getType())) {
                        field.setAccessible(true);
                        try {
                            return field.get(target);
                        } catch (IllegalAccessException e) {
                            throw new ReflectedApiException(e);
                        }
                    }
                }
            }
        }
        throw new ReflectedApiException(new NoSuchFieldException(java.util.Arrays.stream(candidates)
                .map(Class::getName).collect(java.util.stream.Collectors.joining(", "))));
    }

    /// Adds the values of every field whose type is assignable to the given collection type.
    private static void collectFields(Object target, Class<?> collectionType, List<Object> out) {
        for (Class<?> current = target.getClass(); current != null && current != Object.class; current = current.getSuperclass()) {
            for (final Field field : current.getDeclaredFields()) {
                if (collectionType.isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    try {
                        out.addAll((Collection<?>) field.get(target));
                    } catch (IllegalAccessException e) {
                        throw new ReflectedApiException(e);
                    }
                }
            }
        }
    }

    /// Invokes a method declared on the target or its superclasses, including non-public ones.
    private static Object callDeclared(Object target, String name, Class<?>[] parameterTypes, Object... parameters) {
        for (Class<?> current = target.getClass(); current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                final Method method = current.getDeclaredMethod(name, parameterTypes);
                method.setAccessible(true);
                return method.invoke(target, parameters);
            } catch (NoSuchMethodException e) {
                // try the next superclass
            } catch (IllegalAccessException | InvocationTargetException e) {
                throw new ReflectedApiException(e);
            }
        }
        throw new ReflectedApiException(new NoSuchMethodException(name));
    }

    private static Class<?>[] withBoolean(Class<?>[] prefix) {
        final Class<?>[] result = new Class<?>[prefix.length + 1];
        System.arraycopy(prefix, 0, result, 0, prefix.length);
        result[prefix.length] = boolean.class;
        return result;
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
