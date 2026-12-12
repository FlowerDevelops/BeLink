import dev.belink.auth.model.BedrockKeyPair;
import dev.belink.net.BedrockConnectionManager;
import dev.belink.net.BlockPalette;
import dev.belink.net.ServerAddress;
import dev.belink.net.SubChunkDecoder;
import org.cloudburstmc.math.vector.Vector2f;
import org.cloudburstmc.math.vector.Vector3f;
import org.cloudburstmc.math.vector.Vector3i;
import org.cloudburstmc.protocol.bedrock.data.ClientPlayMode;
import org.cloudburstmc.protocol.bedrock.data.InputInteractionModel;
import org.cloudburstmc.protocol.bedrock.data.InputMode;
import org.cloudburstmc.protocol.bedrock.data.PlayerAuthInputData;
import org.cloudburstmc.protocol.bedrock.packet.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Headless test client driving BeLink's BedrockConnectionManager.
 * Emulates the parts of WorldBridge/PlayerStateBridge that are pure
 * packet logic (skeleton subchunk requests, HANDLE_TELEPORT ack,
 * Respawn CLIENT_READY on SetHealth(0), PlayerAction(RESPAWN) on
 * SERVER_READY) because those bridges require a Minecraft client.
 */
public class TestClient {
    static final long RUNTIME_ID = 4242L;
    static final Vector3f SPAWN = Vector3f.from(0.5f, 64f, 0.5f);

    static BedrockConnectionManager manager;
    static AtomicLong authTick = new AtomicLong(1);
    static AtomicInteger pendingTeleportAck = new AtomicInteger(0);
    static List<String> checkResults = new ArrayList<>();
    static List<String> failedChecks = new ArrayList<>();

    static void check(String name, boolean ok, String detail) {
        String line = "CHECK " + name + " " + (ok ? "PASS" : "FAIL") + " " + detail;
        System.out.println(line);
        System.out.flush();
        checkResults.add(line);
        if (!ok) failedChecks.add(name);
    }

