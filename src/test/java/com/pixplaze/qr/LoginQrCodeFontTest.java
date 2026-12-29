package com.pixplaze.qr;

import com.google.gson.JsonParser;
import io.nayuki.qrcodegen.QrCode;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

/// Checks that the shared font reproduces the QR matrix for each sign-in URL.
class LoginQrCodeFontTest {
    /// Changing the player code must change the title while keeping the ZIP byte-identical.
    @Test
    void packContainsOnlyReusableResources() throws IOException {
        var before = QrFont.pack();
        var a = QrFont.title("https://example.org/auth?userCode=ABCDEFGH");
        var b = QrFont.title("https://example.org/auth?userCode=ABCDEFGJ");
        assertNotEquals(a, b);
        assertArrayEquals(before, QrFont.pack());
        assertEquals(3, unpack(before).size());
    }

    /// Reads the actual atlas and font metrics to check every tile against the source matrix.
    @Test
    void glyphsReproduceTheMatrixWithWhiteMarginsAndNoGaps() throws IOException {
        var files = unpack(QrFont.pack());
        var atlas = ImageIO.read(new ByteArrayInputStream(files.get("assets/pixplaze/textures/font/qr.png")));
        var font = new String(files.get("assets/minecraft/font/default.json"), StandardCharsets.UTF_8);
        var providers = JsonParser.parseString(font).getAsJsonObject().getAsJsonArray("providers");
        var advances = providers.get(0).getAsJsonObject().getAsJsonObject("advances");
        int side = 2 * (providers.size() - 1);
        for (var url : new String[]{"https://example.org/auth?userCode=QRTS5678", "https://example.org/" + "a".repeat(62)}) {
            var qr = QrCode.encodeText(url, QrCode.Ecc.MEDIUM);
            int pad = (side - qr.size) / 2;
            assertTrue(pad >= 4);
            var text = QrFont.title(url);
            int x = 0, pos = 0;
            for (int row = 0; row < side / 2; row++) {
                var provider = providers.get(row + 1).getAsJsonObject();
                var chars = provider.getAsJsonArray("chars").get(0).getAsString();
                int height = provider.get("height").getAsInt();
                assertEquals(-12 - height * row, provider.get("ascent").getAsInt());
                if (row > 0) x += advances.get(String.valueOf(text.charAt(pos++))).getAsInt();
                assertEquals(0, x);
                for (int col = 0; col < side / 2; col++) {
                    int tile = chars.indexOf(text.charAt(pos++));
                    assertTrue(tile >= 0);
                    for (int dy = 0; dy < 2; dy++) {
                        for (int dx = 0; dx < 2; dx++) {
                            boolean dark = qr.getModule(col * 2 + dx - pad, row * 2 + dy - pad);
                            assertEquals(dark ? 0xFF000000 : 0xFFFFFFFF, atlas.getRGB(tile * 2 + dx, dy));
                        }
                    }
                    x += height + 1 + advances.get(String.valueOf(text.charAt(pos++))).getAsInt();
                    assertEquals((col + 1) * height, x);
                }
            }
            assertEquals(text.length(), pos);
        }
    }

    /// A code that would lose its quiet zone must fall back to chat.
    @Test
    void overlyLongUrlCannotProduceACroppedCode() {
        assertThrows(IllegalArgumentException.class, () -> QrFont.title("https://example.org/" + "a".repeat(128)));
    }

    /// Indexes the generated resources by their paths inside the ZIP.
    private Map<String, byte[]> unpack(byte[] pack) throws IOException {
        var entries = new HashMap<String, byte[]>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(pack))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                entries.put(entry.getName(), zip.readAllBytes());
            }
        }
        return entries;
    }
}
