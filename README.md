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

## HMAC secret file

`hmac.key` is stored outside normal configuration. On POSIX systems the plugin
creates or tightens the file to owner read/write permissions (`0600`). This
guarantees only on POSIX-capable filesystems that honor those attributes.

Windows ACLs, ownership, mount options, containers, and network filesystems
do not consistently expose POSIX permission behavior. Administrators must
protect the secret file through OS ACLs or filesystem isolation on those
platforms. Losing or replacing the secret invalidates pending HMAC codes but
does not alter permanent account mappings.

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
