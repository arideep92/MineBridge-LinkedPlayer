# MineBridge-LinkedPlayer

Standalone Bukkit/Paper account-linking extension for MineBridge.

## Phase 2A scope

This repository currently provides the Gradle foundation, plugin bootstrap,
configuration validation, linking-code and HMAC services, SQLite storage,
transaction/repository primitives, and storage/security tests. Discord and
Minecraft commands and account-linking interactions are intentionally not
implemented.

## Dependencies

- Java 21
- MineBridge-API `1.0.0`, compile-only
- MineBridge-Core `1.5.0`, runtime plugin dependency
- Paper API `1.21.4-R0.1-SNAPSHOT`, compile-only
- SQLite JDBC `3.47.1.0`, bundled by Shadow
- JUnit Jupiter `5.12.2`
- Mockito `5.17.0`

Core and API repositories are not embedded or modified. Publish
`com.minebridge:minebridge-api:1.0.0` to a local Maven repository or configure
the repository where the API artifact is available before building.

## Extension lifecycle boundary

The API source defines bootstrap lookup through Bukkit's service manager and
requires extension registration during `onLoad()` before Core initialization.
The API callback contract itself does not define ordering relative to this
plugin's Bukkit callbacks or promise an interaction-drain deadline. The local
MineBridge Core 1.5.0 source was inspected: `MineBridgePlugin.onEnable()` calls
`CommandSubsystem.enableExtensions()`, and `CoreShutdownCoordinator` closes
admission, drains handlers against a shared five-second deadline, detaches and
best-effort cancels stragglers, then invokes enabled extension disable callbacks.
When bootstrap is available, this plugin starts its runtime, creates exactly
one extension instance, attaches the runtime to that instance, and registers
that same instance during `onLoad()`, so Core cannot enable an uninitialized
runtime and Core enable/disable callbacks reach the attached runtime. The
extension also records callbacks that arrive before attachment for
order-independent lifecycle handling. Without bootstrap, no extension is
registered and runtime startup falls back to Bukkit `onEnable()`; Bukkit
disable then shuts the runtime down directly. Bukkit disable does not shut
down a runtime whose Core extension has enabled — Core's disable callback
does. Revalidate this behavior against the deployed Core release.

Database shutdown waits up to five seconds gracefully and then allows two
additional seconds after interrupting the writer. Task-start transitions and
shutdown task classification are mutually exclusive under one gate: after
classification, no previously queued task can start. Queued tasks are
completed as cancelled and never execute; a running task is completed with an
indeterminate outcome. An indeterminate operation may still commit if it
eventually finishes after shutdown returns — its already-reported future
outcome does not change. Java cannot forcibly stop a task that ignores
interruption, so the JDBC connection is not closed cross-thread: the queued
close sentinel (never drained by `shutdownNow()`, which is not used) closes
it on the writer thread if and when the writer exits. Connection closure is
therefore **not guaranteed** if the writer never exits; shutdown records a
cleanup failure in that case. To keep a permanently stuck operation from
blocking JVM exit forever, the writer thread is a daemon thread — the
trade-off is that a stuck writer also means the sentinel may never run and
the WAL/connection resources are abandoned at process exit.

## HMAC secret file

`hmac.key` is stored outside normal configuration. On POSIX systems the plugin
creates or tightens the file to owner read/write
permissions (`0600`) and verifies the result. On filesystems without POSIX
permissions, it requires a supported ACL view and installs/verifies an
owner-only ACL. Startup fails closed if neither mechanism can establish
owner-only access. Filesystem implementations, mount options, containers,
and network filesystems must honor the requested attributes; administrators
should validate their actual deployment ACLs. Existing secret files are
preserved and secured before being read. Losing or replacing the secret
invalidates pending HMAC codes but does not alter permanent account mappings.
Key rotation with previous-key acceptance is not implemented; replacing the
secret invalidates pending codes and should be treated as a future feature.

## Offline-mode security

`security.require-online-mode: false` does not authenticate offline-mode
UUIDs. Supporting such servers requires:

- Authenticated proxy forwarding, such as Velocity modern forwarding with a
  protected secret.
- Matching proxy and backend forwarding configuration.
- Backend listeners inaccessible from public networks.
- Firewall or network rules allowing backend connections only from the proxy.
- Correct isolation against direct backend access and proxy spoofing.

Disabling online-mode enforcement alone is not safe.

## Why `link_attempt` has no `failed_claims` column

Code redemption looks up attempts solely by HMAC-SHA256 digest of the
user-supplied code. An unknown or mistyped digest cannot reliably identify a
specific `link_attempt` row, so storing a per-attempt `failed_claims` counter
would be misleading and incomplete. Instead, brute-force protection is enforced
intentionally via identity-scoped rate limiting (`SlidingWindowRateLimiter`),
60-bit cryptographically random linking codes (`LinkingCodeGenerator`), and
server-side HMAC-SHA256 digest verification. This is an intentional design
decision, not an unfinished schema feature.

## Installation & Usage (MVP)

### Requirements
- **Paper / Spigot**: `1.21+` (`api-version: '1.21'`)
- **Java**: `21`
- **MineBridge-Core**: Required plugin dependency (`depend: [MineBridge]`), running in **BOT** (or **HYBRID**) mode.
  - `WEBHOOK` mode is **not** supported because Discord slash-command interactions require a Discord gateway bot. Startup/enable fails closed if MineBridge-Core is in `WEBHOOK` mode.

### Building the JAR
```bash
./gradlew clean build
```
Output shaded JAR:
`build/libs/MineBridge-LinkedPlayer-1.0.0-SNAPSHOT-all.jar`
(Note: `MineBridge-API` and `Paper-API` are `compileOnly` and are not shaded into the extension JAR.)

### Installation
1. Install `MineBridge-Core` in your server's `plugins/` folder and configure it in `BOT` mode with `applications.commands` scope enabled on the bot.
2. Copy `build/libs/MineBridge-LinkedPlayer-1.0.0-SNAPSHOT-all.jar` into `plugins/`.
3. Start the server once to generate `plugins/MineBridge-LinkedPlayer/config.yml`, `linked-player.db`, and `hmac.key`.

### Configuration (`plugins/MineBridge-LinkedPlayer/config.yml`)
- `security.require-online-mode` (default `true`): Must be `true` for Mojang `online-mode=true` servers.
- `auth.mode` (default `PREMIUM`):
  - `PREMIUM`: Requires `online-mode=true` on the Paper server; uses the Mojang-authenticated UUID.
  - `TRUSTED_PROXY`: Requires `security.require-online-mode: false`; trusts proxy-forwarded UUIDs only when behind Velocity modern forwarding and firewall/network isolation.
  - `SPARK_LOGIN`: Fails closed in this MVP because Spark Login's public API is not bundled. Do not use until a verified Spark Login adapter is added.
- **Bedrock / Floodgate**: Not supported in this MVP (no Floodgate API dependency is bundled).
- `linking.code-lifetime-seconds` (default `300`): Lifetime of generated `/link start` codes.
- `linking.confirmation-lifetime-seconds` (default `300`): Lifetime for `/link confirm` after in-game redemption.
- `permissions.redeem` (`linkedplayer.redeem`), `permissions.status` (`linkedplayer.status`), `permissions.unlink` (`linkedplayer.unlink`).
- `rate-limit.discord-start-per-minute` (`5`), `rate-limit.minecraft-redeem-per-minute` (`5`).
- `database.file` (`linked-player.db`), `hmac.secret-file` (`hmac.key`): Stored inside `plugins/MineBridge-LinkedPlayer/`.

### End-to-End Linking Workflow
1. **Discord**: Run `/link start` — receives an ephemeral linking code.
2. **Minecraft**: Run `/linkedplayer redeem <code>` — claims the code asynchronously.
3. **Discord**: Run `/link confirm` — atomically creates the permanent link.
4. **Status / Unlink**:
   - Discord: `/link status`, `/link unlink`
   - Minecraft: `/linkedplayer status`, `/linkedplayer unlink`
