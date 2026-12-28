# Multi-User Authentication

Suwayomi supports a multi-user mode in which each person on the server has their own account, their own library, their own downloads, and their own per-user settings. This page explains how to enable it, how accounts work, and what the security posture is.

The `ui_login` and `oidc_only` authentication modes give each user a separate account. In `none`, `basic_auth`, and `simple_login`, the server uses a single admin account.

## Enabling multi-user mode

Set the authentication mode to `ui_login` in `server.conf`:

```
server.authMode = "ui_login"
```

Restart the server. With `ui_login` enabled:

- The UI (e.g. WebUI) shows a login page. Login is handled by the `login` GraphQL mutation, which returns a JWT access token and a refresh token.
- Every request authenticates via the `Authorization: Bearer <token>` header (or the `suwayomi-server-token` cookie / `?token=` query param as fallbacks).
- Data is scoped per account: each user sees only their own library, chapters, categories, downloads, and settings.

The `jwt*` settings tune session duration:

```
server.jwtAudience = "suwayomi-server-api"   # embedded in every token; changing it logs out all users
server.jwtTokenExpiry = "5m"                 # access token lifetime
server.jwtRefreshExpiry = "60d"              # refresh token lifetime
```

## OpenID Connect sign-in

To allow existing accounts to sign in through an OpenID provider, enable `ui_login` and create `oidc.conf` alongside `server.conf`. Restrict this file to the server account. The server reads it at startup. Password login stays available. To disable OIDC, remove the file and restart.

```hocon
issuer = "https://login.example.org/realms/readers"
origin = "https://manga.example.org"
clientId = "suwayomi"
clientSecret = "replace-with-the-registered-secret"
accounts = [
  { issuer = "https://login.example.org/realms/readers", subject = "reader-42", userId = 2 }
]
```

Register the exact callback `https://manga.example.org/api/auth/oidc/callback` with the provider. Include the configured `webUISubpath` before `/api` if applicable. Use Authorization Code, the `openid` scope and PKCE S256. Confidential clients use `client_secret_basic`. For a public client registered with `none`, omit `clientSecret`. The ID token signing algorithm defaults to RS256. Set `algorithm = "ES256"` for an ES256 registration.

Use the issuer's exact URL, including its path. The server checks discovery and requires S256 support. If the provider omits `code_challenge_methods_supported`, set `supportsS256 = true` only after confirming that the provider enforces S256. The server rejects a fallback to plain.

Repeat the issuer in each mapping to prevent a provider change from reassigning accounts. Each mapping authorizes one exact issuer and subject for an existing local user ID. Check the subject for this client with the provider before adding it. Review all mappings before changing issuer or client. Local roles and permissions determine access. The server ignores email and provider roles. Removing a mapping blocks future sign-ins. To revoke existing sessions, use the same local revocation procedure as for password login.

Serve the WebUI and API on the same HTTPS origin. Forward the callback path unchanged and omit callback queries from proxy logs. The server keeps the verifier, state and nonce for five minutes and binds each attempt to a Secure, HttpOnly cookie. The callback consumes the attempt once, checks the issuer's signature and ID token claims, and redirects to the WebUI root with `?oidc=complete&oidcAttempt=<selector>` or `?oidc=error`. The server accepts only its own client ID as audience. A restart invalidates pending attempts.

Clients can check `GET /api/auth/oidc` for the booleans `enabled` and `required`. Offer OpenID Connect sign-in when `enabled` is true and hide password sign-in when `required` is true. Both fields stay true in `oidc_only` even if sign-in is unavailable.

Navigate to `GET /api/auth/oidc/start` to sign in. On completion, read the non-secret `oidcAttempt` selector, remove the query and send a same-origin `POST /api/auth/oidc/redeem` with cookies and the headers `X-Suwayomi-OIDC: redeem` and `X-Suwayomi-OIDC-Attempt: <selector>`. The server checks the browser's Origin and consumes the matching 30-second grant to return the same `accessToken` and `refreshToken` as `login`.

### Require OpenID Connect sign-in

Sign in with OpenID Connect as a mapped administrator while the server is in `ui_login`. Then set `server.authMode = "oidc_only"` in `server.conf` and restart. This disables password login, the HTTP Basic fallback, and registration and recovery code redemption. Existing access and refresh tokens follow their normal expiry and revocation rules. Change `server.jwtAudience` before the restart to require everyone to sign in again.

