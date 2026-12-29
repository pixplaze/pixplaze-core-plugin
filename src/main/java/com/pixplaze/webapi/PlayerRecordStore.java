package com.pixplaze.webapi;

import com.google.gson.JsonParseException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/// Player files {@code players/<first two UUID chars>/<uuid>.json}: 256 subfolders keep big servers
/// (millions of players) usable by hosting panels, FTP and backups. Written atomically.
final class PlayerRecordStore {

    private final Path root;

    PlayerRecordStore(Path root) {
        this.root = root;
    }

    Optional<PlayerRecord> load(UUID id) {
        final var file = fileOf(id);
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(PixplazeHttpClient.json.fromJson(Files.readString(file, StandardCharsets.UTF_8), PlayerRecord.class));
        } catch (IOException | JsonParseException e) {
            throw new IllegalStateException("Cannot read " + file + ": " + e.getMessage(), e);
        }
    }

    void save(PlayerRecord record) {
        AtomicFiles.write(fileOf(record.id()), PixplazeHttpClient.json.toJson(record));
    }

    /// Resolve saved sessions without a blocking profile lookup or a guessed offline UUID.
    /// Return at most two matches so callers can reject ambiguous nicknames.
    List<UUID> sessionsNamed(String name) throws IOException {
        if (!Files.isDirectory(root)) return List.of();
        var matches = new ArrayList<UUID>(2);
        try (var files = Files.find(root, 2, (path, attrs) ->
                attrs.isRegularFile() && path.getFileName().toString().endsWith(".json"))) {
            var iterator = files.iterator();
            while (matches.size() < 2 && iterator.hasNext()) {
                var file = iterator.next();
                var filename = file.getFileName().toString();
                final UUID id;
                try {
                    id = UUID.fromString(filename.substring(0, filename.length() - 5));
                } catch (IllegalArgumentException invalidFilename) {
                    continue;
                }
                if (!file.equals(fileOf(id))) continue;
                load(id).filter(record -> id.equals(record.id()) && record.hasTokens()
                        && name.equalsIgnoreCase(record.username())).ifPresent(record -> matches.add(id));
            }
        }
        return matches;
    }

    /// Clear tokens and IP trust atomically before handing the previous refresh token to the gateway.
    Optional<String> signOut(UUID id, String name) {
        var record = load(id).orElse(null);
        if (record == null) return Optional.empty();
        if (!id.equals(record.id()) || !name.equalsIgnoreCase(record.username())) {
            throw new IllegalStateException("Player identity changed during logout for " + id);
        }
        save(record.withoutTokens());
        return Optional.ofNullable(record.refreshToken());
    }

    private Path fileOf(UUID id) {
        final var name = id.toString();
        return root.resolve(name.substring(0, 2)).resolve(name + ".json");
    }
}
