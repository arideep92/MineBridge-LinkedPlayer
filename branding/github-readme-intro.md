# MineBridge-LinkedPlayer — README Introduction & Positioning

## Proposed README Introduction

```markdown
# MineBridge-LinkedPlayer

A Minecraft-to-Discord account linking extension for **MineBridge-Core**.

`MineBridge-LinkedPlayer` lets players verify and bind their Minecraft account to their Discord account using short-lived six-digit codes, interactive Discord confirmation buttons, and persistent SQLite storage. It runs on top of **MineBridge-Core**'s existing Discord bot connection without creating a separate JDA client or bundling MineBridge internals.

## Who Should Use This

- **Server owners** already running **MineBridge-Core** (`1.6.0+`) in `BOT` or `HYBRID` mode who want verified account linking on premium Paper servers, Velocity modern-forwarding proxies, or AuthMeReloaded offline-mode servers.
- Not a standalone Discord bridge: it requires **MineBridge-Core** at runtime (`WEBHOOK`-only mode is not supported).

## Ecosystem Overview

- **MineBridge-Core (`1.6.0+`)**: The required base plugin providing the Discord gateway, slash command routing, and extension lifecycle.
- **MineBridge-API (`1.1.0+` / `1.2.0`)**: The public contract `MineBridge-LinkedPlayer` compiles against (`compileOnly`).
- **MineBridge-LinkedPlayer (`1.0.0`)**: This extension, adding `/linkedplayer` in-game, `/link` in Discord, persistent audit logs, and optional role/ban synchronization.
```

## Positioning & Structure Recommendations

1. **Add an introduction before Requirements**: Currently `README.md` jumps directly from a one-line subtitle to *Requirements & Compatibility*. Adding the concise intro above clarifies the dependency on `MineBridge-Core` immediately.
2. **Keep security boundaries prominent**: The existing *Authentication Modes & Security* table is accurate and thorough—retain it as-is, especially the explicit fail-closed behavior for `SPARK_LOGIN` and network-isolation requirement for `TRUSTED_PROXY`.
3. **Add cross-links**: Link directly to `MineBridge-Core` (`https://github.com/arideep92/Minebridge`) in the *Requirements & Compatibility* and *Installation* sections so server owners know where to get the required base plugin.
