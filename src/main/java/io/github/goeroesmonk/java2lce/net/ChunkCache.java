package io.github.goeroesmonk.java2lce.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The chunks the server sent, for when it shows them again.
 * <p>
 * An LCE server sends every chunk only once per connection (LCE consoles keep every chunk they got, the world is
 * small). When the player goes away it only hides the chunk (ChunkVisibility false) and when the player comes back it
 * shows it again (ChunkVisibility true) without sending the data. A Java client has unloaded it by then, so the plugin
 * keeps the data (compressed, as the server sent it) with the block changes, signs and tile entities that came after,
 * and sends it again.
 */
final class ChunkCache {

    private static final int MAX_CHUNKS = 20_000;

    private static final class Kept {
        final byte[] compressed; // null: empty chunk
        final int ys;
        final Map<Integer, Integer> edits = new HashMap<>();   // y << 8 | z << 4 | x -> id << 4 | data
        Boolean lightChanged; // a changed block lets through or gives other light than the one before, null = not looked at
        byte[] lit;           // the data with the changes and the right light (deflated), null when it has to be worked out
        int litYs;
        final Map<Integer, byte[]> tiles = new LinkedHashMap<>(); // (y << 8 | z << 4 | x) << 1 | sign -> 1.6.4 packet

        Kept(final byte[] compressed, final int ys) {
            this.compressed = compressed;
            this.ys = ys;
        }
    }

