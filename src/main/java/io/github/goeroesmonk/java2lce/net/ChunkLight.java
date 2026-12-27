package io.github.goeroesmonk.java2lce.net;

import java.util.Arrays;

/**
 * Works out the light of a kept chunk again after blocks in or next to it changed.
 * <p>
 * The LCE server sends the light only with the whole chunk. Clients work out the light of later block changes themselves,
 * but not when they get the chunk again with those changes in it (ChunkCache): a mined block stayed as dark as the stone
 * that was there. This starts with the light the server sent and only changes what the changed blocks change, in the
 * chunk and the eight around it (light goes 15 blocks far).
 */
final class ChunkLight {

    /** How much light a block takes away (LCE Tile::lightBlock), 15 = all of it, and how much it gives. */
    private static final byte[] OPACITY = new byte[256], EMISSION = new byte[256];

    static {
        Arrays.fill(OPACITY, (byte) 15);
        for (int id : new int[]{0, 6, 20, 26, 27, 28, 29, 31, 32, 33, 34, 36, 37, 38, 39, 40, 50, 51, 52, 54, 55, 59, 63, 64, 65, 66, 68, 69, 70, 71,
                72, 75, 76, 77, 78, 81, 83, 85, 90, 92, 93, 94, 95, 96, 101, 102, 104, 105, 106, 107, 111, 113, 115, 116, 117, 118, 119, 120, 122,
                127, 130, 131, 132, 138, 139, 140, 141, 142, 143, 144, 145, 146, 147, 148, 149, 150, 151, 154, 157, 160, 171}) OPACITY[id] = 0;
        for (int id : new int[]{18, 30, 161}) OPACITY[id] = 1;
        for (int id : new int[]{8, 9, 79}) OPACITY[id] = 3;
        for (int id : new int[]{10, 11, 51, 89, 91, 119, 124, 138}) EMISSION[id] = 15;
        for (int id : new int[]{39, 117, 120, 122}) EMISSION[id] = 1;
        for (int id : new int[]{74, 94, 150}) EMISSION[id] = 9;
        for (int id : new int[]{76, 130}) EMISSION[id] = 7;
        EMISSION[50] = 14;
        EMISSION[62] = 13;
        EMISSION[90] = 11;
    }

    /** A chunk as the server sent it, and with the changes since (blocks, data; its light is still the old one). */
    record Column(byte[] before, int beforeYs, byte[] now, int ys) {
    }

    private static final int W = 48, LAYER = W * W;
    private static final int[] STEP = {-LAYER, LAYER, -1, 1, -W, W}; // down first

    private final int height;
    private final byte[] ids;
    /** The chunk is there (not kept: unknown, light does not go there). */
    private final boolean[] known = new boolean[9];
    private byte[] light;
    private int[] queue = new int[4096];
    private int size;

    private ChunkLight(final int height) {
        this.height = height;
        this.ids = new byte[LAYER * height];
    }

