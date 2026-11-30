# Private remote browser sign-ins

Muse can keep the login state for one HTTPS site across remote browser sessions, including after restarting the compute node. This is a **manual browser feature**, not a way to give Agent tools an account session. Ordinary browser sessions still open fresh and never save anything automatically.

## Use a dedicated node

Set up a **separate, trusted Linux account or host** with Muse's browser pack. Do not use a node or OS user that has already run Agent scripts or that other automation can access. On that dedicated node, run the updated muse-node service with `MUSE_NODE_BROWSER_PROFILES=1` in its process environment. For systemd, use a drop-in with:

```ini
[Service]
Environment=MUSE_NODE_BROWSER_PROFILES=1
```

Restart the service after applying the drop-in. Keep the transport as Muse's SSH tunnel or pinned TLS pairing; don't expose an unauthenticated browser endpoint. A dedicated node refuses ordinary browser opens, remote execution, package installation, file tools, and watcher requests, and it does not start existing Watcher scripts. Use a regular compute node separately for those capabilities. Leave the dedicated vault and Agent workspaces separate: a server process refuses to enable Agent execution if it sees an existing private browser vault in its data directory.

## Save, reuse, or revoke

1. On your phone, open **Agent → Workbench → Squad**, then select **Browser** on the dedicated node's card.
2. Enter the site's full HTTPS URL on port 443 and choose **Open privately**. Take control and sign in manually. Return to that same site after any sign-in provider redirects.
3. Choose **Save sign-in** and confirm. To use it in a different browser session, enter the same site's URL and choose **Restore sign-in**. Android requires device-credential confirmation to save, restore, or forget a sign-in; the phone must have a secure screen lock.
4. To revoke, enter the same site and choose **Forget sign-in**. This closes its private sessions and deletes the encrypted copy on the node. Use the site's account settings to invalidate the login itself if needed.

A restored session is intentionally limited to one origin. It admits only secure host-only cookies and that origin's local storage. It does not restore subdomain cookies, IndexedDB, other accounts, or complete browser profiles. It blocks cross-origin requests, service workers, and server redirects in restored mode, so use a canonical URL; sites that need third-party resources or redirects may not support restore. In that case, use a fresh private login.

## Security boundary

The phone generates an independent random key per node pairing and seals it with Android Keystore in the phone's no-backup directory. The node saves an AES-256-GCM encrypted record outside the workspace. The encryption key is transmitted only to the paired node, only while making a private profile operation. Data and keys are not returned via browser APIs, added to conversation or passed into model tools. Even a client with the node bearer token cannot obtain or control a private live session without its separate per-session access secret. Removing the app or pairing may make existing ciphertext unrecoverable; clean old records on the dedicated node if the phone can no longer revoke them.

The Android panel suppresses screenshots and display capture using the platform secure-window policy, keeps passwords out of saved UI state, and never adds a private thumbnail to the conversation. On Android 14 or later, it also marks the pane as accessibility-sensitive. This does not protect an active browser session against the node administrator, anyone controlling that Linux account, the browser/site itself, trusted accessibility tools or privileged device software, or another program with access to the same process account. Never install Agent shell access for that Linux user or use an untrusted host. Your browser origin can still observe the account data you sign in to. The private browser feature does not replace a site's sign-out or password-change controls.
