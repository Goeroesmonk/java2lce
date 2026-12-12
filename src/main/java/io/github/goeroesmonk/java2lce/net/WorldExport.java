package io.github.goeroesmonk.java2lce.net;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

/**
 * Writes the chunks the plugin kept (ChunkCache) as a Java world: Anvil region files and a level.dat in the old
 * (1.6 era, before 1.13) format. Newer Minecraft versions upgrade such a world when they open it.
 */
final class WorldExport {

    /** A kept chunk with its changes applied: LCE chunk data and the 1.6.4 sign / tile entity packets in it. */
    record Column(int dim, int cx, int cz, int ys, byte[] data, List<byte[]> tiles) {
    }

    private static final int TAG_END = 0, TAG_BYTE = 1, TAG_INT = 3, TAG_LONG = 4, TAG_BYTE_ARRAY = 7, TAG_STRING = 8,
            TAG_LIST = 9, TAG_COMPOUND = 10, TAG_INT_ARRAY = 11;

    private WorldExport() {
    }

    /** @return the number of chunks written */
    static int write(final File dir, final String name, final List<Column> columns, final int spawnX, final int spawnY, final int spawnZ)
            throws IOException {
        if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException("could not make " + dir);
        // dimension -> region -> chunks
        final Map<Integer, Map<Long, List<Column>>> regions = new HashMap<>();
        for (Column c : columns) {
            regions.computeIfAbsent(c.dim(), d -> new HashMap<>())
                    .computeIfAbsent(((long) (c.cx() >> 5) << 32) | ((c.cz() >> 5) & 0xFFFFFFFFL), r -> new ArrayList<>()).add(c);
        }
        int written = 0;
        for (Map.Entry<Integer, Map<Long, List<Column>>> d : regions.entrySet()) {
            final File regionDir = new File(dir, d.getKey() == 0 ? "region" : "DIM" + d.getKey() + File.separator + "region");
            if (!regionDir.mkdirs() && !regionDir.isDirectory()) throw new IOException("could not make " + regionDir);
            for (Map.Entry<Long, List<Column>> r : d.getValue().entrySet()) {
                final int rx = (int) (r.getKey() >> 32), rz = (int) (long) r.getKey();
                written += writeRegion(new File(regionDir, "r." + rx + "." + rz + ".mca"), r.getValue());
            }
        }
        writeLevel(new File(dir, "level.dat"), name, spawnX, spawnY, spawnZ);
        return written;
    }

    // ------------------------------------------------------------------ region files