    /**
     * Puts the right light into the middle chunk's data.
     *
     * @param columns 3 x 3 chunks, z * 3 + x, null when not kept
     * @return false when no block changed the light
     */
    static boolean relight(final Column[] columns, final boolean sky) {
        int height = 16;
        for (Column c : columns) if (c != null) height = Math.max(height, c.ys);
        final ChunkLight l = new ChunkLight(height);
        int[] changed = new int[256];
        int count = 0;
        for (int i = 0; i < 9; i++) {
            final Column c = columns[i];
            if (c == null) continue;
            l.known[i] = true;
            for (int y = 0; y < c.ys; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        final int from = y * 256 + z * 16 + x;
                        final byte now = from < c.now.length ? c.now[from] : 0;
                        final int at = at(i, x, y, z);
                        l.ids[at] = now;
                        final byte old = y < c.beforeYs && from < c.before.length ? c.before[from] : 0;
                        if (now == old || OPACITY[now & 0xFF] == OPACITY[old & 0xFF] && EMISSION[now & 0xFF] == EMISSION[old & 0xFF]) continue;
                        if (count == changed.length) changed = Arrays.copyOf(changed, count * 2);
                        changed[count++] = at;
                    }
                }
            }
        }
        if (count == 0) return false;
        l.run(columns, 1, changed, count);
        if (sky) l.run(columns, 2, changed, count);
        return true;
    }

    private static int at(final int column, final int x, final int y, final int z) {
        return y * LAYER + (column / 3 * 16 + z) * W + column % 3 * 16 + x;
    }

    /** One kind of light: 1 = from blocks, 2 = from the sky. */
    private void run(final Column[] columns, final int plane, final int[] changed, final int count) {
        final boolean sky = plane == 2;
        this.light = new byte[this.ids.length];
        for (int i = 0; i < 9; i++) {
            final Column c = columns[i];
            if (c == null) continue;
            for (int y = 0; y < this.height; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        final int v = y < c.beforeYs ? ChunkConverter.nibbleAt(c.before, c.beforeYs, plane, x, z, y) : -1;
                        this.light[at(i, x, y, z)] = (byte) (v >= 0 ? v : sky ? 15 : 0); // nothing there: open sky
                    }
                }
            }
        }

        // take away the light of and through the changed blocks; what is next to that shines in again
        int[] again = new int[4096];
        int n = 0;
        this.size = 0;
        for (int i = 0; i < count; i++) {
            push(changed[i] << 4 | this.light[changed[i]]);
            this.light[changed[i]] = 0;
        }
        for (int head = 0; head < this.size; head++) {
            final int cell = this.queue[head] >>> 4, old = this.queue[head] & 15;
            for (int d = 0; d < 6; d++) {
                final int next = next(cell, d);
                if (next < 0) continue;
                final int l = this.light[next];
                if (l == 0) continue;
                if (l < old || sky && d == 0 && old == 15 && l == 15) {
                    this.light[next] = 0;
                    push(next << 4 | l);
                } else {
                    if (n == again.length) again = Arrays.copyOf(again, n * 2);
                    again[n++] = next;
                }
            }
        }
        // blocks that give light themselves, and the open sky above the highest layer
        final int removed = this.size;
        for (int i = 0; i < removed; i++) {
            final int cell = this.queue[i] >>> 4, id = this.ids[cell] & 0xFF;
            final int l = !sky ? EMISSION[id] : cell / LAYER == this.height - 1 ? 15 - OPACITY[id] : 0;
            if (l <= this.light[cell]) continue;
            this.light[cell] = (byte) l;
            if (n == again.length) again = Arrays.copyOf(again, n * 2);
            again[n++] = cell;
        }

        this.size = 0;
        for (int i = 0; i < n; i++) push(again[i]);
        for (int head = 0; head < this.size; head++) {
            final int cell = this.queue[head], l = this.light[cell];
            if (l <= 1) continue;
            for (int d = 0; d < 6; d++) {
                final int next = next(cell, d);
                if (next < 0) continue;
                final int opacity = OPACITY[this.ids[next] & 0xFF];
                final int nl = sky && d == 0 && l == 15 && opacity == 0 ? 15 : l - Math.max(1, opacity);
                if (nl <= this.light[next]) continue;
                this.light[next] = (byte) nl;
                push(next);
            }
        }

        final Column middle = columns[4];
        for (int y = 0; y < middle.ys; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) ChunkConverter.setNibbleAt(middle.now, middle.ys, plane, x, z, y, this.light[at(4, x, y, z)]);
            }
        }
    }

    private void push(final int value) {
        if (this.size == this.queue.length) this.queue = Arrays.copyOf(this.queue, this.size * 2);
        this.queue[this.size++] = value;
    }

    /** The cell next to one, -1 outside. */
    private int next(final int cell, final int d) {
        final int x = cell % W, z = cell / W % W;
        if (d == 2 && x == 0 || d == 3 && x == W - 1 || d == 4 && z == 0 || d == 5 && z == W - 1) return -1;
        final int next = cell + STEP[d];
        if (next < 0 || next >= this.ids.length) return -1;
        return this.known[next / W % W / 16 * 3 + next % W / 16] ? next : -1;
    }
}
