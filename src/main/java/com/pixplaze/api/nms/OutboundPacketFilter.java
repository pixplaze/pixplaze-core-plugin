package com.pixplaze.api.nms;

import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.RecordComponent;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/// Outbound-only netty handler that hides the world from a not-yet-signed-in client: every
/// clientbound packet is dropped except a keep-set (connection, chat, titles, player list, the
/// player's own abilities and respawn) and the position sync, which is rewritten to a fixed spot.
/// The login and respawn packets are kept but rebuilt with an empty lastDeathLocation, so the
/// player's death history does not leak either.
/// Server state is untouched; the filter is removed on sign-in and the world is re-sent.
@Sharable
public final class OutboundPacketFilter extends ChannelDuplexHandler {

    /// Shared instance: the handler is stateless, safe to add to several pipelines.
    public static final OutboundPacketFilter INSTANCE = new OutboundPacketFilter();

    private static final String GAME = "net.minecraft.network.protocol.game.";
    private static final String COMMON = "net.minecraft.network.protocol.common.";
    private static final String LAST_DEATH = "lastDeathLocation";

    /// Y of the frozen position: above the overworld build height (maxY 319), so the client's
    /// level-load tracker sees the player outside the build height and skips waiting for the
    /// chunk under its feet — which this filter never sends — letting the frozen client into
    /// the world at once instead of after the 30 s client-side load timeout.
    private static final double FAKE_POSITION_Y = 512.0;

    /// Clientbound packets the frozen client still needs. Each entry lists the candidate class
    /// names to try in order: the Mojang name first, the Spigot obfuscated-mapping name second.
    private static final String[][] KEEP = {
            {COMMON + "ClientboundKeepAlivePacket"},
            {COMMON + "ClientboundDisconnectPacket"},
            {COMMON + "ClientboundCustomPayloadPacket"},
            {COMMON + "ClientboundPingPacket"},
            {COMMON + "ClientboundResourcePackPushPacket"},
            {COMMON + "ClientboundResourcePackPopPacket"},
            {COMMON + "ClientboundUpdateTagsPacket"},
            {COMMON + "ClientboundTransferPacket"},
            {COMMON + "ClientboundServerLinksPacket"},
            {COMMON + "ClientboundStoreCookiePacket"},
            {COMMON + "ClientboundClearDialogPacket"},
            {COMMON + "ClientboundShowDialogPacket"},
            {GAME + "ClientboundPlayerInfoUpdatePacket"},
            {GAME + "ClientboundPlayerInfoRemovePacket"},
            {GAME + "ClientboundTabListPacket", GAME + "PacketPlayOutPlayerListHeaderFooter"},
            {GAME + "ClientboundSystemChatPacket"},
            {GAME + "ClientboundPlayerChatPacket"},
            {GAME + "ClientboundDisguisedChatPacket"},
            {GAME + "ClientboundCustomChatCompletionsPacket"},
            {GAME + "ClientboundSetTitleTextPacket"},
            {GAME + "ClientboundSetSubtitleTextPacket"},
            {GAME + "ClientboundSetActionBarTextPacket"},
            {GAME + "ClientboundClearTitlesPacket"},
            {GAME + "ClientboundSetTitlesAnimationPacket"},
            {GAME + "ClientboundTickingStatePacket"},
            {GAME + "ClientboundTickingStepPacket"},
            {GAME + "ClientboundSetSimulationDistancePacket"},
            {GAME + "ClientboundServerDataPacket"},
            // Carries LEVEL_CHUNKS_LOAD_START, which moves the client out of its level-loading
            // screen; without it a frozen client waits forever (that state has no timeout).
            {GAME + "ClientboundGameEventPacket"},
            {GAME + "ClientboundPlayerAbilitiesPacket", GAME + "PacketPlayOutAbilities"},
            {GAME + "ClientboundCommandsPacket", GAME + "PacketPlayOutCommands"},
            {GAME + "ClientboundCommandSuggestionsPacket", GAME + "PacketPlayOutTabComplete"},
            {GAME + "ClientboundRespawnPacket", GAME + "PacketPlayOutRespawn"},
            // Chunk-batch flow control: the client acks a finished batch, which unblocks the
            // server's chunk sender; dropping them would stall the post-sign-in world re-send.
            {GAME + "ClientboundChunkBatchStartPacket"},
            {GAME + "ClientboundChunkBatchFinishedPacket"},
    };

