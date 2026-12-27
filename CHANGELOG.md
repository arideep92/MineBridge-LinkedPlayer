# Changelog

All notable changes to MineBridge-LinkedPlayer are documented in this file.

## [1.1.0] - 2026-12-27

### Added
- Enforced minimum `MineBridge-Core >= 1.7.0` / `MineBridge-API >= 1.3.0` via `CoreCompatibility` and `ExtensionDescriptor#minimumApiVersion(1.3.0)` (fails closed with a clear diagnostic on older Core versions such as `1.6.0`).
- `/linkedplayer reload` (permission `linkedplayer.admin`, console-supported) routes through the public `ExtensionLifecycleService` (`MineBridgeAPI#getExtensionLifecycleService()`) with zero reflective access to Core internals, using candidate-and-swap runtime reload that preserves the previous working runtime if validation fails.
- Configuration recovery and migration in `LinkedPlayerConfig.loadFromPath`: normalizes case/whitespace, migrates `AUTHEME` → `AUTHME`, `LIBLOGIN` → `LIBRELOGIN`, and `BEDROCK` → `FLOODGATE` idempotently, and backs up + recovers corrupted YAML or unknown `auth.mode` safely to `AUTO`.
- Two-stage Paper lifecycle separation: `onLoad()` only registers with `MineBridgeBootstrap`; runtime startup and optional auth-provider validation run in `onEnable()` after `depend`/`softdepend` plugins have enabled.
- Multi-provider authentication architecture (`PlayerAuthProvider.AuthState` distinguishing `AUTHENTICATED`, `NOT_AUTHENTICATED`, `UNKNOWN`, and `PROVIDER_UNAVAILABLE`, plus `AvailabilityStatus` and `AuthProviderRegistry`).
- Reflection-isolated optional adapters (zero bundled classes) for:
  - **Floodgate (Minecraft Bedrock)** (`FloodgateAuthProvider`: `FloodgateApi#isFloodgatePlayer`, `#getPlayer`, matching `getCorrectUniqueId()`, non-blank XUID validation without logging raw XUIDs, and linked Java UUID verification).
  - **nLogin** (`NLoginAuthProvider`: `nLoginAPI#isAvailable()` and `#isAuthenticated(String)`).
  - **OpeNLogin / OpeNLogin-Reborn** (`OpenLoginAuthProvider`: `OpenLoginBukkit#getLoginManagement()#isAuthenticated(String)`).
  - **LibreLogin / LibreLoginNext** (`LibreLoginAuthProvider`: `LibreLoginApi.find()` and `AuthorizationProvider#isAuthorized`).
  - **LoginSecurity** (`LoginSecurityAuthProvider`: `SessionManager#getPlayerSession`, `isLoggedIn()`, `AuthMode.AUTHENTICATED`, and `AuthModeChangedEvent` invalidation).
- Per-player Java/Bedrock routing in `AutoAuthProvider`: verified Floodgate connections route to `FloodgateAuthProvider` on both online-mode and offline-mode servers without counting as ambiguity against Java offline auth plugins.
- Ambiguity protection in `AutoAuthProvider`: fails closed if multiple external Java providers are installed without explicit `auth.mode` or `auth.provider` disambiguation, plus `auth.providers.<name>.enabled` toggles (`floodgate`, `authme`, `nlogin`, `openlogin`, `librelogin`, `loginsecurity`, `sparklogin`).
- `plugin.yml` `softdepend` entries for `floodgate`, `nLogin`, `OpeNLogin`, `LibreLogin`, and `LoginSecurity`.

### Security
- Enforced live Minecraft player authentication verification in `LinkingService` at Discord code entry (`enterCodeFromDiscord`) and immediately before link confirmation (`confirmLinking` / `confirmLinkingAttempt`), cancelling pending attempts and auditing rejections if authentication is lost, `UNKNOWN`, or `PROVIDER_UNAVAILABLE`.
- Kept `SPARK_LOGIN` (`SparkLogin`) explicitly unsupported and fail-closed due to the absence of a public authentication-state API in `PavitraXD/Spark-Login`.

## [1.0.0] - 2026-12-13

### Added
- Minecraft-first linking workflow (`/linkedplayer link`, `/link code <code>`, Confirm/Cancel buttons, `/link confirm` fallback).
- Private 6-digit numeric linking codes generated via `SecureRandom`, stored exclusively as HMAC-SHA256 digests (`hmac.key` with owner-only POSIX/Windows ACL permissions).
- Rate limiting, per-code failure budget, atomic single-use redemption, and actor-verified confirmation/cancellation.
- SQLite schema v3 with transactional v1/v2 -> v3 migration, WAL mode, non-destructive index repair, persistent `audit_log`, and `synced_bans` ownership tracking.
- Minecraft commands: `/linkedplayer <link|status|unlink|help|redeem>` with permission checks and human-readable UTC timestamps.
- Discord slash commands: `/link <help|status|code|confirm|unlink|logs>` with ephemeral replies, Confirm/Cancel buttons, and fail-closed admin permission checks (`ADMINISTRATOR` or `MANAGE_GUILD`) on `/link logs`.
- Integrated with `MineBridge-API` `1.1.0` / `MineBridge-Core` `1.6.0` for real `DiscordRoleService` (`CoreDiscordRoleGateway`) and `DiscordGuildEventRegistrar` (`BanSyncService`) support, with safe `UNAVAILABLE` fallback when Core is disconnected or lacks the capability.

### Security & Hardening
- Added `AUTHME` (`AuthMeAuthProvider` with optional AuthMeReloaded `softdepend`, `AuthMeApi#isAuthenticated` verification, and `LogoutEvent`/`PlayerQuitEvent` session cancellation) and `AUTO` (`AutoAuthProvider` fail-closed auto-detection) identity modes for cracked/offline-mode servers.
- Hardened `TrustedProxyAuthProvider` to fail closed unless Paper `online-mode=false`, `proxies.velocity.enabled=true`, `proxies.velocity.online-mode=true`, and a non-empty `proxies.velocity.secret` are configured in `paper-global.yml`.
- Added offline-mode (`OfflinePlayer:<name>`) UUID rejection in both `PremiumAuthProvider` and `TrustedProxyAuthProvider`.
- Enforced configuration coherence between `security.require-online-mode` and `auth.mode` (`PREMIUM` requires `true`, `TRUSTED_PROXY` requires `false`).
- Fixed Windows NTFS ACL permissions in `HmacSecretFile` (`SYNCHRONIZE`, `DELETE`, named attributes) so owner-only secret creation and loading succeed on Windows hosts.
- Wired `database.busy-timeout-millis` from `config.yml` to `DatabaseManager` and bounded shutdown await so WAL checkpointing completes cleanly on server stop.
