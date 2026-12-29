package com.pixplaze.qr;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.nayuki.qrcodegen.QrCode;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/// A boss bar is a single centered line. Each glyph draws a 2×2 block of modules.
/// All rows share one bitmap, with a different vertical offset and character range per row.
final class QrFont {
    private static final int TILES = 23; // QR versions 1–5 plus a quiet zone of at least four modules
    private static final int TILE_SIZE = 4;
    private static final int PATTERNS = 16;
    private static final char FIRST = '\uE900';
    private static final char KERN = '\uE8FE';
    private static final char RETURN = '\uE8FF';

    private QrFont() {}

    static String title(String url) {
        var qr = QrCode.encodeText(url, QrCode.Ecc.MEDIUM);
        int margin = (TILES * 2 - qr.size) / 2;
        if (margin < 4) {
            throw new IllegalArgumentException("Sign-in URL exceeds the QR font capacity");
        }
        var line = new StringBuilder();
        for (int row = 0; row < TILES; row++) {
            if (row > 0) line.append(RETURN);
            for (int col = 0; col < TILES; col++) {
                int bits = 0;
                for (int i = 0; i < 4; i++) {
                    // Nayuki returns white outside the matrix.
                    if (qr.getModule(col * 2 + i % 2 - margin, row * 2 + i / 2 - margin)) {
                        bits |= 1 << i;
                    }
                }
                line.append(glyph(row, bits)).append(KERN);
            }
        }
        return line.toString();
    }

    private static char glyph(int row, int pattern) {
        return (char) (FIRST + row * PATTERNS + pattern);
    }

    private static String font() {
        var providers = new JsonArray();
        var advances = new JsonObject();
        advances.addProperty(String.valueOf(KERN), -1); // bitmap glyphs add one pixel of spacing
        advances.addProperty(String.valueOf(RETURN), -TILES * TILE_SIZE);
        var space = new JsonObject();
        space.addProperty("type", "space");
        space.add("advances", advances);
        providers.add(space);
        for (int row = 0; row < TILES; row++) {
            var chars = new StringBuilder();
            for (int pattern = 0; pattern < PATTERNS; pattern++) chars.append(glyph(row, pattern));
            var bitmap = new JsonObject();
            bitmap.addProperty("type", "bitmap");
            bitmap.addProperty("file", "pixplaze:font/qr.png");
            bitmap.addProperty("height", TILE_SIZE);
            bitmap.addProperty("ascent", -12 - row * TILE_SIZE); // below the vanilla bar
            var lines = new JsonArray();
            lines.add(chars.toString());
            bitmap.add("chars", lines);
            providers.add(bitmap);
        }
        var font = new JsonObject();
        font.add("providers", providers);
        return font.toString();
    }

    /// Build once per plugin load. The ZIP contains only the shared font.
    static byte[] pack() throws IOException {
        var atlas = new BufferedImage(PATTERNS * 2, 2, BufferedImage.TYPE_INT_RGB);
        for (int pattern = 0; pattern < PATTERNS; pattern++) {
            for (int i = 0; i < 4; i++) {
                atlas.setRGB(pattern * 2 + i % 2, i / 2, (pattern & (1 << i)) == 0 ? 0xFFFFFF : 0);
            }
        }
        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            entry(zip, "pack.mcmeta");
            zip.write("""
                    {"pack":{"description":"Pixplaze login QR","pack_format":46,
                    "supported_formats":[22,84],"min_format":22,"max_format":84}}
                    """.getBytes(StandardCharsets.UTF_8));
            entry(zip, "assets/minecraft/font/default.json");
            zip.write(font().getBytes(StandardCharsets.UTF_8));
            entry(zip, "assets/pixplaze/textures/font/qr.png");
            ImageIO.write(atlas, "png", zip);
        }
        return out.toByteArray();
    }

    private static void entry(ZipOutputStream zip, String path) throws IOException {
        var entry = new ZipEntry(path);
        entry.setTimeLocal(LocalDateTime.of(2020, 1, 1, 0, 0)); // stable client cache key
        zip.putNextEntry(entry);
    }
}