    private static int writeRegion(final File file, final List<Column> columns) throws IOException {
        final int[] offsets = new int[1024];
        final int[] times = new int[1024];
        final int now = (int) (System.currentTimeMillis() / 1000);
        try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
            out.setLength(0);
            out.write(new byte[8192]);
            int sector = 2;
            for (Column c : columns) {
                final byte[] nbt = chunkNbt(c);
                final Deflater deflater = new Deflater();
                deflater.setInput(nbt);
                deflater.finish();
                final ByteArrayOutputStream z = new ByteArrayOutputStream(nbt.length / 4 + 64);
                final byte[] tmp = new byte[65536];
                while (!deflater.finished()) z.write(tmp, 0, deflater.deflate(tmp));
                deflater.end();
                final byte[] packed = z.toByteArray();
                final int sectors = (packed.length + 5 + 4095) / 4096;
                if (sectors >= 256) continue; // too big for the region format (does not happen with real chunks)
                out.seek(sector * 4096L);
                out.writeInt(packed.length + 1);
                out.writeByte(2); // zlib
                out.write(packed);
                final int pad = sectors * 4096 - (packed.length + 5);
                if (pad > 0) out.write(new byte[pad]);
                final int i = (c.cx() & 31) + (c.cz() & 31) * 32;
                offsets[i] = (sector << 8) | sectors;
                times[i] = now;
                sector += sectors;
            }
            out.seek(0);
            for (int o : offsets) out.writeInt(o);
            for (int t : times) out.writeInt(t);
            int count = 0;
            for (int o : offsets) if (o != 0) count++;
            return count;
        }
    }

    private static byte[] chunkNbt(final Column c) throws IOException {
        final ChunkConverter.Sections s = ChunkConverter.sections(c.ys(), c.data(), true);
        final int count = Integer.bitCount(s.mask());
        final byte[] raw = s.raw();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream(raw.length + 4096);
        final DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(TAG_COMPOUND);
        out.writeUTF("");
        beginCompound(out, "Level");
        intTag(out, "xPos", c.cx());
        intTag(out, "zPos", c.cz());
        longTag(out, "LastUpdate", 0);
        longTag(out, "InhabitedTime", 0);
        byteTag(out, "TerrainPopulated", 1);
        byteTag(out, "LightPopulated", 1);
        byteTag(out, "V", 1);
        // biomes come last in the 1.6.4 data
        final byte[] biomes = new byte[256];
        System.arraycopy(raw, raw.length - 256, biomes, 0, 256);
        byteArrayTag(out, "Biomes", biomes);
        // height map: above the highest block of every column
        final int[] height = new int[256];
        for (int i = 0, n = 0; i < 16; i++) {
            if ((s.mask() & (1 << i)) == 0) continue;
            final int base = n++ * 4096;
            for (int ly = 0; ly < 16; ly++) {
                for (int zx = 0; zx < 256; zx++) {
                    if (raw[base + (ly << 8) + zx] != 0) height[zx] = (i << 4) + ly + 1;
                }
            }
        }
        out.writeByte(TAG_INT_ARRAY);
        out.writeUTF("HeightMap");
        out.writeInt(256);
        for (int h : height) out.writeInt(h);
        // sections: all block arrays, then all data, block light and sky light arrays (1.6.4 chunk data order)
        out.writeByte(TAG_LIST);
        out.writeUTF("Sections");
        out.writeByte(TAG_COMPOUND);
        out.writeInt(count);
        for (int i = 0, n = 0; i < 16; i++) {
            if ((s.mask() & (1 << i)) == 0) continue;
            byteTag(out, "Y", i);
            byteArrayTag(out, "Blocks", slice(raw, n * 4096, 4096));
            byteArrayTag(out, "Data", slice(raw, count * 4096 + n * 2048, 2048));
            byteArrayTag(out, "BlockLight", slice(raw, count * 6144 + n * 2048, 2048));
            byteArrayTag(out, "SkyLight", slice(raw, count * 8192 + n * 2048, 2048));
            out.writeByte(TAG_END);
            n++;
        }
        out.writeByte(TAG_LIST);
        out.writeUTF("Entities");
        out.writeByte(TAG_COMPOUND);
        out.writeInt(0);
        writeTiles(out, c.tiles());
        out.writeByte(TAG_END); // Level
        out.writeByte(TAG_END); // root
        out.flush();
        return bytes.toByteArray();
    }

    private static void writeTiles(final DataOutputStream out, final List<byte[]> tiles) throws IOException {
        final List<byte[]> compounds = new ArrayList<>();
        final Set<Long> signs = new HashSet<>();
        for (byte[] t : tiles) {
            if ((t[0] & 0xFF) != 0x82) continue;
            final java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(t, 1, t.length - 1);
            final int x = b.getInt(), y = b.getShort(), z = b.getInt();
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            final DataOutputStream sign = new DataOutputStream(bytes);
            stringTag(sign, "id", "Sign");
            intTag(sign, "x", x);
            intTag(sign, "y", y);
            intTag(sign, "z", z);
            for (int i = 1; i <= 4; i++) {
                final int len = b.getShort();
                final char[] chars = new char[Math.max(len, 0)];
                for (int j = 0; j < chars.length; j++) chars[j] = b.getChar();
                stringTag(sign, "Text" + i, new String(chars));
            }
            sign.writeByte(TAG_END);
            compounds.add(bytes.toByteArray());
            signs.add(((long) x << 40) ^ ((long) y << 32) ^ (z & 0xFFFFFFFFL));
        }
        for (byte[] t : tiles) {
            if ((t[0] & 0xFF) != 0x84 || t.length < 14) continue;
            final java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(t, 1, t.length - 1);
            final int x = b.getInt(), y = b.getShort(), z = b.getInt();
            b.get(); // action
            final int len = b.getShort();
            if (len <= 0 || signs.contains(((long) x << 40) ^ ((long) y << 32) ^ (z & 0xFFFFFFFFL))) continue;
            final byte[] gz = new byte[len];
            b.get(gz);
            final byte[] nbt;
            try (java.util.zip.GZIPInputStream in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gz))) {
                nbt = in.readAllBytes();
            }
            // a named compound: type, name, then the content (what a list element is)
            if (nbt.length < 4 || nbt[0] != TAG_COMPOUND) continue;
            final int nameLen = ((nbt[1] & 0xFF) << 8) | (nbt[2] & 0xFF);
            if (3 + nameLen > nbt.length) continue;
            final byte[] body = new byte[nbt.length - 3 - nameLen];
            System.arraycopy(nbt, 3 + nameLen, body, 0, body.length);
            compounds.add(body);
        }
        out.writeByte(TAG_LIST);
        out.writeUTF("TileEntities");
        out.writeByte(TAG_COMPOUND);
        out.writeInt(compounds.size());
        for (byte[] c : compounds) out.write(c);
    }

    // ------------------------------------------------------------------ level.dat

    private static void writeLevel(final File file, final String name, final int x, final int y, final int z) throws IOException {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(TAG_COMPOUND);
        out.writeUTF("");
        beginCompound(out, "Data");
        intTag(out, "version", 19133);
        byteTag(out, "initialized", 1);
        stringTag(out, "LevelName", name);
        // a superflat world with only air (void biome): the chunks that were not saved stay empty
        stringTag(out, "generatorName", "flat");
        intTag(out, "generatorVersion", 0);
        stringTag(out, "generatorOptions", "3;minecraft:air;127;");
        longTag(out, "RandomSeed", 0);
        byteTag(out, "MapFeatures", 0);
        longTag(out, "LastPlayed", System.currentTimeMillis());
        longTag(out, "SizeOnDisk", 0);
        byteTag(out, "allowCommands", 1);
        byteTag(out, "hardcore", 0);
        intTag(out, "GameType", 1); // creative: for looking around
        byteTag(out, "Difficulty", 1);
        intTag(out, "SpawnX", x);
        intTag(out, "SpawnY", y);
        intTag(out, "SpawnZ", z);
        longTag(out, "Time", 6000);
        longTag(out, "DayTime", 6000);
        byteTag(out, "raining", 0);
        intTag(out, "rainTime", 0);
        byteTag(out, "thundering", 0);
        intTag(out, "thunderTime", 0);
        beginCompound(out, "GameRules");
        stringTag(out, "spawnRadius", "0");
        out.writeByte(TAG_END);
        out.writeByte(TAG_END); // Data
        out.writeByte(TAG_END); // root
        out.flush();
        try (GZIPOutputStream gz = new GZIPOutputStream(new java.io.FileOutputStream(file))) {
            gz.write(bytes.toByteArray());
        }
    }

    // ------------------------------------------------------------------ NBT

    private static byte[] slice(final byte[] raw, final int off, final int len) {
        final byte[] b = new byte[len];
        if (off < raw.length) System.arraycopy(raw, off, b, 0, Math.min(len, raw.length - off));
        return b;
    }

    private static void beginCompound(final DataOutputStream out, final String name) throws IOException {
        out.writeByte(TAG_COMPOUND);
        out.writeUTF(name);
    }

    private static void byteTag(final DataOutputStream out, final String name, final int v) throws IOException {
        out.writeByte(TAG_BYTE);
        out.writeUTF(name);
        out.writeByte(v);
    }

    private static void intTag(final DataOutputStream out, final String name, final int v) throws IOException {
        out.writeByte(TAG_INT);
        out.writeUTF(name);
        out.writeInt(v);
    }

    private static void longTag(final DataOutputStream out, final String name, final long v) throws IOException {
        out.writeByte(TAG_LONG);
        out.writeUTF(name);
        out.writeLong(v);
    }

    private static void stringTag(final DataOutputStream out, final String name, final String v) throws IOException {
        out.writeByte(TAG_STRING);
        out.writeUTF(name);
        final byte[] b = v.getBytes(StandardCharsets.UTF_8);
        out.writeShort(b.length);
        out.write(b);
    }

    private static void byteArrayTag(final DataOutputStream out, final String name, final byte[] v) throws IOException {
        out.writeByte(TAG_BYTE_ARRAY);
        out.writeUTF(name);
        out.writeInt(v.length);
        out.write(v);
    }
}
