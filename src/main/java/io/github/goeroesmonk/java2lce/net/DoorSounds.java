package io.github.goeroesmonk.java2lce.net;

import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.minecraft.BlockPosition;
import com.viaversion.viaversion.api.protocol.packet.PacketWrapper;
import com.viaversion.viaversion.api.protocol.packet.State;
import com.viaversion.viaversion.api.type.Types;
import com.viaversion.viaversion.protocols.v1_8to1_9.Protocol1_8To1_9;
import com.viaversion.viaversion.protocols.v1_8to1_9.packet.ClientboundPackets1_9;
import io.netty.channel.Channel;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;
import net.raphimc.viaproxy.util.logging.Logger;

/**
 * The sounds of doors, trapdoors and fence gates for 1.9+ clients.
 * <p>
 * LCE and 1.6.4 have one event for all of them, opening and closing. 1.9 has one for each, and ViaVersion turns the old
 * one into an iron door that opens. So the plugin looks at the block and sends the 1.9 event itself.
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

    /** Sends the 1.9 event; false when the client is older (it knows the old one) or not in the game yet. */
    static boolean send(final Channel channel, final int event, final int x, final int y, final int z) {
        try {
            final ProxyConnection proxy = ProxyConnection.fromChannel(channel);
            final UserConnection user = proxy == null ? null : proxy.getUserConnection();
            if (user == null || !user.getProtocolInfo().getPipeline().contains(Protocol1_8To1_9.class)) return false;
            if (user.getProtocolInfo().getServerState() != State.PLAY || user.getProtocolInfo().getClientState() != State.PLAY) return false;
            final PacketWrapper p = PacketWrapper.create(ClientboundPackets1_9.LEVEL_EVENT, user);
            p.write(Types.INT, event);
            p.write(Types.BLOCK_POSITION1_8, new BlockPosition(x, y, z));
            p.write(Types.INT, 0);
            p.write(Types.BOOLEAN, false);
            p.send(Protocol1_8To1_9.class);
            return true;
        } catch (Throwable t) {
            Logger.LOGGER.warn("LCE: could not play a door sound: " + t);
            return false;
        }
    }
}
