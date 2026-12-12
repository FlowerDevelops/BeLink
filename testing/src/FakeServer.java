import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.belink.net.BlockPalette;
import dev.belink.net.NetherNetClientInitializer;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import org.cloudburstmc.math.vector.Vector2f;
import org.cloudburstmc.math.vector.Vector3f;
import org.cloudburstmc.math.vector.Vector3i;
import org.cloudburstmc.nbt.NbtList;
import org.cloudburstmc.nbt.NbtMap;
import org.cloudburstmc.nbt.NbtType;
import org.cloudburstmc.netty.channel.nethernet.NetherNetChannelFactory;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetHTTPServerSignaling;
import org.cloudburstmc.netty.channel.nethernet.signaling.PongData;
import org.cloudburstmc.netty.channel.raknet.RakChannelFactory;
import org.cloudburstmc.netty.channel.raknet.config.RakChannelOption;
import org.cloudburstmc.netty.util.nethernet.Identity;
import org.cloudburstmc.netty.util.nethernet.OperatorIdentity;
import org.cloudburstmc.netty.util.nethernet.TokenTrust;
import org.cloudburstmc.protocol.bedrock.BedrockPeer;
import org.cloudburstmc.protocol.bedrock.BedrockPong;
import org.cloudburstmc.protocol.bedrock.BedrockServerSession;
import org.cloudburstmc.protocol.bedrock.BedrockSession;
import org.cloudburstmc.protocol.bedrock.PacketDirection;
import org.cloudburstmc.protocol.bedrock.codec.v2259.Bedrock_v2259;
import org.cloudburstmc.protocol.bedrock.data.AttributeData;
import org.cloudburstmc.protocol.bedrock.data.AuthoritativeMovementMode;
import org.cloudburstmc.protocol.bedrock.data.ChatRestrictionLevel;
import org.cloudburstmc.protocol.bedrock.data.EncodingSettings;
import org.cloudburstmc.protocol.bedrock.data.GamePublishSetting;
import org.cloudburstmc.protocol.bedrock.data.GameType;
import org.cloudburstmc.protocol.bedrock.data.HeightMapDataType;
import org.cloudburstmc.protocol.bedrock.data.PacketCompressionAlgorithm;
import org.cloudburstmc.protocol.bedrock.data.PlayerPermission;
import org.cloudburstmc.protocol.bedrock.data.SpawnBiomeType;
import org.cloudburstmc.protocol.bedrock.data.SubChunkData;
import org.cloudburstmc.protocol.bedrock.data.SubChunkRequestResult;
import org.cloudburstmc.protocol.bedrock.data.command.CommandData;
import org.cloudburstmc.protocol.bedrock.data.command.CommandEnumData;
import org.cloudburstmc.protocol.bedrock.data.command.CommandOverloadData;
import org.cloudburstmc.protocol.bedrock.data.command.CommandParam;
import org.cloudburstmc.protocol.bedrock.data.command.CommandParamData;
import org.cloudburstmc.protocol.bedrock.data.command.CommandPermission;
import org.cloudburstmc.protocol.bedrock.data.definitions.ItemDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleBlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleItemDefinition;
import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;
import org.cloudburstmc.protocol.bedrock.netty.codec.compression.CompressionCodec;
import org.cloudburstmc.protocol.bedrock.netty.codec.packet.BedrockPacketCodec;
import org.cloudburstmc.protocol.bedrock.netty.codec.packet.BedrockPacketCodec_v3;
import org.cloudburstmc.protocol.bedrock.netty.initializer.BedrockChannelInitializer;
import org.cloudburstmc.protocol.bedrock.netty.initializer.BedrockServerInitializer;
import org.cloudburstmc.protocol.bedrock.packet.*;
import org.cloudburstmc.protocol.common.PacketSignal;
import org.cloudburstmc.protocol.common.util.OptionalBoolean;
import org.cloudburstmc.protocol.common.util.VarInts;

import javax.crypto.KeyAgreement;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fake Bedrock server for BeLink headless tests.
 * RakNet 19199 -> embedded chunks; NetherNet 19200 -> skeleton chunks.
 */
public class FakeServer {
    static final long RUNTIME_ID = 4242L;
    static final Vector3f SPAWN = Vector3f.from(0.5f, 64f, 0.5f);
    static final int HASH_AIR = BlockPalette.hashBlockState("minecraft:air", Map.of());
    static final int HASH_STONE = BlockPalette.hashBlockState("minecraft:stone", Map.of());
    static final int HASH_GRASS = BlockPalette.hashBlockState("minecraft:grass_block", Map.of());
    static final String COMPRESSION_MODE = System.getProperty("fake.compression", "zlib");
    static final String NN_TRUST_MODE = System.getProperty("fake.nnTrust", "lenient-any");

