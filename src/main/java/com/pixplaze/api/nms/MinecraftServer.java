package com.pixplaze.api.nms;

import java.lang.reflect.InvocationTargetException;

public final class MinecraftServer {
    private MinecraftServer() {
    }

    public static Object produce() throws ClassNotFoundException, NoSuchMethodException, InvocationTargetException, IllegalAccessException {
        final var minecraftServerClass = Class.forName("net.minecraft.server.MinecraftServer");
        final var getMinecraftServerMethod = minecraftServerClass.getMethod("getServer");
        return getMinecraftServerMethod.invoke(null);
    }
}
