package io.github.goeroesmonk.java2lce.net;

/**
 * The sounds of doors, trapdoors and fence gates for 1.9+ clients.
 * <p>
 * LCE and 1.6.4 have one event for all of them, opening and closing. 1.9 has one for each, and ViaVersion turns the old
 * one into an iron door that opens. So the plugin looks at the block and sends the 1.9 event itself ({@link ClientSounds}).
 */
final class DoorSounds {

    /** The LCE / 1.6.4 level event. */
    static final int EVENT = 1003;

    private static final int WOODEN_DOOR = 64, IRON_DOOR = 71, TRAPDOOR = 96, FENCE_GATE = 107;

    private DoorSounds() {
    }

    /**
     * The 1.9 level event for a door that is used now. The server sends the event at once and the changed block at the
     * end of its tick, so the kept block still is the old one: an open door is closing.
     *
     * @param block the block at the position (id << 4 | data), -1 when not known
     * @param below the block below it: the bottom half of a door has the open bit
     */
    static int event(final int block, final int below) {
        final int id = block < 0 ? -1 : block >> 4;
        final boolean top = (id == WOODEN_DOOR || id == IRON_DOOR) && (block & 8) != 0;
        final int state = top ? below : block;
        final boolean closing = state >= 0 && state >> 4 == id && (state & 4) != 0;
        final int open = switch (id) {
            case IRON_DOOR -> 1005;
            case TRAPDOOR -> 1007;
            case FENCE_GATE -> 1008;
            default -> 1006; // wooden door
        };
        return closing ? open + 6 : open;
    }
}
