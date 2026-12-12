package dev.belink.net;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetherNetProbeTest {
	@Test
	void parsesBdsJoinDocument() {
		String body = "{\"name\":\"Dedicated Server\",\"protocol\":2259,\"version\":\"1.26.70\","
			+ "\"level\":\"Bedrock level\",\"players\":0,\"maxPlayers\":10,\"gameType\":0}";

		NetherNetProbe.Result result = NetherNetProbe.parseJoinDocument(body);

		assertNotNull(result);
		assertEquals(new NetherNetProbe.Result(true, 2259, "1.26.70", "Dedicated Server"), result);
	}

	@Test
	void parsesPowerNukkitXJoinDocument() {
		String body = "{\"name\":\"PowerNukkitX Server\",\"protocol\":2259,\"version\":\"1.26.70\","
			+ "\"level\":\"world\",\"players\":3,\"maxPlayers\":20,\"gameType\":1}";

		NetherNetProbe.Result result = NetherNetProbe.parseJoinDocument(body);

		assertNotNull(result);
		assertTrue(result.supported());
		assertEquals(2259, result.protocol());
		assertEquals("1.26.70", result.version());
		assertEquals("PowerNukkitX Server", result.name());
	}

	@Test
	void missingVersionAndNameDefaultToEmpty() {
		NetherNetProbe.Result result = NetherNetProbe.parseJoinDocument("{\"protocol\":2259}");

		assertNotNull(result);
		assertEquals(new NetherNetProbe.Result(true, 2259, "", ""), result);
	}

	@Test
	void missingProtocolIsUnsupportedWithDefaults() {
		// Contract: a body that parses as a JSON object (but has no usable
		// protocol) yields an unsupported result, not null.
		NetherNetProbe.Result result = NetherNetProbe.parseJoinDocument(
			"{\"name\":\"Dedicated Server\",\"version\":\"1.26.70\"}");

		assertNotNull(result);
		assertFalse(result.supported());
		assertEquals(-1, result.protocol());
		assertEquals("1.26.70", result.version());
		assertEquals("Dedicated Server", result.name());

		assertEquals(new NetherNetProbe.Result(false, -1, "", ""),
			NetherNetProbe.parseJoinDocument("{}"));
	}

	@Test
	void unparseableProtocolIsUnsupported() {
		NetherNetProbe.Result result = NetherNetProbe.parseJoinDocument(
			"{\"name\":\"Dedicated Server\",\"protocol\":\"soon\",\"version\":\"1.26.70\"}");

		assertNotNull(result);
		assertFalse(result.supported());
		assertEquals(-1, result.protocol());
	}

	@Test
	void nullBlankAndGarbageBodiesReturnNull() {
		assertNull(NetherNetProbe.parseJoinDocument(null));
		assertNull(NetherNetProbe.parseJoinDocument(""));
		assertNull(NetherNetProbe.parseJoinDocument("   "));
		assertNull(NetherNetProbe.parseJoinDocument("not json"));
		assertNull(NetherNetProbe.parseJoinDocument("{"));
		assertNull(NetherNetProbe.parseJoinDocument("[1,2,3]"));
		assertNull(NetherNetProbe.parseJoinDocument("\"hello\""));
		assertNull(NetherNetProbe.parseJoinDocument("null"));
	}

	@Test
	void probeNeverThrowsOnNullAddress() {
		assertEquals(new NetherNetProbe.Result(false, -1, "", ""), NetherNetProbe.probe(null));
	}
}
