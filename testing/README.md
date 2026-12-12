# BeLink headless networking integration suite

Headless integration suite (does not modify BeLink sources;
`run.sh` only runs its `compileJava`/`compileClientJava`).

## Run

```sh
testing/run.sh
# exit 0 iff both scenarios pass; logs: server.log client-raknet.log client-nethernet.log
# strict NetherNet trust reproduction:
FAKE_NN_TRUST=ANY testing/run.sh   # nethernet scenario fails at signaling HTTP 401 (see below)
```

`run.sh` is re-runnable: it kills stale `FakeServer`, truncates logs, recompiles
BeLink + suite (`src/FakeServer.java`, `src/TestClient.java`) against jars found
under `~/.gradle/caches/modules-2` (classpath saved to `cp.txt`, incl. CR6 RakNet,
libdatachannel, log4j so BeLink's slf4j logger is visible), starts one server
(RakNet 19199 embedded chunks + NetherNet 19200 skeleton chunks), runs the RakNet
client then the NetherNet client, kills the server, prints a summary.

## What is exercised (per scenario, 17 checks)

Transport connect → NetworkSettings (server `ASSERT network-settings-sent`, then
`setCompression(ZLIB)`) → Login (`CertificateChainPayload`, 1-element self-signed
chain, `multiplayerToken=null`) → ES384 ServerToClientHandshake (manual JCA JWT:
`x5u` = base64 SPKI P-384 server key, `salt` = base64 16 random bytes; ECDH +
SHA256(salt||shared) AES — RakNet enables Bedrock encryption server-side,
NetherNet peer is a no-op/DTLS like BeLink's client) → resource packs
(HAVE_ALL_PACKS → COMPLETED, records `RequestChunkRadius`/`ClientCacheStatus`) →
StartGame (runtime 4242, hashed ids, empty block palette ⇒ client embedded
fallback) → ItemComponent (air/stone/diamond_sword, runtimeIds 0/1/2) →
AvailableCommands (`gamemode`, `say`) → InventoryContent container 0
(slot0 `minecraft:stone`x3, netId) → 9 chunks (-1..1)²:
embedded = 24 v9 sections (stone −4..2, grass top at y=63, air 3..19) decoded via
`SubChunkDecoder` + `BlockPalette.getByHash`; skeleton = biome-only LevelChunks +
client-emulated `SubChunkRequestPacket`(centre `(cx,-4,cz)`, offsets 0..23) →
`SubChunkPacket` SUCCESS −4..3 / SUCCESS_ALL_AIR 4..19, grass decoded via
`decodeSingle` → `PlayerAuthInputPacket` + `SetLocalPlayerAsInitialized` →
`/gamemode creative` and `/die` via real `ChatCommandBridge.sendChat` (server
`ASSERT command` lines polled from `server.log` offsets) → death
(`SetHealth(0)`+health attribute) → client-emulated `RespawnPacket(CLIENT_READY)`
→ `RespawnPacket(SERVER_READY)` + `MovePlayer(RESPAWN)` → client
`PlayerActionPacket(RESPAWN)` + auth input with `HANDLE_TELEPORT` (both asserted
in server log).

Headless limitation: `WorldBridge`/`PlayerStateBridge` need a Minecraft client, so
TestClient emulates exactly their pure packet behaviour (skeleton requests,
HANDLE_TELEPORT ack, CLIENT_READY on health 0, PlayerAction(RESPAWN) on
SERVER_READY). Chunk *assembly into a Java world* is not covered.

## Known BeLink issues found

1. **NetherNet fallback identity rejected even by `TokenTrust.ANY` (HTTP 401).**
   With the literal Cloudburst `TokenTrust.ANY`, BeLink's no-token fallback
   `OperatorIdentity.generate("BeLink")` (`BedrockConnectionManager.createClientIdentity`)
   produces a token with claims `{cpk,iat,iss}` — **no `exp`** — and ANY's
   JwtConsumer (`setRequireExpirationTime`) rejects it:
   `Signaling to /127.0.0.1:19200 failed: HTTP 401` before any Bedrock packet.
   `OperatorIdentity.generate(...).forPlayer(xid,name)` adds `exp` and passes ANY.
   Fix: fallback should be `.forPlayer(<uuid>, <gamertag>)` (needs gamertag/xuid
   plumbed into `createClientIdentity`). The retail multiplayer-token path is unaffected.
   Suite default server trust is therefore a lenient ANY-equivalent
   (`-Dfake.nnTrust=lenient-any`, no exp requirement) so the rest of the NetherNet
   login/skeleton flow is testable; `FAKE_NN_TRUST=ANY` reproduces the 401
   (see `client-nn-strict.log`).
2. **InventoryContent silently dropped if StartGame+Inventory arrive in one batch.**
   Block definitions are installed only in the StartGame *packet handler*, after the
   codec has decoded the whole batch; if InventoryContent is decoded in the same
   batch (or reordered ahead of StartGame) it dies with
   `DecoderException … NPE: "this.blockDefinitions" is null at BedrockCodecHelper_v2168.readNetworkItemStackDescriptor`
   and is dropped (only a tail-pipeline WARN). Servers that flush StartGame in its
   own batch first (BDS/PNX tick behaviour, and this suite) are unaffected.
   Robustness fix: pre-install embedded block definitions at session bind as a fallback.
3. `ChatCommandBridge.sendChat` returns `true` even when disconnected
   (`BedrockConnectionManager.sendPacket` silently drops), so callers can't tell a
   dropped command/chat from a sent one. (Suite checks the server log, not the return value.)

## Compression note

NetworkSettings carries `algorithm=ZLIB` (initial wire is NOOP/v11 until the switch);
both sides call `setCompression(ZLIB)` right after. BeLink's client switches from the
packet field, so `NONE` in the packet + server-side ZLIB would desync.
