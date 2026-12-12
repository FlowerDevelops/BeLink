package dev.belink.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.cloudburstmc.protocol.bedrock.packet.LevelChunkPacket;
import org.cloudburstmc.protocol.common.util.VarInts;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SubChunkDecoderTest {
	@Test
	void decodesVersion9IndexedStorageXzyOrder() {
		ByteBuf data = Unpooled.buffer();
		data.writeByte(9);        // version
		data.writeByte(1);        // one layer
		data.writeByte(-4);       // section Y
		data.writeByte(0x03);     // header: bits=1, runtime
		// 128 words; word 0 has bit0 set -> cell 0 (x0,y0,z0) uses palette[1].
		data.writeIntLE(1);
		for (int i = 1; i < 128; i++) {
			data.writeIntLE(0);
		}
		VarInts.writeInt(data, 2);   // palette size
		VarInts.writeInt(data, 5);   // runtime id for palette[0]
		VarInts.writeInt(data, 9);   // runtime id for palette[1]

		LevelChunkPacket packet = new LevelChunkPacket();
		packet.setChunkX(3);
		packet.setChunkZ(-2);
		packet.setDimension(0);
		packet.setSubChunksLength(1);
		packet.setData(data);

		SubChunkDecoder.DecodedChunk chunk = SubChunkDecoder.decode(packet);
		assertEquals(3, chunk.chunkX());
		assertEquals(-2, chunk.chunkZ());
		assertEquals(1, chunk.subChunks().size());
		var sub = chunk.subChunks().get(0);
		assertEquals(-4, sub.sectionY());
		assertEquals(9, sub.runtimeId(0, 0, 0, 0));   // cell 0 -> palette[1]
		assertEquals(5, sub.runtimeId(0, 1, 0, 0));   // x=1 -> index 256 -> palette[0]
		assertEquals(5, sub.runtimeId(0, 0, 1, 0));   // y=1 -> palette[0]
		assertEquals(5, sub.runtimeId(0, 0, 0, 1));   // z=1 -> palette[0]
	}

	@Test
	void decodesUniformStorageAndVersion8() {
		ByteBuf data = Unpooled.buffer();
		data.writeByte(8);        // version 8: layer count byte, no Y byte
		data.writeByte(1);        // one layer
		data.writeByte(0x01);     // header: bits=0, runtime (uniform)
		VarInts.writeInt(data, 7); // single runtime id

		LevelChunkPacket packet = new LevelChunkPacket();
		packet.setChunkX(0);
		packet.setChunkZ(0);
		packet.setDimension(0);
		packet.setSubChunksLength(1);
		packet.setData(data);

		var chunk = SubChunkDecoder.decode(packet);
		var sub = chunk.subChunks().get(0);
		assertEquals(-4, sub.sectionY()); // overworld min section
		assertEquals(7, sub.runtimeId(0, 15, 15, 15));
	}

	@Test
	void decodesSingleSubChunkPacketSection() {
		ByteBuf data = Unpooled.buffer();
		data.writeByte(9);        // version
		data.writeByte(1);        // one layer
		data.writeByte(3);        // section Y (echoed; caller position wins)
		data.writeByte(0x01);     // header: bits=0, runtime (uniform)
		VarInts.writeInt(data, 11);

		var sub = SubChunkDecoder.decodeSingle(data, 0, 3);
		assertEquals(3, sub.sectionY());
		assertEquals(11, sub.runtimeId(0, 2, 3, 4));
	}
}
