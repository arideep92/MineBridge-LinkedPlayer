package com.minebridge.linkedplayer.config;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;

public record LinkedPlayerConfig(
    boolean requireOnlineMode,
    AuthMode authMode,
    int codeLifetimeSeconds,
    int confirmationLifetimeSeconds,
    String redeemPermission,
    String statusPermission,
    String unlinkPermission,
    int discordStartPerMinute,
    int minecraftRedeemPerMinute,
    String databaseFile,
    int busyTimeoutMillis,
    String hmacSecretFile
) {
    public enum AuthMode {
        PREMIUM,
        TRUSTED_PROXY,
        SPARK_LOGIN
    }

    public LinkedPlayerConfig(
        boolean requireOnlineMode,
        int codeLifetimeSeconds,
        int confirmationLifetimeSeconds,
        String databaseFile,
        int busyTimeoutMillis,
        String hmacSecretFile) {
        this(
            requireOnlineMode,
            requireOnlineMode ? AuthMode.PREMIUM : AuthMode.TRUSTED_PROXY,
            codeLifetimeSeconds,
            confirmationLifetimeSeconds,
            "linkedplayer.redeem",
            "linkedplayer.status",
            "linkedplayer.unlink",
            5,
            5,
            databaseFile,
            busyTimeoutMillis,
            hmacSecretFile
        );
    }

    public LinkedPlayerConfig {
        Objects.requireNonNull(authMode, "authMode");
        if (codeLifetimeSeconds <= 0 || codeLifetimeSeconds > 86_400) {
            throw new IllegalArgumentException("linking.code-lifetime-seconds must be 1..86400");
        }
        if (confirmationLifetimeSeconds <= 0 || confirmationLifetimeSeconds > 86_400) {
            throw new IllegalArgumentException(
                "linking.confirmation-lifetime-seconds must be 1..86400");
        }
        validatePermission(redeemPermission, "permissions.redeem");
        validatePermission(statusPermission, "permissions.status");
        validatePermission(unlinkPermission, "permissions.unlink");
        if (discordStartPerMinute <= 0 || discordStartPerMinute > 1000) {
            throw new IllegalArgumentException("rate-limit.discord-start-per-minute must be 1..1000");
        }
        if (minecraftRedeemPerMinute <= 0 || minecraftRedeemPerMinute > 1000) {
            throw new IllegalArgumentException("rate-limit.minecraft-redeem-per-minute must be 1..1000");
        }
        if (busyTimeoutMillis < 100 || busyTimeoutMillis > 60_000) {
            throw new IllegalArgumentException(
                "database.busy-timeout-millis must be 100..60000");
        }
        validateRelativeFile(databaseFile, "database.file");
        validateRelativeFile(hmacSecretFile, "hmac.secret-file");
        if (requireOnlineMode && authMode == AuthMode.TRUSTED_PROXY) {
            throw new IllegalArgumentException(
                "auth.mode=TRUSTED_PROXY requires security.require-online-mode=false");
        }
    }

    public static LinkedPlayerConfig load(JavaPlugin plugin) {
        Objects.requireNonNull(plugin, "plugin");
        plugin.saveDefaultConfig();
        FileConfiguration yaml = plugin.getConfig();

        boolean requireOnlineMode = yaml.getBoolean("security.require-online-mode", true);
        String rawAuthMode = yaml.getString("auth.mode",
            requireOnlineMode ? "PREMIUM" : "TRUSTED_PROXY");
        AuthMode authMode;
        try {
            authMode = AuthMode.valueOf(rawAuthMode.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                "Invalid auth.mode '" + rawAuthMode
                    + "'. Supported values: PREMIUM, TRUSTED_PROXY, SPARK_LOGIN", e);
        }

        LinkedPlayerConfig config = new LinkedPlayerConfig(
            requireOnlineMode,
            authMode,
            yaml.getInt("linking.code-lifetime-seconds", 300),
            yaml.getInt("linking.confirmation-lifetime-seconds", 300),
            yaml.getString("permissions.redeem", "linkedplayer.redeem"),
            yaml.getString("permissions.status", "linkedplayer.status"),
            yaml.getString("permissions.unlink", "linkedplayer.unlink"),
            yaml.getInt("rate-limit.discord-start-per-minute", 5),
            yaml.getInt("rate-limit.minecraft-redeem-per-minute", 5),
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

    private static void validatePermission(String value, String setting) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(setting + " must not be blank");
        }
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
