# BeLink

Join **Bedrock Edition** servers from **Java Edition** — inside the game, with
no external proxy. BeLink embeds the [CloudburstMC Protocol](https://github.com/CloudburstMC/Protocol)
libraries (including their RakNet transport) in the mod jar and translates
Bedrock packets to Java packets internally.

> **Status: Milestone 1 — authentication and menu UI.**
> Sign-in (Microsoft device code → Xbox Live → XSTS → Bedrock identity chain),
> token caching/refresh, and the BeLink menu are implemented. Packet
> translation, world/entity handling and the actual Bedrock server connection
> come in later milestones; joining a Bedrock server is not possible yet.

## Requirements

| | |
|---|---|
| Minecraft | 26.4 (Java Edition) |
| Java | **25** |
| Fabric Loader | 0.20.1 |
| Fabric API | 0.169.3+26.4 |

Minecraft 26.x is unobfuscated and ships with Mojang's own names, so there is
no Yarn mappings version for 26.4 — the build uses them directly (verified
against <https://fabricmc.net/develop> for 26.4: Loader 0.20.1, Fabric API
0.169.3+26.4, Loom 1.19, Gradle 9.8.0).

## Building

```bash
export JAVA_HOME=/path/to/jdk-25   # any JDK 25
./gradlew build        # builds build/libs/belink-0.2.0.jar
./gradlew test         # unit tests for the auth/config logic
./gradlew runClient    # launches a dev client
```

The finished mod jar is self-contained: the CloudburstMC artifacts are bundled
jar-in-jar (`META-INF/jars/…`, listed in `fabric.mod.json`), except for the
libraries Minecraft already ships (Netty, SLF4J, and fastutil — Cloudburst's
split fastutil modules must not shadow Minecraft's newer full fastutil jar).

## Setting up the Azure app (one time)

BeLink signs you in with Microsoft's OAuth2 **device code flow** as a
*public client* — there is no client secret to store.

1. Go to the [Azure portal](https://portal.azure.com/) → **Microsoft Entra ID**
   → **App registrations** → **New registration**.
2. Name it anything (e.g. `BeLink`). For *Supported account types*, choose
   **Personal Microsoft accounts only** if you only sign in with personal
   accounts (this matches the default `consumers` tenant), or pick a broader
   option if you understand your tenant's implications. Leave the redirect
   URI empty for now.
3. Open the app → **Authentication** → under **Advanced settings** enable
   **Allow public client flows** (this is what permits the device-code flow
   for a public client). Save.
   Optionally, under **Platforms**, add a **Mobile and desktop applications**
   platform with redirect URI `https://login.microsoftonline.com/common/oauth2/nativeclient`.
4. Back on the app's **Overview** page, copy the **Application (client) ID**.
   No client secret and no API permissions are needed — BeLink requests the
   `XboxLive.signin` and `offline_access` scopes at runtime.

> **Maintainers:** to ship BeLink with *your* app pre-filled (so users don't
> each need an Azure registration), paste that ID into
> `BeLinkConfig.DEFAULT_CLIENT_ID` in
> `src/main/java/dev/belink/config/BeLinkConfig.java`. A public client's ID
> is a public identifier, not a secret (there is no client secret to protect),
> so it is safe to commit — desktop apps ship theirs this way. Use **your own**
> app registration, never Microsoft's/Minecraft's official client IDs.
> Config files with an empty saved ID fall back to this default, and any ID
> a user types in the menu overrides it.

## Using BeLink

1. Launch Minecraft with BeLink installed. Click **BeLink** (bottom-left) on
   the title screen or on the multiplayer screen.
2. Click **Login** — that's normally all you need to do. This build ships
   with a default client ID (see `BeLinkConfig.DEFAULT_CLIENT_ID`), so the
   menu is pre-filled and ready to go.
   The Azure credentials (client ID, tenant — default `consumers` — and
   scopes) live under **Advanced settings** in the menu, hidden by default
   since most people never need to change them. Expanding it and editing a
   field saves to `config/belink.json` immediately, and a value you set
   there overrides the shipped default.
3. Click **Login**. BeLink shows a verification link and a short code:
   open the link in a browser, enter the code (or use **Copy code**), and
   sign in with the Microsoft account that owns Minecraft, approving the
   sign-in. Progress is shown in the menu; then it reads *Signed in as …*.
4. **Logout** clears all cached credentials.

If the client ID is missing, Login explains what's needed instead of failing
with an error dump.

### Files BeLink writes

| File | Contents |
|---|---|
| `config/belink.json` | Azure credentials: `clientId`, `tenant` (default `consumers`), `scopes`. Safe to edit by hand; the menu edits the same file. |
| `config/belink-tokens.json` | **Secrets**: Microsoft access/refresh tokens, Xbox/XSTS tokens, the Bedrock certificate chain, and the Bedrock private key. Written owner-only (`rw-------`) where supported. **Never share this file** — anyone holding it can sign in as you until you log out / revoke the session. |

## How sign-in works

```
Device code (login.microsoftonline.com/{tenant}/oauth2/v2.0/devicecode)
  → Microsoft access + refresh tokens        scope: XboxLive.signin offline_access
  → Xbox Live user token                     user.auth.xboxlive.com/user/authenticate
  → XSTS token for the Bedrock RP            xsts.auth.xboxlive.com/xsts/authorize
        relying party https://multiplayer.minecraft.net/
  → Bedrock certificate chain                multiplayer.minecraft.net/authentication
        generates an ECDSA P-384 key pair, presents its public key,
        returns the signed chain the Bedrock login packet needs
```

Each stage is an isolated HTTP client with a plain model class
(`dev.belink.auth.model`), and every stage's expiry is cached on disk.
Before any Bedrock join attempt, `AuthService.ensureValidChain` reuses
whatever is still valid and refreshes through the chain from the Microsoft
refresh token; it only asks for a fresh device-code login when the refresh
token itself is dead (with an actionable message, not a stack trace).
All network work runs off the render thread. Tokens are never logged —
`toString` on every credential type is redacted, and server errors are
reduced to codes/descriptions passed through `Redactor`.

## Project layout

```
src/main/java/dev/belink/
  BeLink.java            mod id + SLF4J logger
  config/                belink.json (Azure credentials) + belink-tokens.json (cache)
  auth/                  staged clients, AuthService, models, redaction
  net/                   embedded CloudburstMC protocol (used from milestone 2)
src/client/java/dev/belink/
  client/                Fabric client entry point, menu-button hooks
  gui/                   the BeLink screen
src/test/java/dev/belink/  unit tests (config, JWT/chain parsing, signing, redaction)
```

## License

MIT — see [LICENSE](LICENSE). CloudburstMC Protocol is Apache-2.0
(<https://github.com/CloudburstMC/Protocol>); its license ships with the
bundled jars.

*Not an official Minecraft product. Not approved by or associated with Mojang.*
