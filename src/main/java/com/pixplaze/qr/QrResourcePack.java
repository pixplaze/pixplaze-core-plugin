package com.pixplaze.qr;

/// Public download URL, ZIP contents and Minecraft resource pack hash.
public record QrResourcePack(String url, byte[] zip, byte[] hash) {}
