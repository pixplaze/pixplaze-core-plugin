package com.pixplaze.api.nms;

import java.lang.reflect.InvocationTargetException;

/// Reflective access to the internal Minecraft server (NMS).
public class MinecraftServer {

    /// Returns the server instance by invoking the static {@code getServer()} method.
    public static Object produce(Object producingObject) throws ClassNotFoundException, InvocationTargetException, NoSuchMethodException, IllegalAccessException {
        final var minecraftServerClass = Class.forName("net.minecraft.server.MinecraftServer");
        final var getMinecraftServerMethod = minecraftServerClass.getMethod("getServer");
        return getMinecraftServerMethod.invoke(producingObject);
    }
}
