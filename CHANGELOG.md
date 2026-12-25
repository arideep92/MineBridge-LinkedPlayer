# Changelog

All notable changes to MineBridge-LinkedPlayer are documented in this file.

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
