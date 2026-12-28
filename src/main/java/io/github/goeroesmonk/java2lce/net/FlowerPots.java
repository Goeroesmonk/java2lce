package io.github.goeroesmonk.java2lce.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * The plants in flower pots. LCE and 1.6.4 keep the plant in the data of the pot block, 1.7+ in a tile entity, and nobody
 * makes that one on the way: every pot was empty.
 */
final class FlowerPots {

    static final int POT = 140;
    /** The kind of tile entity packet: LCE does not send this one. */
    static final int ACTION = 5;

    /** The plant for each data value: item id and damage (LCE FlowerPotTile::TYPE_*). */
    private static final int[][] PLANTS = {{0, 0}, {38, 0}, {37, 0}, {6, 0}, {6, 1}, {6, 2}, {6, 3}, {40, 0}, {39, 0}, {81, 0}, {32, 0}, {31, 2}};

    private FlowerPots() {
    }

    /** The 1.6.4 tile entity packet (0x84) for a pot. */
    static ByteBuf packet(final ByteBufAllocator alloc, final int x, final int y, final int z, final int data) {
        final int[] plant = PLANTS[data >= 0 && data < PLANTS.length ? data : 0];
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream nbt = new DataOutputStream(bytes)) {
            nbt.writeByte(10);
            nbt.writeUTF("");
            nbt.writeByte(8);
            nbt.writeUTF("id");
            nbt.writeUTF("FlowerPot");
            writeInt(nbt, "x", x);
            writeInt(nbt, "y", y);
            writeInt(nbt, "z", z);
            writeInt(nbt, "Item", plant[0]);
            writeInt(nbt, "Data", plant[1]);
            nbt.writeByte(0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        final byte[] gz = Types.gzip(bytes.toByteArray());
        return alloc.buffer(gz.length + 14).writeByte(0x84).writeInt(x).writeShort(y).writeInt(z).writeByte(ACTION).writeShort(gz.length).writeBytes(gz);
    }

    private static void writeInt(final DataOutputStream nbt, final String name, final int value) throws IOException {
        nbt.writeByte(3);
        nbt.writeUTF(name);
        nbt.writeInt(value);
    }

    /** The plants in a chunk (LCE data), to be sent after it. */
    static void inChunk(final ByteBufAllocator alloc, final int cx, final int cz, final int ys, final byte[] data, final List<ByteBuf> out) {
        final int end = Math.min(256 * ys, data.length);
        for (int i = 0; i < end; i++) {
            if (data[i] != (byte) POT) continue;
            final int x = i & 15, z = i >> 4 & 15, y = i >> 8;
            out.add(packet(alloc, (cx << 4) + x, y, (cz << 4) + z, ChunkConverter.dataAt(data, ys, x, z, y)));
        }
    }
}
