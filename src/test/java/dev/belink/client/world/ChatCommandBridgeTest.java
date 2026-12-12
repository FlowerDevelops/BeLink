package dev.belink.client.world;

import org.cloudburstmc.protocol.bedrock.packet.BedrockPacket;
import org.cloudburstmc.protocol.bedrock.packet.CommandRequestPacket;
import org.cloudburstmc.protocol.bedrock.packet.TextPacket;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatCommandBridgeTest {
	private static final UUID PLAYER_UUID = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");

	@Test
	void slashMessageBecomesCommandRequestWithSlashKept() {
		List<BedrockPacket> sent = new ArrayList<>();
		boolean ok = ChatCommandBridge.sendChat(sent::add, 4242L, PLAYER_UUID, "TestPlayer", "/gamemode creative");
		assertTrue(ok);
		assertEquals(1, sent.size());
		CommandRequestPacket packet = assertInstanceOf(CommandRequestPacket.class, sent.get(0));
		assertEquals("/gamemode creative", packet.getCommand());
		assertEquals(4242L, packet.getCommandOriginData().getPlayerId());
		assertEquals(PLAYER_UUID, packet.getCommandOriginData().getUuid());
		assertFalse(packet.isInternal());
	}

	@Test
	void plainMessageBecomesChatTextPacket() {
		List<BedrockPacket> sent = new ArrayList<>();
		boolean ok = ChatCommandBridge.sendChat(sent::add, 4242L, PLAYER_UUID, "TestPlayer", "hello world");
		assertTrue(ok);
		assertEquals(1, sent.size());
		TextPacket packet = assertInstanceOf(TextPacket.class, sent.get(0));
		assertEquals(TextPacket.Type.CHAT, packet.getType());
		assertEquals("TestPlayer", packet.getSourceName());
		assertEquals("hello world", packet.getMessage().toString());
	}

	@Test
	void blankAndNullMessagesDrop() {
		List<BedrockPacket> sent = new ArrayList<>();
		assertFalse(ChatCommandBridge.sendChat(sent::add, 1L, PLAYER_UUID, "P", "   "));
		assertFalse(ChatCommandBridge.sendChat(sent::add, 1L, PLAYER_UUID, "P", null));
		assertFalse(ChatCommandBridge.sendChat((ChatCommandBridge.Sender) null, 1L, PLAYER_UUID, "P", "hi"));
		assertEquals(0, sent.size());
	}

	@Test
	void commandWithoutUuidDropsButChatStillWorks() {
		List<BedrockPacket> sent = new ArrayList<>();
		assertFalse(ChatCommandBridge.sendChat(sent::add, 1L, null, "P", "/tp 0 64 0"));
		assertEquals(0, sent.size());
		assertTrue(ChatCommandBridge.sendChat(sent::add, 1L, null, "P", "still chatting"));
		assertEquals(1, sent.size());
	}
}
