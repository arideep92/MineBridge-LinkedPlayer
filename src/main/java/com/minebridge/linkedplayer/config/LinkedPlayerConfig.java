package com.minebridge.linkedplayer.config;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Logger;

public record LinkedPlayerConfig(
    boolean requireOnlineMode,
    AuthMode authMode,
    String preferredProvider,
    Map<String, Boolean> enabledProviders,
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
        AUTO,
        PREMIUM,
        FLOODGATE,
        TRUSTED_PROXY,
        AUTHME,
        NLOGIN,
        OPENLOGIN,
        LIBRELOGIN,
        LOGINSECURITY,
        SPARK_LOGIN;

        public boolean isOfflineProviderMode() {
            return this == TRUSTED_PROXY
                || this == AUTHME
                || this == NLOGIN
                || this == OPENLOGIN
                || this == LIBRELOGIN
                || this == LOGINSECURITY;
        }
    }

    public LinkedPlayerConfig(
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
        boolean banSyncAutoUnban) {
        this(
            requireOnlineMode,
            authMode,
            "AUTO",
            defaultEnabledProviders(),
            codeLifetimeSeconds,
            confirmationLifetimeSeconds,
            redeemPermission,
            statusPermission,
            unlinkPermission,
            discordStartPerMinute,
            minecraftRedeemPerMinute,
            databaseFile,
            busyTimeoutMillis,
            hmacSecretFile,
            discordCodeEntryPerMinute,
            maxFailedEntriesPerCode,
            maxCodeGenerationAttempts,
            roleSyncEnabled,
            roleGuildId,
            linkedRoleId,
            removeRoleOnUnlink,
            roleSyncMaxRetries,
            auditRetentionDays,
            banSyncEnabled,
            banSyncGuildId,
            banSyncAutoUnban
        );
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
        preferredProvider = preferredProvider == null || preferredProvider.isBlank()
            ? "AUTO" : preferredProvider.trim();
        enabledProviders = enabledProviders == null
            ? defaultEnabledProviders()
            : Collections.unmodifiableMap(new LinkedHashMap<>(enabledProviders));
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
        if (requireOnlineMode && authMode.isOfflineProviderMode()) {
            throw new IllegalArgumentException(
                "auth.mode=" + authMode + " requires security.require-online-mode=false");
        }
        if (!requireOnlineMode && authMode == AuthMode.PREMIUM) {
            throw new IllegalArgumentException(
                "auth.mode=PREMIUM requires security.require-online-mode=true");
        }
    }

    public boolean isProviderEnabled(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            return false;
        }
        String key = normalizeProviderKey(providerId);
        return enabledProviders.getOrDefault(key, true);
    }

    public static Map<String, Boolean> defaultEnabledProviders() {
        Map<String, Boolean> map = new LinkedHashMap<>();
        map.put("floodgate", true);
        map.put("authme", true);
        map.put("sparklogin", true);
        map.put("nlogin", true);
        map.put("openlogin", true);
        map.put("librelogin", true);
        map.put("loginsecurity", true);
        return Collections.unmodifiableMap(map);
    }

    private static String normalizeProviderKey(String raw) {
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if ("liblogin".equals(lower)) {
            return "librelogin";
        }
        if ("spark_login".equals(lower)) {
            return "sparklogin";
        }
        return lower;
    }

    public static LinkedPlayerConfig load(JavaPlugin plugin) {
        Objects.requireNonNull(plugin, "plugin");
        plugin.saveDefaultConfig();
        Path configPath = plugin.getDataFolder().toPath().resolve("config.yml");
        boolean onlineMode = plugin.getServer() != null && plugin.getServer().getOnlineMode();
        return loadFromPath(configPath, onlineMode, plugin.getLogger(), plugin::saveResource);
    }

    public static LinkedPlayerConfig loadFromPath(
            Path configPath,
            boolean serverOnlineMode,
            Logger logger,
            java.util.function.BiConsumer<String, Boolean> saveDefaultCallback) {
        Objects.requireNonNull(configPath, "configPath");
        Logger log = logger != null ? logger : Logger.getLogger(LinkedPlayerConfig.class.getName());
        YamlConfiguration yaml = new YamlConfiguration();
        if (Files.exists(configPath)) {
            try {
                yaml.load(configPath.toFile());
            } catch (IOException | InvalidConfigurationException corrupted) {
                backupConfig(configPath, log);
                log.warning("config.yml was corrupted and backed up. Regenerating default config.yml ("
                    + corrupted.getMessage() + ").");
                if (saveDefaultCallback != null) {
                    saveDefaultCallback.accept("config.yml", true);
                }
                yaml = new YamlConfiguration();
                if (Files.exists(configPath)) {
                    try {
                        yaml.load(configPath.toFile());
                    } catch (IOException | InvalidConfigurationException ignored) {
                        yaml = new YamlConfiguration();
                    }
                }
            }
        }

        boolean requireOnlineMode = yaml.getBoolean("security.require-online-mode", true);
        boolean configModified = false;

        String rawAuthMode = yaml.getString("auth.mode", "AUTO");
        AuthMode authMode = parseAuthModeWithRecovery(rawAuthMode, configPath, log);
        String canonicalMode = authMode.name();
        String trimmedRaw = rawAuthMode == null ? "" : rawAuthMode.trim().toUpperCase(Locale.ROOT);
        if (!trimmedRaw.isEmpty() && !trimmedRaw.equals(canonicalMode)) {
            yaml.set("auth.mode", canonicalMode);
            configModified = true;
        }
        // Keep security.require-online-mode coherent with an explicitly recovered/offline provider mode
        // only when migrating a known alias/recovery to AUTO? Never silently relax require-online-mode
        // for offline providers; if AUTHEME was explicitly configured with require-online-mode=true,
        // keep validation strict so administrators explicitly confirm offline-mode.
        if (configModified && Files.exists(configPath)) {
            try {
                yaml.save(configPath.toFile());
            } catch (IOException saveErr) {
                log.warning("Could not persist migrated auth.mode to config.yml: " + saveErr.getMessage());
            }
        }

        String preferredProvider = normalizePreferredProvider(yaml.getString("auth.provider", "AUTO"));
        Map<String, Boolean> enabledProviders = new LinkedHashMap<>();
        enabledProviders.put("floodgate", yaml.getBoolean("auth.providers.floodgate.enabled", true));
        enabledProviders.put("authme", yaml.getBoolean("auth.providers.authme.enabled", true));
        enabledProviders.put("sparklogin", yaml.getBoolean("auth.providers.sparklogin.enabled", true));
        enabledProviders.put("nlogin", yaml.getBoolean("auth.providers.nlogin.enabled", true));
        enabledProviders.put("openlogin", yaml.getBoolean("auth.providers.openlogin.enabled", true));
        boolean libreEnabled = yaml.contains("auth.providers.librelogin.enabled")
            ? yaml.getBoolean("auth.providers.librelogin.enabled", true)
            : yaml.getBoolean("auth.providers.liblogin.enabled", true);
        enabledProviders.put("librelogin", libreEnabled);
        enabledProviders.put("loginsecurity", yaml.getBoolean("auth.providers.loginsecurity.enabled", true));

        LinkedPlayerConfig config = new LinkedPlayerConfig(
            requireOnlineMode,
            authMode,
            preferredProvider,
            enabledProviders,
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

        if (!config.requireOnlineMode() && config.authMode() == AuthMode.TRUSTED_PROXY) {
            log.warning(
                "auth.mode=TRUSTED_PROXY requires backend network isolation (firewall/private network) "
                    + "so players cannot bypass Velocity modern forwarding.");
        } else if (!config.requireOnlineMode() && !serverOnlineMode && config.authMode() == AuthMode.AUTO) {
            log.info(
                "Server is in offline-mode with auth.mode=AUTO; LinkedPlayer will verify identity "
                    + "using an active supported authentication provider or Velocity modern forwarding.");
        }
        return config;
    }

    private static AuthMode parseAuthModeWithRecovery(String rawAuthMode, Path configPath, Logger log) {
        if (rawAuthMode == null || rawAuthMode.isBlank()) {
            return AuthMode.AUTO;
        }
        String normalized = rawAuthMode.trim().toUpperCase(Locale.ROOT);
        if ("AUTHEME".equals(normalized)) {
            log.warning("Migrated auth.mode typo 'AUTHEME' -> 'AUTHME'.");
            return AuthMode.AUTHME;
        }
        if ("LIBLOGIN".equals(normalized)) {
            log.warning("Migrated auth.mode alias 'LIBLOGIN' -> 'LIBRELOGIN'.");
            return AuthMode.LIBRELOGIN;
        }
        if ("BEDROCK".equals(normalized)) {
            log.warning("Migrated auth.mode alias 'BEDROCK' -> 'FLOODGATE'.");
            return AuthMode.FLOODGATE;
        }
        if ("SPARKLOGIN".equals(normalized)) {
            return AuthMode.SPARK_LOGIN;
        }
        try {
            return AuthMode.valueOf(normalized);
        } catch (IllegalArgumentException unknown) {
            backupConfig(configPath, log);
            log.warning("Unknown auth.mode '" + rawAuthMode
                + "'. Backed up config.yml and recovered safely to 'AUTO'. "
                + "Supported values: AUTO, PREMIUM, TRUSTED_PROXY, AUTHME, NLOGIN, "
                + "OPENLOGIN, LIBRELOGIN, LOGINSECURITY, SPARK_LOGIN");
            return AuthMode.AUTO;
        }
    }

    private static String normalizePreferredProvider(String raw) {
        if (raw == null || raw.isBlank()) {
            return "AUTO";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if ("AUTHEME".equals(upper)) {
            return "authme";
        }
        if ("LIBLOGIN".equals(upper)) {
            return "librelogin";
        }
        if ("BEDROCK".equals(upper)) {
            return "floodgate";
        }
        if ("SPARK_LOGIN".equals(upper)) {
            return "sparklogin";
        }
        return upper.equals("AUTO") ? "AUTO" : upper.toLowerCase(Locale.ROOT);
    }

    private static void backupConfig(Path configPath, Logger log) {
        if (!Files.exists(configPath)) {
            return;
        }
        Path backup = configPath.resolveSibling("config.yml.bak." + Instant.now().getEpochSecond());
        try {
            Files.copy(configPath, backup, StandardCopyOption.REPLACE_EXISTING);
            log.info("Backed up previous config.yml to " + backup.getFileName());
        } catch (IOException backupErr) {
            log.warning("Failed to create config.yml backup: " + backupErr.getMessage());
        }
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
