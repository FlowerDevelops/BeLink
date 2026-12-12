package dev.belink.net;

import dev.belink.auth.model.BedrockKeyPair;
import org.cloudburstmc.protocol.bedrock.data.auth.AuthType;
import org.cloudburstmc.protocol.bedrock.data.auth.CertificateChainPayload;
import org.cloudburstmc.protocol.bedrock.packet.LoginPacket;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetClassesTest {
	@Test
	void parsesHostWithDefaultPort() {
		ServerAddress address = ServerAddress.parse("play.example.com");
		assertEquals("play.example.com", address.host());
		assertEquals(19132, address.port());
		assertEquals("play.example.com:19132", address.toString());
	}

	@Test
	void parsesHostAndPort() {
		ServerAddress address = ServerAddress.parse("  play.example.com:25566 ");
		assertEquals("play.example.com", address.host());
		assertEquals(25566, address.port());
	}

	@Test
	void parsesBracketedIpv6() {
		ServerAddress address = ServerAddress.parse("[::1]:19142");
		assertEquals("::1", address.host());
		assertEquals(19142, address.port());
		assertEquals("[::1]:19142", address.toString());
		assertEquals(19132, ServerAddress.parse("[2001:db8::1]").port());
	}

	@Test
	void emptyDefaultsToLocalhost() {
		assertEquals(ServerAddress.DEFAULT, ServerAddress.parse(""));
		assertEquals(ServerAddress.DEFAULT, ServerAddress.parse(null));
	}

	@Test
	void rejectsBadInput() {
		assertThrows(IllegalArgumentException.class, () -> ServerAddress.parse("host:notaport"));
		assertThrows(IllegalArgumentException.class, () -> ServerAddress.parse("host:99999"));
		assertThrows(IllegalArgumentException.class, () -> ServerAddress.parse(":19132"));
		assertThrows(IllegalArgumentException.class, () -> ServerAddress.parse("::1"));
	}

	@Test
	void loginPacketCarriesChainAndSignedClientData() throws Exception {
		BedrockKeyPair keyPair = BedrockKeyPair.generate();
		List<String> chain = List.of("head.jwt.token", "mojang.jwt.token", "identity.jwt.token");
		LoginPacket packet = BedrockLogin.createLoginPacket(chain, keyPair, "TestPlayer", "play.example.com:19132");

		assertEquals(BedrockProtocolInfo.latestProtocolVersion(), packet.getProtocolVersion());
		assertTrue(packet.getAuthPayload() instanceof CertificateChainPayload);
		CertificateChainPayload payload = (CertificateChainPayload) packet.getAuthPayload();
		assertEquals(chain, payload.getChain());
		assertEquals(AuthType.FULL, payload.getAuthType());

		String jwt = packet.getClientJwt();
		assertNotNull(jwt);
		String[] parts = jwt.split("\\.");
		assertEquals(3, parts.length);
		String header = new String(Base64.getUrlDecoder().decode(pad(parts[0])), StandardCharsets.UTF_8);
		String body = new String(Base64.getUrlDecoder().decode(pad(parts[1])), StandardCharsets.UTF_8);
		assertTrue(header.contains(keyPair.publicKeyBase64()), header);
		assertTrue(body.contains("\"GameVersion\":\"" + BedrockProtocolInfo.latestMinecraftVersion() + "\""), body);
		assertTrue(body.contains("\"ThirdPartyName\":\"TestPlayer\""), body);
		assertTrue(body.contains("\"SkinData\":\""), body);

		// Signature verifies against the identity public key.
		byte[] rawSignature = Base64.getUrlDecoder().decode(pad(parts[2]));
		assertEquals(96, rawSignature.length);
		Signature verifier = Signature.getInstance("SHA384withECDSA");
		verifier.initVerify(keyPair.publicKey());
		verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
		assertTrue(verifier.verify(rawToDer(rawSignature)));
	}

	@Test
	void fullEnvelopeCarriesChainAndToken() {
		BedrockKeyPair keyPair = BedrockKeyPair.generate();
		List<String> chain = List.of("head.jwt.token", "mojang.jwt.token", "identity.jwt.token");
		LoginPacket packet = BedrockLogin.createLoginPacket(chain, "fake.multiplayer.token", "PF123",
			keyPair, "TestPlayer", "play.example.com:19132");
		assertTrue(packet.getAuthPayload() instanceof FullAuthPayload);
		FullAuthPayload full = (FullAuthPayload) packet.getAuthPayload();
		assertEquals(chain, full.getChain());
		assertEquals("fake.multiplayer.token", full.getToken());

		String authJwt = LoginSerializerFull.INSTANCE.writeAuthJwt(full);
		assertTrue(authJwt.contains("\"AuthenticationType\":0"), authJwt);
		assertTrue(authJwt.contains("\"Token\":\"fake.multiplayer.token\""), authJwt);
		assertTrue(authJwt.contains("identity.jwt.token"), authJwt);

		var decoded = LoginSerializerFull.INSTANCE.readAuthJwt(authJwt);
		assertTrue(decoded instanceof FullAuthPayload);
		FullAuthPayload roundTrip = (FullAuthPayload) decoded;
		assertEquals(chain, roundTrip.getChain());
		assertEquals("fake.multiplayer.token", roundTrip.getToken());

		String body = new String(Base64.getUrlDecoder().decode(pad(packet.getClientJwt().split("\\.")[1])),
			java.nio.charset.StandardCharsets.UTF_8);
		assertTrue(body.contains("\"PlayFabId\":\"PF123\""), body);
		// SkinData is raw RGBA: 64*64*4 bytes -> base64 length 21848 (with padding).
		assertTrue(body.contains("\"SkinImageWidth\":64"), body);
		// Geometry data is the real default geometry (base64 JSON), engine version base64("0.0.0").
		// (Assert on parsed JSON: Gson escapes '=' in the serialized form.)
		com.google.gson.JsonObject claims = com.google.gson.JsonParser.parseString(body).getAsJsonObject();
		assertEquals("MC4wLjA=", claims.get("SkinGeometryDataEngineVersion").getAsString());
		String geometry = new String(Base64.getDecoder().decode(claims.get("SkinGeometryData").getAsString()),
			java.nio.charset.StandardCharsets.UTF_8);
		assertTrue(geometry.contains("minecraft:geometry"), geometry);
	}

	@Test
	void parsesRakNetPongMotd() {
		String motd = "MCPE;PowerNukkitX Server;686;1.21.0;3;20;12345;Sub;Survival;1;19132;19133;";
		byte[] motdBytes = motd.getBytes(StandardCharsets.UTF_8);
		byte[] pong = new byte[35 + motdBytes.length];
		pong[0] = 0x1c;
		pong[33] = (byte) (motdBytes.length >> 8);
		pong[34] = (byte) motdBytes.length;
		System.arraycopy(motdBytes, 0, pong, 35, motdBytes.length);

		String[] fields = BedrockConnectionManager.parsePongMotd(pong, pong.length);
		assertNotNull(fields);
		assertEquals("MCPE", fields[0]);
		assertEquals("PowerNukkitX Server", fields[1]);
		assertEquals("686", fields[2]);
		assertEquals("1.21.0", fields[3]);
		assertEquals("3", fields[4]);

		// Malformed inputs are rejected, not thrown.
		assertTrue(BedrockConnectionManager.parsePongMotd(new byte[]{0x1c}, 1) == null);
		assertTrue(BedrockConnectionManager.parsePongMotd(pong, 10) == null);
	}

	private static String pad(String segment) {
		int remainder = segment.length() % 4;
		return remainder == 0 ? segment : segment + "=".repeat(4 - remainder);
	}

	private static byte[] rawToDer(byte[] raw) {
		byte[] r = derInteger(raw, 0);
		byte[] s = derInteger(raw, 48);
		byte[] out = new byte[r.length + s.length + 2];
		out[0] = 0x30;
		out[1] = (byte) (r.length + s.length);
		System.arraycopy(r, 0, out, 2, r.length);
		System.arraycopy(s, 0, out, 2 + r.length, s.length);
		return out;
	}

	private static byte[] derInteger(byte[] raw, int offset) {
		byte[] bytes = new BigInteger(1, java.util.Arrays.copyOfRange(raw, offset, offset + 48)).toByteArray();
		byte[] out = new byte[bytes.length + 2];
		out[0] = 0x02;
		out[1] = (byte) bytes.length;
		System.arraycopy(bytes, 0, out, 2, bytes.length);
		return out;
	}
}
