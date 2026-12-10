# MineBridge-LinkedPlayer

Secure Minecraft ↔ Discord account linking as a MineBridge extension
(Paper 1.21+, Java 21, MineBridge-Core in BOT or HYBRID mode).

## Linking workflow (Minecraft-first)

1. In Minecraft, run `/linkedplayer link`.
2. You privately receive a **six-digit code** (only you see it; it is never
   broadcast, logged, or stored raw — only its HMAC-SHA256 digest is saved).
3. In Discord (DM with the MineBridge bot works best), run
   `/link code <code>`.
4. The bot shows your Minecraft username and **Confirm/Cancel** buttons.
   Only the Discord user who entered the code can press them.
5. Press **Confirm** — the accounts are linked.

Codes expire after 5 minutes (configurable). Entry and generation attempts
are rate-limited per user, and a code is cancelled after too many
conflicting entries, so the small code space cannot be brute-forced.

> Note: MineBridge Core exposes slash commands and buttons to extensions,
> but not plain DM message intake. Entering the code therefore uses the
> `/link code` slash command in the bot DM rather than a free-text message.

## Commands

Minecraft (`/linkedplayer`):

| Command | Description |
| --- | --- |
| `/linkedplayer link` | Get a private 6-digit linking code |
| `/linkedplayer status` | Show your link status |
| `/linkedplayer unlink` | Unlink your accounts |
| `/linkedplayer help` | Show help |
| `/linkedplayer redeem <code>` | Legacy Discord-first redeem (kept for compatibility; same auth/rate-limit/expiry checks) |

Discord (`/link`, usable in guilds and bot DMs):

| Command | Description |
| --- | --- |
| `/link help` | Show linking help |
| `/link status` | Show linked Minecraft username/UUID, link date, role-sync state |
| `/link code <code>` | Enter the 6-digit Minecraft code; shows Confirm/Cancel buttons |
| `/link confirm` | Fallback confirmation if buttons are unavailable |
| `/link unlink` | Unlink or cancel a pending request |
| `/link logs [page]` | Admin-only audit log (Administrator or Manage Server permission required) |

## Configuration (`plugins/MineBridge-LinkedPlayer/config.yml`)

Defaults are safe out of the box. Key groups:

- `linking.code-lifetime-seconds` (300), `confirmation-lifetime-seconds` (300),
  `linking.max-code-generation-attempts` (5)
- `verification.code-entry-per-minute` (5),
  `verification.max-failed-entries-per-code` (3, 0 = unlimited)
- `roles.*` — optional automatic Discord linked-role grant/removal
  (`enabled`, `guild-id`, `linked-role-id`, `remove-on-unlink`, `max-retries`)
- `audit.retention-days` (90, 0 = keep forever) — persistent audit log pruning
- `ban-sync.*` — optional Discord-guild-ban → Minecraft ban synchronization
  (`enabled`, `guild-id`, `auto-unban`)
- `auth.mode` (`PREMIUM` recommended), `security.require-online-mode`,
  permissions, rate limits, database and HMAC settings

## Audit log

Link starts, verifications, confirmations, cancellations, unlinks, role and
ban-sync outcomes, authentication failures, and admin actions are recorded
in the `audit_log` table (survives restarts) and viewable by Discord
administrators with `/link logs`. Raw codes, HMAC secrets, and tokens are
never logged. Logging failures never break linking.

## Role synchronization & ban synchronization — current production status

MineBridge Core's public API currently exposes **no** Discord
role-management API and **no** guild-ban event API to extensions, and this
plugin does not create its own JDA instance or invent APIs:

- **Roles**: implemented behind a gateway (`DiscordRoleGateway`) with
  retries and audit logging. The production gateway returns an explicit
  `UNAVAILABLE` result — linked roles are **not** silently granted. Status
  and `/link logs` show this. Unit tests use a fake gateway only; they do
  not prove real Discord role assignment.
- **Ban sync**: implemented behind a gateway with strict safeguards (only
  the configured guild, only linked authenticated UUIDs, failures never
  reported as success, auto-unban only for bans this extension created).
  Because Core delivers no ban events, **no Discord bans are received in
  production yet**; enabling `ban-sync` logs a startup warning.
- **Status UI**: Core replies are text + components (no embed API), so the
  status view is a clean formatted message rather than a Discord embed.

These become fully functional when Core adds the corresponding APIs; the
extension-side services and tests are already in place.

## Security

- Six-digit codes via `SecureRandom`; only HMAC-SHA256 digests stored
  (secret in `hmac.key`, owner-only permissions, fail-closed on POSIX/ACL).
- Code expiry, per-user entry limits, per-code failure budget, single-use
  codes, attempt-bound confirmation (button presses re-verify the acting
  Discord user ID against the stored initiator).
- Minecraft identity is only trusted when authenticated:
  `PREMIUM` (online-mode) or `TRUSTED_PROXY` behind Velocity modern
  forwarding with a network-isolated backend. Offline-mode UUIDs without
  that isolation are **not** safe.
- Database schema v3 migrates transactionally from v1/v2, preserving
  existing links. All DB/Discord work is asynchronous; Bukkit main-thread
  operations (messages, bans, kicks) are scheduled properly.

## Building

```bash
./gradlew clean test
./gradlew build
# JAR: build/libs/MineBridge-LinkedPlayer-1.0.0-SNAPSHOT-all.jar
```

MineBridge-API and Paper-API are compile-only; SQLite JDBC is shaded.
Core/API sources are never modified by this project.

## Known limitations

- No production role assignment or Discord ban-event delivery until
  MineBridge Core exposes those APIs (see above).
- No plain-text DM code intake (use `/link code` in DM).
- Status replies are formatted text, not embeds (no embed API in Core).
- Bedrock/Floodgate and SparkLogin auth modes are not supported.
