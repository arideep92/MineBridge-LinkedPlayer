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
When bootstrap is available, this plugin starts and attaches its runtime before
registering the extension during `onLoad()`, so Core cannot enable an
uninitialized runtime. The extension also records callbacks that arrive before
attachment for order-independent lifecycle handling. Without bootstrap, no
extension is registered and runtime startup falls back to Bukkit `onEnable()`.
Bukkit disable does not shut down a runtime whose Core extension has enabled.
Revalidate this behavior against the deployed Core release.

Database shutdown waits up to five seconds gracefully and then allows two
additional seconds after interrupting the writer. Java cannot forcibly stop a
task that ignores interruption. Its future is completed with an indeterminate
outcome, and SQLite is left open until the writer exits and the queued close
sentinel can safely run.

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
