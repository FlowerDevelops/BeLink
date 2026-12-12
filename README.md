# BeLink

Join **Bedrock Edition** servers from **Java Edition** — inside the game, with
no external proxy. BeLink embeds the [CloudburstMC Protocol](https://github.com/CloudburstMC/Protocol)
libraries (including their RakNet transport) in the mod jar and translates
Bedrock packets to Java packets internally.

> **Status: Milestone 3 — world translation (v1).**
> Sign-in, token caching/refresh, account switching, and the BeLink menu are
> implemented — and BeLink can now **join a Bedrock server and see its
> terrain in the Java client**: RakNet connect, compression/encryption
> negotiation, login (chain + multiplayer token), resource packs, then
> `StartGame` creates a real Java `ClientLevel` + player, and Bedrock
> `LevelChunk` packets are decoded and installed as Java chunks with
> translated block states (verified end-to-end against a Cloudburst test
> server sending terrain chunks). Not there yet: entities, block entities,
> inventory/interactions, and server-authoritative movement correction —
> the world is viewable and walkable locally, but interactions are next.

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
./gradlew build        # builds build/libs/belink-0.5.0.jar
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

1. Launch Minecraft with BeLink installed. Click **BeLink** in the title
   screen's menu column (under Options/Quit), or bottom-left on the
   multiplayer screen.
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
4. **Logout** removes the active account's cached credentials.
5. **Switch account** (shown while signed in) opens the account switcher:
   pick any saved account to make it active, or use **+ Add account** to
   sign in with another Microsoft account. Switching just changes which
   account's tokens BeLink uses — logging in as the same player again
   updates that account instead of duplicating it.
6. To join a server, type its address into **Bedrock server**
   (`play.example.com` or `play.example.com:19132`; the last address is
   remembered in `config/belink.json`) and click **Join server**. BeLink
   validates/refreshes your sign-in first, then connects and logs in —
   if you're not signed in yet, Join starts the sign-in flow and connects
   right after it. The button becomes **Disconnect** while connected.
   (Cloudburst speaks the newest Bedrock protocol, 2259 / Minecraft
   1.26.70; older servers will reject the login as outdated.)

If the client ID is missing, Login explains what's needed instead of failing
with an error dump.

### Files BeLink writes

| File | Contents |
|---|---|
| `config/belink.json` | Azure credentials (`clientId`, `tenant` default `consumers`, `scopes`) plus the last used `serverAddress`. Safe to edit by hand; the menu edits the same file. |
| `config/belink-tokens.json` | **Secrets for every saved account**: Microsoft access/refresh tokens, Xbox/XSTS tokens, Bedrock certificate chains, and Bedrock private keys, plus which account is active. Written owner-only (`rw-------`) where supported. **Never share this file** — anyone holding it can sign in as you until you log out / revoke the session. |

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
  → Multiplayer token (for 1.26.x servers)   PlayFab LoginWithXbox →
        franchise session/start → multiplayer/session/start
        sent alongside the chain in the login envelope's Token field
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
  net/                   Cloudburst RakNet client: login packet, session manager, server address
src/client/java/dev/belink/
  client/                Fabric client entry point, menu-button hooks
  client/world/          Bedrock→Java world bridge (level/player/chunks, block translation)
  gui/                   the BeLink screen + Ore-style buttons
src/test/java/dev/belink/  unit tests (config, accounts, JWT/chain parsing, signing, redaction)
```

## Credits

- **CloudburstMC Protocol** (Apache-2.0) — the Bedrock protocol/RakNet
  libraries this mod is built on; see its license in the bundled jars.
- **Ore UI styling**: BeLink's buttons are rendered pixel-for-pixel from
  Mojang's Ore UI button tiles (elevated primary/secondary/neutral in
  default, hovered, focused and pressed states), 9-sliced exactly as
  Bedrock does — colours sampled from the textures as documented and
  pictured on the [Minecraft Wiki — Ore UI](https://minecraft.wiki/w/Ore_UI)
  and its [Development Gallery](https://minecraft.wiki/w/Ore_UI/Development_Gallery).
  The panel layout follows the gallery sign-in screens. Widget code and
  logo are original. Ore UI design/textures © Mojang/Microsoft, via the wiki.
- **Default skin geometry**: `assets/belink/skin_geometry.json` is Mojang's
  default `geometry.humanoid.custom` model, as embedded by
  [gophertunnel](https://github.com/Sandertv/gophertunnel) (Mojang/Microsoft).
- **Block palette**: `assets/belink/block_palette.tsv` is derived from
  [minecraft-data](https://github.com/PrismarineJS/minecraft-data) Bedrock
  1.26.60 block states (runtime-id order), used for protocol 2259 chunk
  translation (ids common to both versions are stable; newer blocks fall
  back to stone).

## License

MIT — see [LICENSE](LICENSE). CloudburstMC Protocol is Apache-2.0
(<https://github.com/CloudburstMC/Protocol>); its license ships with the
bundled jars.

*Not an official Minecraft product. Not approved by or associated with Mojang.*
