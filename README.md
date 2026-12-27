# MineBridge-LinkedPlayer

Secure Minecraft ↔ Discord account linking as an independent extension for **MineBridge-Core**.

## Requirements & Compatibility

- **Minecraft / Server**: Paper **1.21+** (tested against Paper `1.21.4-R0.1-SNAPSHOT` API)
- **Java**: **Java 21** or newer
- **MineBridge-Core**: **1.7.0+** (`minebridge-api >= 1.3.0`, required for the deferred post-enable startup barrier and public `ExtensionLifecycleService`) running in **`BOT`** or **`HYBRID`** integration mode (`WEBHOOK` mode is rejected because slash commands require a Discord bot gateway)

## Installation

1. Install and configure **MineBridge-Core** in `plugins/` with `BOT` or `HYBRID` mode enabled.
2. Download or build `MineBridge-LinkedPlayer-1.1.0-all.jar` and place it in `plugins/`.
3. Start the server once to generate `plugins/MineBridge-LinkedPlayer/config.yml`, `hmac.key`, and `linked-player.db`.
4. Ensure your server is in `online-mode=true` (recommended) or behind Velocity modern forwarding (see [Authentication Modes & Security](#authentication-modes--security)).
5. Restart the server and verify in console that `MineBridge LinkedPlayer` registers cleanly with `MineBridge`.

## Linking Workflow (Minecraft-first)

1. In Minecraft, run `/linkedplayer link`.
2. You privately receive a **6-digit code** in chat (only you see it; it is never broadcast, logged, or stored raw — only its HMAC-SHA256 digest is persisted).
3. In Discord (a DM with the MineBridge bot works best), run `/link code <code>`.
4. The bot displays your Minecraft username and **Confirm / Cancel** buttons. Only the Discord user who entered the code can press them.
5. Press **Confirm** (or run `/link confirm` if buttons are unavailable) to finalize the link.

> Note: MineBridge Core exposes slash commands and interactive components to extensions, not free-text DM message intake. Entering the code therefore uses `/link code <code>` in Discord.

## Commands & Permissions

### Minecraft (`/linkedplayer`)

| Command | Permission | Default | Description |
| --- | --- | --- | --- |
| `/linkedplayer link` | `linkedplayer.redeem` | `true` | Generate and privately receive a 6-digit linking code |
| `/linkedplayer status` | `linkedplayer.status` | `true` | Check your link status and UTC link date |
| `/linkedplayer unlink` | `linkedplayer.unlink` | `true` | Unlink your Minecraft account or cancel an active request |
| `/linkedplayer help` | *(none)* | `true` | Show command usage and linking instructions |
| `/linkedplayer reload` | `linkedplayer.admin` | `op` | Reload configuration and runtime (console-supported; preserves old runtime on failure) |
| `/linkedplayer redeem <code>` | `linkedplayer.redeem` | `true` | Legacy Discord-first code redemption (same auth/expiry/rate-limit checks) |

### Discord (`/link`, usable in guilds and bot DMs)

| Command | Access | Description |
| --- | --- | --- |
| `/link help` | Everyone | Show linking instructions |
| `/link status` | Everyone | Show Minecraft username, UUID, Discord account, link date, role-sync status, and any unavailable optional integration |
| `/link code <code>` | Everyone | Enter your 6-digit Minecraft code and receive Confirm/Cancel buttons |
| `/link confirm` | Everyone | Fallback confirmation if buttons are unavailable |
| `/link unlink` | Everyone | Unlink your accounts or cancel a pending request |
| `/link logs [page]` | Guild `ADMINISTRATOR` or `MANAGE_GUILD` | View paginated persistent audit logs (denied in DMs) |

## Authentication Modes & Security

Configure `auth.mode` and `security.require-online-mode` in `plugins/MineBridge-LinkedPlayer/config.yml`:

| `auth.mode` | `security.require-online-mode` | Behavior & Requirements |
| --- | --- | --- |
| `AUTO` *(default)* | `true` or `false` | Per-player routing: verified **Floodgate** Bedrock connections route to `FLOODGATE` (on both online-mode and offline-mode servers without causing ambiguity with Java auth plugins). Java players use `PREMIUM` (`online-mode=true`) → fail-closed if `require-online-mode=true` on offline server → `TRUSTED_PROXY` (Velocity modern forwarding) → single available external provider (`AuthMe`, `nLogin`, `OpeNLogin`, `LibreLogin`, `LoginSecurity`). Rejects ambiguity if multiple external Java providers are installed unless `auth.provider` is set. |
| `PREMIUM` | `true` | Requires Paper `online-mode=true`. Rejects offline-mode servers and offline (`OfflinePlayer:`) UUIDs. |
| `FLOODGATE` *(alias: `BEDROCK`)* | `true` or `false` | **Floodgate (Minecraft Bedrock)** via `org.geysermc.floodgate.api.FloodgateApi`. Verifies `isFloodgatePlayer(uuid)`, non-null `getPlayer(uuid)`, matching `getCorrectUniqueId()`, non-blank XUID (never logged), and matching linked Java UUID when `isLinked()`. Rejects non-Floodgate Java players and fails closed when Floodgate is missing/disabled/uninitialized. |
| `TRUSTED_PROXY` | `false` | Requires Paper `online-mode=false` **and** Paper Velocity modern forwarding (`proxies.velocity.enabled: true`, `proxies.velocity.online-mode: true`, and a non-empty `proxies.velocity.secret` in `paper-global.yml`). Legacy BungeeCord forwarding is rejected. **Backend network isolation (firewall/private network) is mandatory and cannot be independently verified by this plugin.** |
| `AUTHME` | `false` | **AuthMeReloaded** (`fr.xephi.authme.api.v3.AuthMeApi#isAuthenticated`). Cancels active attempts on `LogoutEvent` / disconnect. |
| `NLOGIN` | `false` | **nLogin** (`com.nickuc.login.api.nLoginAPI#isAvailable()` and `#isAuthenticated(String)`). Treats unready API as `UNKNOWN` and fails closed. |
| `OPENLOGIN` | `false` | **OpeNLogin / OpeNLogin-Reborn** (`OpenLoginBukkit#getLoginManagement()#isAuthenticated(String)`). Supports both `com.olympitech.openlogin` and `com.nickuc.openlogin` packages. |
| `LIBRELOGIN` | `false` | **LibreLogin / LibreLoginNext** (`LibreLoginApi.find()` → `AuthorizationProvider#isAuthorized`). |
| `LOGINSECURITY` | `false` | **LoginSecurity** (`LoginSecurity.getSessionManager().getPlayerSession(player)` requiring `isLoggedIn()` and `AuthMode.AUTHENTICATED`). Cancels active attempts on `AuthModeChangedEvent`. |
| `SPARK_LOGIN` | `true` or `false` | **Unsupported.** Fails closed at startup and rejects all linking attempts because SparkLogin does not expose a public authentication-state API across its pre-join and post-join flows. |

### Supported Authentication Providers

| Provider | Plugin / API | Auto-Detected | Status | Notes & Limitations |
| --- | --- | --- | --- | --- |
| **Floodgate** | `floodgate` (`FloodgateApi`) | Yes (Bedrock only) | Implemented & tested (mocks) | Reflection-only; per-player Java/Bedrock routing in `AUTO`. Never logs raw XUIDs. Not live-tested. |
| **AuthMeReloaded** | `AuthMe` (`AuthMeApi` v3) | Yes | Implemented & tested (mocks) | Requires live Paper + AuthMe verification for production sign-off. |
| **nLogin** | `nLogin` (`nLoginAPI` 10.4+) | Yes | Implemented & tested (mocks) | Reflection-only; unready API (`!isAvailable()`) returns `UNKNOWN`. Not live-tested. |
| **OpeNLogin / Reborn** | `OpeNLogin` (`LoginManagement`) | Yes | Implemented & tested (mocks) | Reflection-only; separate from nLogin. Not live-tested. |
| **LibreLogin / Next** | `LibreLogin` (`LibreLoginApi`) | Yes | Implemented & tested (mocks) | Reflection-only; checks live `AuthorizationProvider.isAuthorized`. Not live-tested. |
| **LoginSecurity** | `LoginSecurity` (`SessionManager`) | Yes | Implemented & tested (mocks) | Reflection-only; requires `isLoggedIn()` + `AuthMode.AUTHENTICATED`. Not live-tested. |
| **SparkLogin** | `SparkLogin` (`PavitraXD/Spark-Login`) | No (flagged) | **Unsupported** | Lacks public `isAuthenticated(UUID)` and login/logout events. Fails closed. |

### Linking Code & Secret Security

- 6-digit numeric codes generated with `java.security.SecureRandom`.
- Persisted exclusively as HMAC-SHA256 digests using a 32-byte key in `hmac.key` (created atomically with owner-only POSIX `0600` or Windows NTFS ACL permissions; symlinks are rejected).
- Strict TTLs (`linking.code-lifetime-seconds`, `linking.confirmation-lifetime-seconds`), per-user rate limits, per-code failure budget (`verification.max-failed-entries-per-code`), and atomic single-use transitions in SQLite.

## Configuration Reference (`config.yml`)

- `security.require-online-mode` (`true`): Must match `auth.mode` (`true` for `PREMIUM`, `false` for `TRUSTED_PROXY`, `AUTHME`, `NLOGIN`, `OPENLOGIN`, `LIBRELOGIN`, `LOGINSECURITY`; `AUTO` and `FLOODGATE` accept either, with `AUTO` failing closed for Java players on offline-mode servers while `true`).
- `auth.mode` (`AUTO`): `AUTO`, `PREMIUM`, `FLOODGATE` (alias: `BEDROCK`), `TRUSTED_PROXY`, `AUTHME`, `NLOGIN`, `OPENLOGIN`, `LIBRELOGIN`, `LOGINSECURITY`, or `SPARK_LOGIN` (unsupported; fails closed).
- `auth.provider` (`AUTO`): Disambiguates when `auth.mode=AUTO` detects multiple external Java providers (`AUTO`, `authme`, `nlogin`, `openlogin`, `librelogin`, `loginsecurity`).
- `auth.providers.<name>.enabled` (`true`): Enables or disables detection of individual providers (`floodgate`, `authme`, `sparklogin`, `nlogin`, `openlogin`, `librelogin`, `loginsecurity`).
- `linking.code-lifetime-seconds` (`300`): Lifetime of a 6-digit code in seconds (`1..86400`).
- `linking.confirmation-lifetime-seconds` (`300`): Window to confirm after entering the code (`1..86400`).
- `linking.max-code-generation-attempts` (`5`): Retries on digest collision (`1..20`).
- `verification.code-entry-per-minute` (`5`): Per-Discord-user `/link code` limit (`1..1000`).
- `verification.max-failed-entries-per-code` (`3`): Cancels a code after this many conflicting entries (`0..100`, `0` = unlimited).
- `permissions.redeem`, `permissions.status`, `permissions.unlink`: Configurable Bukkit permission nodes.
- `rate-limit.discord-start-per-minute` (`5`), `rate-limit.minecraft-redeem-per-minute` (`5`).
- `roles.*`: `enabled` (`false`), `guild-id`, `linked-role-id`, `remove-on-unlink` (`true`), `max-retries` (`3`).
- `audit.retention-days` (`90`): Prunes `audit_log` entries older than N days on startup (`0` = keep forever).
- `ban-sync.*`: `enabled` (`false`), `guild-id`, `auto-unban` (`false`).
- `database.file` (`linked-player.db`), `database.busy-timeout-millis` (`5000`).
- `hmac.secret-file` (`hmac.key`).

## Database & Migrations

- Uses SQLite in WAL mode (`PRAGMA foreign_keys = ON`, `IMMEDIATE` transactions) on a dedicated single-writer thread.
- **Schema v3**: Fresh databases create `permanent_links`, `link_attempt`, `confirmation_audit`, `unlink_audit`, `audit_log`, and `synced_bans` with partial unique indexes enforcing one active attempt per Discord/Minecraft account.
- **v1/v2 → v3 migration**: Runs inside a single transaction, preserves all `permanent_links` and existing attempts, recreates any missing indexes non-destructively, and rolls back cleanly on error.
- **Shutdown**: Stops accepting new operations, awaits WAL checkpoint (`TRUNCATE`) and connection close (bounded to 5 seconds).

## Role & Ban Synchronization — Core Integration Status

`MineBridge-LinkedPlayer` `1.1.0` compiles against `MineBridge-API` `1.3.0` (`compileOnly`; neither API nor Core classes are bundled in the shaded JAR) and integrates at runtime with `MineBridge-Core` `1.7.0+` via `CoreDiscordRoleGateway`, `DiscordGuildEventRegistrar`, and `ExtensionLifecycleService`, without creating a second JDA client or using reflection into Core internals:

- **Role sync**: When `roles.enabled: true`, `RoleSyncService` invokes Core's `DiscordRoleService` (`MANAGE_ROLES` + role hierarchy validated by Core) with bounded retries and persistent audit logging. If Core is disconnected or lacks the capability, it reports `UNAVAILABLE` (never silently succeeding).
- **Ban sync**: When `ban-sync.enabled: true`, `LinkedPlayerRuntime` subscribes to Core's `DiscordGuildEventRegistrar` for `DiscordGuildBanEvent` / `DiscordGuildUnbanEvent`, enforcing guild filtering, linked-UUID-only bans, and extension-owned auto-unban tracking in `synced_bans`.
- **Verification note**: Automated tests verify Core/API/LinkedPlayer integration using JDA/Core test doubles; real Discord role assignment and guild-ban delivery require live verification on your Petro panel server.

## Troubleshooting

- **Plugin fails to start with `auth.mode=PREMIUM requires server online-mode=true`**: Set `online-mode=true` in `server.properties`, or if behind Velocity modern forwarding, configure `security.require-online-mode: false` and `auth.mode: TRUSTED_PROXY`.
- **Plugin fails to start in `TRUSTED_PROXY` mode**: Verify `paper-global.yml` has `proxies.velocity.enabled: true`, `proxies.velocity.online-mode: true`, and a non-empty `proxies.velocity.secret`. Legacy BungeeCord forwarding is intentionally rejected.
- **Floodgate / Bedrock setup**:
  - *Standalone Paper + Geyser + Floodgate*: Install `floodgate` and `Geyser-Spigot` in `plugins/`. Leave `auth.mode: AUTO` (default) so Java players use `PREMIUM`/Java auth and Bedrock players route to `Floodgate`.
  - *Velocity / BungeeCord proxy*: Install `Geyser` and `Floodgate` on the proxy and `floodgate` on the backend Paper server. Configure `send-floodgate-data: true` on the proxy Floodgate config and copy the proxy's `key.pem` to the backend `plugins/floodgate/` directory. **Never expose `key.pem` or commit it to Git.**
  - *Troubleshooting*: If Bedrock players are rejected, verify `floodgate` is enabled (`plugins` list), `FloodgateApi.getInstance()` is initialized, `send-floodgate-data` is enabled for proxy setups, and that the player's server UUID matches `FloodgatePlayer#getCorrectUniqueId()` (and linked Java UUID when linked).
- **`MineBridge-LinkedPlayer slash commands require MineBridge-Core BOT mode`**: Switch `MineBridge-Core` from `WEBHOOK` to `BOT` or `HYBRID`.
- **`HMAC secret file` permission error**: Ensure the server process owns `plugins/MineBridge-LinkedPlayer/hmac.key` and that it is not a symlink.

## Known Limitations

- Role assignment and Discord-to-Minecraft ban sync require `MineBridge-Core >= 1.7.0` (`minebridge-api >= 1.3.0`) and live Discord verification on a real server.
- External authentication plugins do not expose transactional locks with SQLite; `LinkingService` revalidates live authentication state at code generation, legacy redemption, Discord code entry, and immediately before confirmation, and cancels pending attempts on logout/disconnect/auth-mode revocation, narrowing (but not mathematically eliminating) the TOCTOU window between the final provider check and the SQLite commit.
- `Floodgate`, `nLogin`, `OpeNLogin`, `LibreLogin`, and `LoginSecurity` adapters are automated-test verified with mocked bridges against upstream source/bytecode signatures, not yet live-server verified.
- No plain-text DM code intake (use `/link code <code>`).
- Discord replies use formatted text + buttons rather than embeds (no embed API in Core).
- SparkLogin is not supported (fails closed).

## Building

```bash
./gradlew clean test
./gradlew build
# Output JAR: build/libs/MineBridge-LinkedPlayer-1.1.0-all.jar
```