    static boolean pollServerLog(Path logPath, long fromOffsetBytes, String needle, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(logPath)) {
                byte[] all = Files.readAllBytes(logPath);
                if (all.length > fromOffsetBytes) {
                    String text = new String(all, (int) fromOffsetBytes, all.length - (int) fromOffsetBytes, StandardCharsets.UTF_8);
                    if (text.contains(needle)) return true;
                }
            }
            Thread.sleep(150);
        }
        return false;
    }

    static long logSize(Path p) {
        try { return Files.exists(p) ? Files.size(p) : 0L; } catch (Exception e) { return 0L; }
    }

    static PlayerAuthInputPacket buildAuth(boolean forceTeleport) {
        boolean handle = forceTeleport;
        if (!handle) {
            int v = pendingTeleportAck.get();
            while (v > 0 && !pendingTeleportAck.compareAndSet(v, v - 1)) v = pendingTeleportAck.get();
            handle = v > 0;
        }
        PlayerAuthInputPacket p = new PlayerAuthInputPacket();
        p.setPosition(SPAWN);
        p.setRotation(Vector3f.from(0f, 0f, 0f));
        p.setDelta(Vector3f.from(0f, 0f, 0f));
        p.setMotion(Vector2f.from(0f, 0f));
        p.setAnalogMoveVector(Vector2f.from(0f, 0f));
        p.setRawMoveVector(Vector2f.from(0f, 0f));
        p.setInteractRotation(Vector2f.from(0f, 0f));
        p.setVehicleRotation(Vector2f.from(0f, 0f));
        p.setCameraOrientation(Vector3f.from(0f, 0f, 0f));
        p.setVrGazeDirection(Vector3f.ZERO);
        Set<PlayerAuthInputData> flags = EnumSet.noneOf(PlayerAuthInputData.class);
        if (handle) flags.add(PlayerAuthInputData.HANDLE_TELEPORT);
        try {
            p.getInputData().addAll(flags);
        } catch (Exception e) {
            System.out.println("[client] inputData default set issue: " + e);
        }
        p.setInputMode(InputMode.MOUSE);
        p.setPlayMode(ClientPlayMode.NORMAL);
        p.setInputInteractionModel(InputInteractionModel.CLASSIC);
        p.setPredictedVehicle(0L);
        p.setTick(authTick.getAndIncrement());
        return p;
    }

    static void sendAuth(boolean forceTeleport) {
        if (manager != null) manager.sendPacket(buildAuth(forceTeleport));
    }

    static void sendRespawnClientReady() {
        RespawnPacket p = new RespawnPacket();
        p.setState(RespawnPacket.State.CLIENT_READY);
        p.setRuntimeEntityId(0);
        p.setPosition(SPAWN);
        manager.sendPacket(p);
        System.out.println("[client] sent RespawnPacket CLIENT_READY");
        System.out.flush();
    }

    static boolean sendCommand(String cmd) {
        // Preferred: real ChatCommandBridge (client sourceset, no Minecraft types in this class)
        try {
            boolean ok = dev.belink.client.world.ChatCommandBridge.sendChat(
                manager, RUNTIME_ID, UUID.randomUUID(), "TestPlayer", cmd);
            System.out.println("[client] ChatCommandBridge.sendChat(" + cmd + ")=" + ok);
            System.out.flush();
            if (ok) return true;
        } catch (Throwable t) {
            System.out.println("[client] ChatCommandBridge unavailable/failed: " + t + " (falling back to manual CommandRequestPacket)");
            System.out.flush();
        }
        try {
            var origin = new org.cloudburstmc.protocol.bedrock.data.command.CommandOriginData(
                org.cloudburstmc.protocol.bedrock.data.command.CommandOriginType.PLAYER,
                UUID.randomUUID(), UUID.randomUUID().toString(), RUNTIME_ID);
            CommandRequestPacket p = new CommandRequestPacket();
            p.setCommand(cmd);
            p.setCommandOriginData(origin);
            p.setInternal(false);
            p.setVersion(48);
            manager.sendPacket(p);
            return true;
        } catch (Throwable t) {
            System.out.println("[client] manual command failed: " + t);
            return false;
        }
    }

    static class Rec implements BedrockConnectionManager.Listener {
        CountDownLatch startGameLatch = new CountDownLatch(1);
        CountDownLatch inventoryLatch = new CountDownLatch(1);
        CountDownLatch healthZeroLatch = new CountDownLatch(1);
        CountDownLatch respawnReadyLatch = new CountDownLatch(1);
        AtomicReference<StartGamePacket> startGame = new AtomicReference<>();
        AtomicInteger levelChunks = new AtomicInteger();
        AtomicInteger skeletonChunks = new AtomicInteger();
        AtomicInteger subChunkPackets = new AtomicInteger();
        AtomicInteger subChunkSuccessEntries = new AtomicInteger();
        AtomicBoolean decodedGrass = new AtomicBoolean(false);
        AtomicReference<String> grassDetail = new AtomicReference<>("");
        Set<String> skeletonRequested = ConcurrentHashMap.newKeySet();
        AtomicReference<String> invSlot0Id = new AtomicReference<>("");
        AtomicInteger invSlot0Count = new AtomicInteger(-1);
        AtomicInteger invContainer = new AtomicInteger(-1);
        List<String> commandNames = new CopyOnWriteArrayList<>();
        List<String> texts = new CopyOnWriteArrayList<>();
        List<String> respawnStates = new CopyOnWriteArrayList<>();
        List<String> moveModes = new CopyOnWriteArrayList<>();
        AtomicBoolean sawRespawnMove = new AtomicBoolean(false);
        AtomicReference<BlockPalette> embeddedPalette = new AtomicReference<>();
        AtomicBoolean hashedMode = new AtomicBoolean(false);

        BlockPalette palette() {
            BlockPalette p = embeddedPalette.get();
            if (p == null) {
                p = BlockPalette.embedded();
                embeddedPalette.set(p);
            }
            return p;
        }

        String resolve(int runtimeId) {
            BlockPalette p = palette();
            if (hashedMode.get()) return p.getByHash(runtimeId).name();
            return p.get(runtimeId).name();
        }

        void checkGrassInDecoded(SubChunkDecoder.DecodedSubChunk sub, String where) {
            try {
                if (sub.sectionY() == 3) {
                    int rid = sub.runtimeId(0, 0, 15, 0);
                    String name = resolve(rid);
                    grassDetail.set(where + " runtimeId=" + rid + " resolved=" + name + " paletteSize=" + palette().size());
                    if ("minecraft:grass_block".equals(name)) decodedGrass.set(true);
                }
            } catch (Exception e) {
                grassDetail.set(where + " decode-check failed: " + e);
            }
        }

        @Override public void onStartGame(StartGamePacket packet) {
            startGame.set(packet);
            hashedMode.set(packet.isBlockNetworkIdsHashed());
            System.out.println("[client] onStartGame runtime=" + packet.getRuntimeEntityId()
                + " dim=" + packet.getDimensionId() + " hashed=" + packet.isBlockNetworkIdsHashed()
                + " pos=" + packet.getPlayerPosition() + " paletteSize=" + (packet.getBlockPalette() == null ? -1 : packet.getBlockPalette().size()));
            System.out.flush();
            startGameLatch.countDown();
        }

        @Override public void onLevelChunk(LevelChunkPacket packet) {
            int n = levelChunks.incrementAndGet();
            System.out.println("[client] onLevelChunk #" + n + " (" + packet.getChunkX() + "," + packet.getChunkZ() + ")"
                + " skeleton=" + packet.isRequestSubChunks() + " limit=" + packet.getSubChunkLimit() + " subLen=" + packet.getSubChunksLength());
            System.out.flush();
            if (packet.isRequestSubChunks()) {
                skeletonChunks.incrementAndGet();
                String key = packet.getDimension() + ":" + packet.getChunkX() + ":" + packet.getChunkZ();
                if (skeletonRequested.add(key)) {
                    // Emulate WorldBridge.sendSubChunkRequest
                    List<Vector3i> offsets = new ArrayList<>();
                    for (int i = 0; i < 24; i++) offsets.add(Vector3i.from(0, i, 0));
                    SubChunkRequestPacket req = new SubChunkRequestPacket();
                    req.setDimension(packet.getDimension());
                    req.setSubChunkPosition(Vector3i.from(packet.getChunkX(), -4, packet.getChunkZ()));
                    req.setPositionOffsets(offsets);
                    manager.sendPacket(req);
                }
                return;
            }
            try {
                var decoded = SubChunkDecoder.decode(packet);
                if (packet.getChunkX() == 0 && packet.getChunkZ() == 0) {
                    for (var sub : decoded.subChunks()) checkGrassInDecoded(sub, "embedded");
                }
            } catch (Exception e) {
                System.out.println("[client] embedded decode failed: " + e);
                System.out.flush();
            }
        }

        @Override public void onSubChunkPacket(org.cloudburstmc.protocol.bedrock.packet.SubChunkPacket packet) {
            int n = subChunkPackets.incrementAndGet();
            int success = 0;
            if (packet.getSubChunks() != null) {
                for (var e : packet.getSubChunks()) {
                    if (e.getResult() == org.cloudburstmc.protocol.bedrock.data.SubChunkRequestResult.SUCCESS) success++;
                }
            }
            subChunkSuccessEntries.addAndGet(success);
            System.out.println("[client] onSubChunkPacket #" + n + " center=" + packet.getCenterPosition()
                + " entries=" + (packet.getSubChunks() == null ? -1 : packet.getSubChunks().size()) + " success=" + success);
            System.out.flush();
            if (packet.getSubChunks() != null && packet.getCenterPosition() != null) {
                for (var e : packet.getSubChunks()) {
                    if (e.getResult() == org.cloudburstmc.protocol.bedrock.data.SubChunkRequestResult.SUCCESS && e.getData() != null) {
                        int sectionY = packet.getCenterPosition().getY() + e.getPosition().getY();
                        int chunkX = packet.getCenterPosition().getX() + e.getPosition().getX();
                        int chunkZ = packet.getCenterPosition().getZ() + e.getPosition().getZ();
                        if (chunkX == 0 && chunkZ == 0) {
                            try {
                                var dec = SubChunkDecoder.decodeSingle(e.getData(), packet.getDimension(), sectionY);
                                checkGrassInDecoded(dec, "skeleton");
                            } catch (Exception ex) {
                                grassDetail.set("skeleton decodeSingle failed: " + ex);
                            }
                        }
                    }
                }
            }
        }

        @Override public void onInventoryContent(InventoryContentPacket packet) {
            invContainer.set(packet.getContainerId());
            try {
                if (packet.getContents() != null && !packet.getContents().isEmpty()) {
                    var item0 = packet.getContents().get(0);
                    String id = "?";
                    if (item0 != null) {
                        if (item0.getDefinition() != null) id = item0.getDefinition().getIdentifier();
                        else id = "null-definition netId=" + item0.getNetId() + " usingNetId=" + item0.isUsingNetId();
                        invSlot0Count.set(item0.getCount());
                    }
                    invSlot0Id.set(id);
                    System.out.println("[client] onInventoryContent container=" + packet.getContainerId()
                        + " slots=" + packet.getContents().size() + " slot0=" + id + "x" + invSlot0Count.get());
                } else {
                    invSlot0Id.set("empty-contents");
                    System.out.println("[client] onInventoryContent empty container=" + packet.getContainerId());
                }
            } catch (Exception e) {
                invSlot0Id.set("exception:" + e);
                System.out.println("[client] onInventoryContent failed: " + e);
            }
            System.out.flush();
            inventoryLatch.countDown();
        }

        @Override public void onAvailableCommands(AvailableCommandsPacket packet) {
            if (packet.getCommands() != null) {
                for (var c : packet.getCommands()) {
                    if (c != null && c.getName() != null) commandNames.add(c.getName());
                }
            }
            System.out.println("[client] onAvailableCommands=" + commandNames);
            System.out.flush();
        }

        @Override public void onText(TextPacket packet) {
            String m = packet.getMessage() == null ? "" : packet.getMessage().toString();
            texts.add(packet.getType() + ":" + m);
            System.out.println("[client] onText type=" + packet.getType() + " msg=" + m);
            System.out.flush();
        }

        @Override public void onSetHealth(SetHealthPacket packet) {
            System.out.println("[client] onSetHealth=" + packet.getHealth());
            System.out.flush();
            if (packet.getHealth() == 0) {
                healthZeroLatch.countDown();
                // Emulate PlayerStateBridge: dead -> Respawn CLIENT_READY
                sendRespawnClientReady();
            }
        }

        @Override public void onRespawn(RespawnPacket packet) {
            respawnStates.add(String.valueOf(packet.getState()));
            System.out.println("[client] onRespawn state=" + packet.getState() + " pos=" + packet.getPosition() + " runtime=" + packet.getRuntimeEntityId());
            System.out.flush();
            if (packet.getState() == RespawnPacket.State.SERVER_READY) {
                respawnReadyLatch.countDown();
                // Emulate PlayerStateBridge.sendRespawnComplete
                try {
                    PlayerActionPacket pa = new PlayerActionPacket();
                    pa.setAction(org.cloudburstmc.protocol.bedrock.data.PlayerActionType.RESPAWN);
                    pa.setRuntimeEntityId(RUNTIME_ID);
                    pa.setBlockPosition(Vector3i.ZERO);
                    pa.setResultPosition(Vector3i.ZERO);
                    pa.setFace(0);
                    manager.sendPacket(pa);
                    System.out.println("[client] sent PlayerAction RESPAWN");
                    System.out.flush();
                } catch (Exception e) {
                    System.out.println("[client] PlayerAction RESPAWN failed: " + e);
                }
            }
        }

        @Override public void onMovePlayer(MovePlayerPacket packet) {
            moveModes.add(String.valueOf(packet.getMode()));
            System.out.println("[client] onMovePlayer mode=" + packet.getMode() + " pos=" + packet.getPosition() + " tick=" + packet.getTick());
            System.out.flush();
            if (packet.getRuntimeEntityId() == RUNTIME_ID
                && (packet.getMode() == MovePlayerPacket.Mode.TELEPORT || packet.getMode() == MovePlayerPacket.Mode.RESPAWN)) {
                if (packet.getMode() == MovePlayerPacket.Mode.RESPAWN) sawRespawnMove.set(true);
                pendingTeleportAck.set(20);
                // immediate ack like WorldBridge would on next auth tick
                sendAuth(true);
            }
        }

        @Override public void onDisconnect(String reason) {
            System.out.println("[client] onDisconnect reason=" + reason);
            System.out.flush();
        }
    }

    public static void main(String[] args) throws Exception {
        String transport = args.length > 0 ? args[0] : "raknet";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : (transport.equals("nethernet") ? 19200 : 19199);
        String expectedMode = args.length > 2 ? args[2] : (transport.equals("nethernet") ? "skeleton" : "embedded");
        Path serverLog = Path.of(args.length > 3 ? args[3] : "/tmp/testsuite/server.log");
        boolean skeleton = expectedMode.equals("skeleton");

        long logOffsetStart = logSize(serverLog);
        System.out.println("[client] transport=" + transport + " port=" + port + " expectedMode=" + expectedMode + " serverLog=" + serverLog + " offset=" + logOffsetStart);
        System.out.flush();

        BedrockKeyPair keyPair = BedrockKeyPair.generate();
        List<String> chain = List.of(keyPair.createSelfSignedChainHead());
        manager = new BedrockConnectionManager();
        Rec rec = new Rec();
        manager.addListener(rec);

        Thread connectThread = new Thread(() -> {
            try {
                manager.connect(new ServerAddress("127.0.0.1", port), chain, null, null, keyPair, "TestPlayer");
            } catch (Throwable t) {
                System.out.println("[client] connect thread exception: " + t);
                t.printStackTrace(System.out); System.out.flush();
            }
        }, "testclient-connect");
        connectThread.setDaemon(true);
        connectThread.start();

        boolean started = rec.startGameLatch.await(15, TimeUnit.SECONDS);
        check("transport-connect+startgame", started,
            "transport=" + transport + " latch=" + started + " state=" + manager.getState() + " status=" + manager.getStatusText());

        boolean inGame = false;
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (manager.getState() == BedrockConnectionManager.State.IN_GAME) { inGame = true; break; }
            Thread.sleep(150);
        }
        check("state-in-game", inGame, "state=" + manager.getState() + " status=" + manager.getStatusText()
            + " runtime=" + (rec.startGame.get() == null ? -1 : rec.startGame.get().getRuntimeEntityId())
            + " hashed=" + (rec.startGame.get() == null ? false : rec.startGame.get().isBlockNetworkIdsHashed()));

        if (!started) {
            // Fail fast: remaining steps all depend on StartGame; don't burn minutes polling.
            for (String n : List.of("network-settings-server", "login-handshake-server",
                "chunk-mode-" + expectedMode, "chunk-grass-decode", "inventory-slot0-stone-x3",
                "available-commands", "auth-input-server-sees", "command-received-server",
                "die-sethealth-zero", "respawn-server-ready-local", "respawn-client-ready-server",
                "respawn-action-server", "respawn-handle-teleport-server", "respawn-move-local")) {
                check(n, false, "skipped-no-startgame state=" + manager.getState());
            }
            System.out.println("RESULT transport=" + transport + " mode=" + expectedMode + " FAIL checks=" + checkResults.size()
                + " failed=" + failedChecks + " packets=" + manager.getPacketsReceived() + " state=" + manager.getState());
            System.out.flush();
            try { manager.disconnect("disconnect.disconnected"); } catch (Throwable ignored) {}
            System.exit(1);
        }

        check("network-settings-server", pollServerLog(serverLog, logOffsetStart,
            "ASSERT network-settings-sent transport=" + transport, 8000),
            "transport=" + transport);
        check("login-handshake-server", pollServerLog(serverLog, logOffsetStart,
            "ASSERT client-handshake transport=" + transport, 8000),
            "transport=" + transport);

        // chunks
        boolean chunksOk = false;
        deadline = System.currentTimeMillis() + 12000;
        while (System.currentTimeMillis() < deadline) {
            if (skeleton) {
                if (rec.skeletonChunks.get() >= 9 && rec.subChunkPackets.get() > 0) { chunksOk = true; break; }
            } else {
                if (rec.levelChunks.get() >= 9) { chunksOk = true; break; }
            }
            Thread.sleep(200);
        }
        if (skeleton) {
            // give subchunk replies a bit more time even if skeleton chunks arrived
            long d2 = System.currentTimeMillis() + 8000;
            while (!chunksOk && System.currentTimeMillis() < d2) {
                if (rec.subChunkPackets.get() > 0) { chunksOk = true; break; }
                Thread.sleep(200);
            }
        }
        check("chunk-mode-" + expectedMode, chunksOk,
            "levelChunks=" + rec.levelChunks.get() + " skeletonChunks=" + rec.skeletonChunks.get()
                + " subChunkPackets=" + rec.subChunkPackets.get() + " subSuccessEntries=" + rec.subChunkSuccessEntries.get()
                + " decodedGrass=" + rec.decodedGrass.get() + " " + rec.grassDetail.get());
        check("chunk-grass-decode", rec.decodedGrass.get(), rec.grassDetail.get());

        boolean inv = rec.inventoryLatch.await(3000, TimeUnit.MILLISECONDS);
        boolean invOk = inv && "minecraft:stone".equals(rec.invSlot0Id.get()) && rec.invSlot0Count.get() == 3;
        check("inventory-slot0-stone-x3", invOk,
            "latch=" + inv + " container=" + rec.invContainer.get() + " slot0=" + rec.invSlot0Id.get() + "x" + rec.invSlot0Count.get());

        deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && !(rec.commandNames.contains("gamemode") && rec.commandNames.contains("say"))) {
            Thread.sleep(150);
        }
        check("available-commands", rec.commandNames.contains("gamemode") && rec.commandNames.contains("say"),
            "commands=" + rec.commandNames);

        // auth input + initialized
        sendAuth(false);
        try {
            SetLocalPlayerAsInitializedPacket init = new SetLocalPlayerAsInitializedPacket();
            init.setRuntimeEntityId(RUNTIME_ID);
            manager.sendPacket(init);
        } catch (Throwable ignored) {}
        check("auth-input-server-sees", pollServerLog(serverLog, logOffsetStart, "ASSERT auth-input transport=" + transport, 8000),
            "transport=" + transport);

        long beforeGamemode = logSize(serverLog);
        boolean cmdSent = sendCommand("/gamemode creative");
        check("command-sent", cmdSent, "ChatCommandBridge-or-manual");
        check("command-received-server", pollServerLog(serverLog, beforeGamemode, "ASSERT command received=/gamemode creative", 8000),
            "server log ASSERT command");
        // also plain chat path sanity (bridge non-command branch) - server should log text
        // (not a hard check, recorded in server log)

        // die -> respawn flow
        long beforeDie = logSize(serverLog);
        boolean dieSent = sendCommand("/die");
        System.out.println("[client] /die sent=" + dieSent);
        System.out.flush();
        boolean healthZero = rec.healthZeroLatch.await(8, TimeUnit.SECONDS);
        check("die-sethealth-zero", healthZero, "healthZeroLatch=" + healthZero + " texts=" + rec.texts);

        boolean respawnReady = rec.respawnReadyLatch.await(4000, TimeUnit.MILLISECONDS);
        if (!respawnReady) {
            System.out.println("[client] no SERVER_READY within 4s of health0; sending Respawn CLIENT_READY scripted fallback");
            System.out.flush();
            sendRespawnClientReady();
            respawnReady = rec.respawnReadyLatch.await(8000, TimeUnit.MILLISECONDS);
        }
        check("respawn-server-ready-local", respawnReady,
            "states=" + rec.respawnStates + " moveModes=" + rec.moveModes + " sawRespawnMove=" + rec.sawRespawnMove.get());

        // extra auth inputs carrying HANDLE_TELEPORT (pending ack already set by MovePlayer listener)
        for (int i = 0; i < 5; i++) {
            sendAuth(false);
            Thread.sleep(150);
        }

        check("respawn-client-ready-server", pollServerLog(serverLog, beforeDie, "ASSERT respawn-packet transport=" + transport + " state=CLIENT_READY", 8000),
            "transport=" + transport);
        check("respawn-action-server", pollServerLog(serverLog, beforeDie, "ASSERT player-action transport=" + transport + " action=RESPAWN", 8000),
            "PlayerActionPacket RESPAWN");
        check("respawn-handle-teleport-server", pollServerLog(serverLog, beforeDie, "ASSERT auth-input-handle-teleport transport=" + transport, 8000),
            "HANDLE_TELEPORT auth flag after respawn");
        check("respawn-move-local", rec.sawRespawnMove.get(), "moveModes=" + rec.moveModes);

        System.out.println("RESULT transport=" + transport + " mode=" + expectedMode
            + " " + (failedChecks.isEmpty() ? "PASS" : "FAIL") + " checks=" + checkResults.size()
            + " failed=" + failedChecks
            + " packets=" + manager.getPacketsReceived() + " levelChunks=" + rec.levelChunks.get()
            + " subChunks=" + rec.subChunkPackets.get() + " state=" + manager.getState());
        System.out.flush();

        try { manager.disconnect("disconnect.disconnected"); } catch (Throwable ignored) {}
        System.exit(failedChecks.isEmpty() ? 0 : 1);
    }
}
