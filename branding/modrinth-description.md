# MineBridge-LinkedPlayer — Modrinth Project Description

> **DRAFT — NO VERIFIED MODRINTH LISTING**
>
> `MineBridge-LinkedPlayer` does not currently have a published Modrinth listing. This draft is prepared for review before publishing.

---

**MineBridge-LinkedPlayer** is an account-linking extension for **MineBridge-Core** that connects Minecraft player identities with Discord accounts.

It uses **MineBridge-Core**'s existing Discord bot connection—it does not run a second Discord client and requires `MineBridge-Core` (`1.6.0+`) in `BOT` or `HYBRID` mode.

## What it does

Players generate a private six-digit code in Minecraft (`/linkedplayer link`), enter it in Discord (`/link code <code>`), and confirm via interactive **Confirm / Cancel** buttons (or `/link confirm`). Accounts can be inspected (`/linkedplayer status`, `/link status`) or unlinked (`/linkedplayer unlink`, `/link unlink`) at any time, with all link, verification, and sync events recorded in a persistent audit log (`/link logs`).

## Key features

- **Verified identity providers (`AUTO` default)**:
  - **Premium (`PREMIUM`)**: Requires `online-mode=true` and rejects offline UUIDs.
  - **Velocity (`TRUSTED_PROXY`)**: Verifies Paper Velocity modern forwarding (`online-mode` + secret; rejects legacy BungeeCord forwarding; requires backend firewall isolation).
  - **AuthMeReloaded (`AUTHME`)**: Verifies `AuthMeApi.isAuthenticated(player)` and cancels active attempts on logout or disconnect.
  - Fails closed when no trusted authentication provider is available (`SPARK_LOGIN` is unsupported and fails closed).
- **Code & storage security**:
  - 6-digit `SecureRandom` codes stored exclusively as HMAC-SHA256 digests (`hmac.key` with owner-only file permissions).
  - Strict expiration, per-user rate limits, per-code failure budgets, and atomic single-use transactions in SQLite WAL mode (`linked-player.db`).
- **Optional Discord role & ban synchronization**:
  - Assigns a configured Discord role on link (and optionally removes it on unlink) via Core's `DiscordRoleService`.
  - Optionally syncs Discord guild bans/unbans to linked Minecraft accounts via Core's `DiscordGuildEventRegistrar`, tracking extension-owned bans before auto-unbanning.
  - Account linking continues working even if optional role or ban sync is disabled or unavailable.

## How it fits into the MineBridge ecosystem

- **MineBridge-Core (`1.6.0+`)**: Required base plugin providing the Discord bot gateway and extension runtime.
- **MineBridge-API (`1.1.0+` / `1.2.0`)**: Public contract used at compile time (provided by Core at runtime).
- **MineBridge-LinkedPlayer (`1.0.0`)**: Optional extension plugin placed in `plugins/` alongside `MineBridge-Core`.

## Requirements and compatibility

- **Server software**: Paper **1.21+** (`api-version: '1.21'`)
- **Java**: Java **21** or newer
- **Required dependency**: **MineBridge-Core 1.6.0+** in **`BOT`** or **`HYBRID`** mode (`WEBHOOK`-only mode is rejected)
- **Optional dependency**: **AuthMeReloaded** (for `AUTHME` / cracked-server verification)

## Installation

1. Install and configure **MineBridge-Core 1.6.0+** in `plugins/` with `BOT` or `HYBRID` mode enabled.
2. Place `MineBridge-LinkedPlayer-1.0.0-all.jar` in `plugins/`.
3. Start the server to generate `plugins/MineBridge-LinkedPlayer/config.yml`, `hmac.key`, and `linked-player.db`.
4. Review `auth.mode` and `security.require-online-mode` (default `AUTO`), then restart.

## Documentation and support

- **GitHub**: https://github.com/arideep92/MineBridge-LinkedPlayer
- **MineBridge-Core**: https://github.com/arideep92/Minebridge

## Suggested Modrinth Metadata (Draft)

- **Primary Category**: `Social` (or `Utility`)
- **Additional Categories**: `Management`, `Security`
- **Loaders**: `Paper` *(Note: built against `paper-api:1.21.4-R0.1-SNAPSHOT` with `api-version: '1.21'`)*
- **Dependencies**: `MineBridge` (Required)