    /**
     * TokenTrust equivalent to ANY except it does not require an 'exp' claim.
     * Cloudburst TokenTrust.ANY's consumer calls setRequireExpirationTime(),
     * so it rejects OperatorIdentity.generate(...) tokens (no player/expiry),
     * which is exactly what BeLink's no-multiplayer-token fallback sends.
     * Use -Dfake.nnTrust=ANY to reproduce that strict 401 behaviour.
     */
    static class LenientAnyTrust implements TokenTrust {
        private final org.jose4j.jwt.consumer.JwtConsumer consumer =
            new org.jose4j.jwt.consumer.JwtConsumerBuilder()
                .setDisableRequireSignature()
                .setSkipSignatureVerification()
                .setSkipDefaultAudienceValidation()
                .build();

        @Override
        public org.jose4j.jwt.JwtClaims claims(Identity identity) throws Exception {
            return consumer.processToClaims(identity.assertion().token());
        }
    }

    static void log(String msg) {
        System.out.println("[server] " + msg);
        System.out.flush();
    }

    static void assertLog(String msg) {
        System.out.println("ASSERT " + msg);
        System.out.flush();
    }

    static String pad(String s) {
        int r = s.length() % 4;
        return r == 0 ? s : s + "=".repeat(4 - r);
    }

    // ---------- JWT / ECDH (plain JCA, avoids EncryptionUtils static discovery fetch) ----------
    static byte[] derToRaw(byte[] der, int compSize) {
        int[] pos = {0};
        if ((der[pos[0]++] & 0xFF) != 0x30) throw new IllegalArgumentException("bad DER sig");
        readDerLen(der, pos);
        BigInteger r = readDerInt(der, pos);
        BigInteger s = readDerInt(der, pos);
        byte[] out = new byte[compSize * 2];
        writePadded(out, 0, r, compSize);
        writePadded(out, compSize, s, compSize);
        return out;
    }

    static int readDerLen(byte[] d, int[] pos) {
        int first = d[pos[0]++] & 0xFF;
        if ((first & 0x80) == 0) return first;
        int n = first & 0x7F;
        int v = 0;
        for (int i = 0; i < n; i++) v = (v << 8) | (d[pos[0]++] & 0xFF);
        return v;
    }

    static BigInteger readDerInt(byte[] d, int[] pos) {
        if ((d[pos[0]++] & 0xFF) != 0x02) throw new IllegalArgumentException("bad DER int");
        int len = readDerLen(d, pos);
        BigInteger v = new BigInteger(1, java.util.Arrays.copyOfRange(d, pos[0], pos[0] + len));
        pos[0] += len;
        return v;
    }

    static void writePadded(byte[] out, int off, BigInteger v, int size) {
        byte[] b = v.toByteArray();
        int src = Math.max(0, b.length - size);
        int cnt = Math.min(size, b.length - src);
        System.arraycopy(b, src, out, off + (size - cnt), cnt);
    }

