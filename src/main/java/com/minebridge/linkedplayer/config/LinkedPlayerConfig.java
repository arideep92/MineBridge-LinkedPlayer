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
    String hmacSecretFile,
    int discordCodeEntryPerMinute,
    int maxFailedEntriesPerCode,
    int maxCodeGenerationAttempts,
    boolean roleSyncEnabled,
    String roleGuildId,
    String linkedRoleId,
    boolean removeRoleOnUnlink,
    int roleSyncMaxRetries,
    int auditRetentionDays,
    boolean banSyncEnabled,
    String banSyncGuildId,
    boolean banSyncAutoUnban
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
            hmacSecretFile,
            5,
            3,
            5,
            false,
            "",
            "",
            true,
            3,
            90,
            false,
            "",
            false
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
        if (discordCodeEntryPerMinute <= 0 || discordCodeEntryPerMinute > 1000) {
            throw new IllegalArgumentException(
                "verification.code-entry-per-minute must be 1..1000");
        }
        if (maxFailedEntriesPerCode < 0 || maxFailedEntriesPerCode > 100) {
            throw new IllegalArgumentException(
                "verification.max-failed-entries-per-code must be 0..100");
        }
        if (maxCodeGenerationAttempts < 1 || maxCodeGenerationAttempts > 20) {
            throw new IllegalArgumentException(
                "linking.max-code-generation-attempts must be 1..20");
        }
        if (roleSyncMaxRetries < 0 || roleSyncMaxRetries > 10) {
            throw new IllegalArgumentException("roles.max-retries must be 0..10");
        }
        if (auditRetentionDays < 0 || auditRetentionDays > 3650) {
            throw new IllegalArgumentException("audit.retention-days must be 0..3650 (0 = keep forever)");
        }
        validateOptionalSnowflake(roleGuildId, "roles.guild-id");
        validateOptionalSnowflake(linkedRoleId, "roles.linked-role-id");
        validateOptionalSnowflake(banSyncGuildId, "ban-sync.guild-id");
        if (roleSyncEnabled
            && (roleGuildId == null || roleGuildId.isBlank()
                || linkedRoleId == null || linkedRoleId.isBlank())) {
            throw new IllegalArgumentException(
                "roles.enabled requires roles.guild-id and roles.linked-role-id");
        }
        if (banSyncEnabled && (banSyncGuildId == null || banSyncGuildId.isBlank())) {
            throw new IllegalArgumentException("ban-sync.enabled requires ban-sync.guild-id");
        }
        if (requireOnlineMode && authMode == AuthMode.TRUSTED_PROXY) {
            throw new IllegalArgumentException(
                "auth.mode=TRUSTED_PROXY requires security.require-online-mode=false");
        }
        if (!requireOnlineMode && authMode == AuthMode.PREMIUM) {
            throw new IllegalArgumentException(
                "auth.mode=PREMIUM requires security.require-online-mode=true");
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
            yaml.getString("hmac.secret-file", "hmac.key"),
            yaml.getInt("verification.code-entry-per-minute", 5),
            yaml.getInt("verification.max-failed-entries-per-code", 3),
            yaml.getInt("linking.max-code-generation-attempts", 5),
            yaml.getBoolean("roles.enabled", false),
            yaml.getString("roles.guild-id", ""),
            yaml.getString("roles.linked-role-id", ""),
            yaml.getBoolean("roles.remove-on-unlink", true),
            yaml.getInt("roles.max-retries", 3),
            yaml.getInt("audit.retention-days", 90),
            yaml.getBoolean("ban-sync.enabled", false),
            yaml.getString("ban-sync.guild-id", ""),
            yaml.getBoolean("ban-sync.auto-unban", false)
        );

        if (!config.requireOnlineMode()) {
            plugin.getLogger().warning(
                "security.require-online-mode is false (auth.mode=" + config.authMode() + "). "
                    + "TRUSTED_PROXY requires Paper Velocity modern forwarding "
                    + "(proxies.velocity.enabled=true, online-mode=true, and secret set in "
                    + "paper-global.yml) PLUS backend network isolation (firewall/private network). "
                    + "The plugin cannot independently verify backend network isolation.");
        }
        return config;
    }

    private static void validateOptionalSnowflake(String value, String setting) {
        if (value == null || value.isBlank()) {
            return;
        }
        String trimmed = value.trim();
        boolean ok = trimmed.length() >= 17 && trimmed.length() <= 19
            && trimmed.charAt(0) != '0';
        if (ok) {
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (c < '0' || c > '9') {
                    ok = false;
                    break;
                }
            }
        }
        if (ok) {
            try {
                ok = Long.parseLong(trimmed) > 0L;
            } catch (NumberFormatException e) {
                ok = false;
            }
        }
        if (!ok) {
            throw new IllegalArgumentException(
                setting + " must be blank or a valid Discord snowflake");
        }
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
