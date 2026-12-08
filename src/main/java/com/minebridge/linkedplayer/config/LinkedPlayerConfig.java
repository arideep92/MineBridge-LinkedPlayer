package com.minebridge.linkedplayer.config;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Objects;

public record LinkedPlayerConfig(
    boolean requireOnlineMode,
    int codeLifetimeSeconds,
    int confirmationLifetimeSeconds,
    String databaseFile,
    int busyTimeoutMillis,
    String hmacSecretFile
) {
    public LinkedPlayerConfig {
        if (codeLifetimeSeconds <= 0 || codeLifetimeSeconds > 86_400) {
            throw new IllegalArgumentException("linking.code-lifetime-seconds must be 1..86400");
        }
        if (confirmationLifetimeSeconds <= 0 || confirmationLifetimeSeconds > 86_400) {
            throw new IllegalArgumentException(
                "linking.confirmation-lifetime-seconds must be 1..86400");
        }
        if (busyTimeoutMillis < 100 || busyTimeoutMillis > 60_000) {
            throw new IllegalArgumentException(
                "database.busy-timeout-millis must be 100..60000");
        }
        validateRelativeFile(databaseFile, "database.file");
        validateRelativeFile(hmacSecretFile, "hmac.secret-file");
    }

    public static LinkedPlayerConfig load(JavaPlugin plugin) {
        Objects.requireNonNull(plugin, "plugin");
        plugin.saveDefaultConfig();
        FileConfiguration yaml = plugin.getConfig();

        LinkedPlayerConfig config = new LinkedPlayerConfig(
            yaml.getBoolean("security.require-online-mode", true),
            yaml.getInt("linking.code-lifetime-seconds", 300),
            yaml.getInt("linking.confirmation-lifetime-seconds", 300),
            yaml.getString("database.file", "linked-player.db"),
            yaml.getInt("database.busy-timeout-millis", 5000),
            yaml.getString("hmac.secret-file", "hmac.key")
        );

        if (!config.requireOnlineMode()) {
            plugin.getLogger().warning(
                "Offline-mode UUID linking is enabled. UUIDs are not independently "
                    + "authenticated. Use only with authenticated proxy forwarding, "
                    + "matching proxy/backend configuration, and a network-isolated backend.");
        }
        return config;
    }

    private static void validateRelativeFile(String value, String setting) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(setting + " must not be blank");
        }
        try {
            Path path = Path.of(value);
            if (path.isAbsolute() || path.getNameCount() == 0
                || path.normalize().startsWith(Path.of(".."))) {
                throw new IllegalArgumentException(setting + " must be a relative file name");
            }
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException(setting + " is invalid", e);
        }
    }
}
