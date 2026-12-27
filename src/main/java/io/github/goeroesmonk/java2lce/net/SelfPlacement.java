package io.github.goeroesmonk.java2lce.net;

import io.netty.buffer.ByteBuf;

import java.util.BitSet;

/**
 * A block that would be placed inside the player who places it. The LCE server allows that (it ignores the placing
 * player, its own client does not even send such a click); newer Java clients send every click and leave the check to
 * the server. The block ended up in the player, who was pushed out of it.
 */
final class SelfPlacement {

    private static final double HALF_WIDTH = 0.3, TOUCH = 0.01;

    /** A click on these does something else than placing a block. */
    private static final BitSet USABLE = set(23, 25, 26, 54, 58, 61, 62, 64, 69, 77, 84, 92, 93, 94, 96, 107, 116, 117, 118, 120, 122, 130, 137, 138,
            140, 143, 145, 146, 149, 150, 151, 154, 158);
    /** Blocks without a collision box, or one that is much smaller than the block: left to the server. */
    private static final BitSet NOT_SOLID = set(6, 8, 9, 10, 11, 26, 27, 28, 30, 31, 32, 34, 36, 37, 38, 39, 40, 50, 51, 55, 59, 63, 64, 65, 66, 68, 69, 70,
            71, 72, 75, 76, 77, 78, 83, 85, 90, 92, 93, 94, 96, 101, 102, 104, 105, 106, 107, 111, 113, 115, 116, 117, 118, 119, 120, 127, 131, 132, 139,
            140, 141, 142, 143, 144, 145, 147, 148, 149, 150, 151, 154, 157, 160, 171);
    /** Slabs and stairs: only the half that is always there counts. */
    private static final BitSet HALF = set(44, 126, 53, 67, 108, 109, 114, 128, 134, 135, 136, 156, 163, 164);
    private static final BitSet INSET = set(54, 81, 130, 146);

    private SelfPlacement() {
    }

    private static BitSet set(final int... ids) {
        final BitSet s = new BitSet(256);
        for (int id : ids) s.set(id);
        return s;
    }

    /** @param p 1.6.4 "place block" (after the id): int x, byte y, int z, byte face, item, 3 cursor bytes */
    static boolean insidePlayer(final LceToJava game, final ByteBuf p) {
        final int r = p.readerIndex();
        if (p.readableBytes() < 15 || game.items == null || !game.positionKnown()) return false;
        int x = p.getInt(r), y = p.getUnsignedByte(r + 4), z = p.getInt(r + 5);
        final int face = p.getUnsignedByte(r + 9);
        // 1.9+ clients do not say what they hold
        final PlayerItems.Item held = game.items.get(PlayerItems.HOTBAR + game.items.selected());
        final int item = held == null || held.empty() ? 0 : held.id();
        if (face > 5 || item <= 0 || item > 173 || NOT_SOLID.get(item)) return false;
        final int clicked = game.chunkCache.blockAt(game.dimension, x, y, z);
        if (clicked < 0) return false;
        final int id = clicked >> 4;
        final boolean slab = item == 44 || item == 126;
        if (USABLE.get(id) || (slab && id == item)) return false;
        final boolean replaced = id == 31 || id == 32 || id == 106 || (id == 78 && (clicked & 7) == 0);
        if (!replaced) {
            if (face == 0) y--;
            else if (face == 1) y++;
            else if (face == 2) z--;
            else if (face == 3) z++;
            else if (face == 4) x--;
            else x++;
        }
        if (slab && game.chunkCache.blockAt(game.dimension, x, y, z) >> 4 == item) return false;
        double bottom = y, top = y + 1;
        if (HALF.get(item)) {
            final boolean upper = face == 0 || (face != 1 && p.getUnsignedByte(p.writerIndex() - 2) > 8);
            if (upper) bottom += 0.5;
            else top -= 0.5;
        }
        final double inset = INSET.get(item) ? 0.0625 : 0;
        if (inset > 0) top -= 0.125;
        final double feet = game.clientY;
        // the head may be lower: sneaking, or swimming / crawling
        final int in = game.chunkCache.blockAt(game.dimension, floor(game.clientX), floor(feet), floor(game.clientZ)) >> 4;
        final double height = in >= 8 && in <= 11 ? 0.6 : 1.5;
        return overlaps(feet, feet + height, bottom, top)
                && overlaps(game.clientX - HALF_WIDTH, game.clientX + HALF_WIDTH, x + inset, x + 1 - inset)
                && overlaps(game.clientZ - HALF_WIDTH, game.clientZ + HALF_WIDTH, z + inset, z + 1 - inset);
    }

    private static int floor(final double d) {
        return (int) Math.floor(d);
    }

    private static boolean overlaps(final double a0, final double a1, final double b0, final double b1) {
        return Math.min(a1, b1) - Math.max(a0, b0) > TOUCH;
    }
}