If `oidc.conf` is missing or invalid or the provider cannot complete sign-in, the browser returns to the WebUI with `?oidc=error`. To restore password login, set `server.authMode = "ui_login"` in `server.conf`, update any launch-time override for that setting, and restart.

## Default admin account

The built-in admin account (user id `1`) mirrors the server auth settings: its username is `server.authUsername` and its password is `server.authPassword` (both fall back to `admin` / `password` when empty).

Because of that, the admin's password **cannot be changed with the `setPassword` mutation** (it is rejected for user `1`) and user `1` is **not a valid recovery-code target**. To change the admin credentials, update `server.authUsername` / `server.authPassword` in `server.conf` (or via the `setSettings` API with `MANAGE_SETTINGS`).

**This is a security-sensitive default.** If you run the server on a network other people can reach, change the admin password immediately. The built-in admin (user `1`) cannot be modified or demoted through the API — it is fixed as the `ADMIN` role.

## Creating accounts

There are three ways to create an account. All require the `MANAGE_USERS` permission (i.e. an admin) except where noted.

### 1. Admin registers a user directly

Use the `register` mutation (requires `MANAGE_USERS`). The new account gets the `USER` role and, by default, the default permissions.

The optional `userPermissions` input overrides the permission set for the new account: when provided (non-null), the account is granted exactly the listed permissions — an empty list creates an account with no permissions at all. When omitted, the default set applies (see [Default permissions for new accounts](#default-permissions-for-new-accounts)).

### 2. Registration codes (controlled self-signup)

An admin issues a one-time registration code with `createRegistrationCode` (requires `MANAGE_USERS`). The code is returned in plaintext exactly once and is handed to the user out-of-band.

The optional `permissions` input binds a permission set to the code: when provided (non-null), the account created on redemption is granted exactly the listed permissions — an empty list creates an account with no permissions at all. When omitted, the account gets the default set (see [Default permissions for new accounts](#default-permissions-for-new-accounts)).

- A registration code is valid for **7 days**.
- Anyone (even a logged-out visitor) can redeem it with the `redeemRegistrationCode` mutation by providing the code, a chosen username, and a chosen password. This creates the account (`USER` role, plus the permission set bound to the code or the defaults if none) and returns a JWT so the user is logged in immediately.
- Registration codes may stack (an admin can issue several). An admin can list outstanding codes (`userCodes`) and revoke any of them (`revokeUserCode`).

### 3. Recovery codes (password recovery)

A user who forgets their password has no way back in on their own (`setPassword` requires the old password and there is no email infrastructure on a self-hosted server). An admin issues a one-time recovery code with `createRecoveryCode` (requires `MANAGE_USERS`), bound to the target user.

- A recovery code is valid for **24 hours**.
- Only **one active recovery code per user** — issuing a new one consumes the outstanding one.
- Anyone (even a logged-out visitor) can redeem it with the `redeemRecoveryCode` mutation by providing the code and a new password. This sets the new password, invalidates all of the account's sessions (see below), and returns a JWT so the user is logged in immediately. The admin never learns the new password.
- User `1` (the built-in admin) is **not** a valid recovery target — its credentials are managed by the server auth settings (see above). If user `1` is the only admin and is locked out, an out-of-band `server.conf` edit + a server restart is required.

All redemption failures (not found, expired, already consumed, revoked) return the same uniform error ("Invalid or expired code") so the API never leaks which state a code is in.

## Permissions

Accounts are granted fine-grained permissions. The `ADMIN` role (user `1`) bypasses all permission checks. For other accounts, each permission gates a set of operations:

| Permission | Gates |
|---|---|
| `INSTALL_EXTENSIONS` | Installing extensions from the store |
| `INSTALL_EXTERNAL_EXTENSIONS` | Installing untrusted extensions (`installExternalExtension`) |
| `UNINSTALL_EXTENSIONS` | Uninstalling extensions |
| `DOWNLOAD_CHAPTERS` | Enqueueing chapter downloads |
| `MANAGE_SETTINGS` | Reading (real values) / writing global server settings; including server settings in backup exports and applying them on backup restore |
| `MANAGE_USERS` | Registering users, listing users, granting/revoking permissions, setting roles, issuing user codes |
| `MANAGE_EXTENSION_STORES` | Adding/removing extension stores |
| `MANAGE_SOURCE_PREFERENCES` | Modifying global ConfigurableSource preferences |
| `MANAGE_CACHE` | Clearing cached images and webview cookies/cache |

### Default permissions for new accounts

**Important security posture:** a newly created account (via `register` or a registration code) is granted, by default — that is, when no explicit permission set is provided: `register` called without `userPermissions`, or a registration code created without `permissions`:

```
INSTALL_EXTENSIONS
INSTALL_EXTERNAL_EXTENSIONS
UNINSTALL_EXTENSIONS
DOWNLOAD_CHAPTERS
```

This means a self-registered user can install **untrusted** `.jar` extensions. This is intentional (it matches the reader's expected capabilities) but it is a deliberate security choice: in a multi-user deployment, treat all accounts as trusted with respect to extension installation. An admin can trim or expand an account's grants with the `updateUser` mutation.

An admin can change an account's permissions and role with `updateUser` (requires `MANAGE_USERS`):

- `permissions` (non-null) replaces the account's full permission set.
- `role` (non-null) replaces the account's single role (`USER` or `ADMIN`). The `VISITOR` role cannot be granted, and user `1` cannot be modified.

Note: permission and role changes take effect at the target account's next access-token refresh (up to `jwtTokenExpiry`), because the claims are embedded in the JWT.

## Session invalidation

Accounts use stateless JWTs (HMAC, no token store). To let the server revoke a session (e.g. after a password change), each account has a `SESSION_VERSION` counter that is embedded in every access and refresh token as the `token_version` claim.

- Changing a password — either the account's own `setPassword` or redeeming a recovery code — bumps the `SESSION_VERSION`.
- Once bumped, **all previously issued access and refresh tokens for that account are rejected** (the `token_version` no longer matches). The account is logged out everywhere.
- Freshly issued tokens (after the change) verify normally.

This means a password change is a full logout: the account must log in again with the new password.

## Per-user vs global settings

Most behavioral settings are **per-user** (each account can override them); a smaller set remains **global** (server-level policy).

### Per-user settings

Accounts read and write their own settings through the `userSettings` query and `setUserSettings` / `resetUserSettings` mutations. An account's override is independent of every other account; `resetUserSettings` clears an account's overrides back to the defaults.

## Downloads (reference-counted, shared)

Downloads are shared on disk but tracked per user:

- Each user has their own download **intent**.
- The actual file state is **global**: a chapter's file is kept as long as **at least one** user has intent for it.
- A user only sees their own intent in the UI. Deleting a download clears that user's intent; the file is only removed when no user has intent anymore.

## Automated backups (one file per user)

Automated backups produce **one backup file per user**, named `org.suwayomi.tachidesk.auto.<username>_<date>.tachibk`, in the shared automated-backup directory. Each file contains only that user's library and per-user settings. A failure for one user does not stop the others.

## Settings API for users without MANAGE_SETTINGS

Pre-user-account clients still call the global `settings` query and the `setSettings` / `resetSettings` mutations. For users **without** `MANAGE_SETTINGS` these do not return an error; instead they operate on a masked view:

- `settings` returns all settings at their **default values**, except the deprecated settings that were moved to per-user storage — those show the caller's **own** effective user setting, so legacy clients keep working for the options they know.
- `setSettings` does **not** change the global config. Only the per-user-moved settings take effect, applied to the caller's own user settings.
- `resetSettings` does **not** reset the global config; it resets the caller's per-user-moved user settings.

Users **with** `MANAGE_SETTINGS` (including the `ADMIN` role) see and write the ServerConfig as before.

## Server settings in backups

- `createBackup` (GraphQL) includes the global server settings in the export **only** for users with `MANAGE_SETTINGS`; for everyone else the `serverSettings` block is omitted so a non-privileged user's backup file cannot leak server settings.
- Restoring a backup changes the global server settings **only** for users with `MANAGE_SETTINGS`. For everyone else the restore is a no-op for the global config, while the backup's per-user settings (including the legacy mapping of the per-user-moved settings from old backups) still apply to the importing user.

## Known limitations

The following are **not** handled by the multi-user work (documented so they are not mistaken for bugs):

- **page-image and CBZ endpoints** serve content without an ownership check; a user could read page content of a manga another user added.
- **Shared download queue control** (`start`/`stop`/`clear`/`reorder`/`dequeue`) operates on the shared queue and is not per-user gated.
- **`updateStop`** cancels all users' library-update jobs (a per-user reset would be invasive); known limitation.
- **Shared library-update status** — the `Updater` emits a single global status/updates stream, so all users see the same update progress (a consequence of the shared update queue).
- **`globalUpdateInterval` is global** — the automatic library-update cadence is shared across all users and is not a per-user setting.