    private final Map<Long, Kept> chunks = new LinkedHashMap<>(1024, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<Long, Kept> eldest) {
            return size() > MAX_CHUNKS;
        }
    };

    private static final int UNPACKED = 32;
    /** The last chunks that were unpacked, as the server sent them: one is often needed many times in a row. Not to be changed. */
    private final Map<Kept, byte[]> unpacked = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<Kept, byte[]> eldest) {
            return size() > UNPACKED;
        }
    };

    private byte[] unpacked(final Kept k) throws Exception {
        byte[] data = this.unpacked.get(k);
        if (data == null) {
            data = k.compressed == null ? new byte[0] : ChunkConverter.decompress(k.compressed);
            this.unpacked.put(k, data);
        }
        return data;
    }

    /** The changes in a chunk change its light (dirt that turns into grass does not). */
    private boolean lightChanged(final Kept k) throws Exception {
        if (k.lightChanged == null) {
            boolean changed = false;
            if (!k.edits.isEmpty()) {
                final byte[] before = unpacked(k);
                for (Map.Entry<Integer, Integer> edit : k.edits.entrySet()) {
                    final int at = edit.getKey(); // y << 8 | z << 4 | x, as in the data
                    final int old = at >> 8 < k.ys && at < before.length ? before[at] & 0xFF : 0;
                    if (ChunkLight.differs(old, edit.getValue() >> 4)) {
                        changed = true;
                        break;
                    }
                }
            }
            k.lightChanged = changed;
        }
        return k.lightChanged;
    }

    private static long key(final int dim, final int cx, final int cz) {
        return ((long) (dim & 0xFF) << 56) | ((long) (cx & 0xFFFFFFF) << 28) | (cz & 0xFFFFFFFL);
    }

    /** A full chunk from the server: it replaces what was kept. */
    void full(final int dim, final int cx, final int cz, final byte[] compressed, final int ys) {
        final Kept kept = new Kept(compressed, ys);
        this.chunks.put(key(dim, cx, cz), kept);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                final Kept near = this.chunks.get(key(dim, cx + dx, cz + dz));
                if (near != null) near.lit = null;
            }
        }
    }

    boolean has(final int dim, final int cx, final int cz) {
        return this.chunks.containsKey(key(dim, cx, cz));
    }

    /** Sends a kept chunk again (with what changed in it since); false when there is none. */
    boolean restore(final int dim, final int cx, final int cz, final ByteBufAllocator alloc, final List<ByteBuf> out) throws Exception {
        final Kept e = this.chunks.get(key(dim, cx, cz));
        if (e == null) return false;
        final byte[] data;
        int ys = e.ys;
        if (e.lit != null) {
            data = inflate(e.lit);
            ys = e.litYs;
        } else if (lightChangedNear(dim, cx, cz)) {
            data = relit(e, dim, cx, cz);
            ys = e.litYs;
        } else {
            ys = height(e.ys, e.edits);
            data = applied(unpacked(e), e.ys, ys, e.edits);
        }
        out.add(ChunkConverter.fullChunk(alloc, cx, cz, ys, data, dim == 0));
        FlowerPots.inChunk(alloc, cx, cz, ys, data, out);
        for (byte[] tile : e.tiles.values()) out.add(alloc.buffer(tile.length).writeBytes(tile));
        return true;
    }

    private boolean lightChangedNear(final int dim, final int cx, final int cz) throws Exception {
        for (int i = 0; i < 9; i++) {
            final Kept k = this.chunks.get(key(dim, cx + i % 3 - 1, cz + i / 3 - 1));
            if (k != null && lightChanged(k)) return true;
        }
        return false;
    }

    /** The data of a kept chunk with the changes since, also in the light. */
    private byte[] relit(final Kept e, final int dim, final int cx, final int cz) throws Exception {
        final ChunkLight.Column[] columns = new ChunkLight.Column[9];
        for (int i = 0; i < 9; i++) {
            final Kept k = this.chunks.get(key(dim, cx + i % 3 - 1, cz + i / 3 - 1));
            if (k == null) continue;
            final byte[] before = unpacked(k);
            final int ys = height(k.ys, k.edits);
            columns[i] = new ChunkLight.Column(before, k.ys, k.edits.isEmpty() && i != 4 ? before : applied(before, k.ys, ys, k.edits), ys);
        }
        ChunkLight.relight(columns, dim == 0);
        final byte[] data = columns[4].now();
        e.litYs = columns[4].ys();
        e.lit = deflate(data);
        return data;
    }

    private static byte[] deflate(final byte[] data) {
        final java.util.zip.Deflater d = new java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED);
        try {
            d.setInput(data);
            d.finish();
            final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(16384);
            final byte[] tmp = new byte[16384];
            out.writeBytes(java.nio.ByteBuffer.allocate(4).putInt(data.length).array());
            while (!d.finished()) out.write(tmp, 0, d.deflate(tmp));
            return out.toByteArray();
        } finally {
            d.end();
        }
    }

    private static byte[] inflate(final byte[] packed) throws Exception {
        final java.util.zip.Inflater i = new java.util.zip.Inflater();
        try {
            final byte[] data = new byte[java.nio.ByteBuffer.wrap(packed).getInt()];
            i.setInput(packed, 4, packed.length - 4);
            int n = 0, r;
            while (n < data.length && (r = i.inflate(data, n, data.length - n)) > 0) n += r;
            return data;
        } finally {
            i.end();
        }
    }

    /** The height with the changed blocks: the server sends a chunk only up to its highest block, they may be above it. */
    private static int height(final int ys, final Map<Integer, Integer> edits) {
        int top = ys - 1;
        for (Map.Entry<Integer, Integer> edit : edits.entrySet()) if (edit.getValue() >> 4 != 0) top = Math.max(top, edit.getKey() >> 8);
        return top < ys ? ys : top + 16 & ~15;
    }

    /** The LCE chunk data with the block changes since applied (a copy). */
    private static byte[] applied(final byte[] before, final int beforeYs, final int ys, final Map<Integer, Integer> edits) {
        final byte[] data = ys == beforeYs ? before.clone() : ChunkConverter.grow(before, beforeYs, ys);
        for (Map.Entry<Integer, Integer> edit : edits.entrySet()) {
            final int k = edit.getKey(), v = edit.getValue();
            final int x = k & 15, z = (k >> 4) & 15, y = k >> 8;
            if (y >= ys) continue;
            final int i = y * 256 + z * 16 + x;
            if (i < data.length) data[i] = (byte) (v >> 4);
            ChunkConverter.setDataAt(data, ys, x, z, y, v & 15);
        }
        return data;
    }

    /** A copy of what is kept, to write it out on another thread (exportColumns). */
    record Snapshot(int dim, int cx, int cz, byte[] compressed, int ys, Map<Integer, Integer> edits, List<byte[]> tiles) {
    }

    List<Snapshot> snapshot() {
        final List<Snapshot> list = new java.util.ArrayList<>(this.chunks.size());
        for (Map.Entry<Long, Kept> en : this.chunks.entrySet()) {
            final long k = en.getKey();
            final Kept e = en.getValue();
            final int dim = (byte) (k >>> 56);
            final int cx = ((int) (k >> 28) << 4) >> 4, cz = ((int) k << 4) >> 4; // 28 bit signed
            list.add(new Snapshot(dim, cx, cz, e.compressed, e.ys, new HashMap<>(e.edits), new java.util.ArrayList<>(e.tiles.values())));
        }
        return list;
    }

    static List<WorldExport.Column> columns(final List<Snapshot> snapshot) throws Exception {
        final List<WorldExport.Column> list = new java.util.ArrayList<>(snapshot.size());
        for (Snapshot s : snapshot) {
            final byte[] before = s.compressed() == null ? new byte[0] : ChunkConverter.decompress(s.compressed());
            final int ys = height(s.ys(), s.edits());
            list.add(new WorldExport.Column(s.dim(), s.cx(), s.cz(), ys, applied(before, s.ys(), ys, s.edits()), s.tiles()));
        }
        return list;
    }

    /** Looks at a 1.6.4 packet that goes to the client: block changes, signs and tile entities go into the kept chunks. */
    void watch(final int dim, final ByteBuf b) {
        final int ri = b.readerIndex();
        if (b.readableBytes() < 1) return;
        switch (b.getUnsignedByte(ri)) {
            case 0x35 -> { // block change: int x, byte y, int z, short id, byte data
                if (b.readableBytes() < 13) return;
                edit(dim, b.getInt(ri + 1), b.getUnsignedByte(ri + 5), b.getInt(ri + 6), b.getUnsignedShort(ri + 10), b.getUnsignedByte(ri + 12));
            }
            case 0x34 -> { // multi block change: int cx, int cz, short count, int size, records
                if (b.readableBytes() < 15) return;
                final int cx = b.getInt(ri + 1), cz = b.getInt(ri + 5), count = b.getUnsignedShort(ri + 9);
                if (b.readableBytes() < 15 + count * 4) return;
                for (int i = 0; i < count; i++) {
                    final int r = b.getInt(ri + 15 + i * 4);
                    edit(dim, (cx << 4) + ((r >>> 28) & 15), (r >>> 16) & 0xFF, (cz << 4) + ((r >>> 24) & 15), (r >>> 4) & 0xFFF, r & 15);
                }
            }
            case 0x82, 0x84 -> { // sign / tile entity: int x, short y, int z, ...
                if (b.readableBytes() < 11) return;
                if (b.getUnsignedByte(ri) == 0x84 && b.readableBytes() > 11 && b.getByte(ri + 11) == FlowerPots.ACTION) return; // made from the block
                final int x = b.getInt(ri + 1), y = b.getShort(ri + 5), z = b.getInt(ri + 7);
                if (y < 0 || y > 255) return;
                final Kept e = this.chunks.get(key(dim, x >> 4, z >> 4));
                if (e == null) return;
                final byte[] copy = new byte[b.readableBytes()];
                b.getBytes(ri, copy);
                e.tiles.put(((y << 8 | (z & 15) << 4 | (x & 15)) << 1) | (b.getUnsignedByte(ri) == 0x82 ? 1 : 0), copy);
            }
            default -> {
            }
        }
    }

    /** The block at a position: id << 4 | data, -1 when its chunk is not kept. */
    int blockAt(final int dim, final int x, final int y, final int z) {
        final Kept e = this.chunks.get(key(dim, x >> 4, z >> 4));
        if (e == null || y < 0 || y > 255) return -1;
        final Integer edit = e.edits.get(y << 8 | (z & 15) << 4 | (x & 15));
        if (edit != null) return edit;
        if (e.compressed == null || y >= e.ys) return 0;
        try {
            final byte[] data = unpacked(e);
            final int i = y * 256 + (z & 15) * 16 + (x & 15);
            return i >= data.length ? 0 : (data[i] & 0xFF) << 4 | Math.max(ChunkConverter.dataAt(data, e.ys, x & 15, z & 15, y), 0);
        } catch (Exception broken) {
            return -1;
        }
    }

    private void edit(final int dim, final int x, final int y, final int z, final int id, final int data) {
        final Kept e = this.chunks.get(key(dim, x >> 4, z >> 4));
        if (e == null) return;
        final int k = y << 8 | (z & 15) << 4 | (x & 15);
        final boolean near = litNear(dim, x >> 4, z >> 4, false);
        final int old = near ? blockAt(dim, x, y, z) : -1;
        e.edits.put(k, id << 4 | data);
        e.lightChanged = null;
        e.lit = null; // the block is in there too
        if (near && (old < 0 || ChunkLight.differs(old >> 4, id))) litNear(dim, x >> 4, z >> 4, true);
        if (id == 0) { // the block is gone: its sign / tile entity too
            e.tiles.remove(k << 1);
            e.tiles.remove(k << 1 | 1);
        }
    }

    /** Light was worked out in this chunk or one next to it; forgets it when told to. */
    private boolean litNear(final int dim, final int cx, final int cz, final boolean forget) {
        boolean any = false;
        for (int i = 0; i < 9; i++) {
            final Kept k = this.chunks.get(key(dim, cx + i % 3 - 1, cz + i / 3 - 1));
            if (k == null || k.lit == null) continue;
            any = true;
            if (forget) k.lit = null;
        }
        return any;
    }

    int size() {
        return this.chunks.size();
    }
}