    private static boolean resolved;
    private static Set<Class<?>> keepSet;
    private static Class<?> positionClass;
    private static RecordComponent[] positionComponents;
    private static RecordComponent[] moveRotationComponents;
    private static Constructor<?> positionConstructor;
    private static Constructor<?> moveRotationConstructor;
    private static Constructor<?> vectorConstructor;
    private static Class<?> loginClass;
    private static Class<?> respawnClass;
    private static Class<?> spawnInfoClass;
    private static Constructor<?> spawnInfoConstructor;
    private static int lastDeathIndex = -1;

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        // Only game-protocol (play phase) packets carry per-player world, position and death data,
        // so only they are filtered. Everything else — pipeline configuration tasks, the login and
        // configuration phases, and connection-level (common) packets — passes through untouched.
        final String msgName = msg.getClass().getName();
        if (!msgName.startsWith(GAME)) {
            ctx.write(msg, promise);
            return;
        }

        resolveOnce();

        if (positionClass != null && positionClass.isInstance(msg)) {
            ctx.write(fakePosition(msg), promise);
        } else if (loginClass != null && loginClass.isInstance(msg)) {
            ctx.write(clearLastDeath(msg, loginClass, 9), promise);
        } else if (respawnClass != null && respawnClass.isInstance(msg)) {
            ctx.write(clearLastDeath(msg, respawnClass, 0), promise);
        } else if (keepSet.contains(msg.getClass())) {
            ctx.write(msg, promise);
        } else {
            ReferenceCountUtil.release(msg);
            promise.setSuccess();
        }
    }

    /// A copy of the position packet pinned to the fake spot, keeping delta movement and rotation.
    private static Object fakePosition(Object msg) {
        try {
            final Object change = component(msg, positionComponents[1]);
            final Object deltaMovement = component(change, moveRotationComponents[1]);
            final float yRot = (float) component(change, moveRotationComponents[2]);
            final float xRot = (float) component(change, moveRotationComponents[3]);
            final Object origin = vectorConstructor.newInstance(0.0, FAKE_POSITION_Y, 0.0);
            final Object pinned = moveRotationConstructor.newInstance(origin, deltaMovement, yRot, xRot);
            final int id = (int) component(msg, positionComponents[0]);
            final Object relatives = component(msg, positionComponents[2]);
            return positionConstructor.newInstance(id, pinned, relatives);
        } catch (ReflectiveOperationException e) {
            return msg; // reconstruction failed — let the original through rather than drop it
        }
    }

    /// A copy of a login or respawn packet whose spawn info carries an empty lastDeathLocation.
    private static Object clearLastDeath(Object msg, Class<?> packetClass, int spawnInfoIndex) {
        try {
            final RecordComponent[] packetComponents = packetClass.getRecordComponents();
            final Object spawnInfo = component(msg, packetComponents[spawnInfoIndex]);
            if (spawnInfo == null || lastDeathIndex < 0) {
                return msg;
            }
            final RecordComponent[] infoComponents = spawnInfoClass.getRecordComponents();
            final Object lastDeath = component(spawnInfo, infoComponents[lastDeathIndex]);
            if (lastDeath == null || ((Optional<?>) lastDeath).isEmpty()) {
                return msg; // nothing to hide
            }
            final Object[] infoArgs = new Object[infoComponents.length];
            for (int i = 0; i < infoComponents.length; i++) {
                infoArgs[i] = component(spawnInfo, infoComponents[i]);
            }
            infoArgs[lastDeathIndex] = Optional.empty();
            final Object[] packetArgs = new Object[packetComponents.length];
            for (int i = 0; i < packetComponents.length; i++) {
                packetArgs[i] = component(msg, packetComponents[i]);
            }
            packetArgs[spawnInfoIndex] = spawnInfoConstructor.newInstance(infoArgs);
            return canonicalConstructor(packetClass, packetComponents).newInstance(packetArgs);
        } catch (ReflectiveOperationException e) {
            return msg; // reconstruction failed — let the original through rather than drop it
        }
    }

    /// The canonical (record) constructor of a record class.
    private static Constructor<?> canonicalConstructor(Class<?> recordClass, RecordComponent[] components) throws NoSuchMethodException {
        final Class<?>[] types = new Class<?>[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
        }
        return recordClass.getConstructor(types);
    }

    /// The value of a record component read from its backing field. Spigot's obfuscated runtime
    /// renames accessor methods away from the component names, so getAccessor() returns null
    /// there; a record's field name always equals its component name.
    private static Object component(Object record, RecordComponent rc) throws ReflectiveOperationException {
        final Field field = record.getClass().getDeclaredField(rc.getName());
        field.setAccessible(true);
        return field.get(record);
    }

    /// Resolves the keep-set and the position packet structure once per runtime.
    private static void resolveOnce() throws NoSuchMethodException {
        if (resolved) {
            return;
        }
        synchronized (OutboundPacketFilter.class) {
            if (resolved) {
                return;
            }
            resolve();
            resolved = true;
        }
    }

    private static void resolve() throws NoSuchMethodException {
        keepSet = new HashSet<>();
        for (final String[] candidates : KEEP) {
            for (final String name : candidates) {
                final Class<?> cls = loadOrNull(name);
                if (cls != null) {
                    keepSet.add(cls);
                    break;
                }
            }
        }

        positionClass = loadOrNull(GAME + "PacketPlayOutPosition");
        if (positionClass == null) {
            positionClass = loadOrNull(GAME + "ClientboundPlayerPositionPacket");
        }
        if (positionClass != null) {
            positionComponents = positionClass.getRecordComponents();
            final Class<?> moveRotation = positionComponents[1].getType();
            moveRotationComponents = moveRotation.getRecordComponents();
            final Class<?> vector = moveRotationComponents[0].getType();
            vectorConstructor = vector.getConstructor(double.class, double.class, double.class);
            moveRotationConstructor = moveRotation.getConstructor(vector, vector, float.class, float.class);
            positionConstructor = positionClass.getConstructor(int.class, moveRotation, Set.class);
        }

        loginClass = loadOrNull(GAME + "PacketPlayOutLogin");
        if (loginClass == null) {
            loginClass = loadOrNull(GAME + "ClientboundLoginPacket");
        }
        respawnClass = loadOrNull(GAME + "PacketPlayOutRespawn");
        if (respawnClass == null) {
            respawnClass = loadOrNull(GAME + "ClientboundRespawnPacket");
        }
        spawnInfoClass = loadOrNull(GAME + "CommonPlayerSpawnInfo");
        if (spawnInfoClass != null) {
            final RecordComponent[] infoComponents = spawnInfoClass.getRecordComponents();
            for (int i = 0; i < infoComponents.length; i++) {
                if (Objects.equals(infoComponents[i].getName(), LAST_DEATH)) {
                    lastDeathIndex = i;
                    break;
                }
            }
            if (lastDeathIndex < 0) {
                // Spigot obfuscates record-component names, so the Mojang name never matches
                // there; lastDeathLocation is the spawn info's only Optional component.
                for (int i = 0; i < infoComponents.length; i++) {
                    if (infoComponents[i].getType() == Optional.class) {
                        lastDeathIndex = i;
                        break;
                    }
                }
            }
            if (lastDeathIndex >= 0) {
                spawnInfoConstructor = canonicalConstructor(spawnInfoClass, infoComponents);
            }
        }
    }

    private static Class<?> loadOrNull(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException e) {
            return null;
        }
    }
}