    static PublicKey parseX5u(String jwt) throws Exception {
        String[] parts = jwt.split("\\.");
        JsonObject header = JsonParser.parseString(new String(Base64.getUrlDecoder().decode(pad(parts[0])), StandardCharsets.UTF_8)).getAsJsonObject();
        String x5u = header.get("x5u").getAsString();
        return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(pad(x5u))));
    }

    static String createHandshakeJwt(KeyPair serverKey, byte[] salt) throws Exception {
        String x5u = Base64.getEncoder().encodeToString(serverKey.getPublic().getEncoded());
        String headerJson = "{\"x5u\":\"" + x5u + "\",\"alg\":\"ES384\"}";
        String payloadJson = "{\"salt\":\"" + Base64.getEncoder().encodeToString(salt) + "\"}";
        Base64.Encoder url = Base64.getUrlEncoder().withoutPadding();
        String input = url.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8)) + "."
            + url.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        Signature signer = Signature.getInstance("SHA384withECDSA");
        signer.initSign(serverKey.getPrivate());
        signer.update(input.getBytes(StandardCharsets.UTF_8));
        byte[] raw = derToRaw(signer.sign(), 48);
        return input + "." + url.encodeToString(raw);
    }

    static SecretKey deriveKey(PrivateKey serverPriv, PublicKey clientPub, byte[] salt) throws Exception {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(serverPriv);
        ka.doPhase(clientPub, true);
        byte[] shared = ka.generateSecret();
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(salt);
        md.update(shared);
        return new SecretKeySpec(md.digest(), "AES");
    }

    static KeyPair genP384() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp384r1"));
        return g.generateKeyPair();
    }

    // ---------- chunk building ----------
    static ByteBuf singleSection(int sectionY) {
        ByteBuf data = Unpooled.buffer();
        data.writeByte(9);
        data.writeByte(1);
        data.writeByte((byte) sectionY);
        if (sectionY >= -4 && sectionY <= 2) {
            data.writeByte(0x01);
            VarInts.writeInt(data, HASH_STONE);
        } else if (sectionY == 3) {
            data.writeByte(0x05); // bits=2, runtime
            int[] words = new int[256];
            for (int idx = 0; idx < 4096; idx++) {
                int ly = idx & 15, lz = (idx >> 4) & 15, lx = idx >> 8;
                int pal = (ly == 15) ? 2 : 1; // 0=air 1=stone 2=grass_block
                words[idx >> 4] |= pal << ((idx & 15) * 2);
            }
            for (int w : words) data.writeIntLE(w);
            VarInts.writeInt(data, 3); // palette size
            VarInts.writeInt(data, HASH_AIR);
            VarInts.writeInt(data, HASH_STONE);
            VarInts.writeInt(data, HASH_GRASS);
        } else {
            data.writeByte(0x01);
            VarInts.writeInt(data, HASH_AIR);
        }
        return data;
    }

    static LevelChunkPacket embeddedChunk(int cx, int cz) {
        ByteBuf data = Unpooled.buffer();
        for (int sy = -4; sy <= 19; sy++) {
            data.writeBytes(singleSection(sy));
        }
        for (int i = 0; i < 24; i++) {
            data.writeByte(0x01);
            VarInts.writeInt(data, 1);
        }
        data.writeByte(0); // border blocks byte count
        data.writeByte(0); // block entities TAG_End
        LevelChunkPacket p = new LevelChunkPacket();
        p.setChunkX(cx); p.setChunkZ(cz);
        p.setDimension(0);
        p.setSubChunksLength(24);
        p.setRequestSubChunks(false);
        p.setCachingEnabled(false);
        p.setData(data);
        return p;
    }

    static LevelChunkPacket skeletonChunk(int cx, int cz) {
        ByteBuf data = Unpooled.buffer();
        for (int i = 0; i < 24; i++) {
            data.writeByte(0x01);
            VarInts.writeInt(data, 1);
        }
        data.writeByte(0); // border
        LevelChunkPacket p = new LevelChunkPacket();
        p.setChunkX(cx); p.setChunkZ(cz);
        p.setDimension(0);
        p.setSubChunksLength(24);
        p.setRequestSubChunks(true);
        p.setSubChunkLimit(8);
        p.setCachingEnabled(false);
        p.setData(data);
        return p;
    }

    static StartGamePacket startGame() {
        StartGamePacket p = new StartGamePacket();
        p.setUniqueEntityId(RUNTIME_ID); p.setRuntimeEntityId(RUNTIME_ID);
        p.setPlayerGameType(GameType.SURVIVAL);
        p.setPlayerPosition(SPAWN);
        p.setRotation(Vector2f.from(0f, 0f));
        p.setSeed(42L);
        p.setSpawnBiomeType(SpawnBiomeType.DEFAULT);
        p.setCustomBiomeName("");
        p.setDimensionId(0); p.setGeneratorId(1);
        p.setLevelGameType(GameType.SURVIVAL);
        p.setDifficulty(1);
        p.setDefaultSpawn(Vector3i.from(0, 64, 0));
        p.setEducationProductionId("");
        p.setMultiplayerGame(true);
        p.setXblBroadcastMode(GamePublishSetting.PUBLIC);
        p.setPlatformBroadcastMode(GamePublishSetting.PUBLIC);
        p.setDefaultPlayerPermission(PlayerPermission.MEMBER);
        p.setVanillaVersion(Bedrock_v2259.CODEC.getMinecraftVersion());
        p.setLevelId("");
        p.setLevelName("");
        p.setPremiumWorldTemplateId("");
        p.setAuthoritativeMovementMode(AuthoritativeMovementMode.CLIENT);
        p.setChatRestrictionLevel(ChatRestrictionLevel.NONE);
        p.setForceExperimentalGameplay(OptionalBoolean.of(false));
        p.setBlockPalette(new NbtList<>(NbtType.COMPOUND, List.of()));
        p.setBlockNetworkIdsHashed(true);
        p.setMultiplayerCorrelationId("");
        p.setServerEngine("BeLinkTestServer");
        p.setPlayerPropertyData(NbtMap.EMPTY);
        p.setWorldTemplateId(UUID.randomUUID());
        p.setServerId("");
        p.setWorldId("");
        p.setScenarioId("");
        p.setOwnerId("");
        return p;
    }

    static List<ItemDefinition> itemDefinitions() {
        return List.of(
            new SimpleItemDefinition("minecraft:air", 0, false),
            new SimpleItemDefinition("minecraft:stone", 1, false),
            new SimpleItemDefinition("minecraft:diamond_sword", 2, false));
    }

    static ItemComponentPacket itemComponent() {
        ItemComponentPacket p = new ItemComponentPacket();
        p.getItems().addAll(itemDefinitions());
        return p;
    }

    static InventoryContentPacket inventoryContent() {
        ItemDefinition stone = itemDefinitions().get(1);
        ItemData stoneItem = ItemData.builder()
            .definition(stone)
            .count(3)
            .damage(0)
            .usingNetId(true)
            .netId(1)
            .blockDefinition(new SimpleBlockDefinition("minecraft:stone", HASH_STONE, NbtMap.EMPTY))
            .build();
        List<ItemData> contents = new ArrayList<>(Collections.nCopies(36, ItemData.AIR));
        contents.set(0, stoneItem);
        InventoryContentPacket p = new InventoryContentPacket();
        p.setContainerId(0);
        p.setContents(contents);
        p.setStorageItem(ItemData.AIR);
        return p;
    }

    static AvailableCommandsPacket availableCommands() {
        AvailableCommandsPacket p = new AvailableCommandsPacket();
        p.getCommands().addAll(List.of(
            command("gamemode", "gamemode-string"),
            command("say", "message")));
        return p;
    }

    static CommandData command(String name, String paramName) {
        CommandParamData param = new CommandParamData();
        param.setName(paramName);
        param.setOptional(false);
        param.setType(CommandParam.STRING);
        param.setPostfix("");
        CommandEnumData aliases = new CommandEnumData(name + "Aliases", Map.of(), false);
        return new CommandData(name, "", Set.of(), CommandPermission.ANY, aliases, List.of(),
            new CommandOverloadData[]{new CommandOverloadData(false, new CommandParamData[]{param})});
    }

    static MovePlayerPacket movePlayer(MovePlayerPacket.Mode mode, long tick) {
        MovePlayerPacket p = new MovePlayerPacket();
        p.setRuntimeEntityId(RUNTIME_ID);
        p.setPosition(SPAWN);
        p.setRotation(Vector3f.from(0f, 0f, 0f));
        p.setMode(mode);
        p.setOnGround(true);
        p.setRidingRuntimeEntityId(0);
        p.setTeleportationCause(MovePlayerPacket.TeleportationCause.UNKNOWN);
        p.setEntityType(0);
        p.setTick(tick);
        return p;
    }

    // ---------- handler ----------
    static class Handler implements BedrockPacketHandler {
        final String transport;
        final String chunkMode;
        BedrockServerSession session;
        KeyPair serverKey;
        byte[] salt;
        SecretKey derivedKey;
        int authCount = 0;
        int handleTeleportLogs = 0;
        int subChunkRequestCount = 0;
        AtomicInteger respawnTick = new AtomicInteger(100);

        Handler(String transport, String chunkMode) {
            this.transport = transport;
            this.chunkMode = chunkMode;
        }

        @Override
        public PacketSignal handlePacket(BedrockPacket packet) {
            if (!(packet instanceof PlayerAuthInputPacket) && !(packet instanceof SubChunkRequestPacket)) {
                log("recv " + packet.getClass().getSimpleName() + " transport=" + transport);
            }
            return BedrockPacketHandler.super.handlePacket(packet);
        }

        @Override
        public void onDisconnect(CharSequence reason) {
            assertLog("disconnect transport=" + transport + " reason=" + reason);
        }

        @Override
        public PacketSignal handle(RequestNetworkSettingsPacket packet) {
            assertLog("network-settings-request transport=" + transport + " protocol=" + packet.getProtocolVersion());
            NetworkSettingsPacket ns = new NetworkSettingsPacket();
            PacketCompressionAlgorithm algo;
            if (COMPRESSION_MODE.equals("none") || COMPRESSION_MODE.equals("none-zlib")) {
                algo = PacketCompressionAlgorithm.NONE;
                ns.setCompressionThreshold(1);
            } else {
                algo = PacketCompressionAlgorithm.ZLIB;
                ns.setCompressionThreshold(0);
            }
            ns.setCompressionAlgorithm(algo);
            ns.setClientThrottleEnabled(false);
            session.sendPacketImmediately(ns);
            if (COMPRESSION_MODE.equals("none")) {
                session.setCompression(PacketCompressionAlgorithm.NONE);
            } else {
                session.setCompression(PacketCompressionAlgorithm.ZLIB);
            }
            assertLog("network-settings-sent transport=" + transport + " algorithm=" + algo
                + " setCompressionAfterSend=" + (COMPRESSION_MODE.equals("none") ? "NONE" : "ZLIB")
                + " mode=" + COMPRESSION_MODE);
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(LoginPacket packet) {
            try {
                PublicKey clientPub = null;
                String gamertag = "";
                try {
                    clientPub = parseX5u(packet.getClientJwt());
                    String[] hp = packet.getClientJwt().split("\\.");
                    JsonObject payload = JsonParser.parseString(new String(Base64.getUrlDecoder().decode(pad(hp[1])), StandardCharsets.UTF_8)).getAsJsonObject();
                    if (payload.has("ThirdPartyName")) gamertag = payload.get("ThirdPartyName").getAsString();
                } catch (Exception e) {
                    log("clientJwt x5u parse failed: " + e + " trying chain");
                }
                if (clientPub == null) {
                    Object ap = packet.getAuthPayload();
                    log("authPayload type=" + (ap == null ? "null" : ap.getClass().getName()));
                    if (ap instanceof org.cloudburstmc.protocol.bedrock.data.auth.CertificateChainPayload c) {
                        log("certificateChain size=" + c.getChain().size());
                        clientPub = parseX5u(c.getChain().get(0));
                    } else if (ap instanceof dev.belink.net.FullAuthPayload f) {
                        log("fullAuth chain=" + f.getChain().size());
                        clientPub = parseX5u(f.getChain().get(0));
                    }
                }
                assertLog("login transport=" + transport + " protocol=" + packet.getProtocolVersion()
                    + " gamertag=" + gamertag + " clientKeyExtracted=" + (clientPub != null));
                if (clientPub == null) throw new IllegalStateException("no client public key");

                serverKey = genP384();
                salt = new byte[16];
                new SecureRandom().nextBytes(salt);
                derivedKey = deriveKey(serverKey.getPrivate(), clientPub, salt);
                ServerToClientHandshakePacket hs = new ServerToClientHandshakePacket();
                hs.setJwt(createHandshakeJwt(serverKey, salt));
                session.sendPacketImmediately(hs);
                assertLog("server-handshake-sent transport=" + transport);
                // RakNet: AES encryption now required. NetherNet: peer override is a no-op (DTLS), calling is safe.
                session.enableEncryption(derivedKey);
                if (transport.equals("nethernet")) {
                    assertLog("encryption-enabled transport=nethernet note=peer-noop-dtls derivedKeyComputed=true");
                } else {
                    assertLog("encryption-enabled transport=raknet");
                }
            } catch (Exception e) {
                log("LOGIN HANDSHAKE FAILED: " + e);
                e.printStackTrace(System.out);
                System.out.flush();
            }
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(ClientToServerHandshakePacket packet) {
            assertLog("client-handshake transport=" + transport);
            PlayStatusPacket ps = new PlayStatusPacket();
            ps.setStatus(PlayStatusPacket.Status.LOGIN_SUCCESS);
            session.sendPacket(ps);
            ResourcePacksInfoPacket info = new ResourcePacksInfoPacket();
            info.setForcedToAccept(false);
            info.setWorldTemplateId(UUID.randomUUID());
            info.setWorldTemplateVersion("");
            session.sendPacket(info);
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(ResourcePackClientResponsePacket packet) {
            assertLog("resource-pack-response transport=" + transport + " status=" + packet.getStatus());
            if (packet.getStatus() == ResourcePackClientResponsePacket.Status.HAVE_ALL_PACKS) {
                ResourcePackStackPacket stack = new ResourcePackStackPacket();
                stack.setForcedToAccept(false);
                stack.setGameVersion(Bedrock_v2259.CODEC.getMinecraftVersion());
                session.sendPacket(stack);
            } else if (packet.getStatus() == ResourcePackClientResponsePacket.Status.COMPLETED) {
                sendWorldSequence();
            }
            return PacketSignal.HANDLED;
        }

        void sendWorldSequence() {
            // IMPORTANT: sendPacketImmediately for every packet. Mixing queued
            // sendPacket with immediately-flushed packets reorders frames
            // (StartGame queued while ItemComponent/Inventory flush first),
            // and the client then decodes InventoryContent before StartGame's
            // handler installs block definitions -> codec NPE, packet dropped.
            // Separate immediate batches, in order, mirror real servers
            // (StartGame batch, then later-tick inventory batches).
            session.sendPacketImmediately(startGame());
            assertLog("startgame-sent transport=" + transport + " runtime=" + RUNTIME_ID + " hashed=true palette=empty");
            session.sendPacketImmediately(itemComponent());
            assertLog("itemcomponent-sent transport=" + transport + " items=3");
            session.sendPacketImmediately(availableCommands());
            assertLog("available-commands-sent transport=" + transport + " names=gamemode,say");
            session.sendPacketImmediately(inventoryContent());
            assertLog("inventory-sent transport=" + transport + " container=0 slot0=minecraft:stone count=3");
            for (int cx = -1; cx <= 1; cx++) {
                for (int cz = -1; cz <= 1; cz++) {
                    session.sendPacketImmediately(chunkMode.equals("skeleton") ? skeletonChunk(cx, cz) : embeddedChunk(cx, cz));
                }
            }
            assertLog("chunks-sent transport=" + transport + " mode=" + chunkMode + " count=9");
            PlayStatusPacket ps = new PlayStatusPacket();
            ps.setStatus(PlayStatusPacket.Status.PLAYER_SPAWN);
            session.sendPacketImmediately(ps);
            session.sendPacketImmediately(movePlayer(MovePlayerPacket.Mode.TELEPORT, 0));
            assertLog("move-teleport-sent transport=" + transport + " mode=TELEPORT tick=0");
        }

        @Override
        public PacketSignal handle(RequestChunkRadiusPacket packet) {
            assertLog("chunk-radius-request transport=" + transport + " radius=" + packet.getRadius() + " max=" + packet.getMaxRadius());
            ChunkRadiusUpdatedPacket upd = new ChunkRadiusUpdatedPacket();
            upd.setRadius(packet.getRadius());
            session.sendPacket(upd);
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(ClientCacheStatusPacket packet) {
            assertLog("client-cache-status transport=" + transport + " supported=" + packet.isSupported());
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(SetLocalPlayerAsInitializedPacket packet) {
            assertLog("initialized transport=" + transport + " runtime=" + packet.getRuntimeEntityId());
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(SubChunkRequestPacket packet) {
            int n = ++subChunkRequestCount;
            Vector3i center = packet.getSubChunkPosition();
            int offCount = packet.getPositionOffsets() == null ? -1 : packet.getPositionOffsets().size();
            if (n <= 12 || n % 20 == 0) {
                assertLog("subchunk-request transport=" + transport + " center=" + center + " offsets=" + offCount
                    + " dim=" + packet.getDimension() + " requestNumber=" + n);
            }
            List<SubChunkData> entries = new ArrayList<>();
            if (packet.getPositionOffsets() != null) {
                for (Vector3i off : packet.getPositionOffsets()) {
                    int sectionY = center.getY() + off.getY();
                    SubChunkData e = new SubChunkData();
                    e.setPosition(off);
                    e.setHeightMapType(HeightMapDataType.NO_DATA);
                    e.setHeightMapData(null);
                    e.setRenderHeightMapType(HeightMapDataType.NO_DATA);
                    e.setRenderHeightMapData(null);
                    e.setCacheEnabled(false);
                    e.setBlobId(null);
                    if (sectionY >= -4 && sectionY <= 3) {
                        e.setResult(SubChunkRequestResult.SUCCESS);
                        ByteBuf buf = singleSection(sectionY);
                        e.setData(buf);
                    } else if (sectionY > 3) {
                        e.setResult(SubChunkRequestResult.SUCCESS_ALL_AIR);
                        e.setData(null);
                    } else {
                        e.setResult(SubChunkRequestResult.INDEX_OUT_OF_BOUNDS);
                        e.setData(null);
                    }
                    entries.add(e);
                }
            }
            SubChunkPacket resp = new SubChunkPacket();
            resp.setCacheEnabled(false);
            resp.setDimension(packet.getDimension());
            resp.setCenterPosition(center);
            resp.setSubChunks(entries);
            session.sendPacket(resp);
            if (n <= 3) assertLog("subchunk-response-sent transport=" + transport + " center=" + center + " entries=" + entries.size());
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(CommandRequestPacket packet) {
            String cmd = packet.getCommand();
            assertLog("command received=" + cmd + " transport=" + transport
                + " origin=" + (packet.getCommandOriginData() == null ? "null" : packet.getCommandOriginData().getOrigin()));
            if (cmd != null && cmd.contains("/die")) {
                assertLog("die-command transport=" + transport);
                SetHealthPacket sh = new SetHealthPacket();
                sh.setHealth(0);
                session.sendPacket(sh);
                UpdateAttributesPacket ua = new UpdateAttributesPacket();
                ua.setRuntimeEntityId(RUNTIME_ID);
                ua.setAttributes(List.of(new AttributeData("minecraft:health", 0f, 20f, 0f)));
                ua.setTick(respawnTick.get());
                session.sendPacket(ua);
                assertLog("die-simulated transport=" + transport + " setHealth=0");
            } else if (cmd != null && cmd.contains("/gamemode")) {
                TextPacket t = new TextPacket();
                t.setType(TextPacket.Type.SYSTEM);
                t.setSourceName("");
                t.setMessage("Gamemode set (fake)");
                t.setParameters(List.of());
                t.setNeedsTranslation(false);
                t.setXuid("");
                t.setPlatformChatId("");
                t.setFilteredMessage("");
                session.sendPacket(t);
            }
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(TextPacket packet) {
            String m = packet.getMessage() == null ? "" : packet.getMessage().toString();
            if (m.length() > 120) m = m.substring(0, 120);
            assertLog("text-received transport=" + transport + " type=" + packet.getType() + " message=" + m);
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(PlayerActionPacket packet) {
            assertLog("player-action transport=" + transport + " action=" + packet.getAction()
                + " runtime=" + packet.getRuntimeEntityId());
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(PlayerAuthInputPacket packet) {
            authCount++;
            boolean handleTeleport = packet.getInputData() != null
                && packet.getInputData().contains(org.cloudburstmc.protocol.bedrock.data.PlayerAuthInputData.HANDLE_TELEPORT);
            if (authCount == 1) {
                assertLog("auth-input transport=" + transport + " first=true tick=" + packet.getTick()
                    + " pos=" + packet.getPosition() + " flags=" + packet.getInputData());
            }
            if (handleTeleport && handleTeleportLogs < 50) {
                handleTeleportLogs++;
                assertLog("auth-input-handle-teleport transport=" + transport + " tick=" + packet.getTick()
                    + " pos=" + packet.getPosition());
            }
            if (authCount % 200 == 0) {
                assertLog("auth-input transport=" + transport + " count=" + authCount + " tick=" + packet.getTick());
            }
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(InventoryTransactionPacket packet) {
            String itemDesc = "null";
            try {
                if (packet.getItemInHand() != null) {
                    var def = packet.getItemInHand().getDefinition();
                    itemDesc = (def == null ? "?" : def.getIdentifier()) + "x" + packet.getItemInHand().getCount();
                }
            } catch (Exception ignored) {}
            int actions = packet.getLegacySlots() == null ? -1 : packet.getLegacySlots().size();
            assertLog("inventory-transaction transport=" + transport + " type=" + packet.getTransactionType()
                + " legacyRequestId=" + packet.getLegacyRequestId() + " legacySlots=" + actions
                + " hotbarSlot=" + packet.getHotbarSlot() + " itemInHand=" + itemDesc
                + " runtime=" + packet.getRuntimeEntityId());
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(RespawnPacket packet) {
            assertLog("respawn-packet transport=" + transport + " state=" + packet.getState()
                + " runtime=" + packet.getRuntimeEntityId() + " pos=" + packet.getPosition());
            if (packet.getState() == RespawnPacket.State.CLIENT_READY) {
                RespawnPacket ready = new RespawnPacket();
                ready.setState(RespawnPacket.State.SERVER_READY);
                ready.setPosition(SPAWN);
                ready.setRuntimeEntityId(RUNTIME_ID);
                session.sendPacket(ready);
                assertLog("respawn-server-ready-sent transport=" + transport);
                session.sendPacket(movePlayer(MovePlayerPacket.Mode.RESPAWN, respawnTick.incrementAndGet()));
                assertLog("respawn-move-sent transport=" + transport + " mode=RESPAWN");
            }
            return PacketSignal.HANDLED;
        }
    }

    static class ExceptionLogger extends ChannelInboundHandlerAdapter {
        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            System.out.println("ASSERT pipeline-exception");
            cause.printStackTrace(System.out);
            System.out.flush();
        }
    }

    static Handler newHandler(BedrockServerSession session, String transport, String mode) {
        Handler h = new Handler(transport, mode);
        h.session = session;
        session.setCodec(Bedrock_v2259.CODEC);
        try {
            session.getPeer().getCodecHelper().setEncodingSettings(EncodingSettings.CLIENT);
        } catch (RuntimeException e) {
            log("encoding settings: " + e.getMessage());
        }
        session.setPacketHandler(h);
        log("session created transport=" + transport + " mode=" + mode);
        return h;
    }

    static class RakInitializer extends BedrockServerInitializer {
        @Override
        protected void postInitChannel(Channel channel) {
            channel.pipeline().addLast(new ExceptionLogger());
        }

        @Override
        protected void initSession(BedrockServerSession session) {
            newHandler(session, "raknet", "embedded");
        }
    }

    static class NNInitializer extends BedrockServerInitializer {
        @Override
        protected void preInitChannel(Channel channel) {
            channel.attr(PacketDirection.ATTRIBUTE).set(PacketDirection.CLIENT_BOUND);
            channel.pipeline().addLast(NetherNetClientInitializer.NetherNetFrameCodec.NAME,
                NetherNetClientInitializer.NetherNetFrameCodec.INSTANCE);
            var strategy = BedrockChannelInitializer.getCompression(PacketCompressionAlgorithm.ZLIB, 11, true);
            channel.pipeline().addLast("compression-codec", new CompressionCodec(strategy, false));
        }

        @Override
        protected void initPacketCodec(Channel channel) {
            channel.pipeline().addLast(BedrockPacketCodec.NAME, new BedrockPacketCodec_v3());
        }

        @Override
        protected BedrockPeer createPeer(Channel channel) {
            return new BedrockPeer(channel, this::createSession) {
                @Override public int getRakVersion() { return 11; }
                @Override public void enableEncryption(SecretKey secretKey) {
                    log("NN peer enableEncryption no-op (DTLS)");
                }
            };
        }

        @Override
        protected void postInitChannel(Channel channel) {
            channel.pipeline().addLast(new ExceptionLogger());
        }

        @Override
        protected void initSession(BedrockServerSession session) {
            newHandler(session, "nethernet", "skeleton");
        }
    }

    public static void main(String[] args) throws Exception {
        int rakPort = args.length > 0 ? Integer.parseInt(args[0]) : 19199;
        int nnPort = args.length > 1 ? Integer.parseInt(args[1]) : 19200;

        // RakNet
        BedrockPong pong = new BedrockPong().edition("MCPE").motd("BeLink Test")
            .playerCount(0).maximumPlayerCount(20).gameType("Survival")
            .protocolVersion(Bedrock_v2259.CODEC.getProtocolVersion());
        new ServerBootstrap()
            .channelFactory(RakChannelFactory.server(NioDatagramChannel.class))
            .option(RakChannelOption.RAK_ADVERTISEMENT, pong.toByteBuf())
            .option(RakChannelOption.RAK_SUPPORTED_PROTOCOLS, new int[]{11})
            .childOption(RakChannelOption.RAK_PROTOCOL_VERSION, Bedrock_v2259.CODEC.getRaknetProtocolVersion())
            .group(new NioEventLoopGroup(1))
            .childHandler(new RakInitializer())
            .bind(new InetSocketAddress("0.0.0.0", rakPort)).syncUninterruptibly();
        log("raknet listening on " + rakPort);

        // NetherNet
        OperatorIdentity identity = OperatorIdentity.generate("TestServer");
        PongData motd = new PongData.Builder()
            .setServerName("BeLinkTest")
            .setProtocol(Bedrock_v2259.CODEC.getProtocolVersion())
            .setVersion(Bedrock_v2259.CODEC.getMinecraftVersion())
            .setLevelName("BeLinkTest")
            .setGameType(0)
            .setPlayerCount(0)
            .setMaxPlayerCount(20)
            .build();
        TokenTrust nnTrust = NN_TRUST_MODE.equals("ANY") ? TokenTrust.ANY : new LenientAnyTrust();
        log("nethernet tokenTrust=" + NN_TRUST_MODE + " (use -Dfake.nnTrust=ANY for strict Cloudburst ANY)");
        NetherNetHTTPServerSignaling signaling = new NetherNetHTTPServerSignaling.Builder()
            .setIdentity(identity)
            .setTokenTrust(nnTrust)
            .setMotd(motd)
            .build();
        new ServerBootstrap()
            .group(new NioEventLoopGroup(1))
            .channelFactory(NetherNetChannelFactory.server(signaling))
            .childHandler(new NNInitializer())
            .bind("0.0.0.0", nnPort).syncUninterruptibly();
        log("nethernet listening on " + nnPort);

        System.out.println("SERVER READY raknet=" + rakPort + " nethernet=" + nnPort
            + " mode=raknet:embedded,nethernet:skeleton compression=" + COMPRESSION_MODE + " nnTrust=" + NN_TRUST_MODE
            + " hashStone=" + HASH_STONE + " hashGrass=" + HASH_GRASS + " hashAir=" + HASH_AIR);
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
    }
}
