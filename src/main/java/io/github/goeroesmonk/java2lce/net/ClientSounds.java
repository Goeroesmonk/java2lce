package io.github.goeroesmonk.java2lce.net;

import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.minecraft.BlockPosition;
import com.viaversion.viaversion.api.protocol.Protocol;
import com.viaversion.viaversion.api.protocol.packet.PacketWrapper;
import com.viaversion.viaversion.api.protocol.packet.State;
import com.viaversion.viaversion.api.type.Types;
import com.viaversion.viaversion.protocols.v1_16_4to1_17.Protocol1_16_4To1_17;
import com.viaversion.viaversion.protocols.v1_8to1_9.Protocol1_8To1_9;
import com.viaversion.viaversion.protocols.v1_8to1_9.packet.ClientboundPackets1_9;
import io.netty.channel.Channel;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;
import net.raphimc.viaproxy.util.logging.Logger;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.function.Consumer;

/**
 * Sounds that newer clients have and 1.6.4 has not, and sounds newer clients play themselves: LCE sends those too, so they
 * were heard twice.
 * <ul>
 *     <li>1.9+: doors ({@link DoorSounds}), witches, thorns, critical hits</li>
 *     <li>1.9+: the buttons and comparators the player clicks, the ground the player hoes and the blocks the player places
 *     are played by the client (ViaVersion looks for placed blocks too, but only for 250 ms: LCE often answers later)</li>
 *     <li>1.17+: explosions and lightning are played by the client</li>
 * </ul>
 */
final class ClientSounds {

    private static final int HOSTILE = 5, PLAYERS = 7; // 1.9 sound categories
    private static final int FLINT_AND_STEEL = 259;
    private static final int CLICK = 1, HOE = 2;
    private static final long CLICK_MS = 2000, PLACE_MS = 5000, LIGHTNING_MS = 3000;

    private final Channel channel;
    private int clickKind, clickX, clickY, clickZ;
    private long clickedAt;
    /** Where the player tries to place something, the oldest first. */
    private final ArrayDeque<Placing> placing = new ArrayDeque<>();

    /** The clicked block (snow and slabs change that one) and the block next to the clicked side. */
    private record Placing(int x, int y, int z, int nextX, int nextY, int nextZ, int item, long at) {
        boolean is(final int bx, final int by, final int bz) {
            return bx == this.nextX && by == this.nextY && bz == this.nextZ || bx == this.x && by == this.y && bz == this.z;
        }
    }

    private int lightningX, lightningZ;
    private long lightningAt;

    ClientSounds(final Channel channel) {
        this.channel = channel;
    }

    /** The player clicks a block (id) with an item. */
    void clicked(final int x, final int y, final int z, final int face, final int block, final int item) {
        if (item > 0) {
            this.placing.add(new Placing(x, y, z, x + (face == 5 ? 1 : face == 4 ? -1 : 0), y + (face == 1 ? 1 : face == 0 ? -1 : 0),
                    z + (face == 3 ? 1 : face == 2 ? -1 : 0), item, System.currentTimeMillis()));
            if (this.placing.size() > 200) this.placing.remove();
        }
        final boolean click = block == 77 || block == 143 || block == 149 || block == 150;
        final boolean hoe = item >= 290 && item <= 294 && face != 0 && (block == 2 || block == 3);
        if (!click && !hoe) return;
        this.clickKind = click ? CLICK : HOE;
        this.clickX = x;
        this.clickY = y;
        this.clickZ = z;
        this.clickedAt = System.currentTimeMillis();
    }

    /** Lightning struck (the entity comes before its sounds); the position in 1/32 blocks. */
    void lightning(final int x, final int z) {
        this.lightningX = x >> 5;
        this.lightningZ = z >> 5;
        this.lightningAt = System.currentTimeMillis();
    }

    /** The client plays this sound itself; the position in 1/8 blocks. */
    boolean playedByClient(final String name, final int x, final int y, final int z, final float volume) {
        final long now = System.currentTimeMillis();
        if (this.clickKind != 0 && x >> 3 == this.clickX && y >> 3 == this.clickY && z >> 3 == this.clickZ
                && (this.clickKind == CLICK ? name.equals("random.click") : name.startsWith("step."))) {
            this.clickKind = 0; // once: a button that comes out again is not played by the client
            return now - this.clickedAt < CLICK_MS && has(Protocol1_8To1_9.class);
        }
        if (volume > 0.6F && (name.startsWith("dig.") || name.equals("step.stone") || name.equals("random.anvil_land") || name.equals("fire.ignite"))) {
            while (!this.placing.isEmpty() && now - this.placing.peek().at > PLACE_MS) this.placing.remove();
            for (final Iterator<Placing> it = this.placing.iterator(); it.hasNext(); ) {
                final Placing p = it.next();
                if (!p.is(x >> 3, y >> 3, z >> 3) || name.equals("fire.ignite") && p.item != FLINT_AND_STEEL) continue;
                it.remove(); // one sound for each click
                return has(Protocol1_8To1_9.class);
            }
        }
        final boolean explode = name.equals("random.explode");
        if (explode && volume == 4) return has(Protocol1_16_4To1_17.class); // comes with an explosion packet
        if (explode && volume == 2 || name.equals("ambient.weather.thunder")) { // without its lightning (far away) it has to be heard
            return now - this.lightningAt < LIGHTNING_MS && Math.abs((x >> 3) - this.lightningX) <= 1 && Math.abs((z >> 3) - this.lightningZ) <= 1
                    && has(Protocol1_16_4To1_17.class);
        }
        return false;
    }

    /** Plays an LCE sound that 1.6.4 does not know; false when the client is too old for it too. */
    boolean play(final String name, final int x, final int y, final int z, final float volume, final int pitch) {
        final String sound = switch (name) {
            case "mob.witch.idle" -> "entity.witch.ambient";
            case "mob.witch.hurt" -> "entity.witch.hurt";
            case "mob.witch.death" -> "entity.witch.death";
            case "damage.thorns" -> "enchant.thorns.hit";
            case "damage.critical" -> "entity.player.attack.crit";
            default -> null;
        };
        return sound != null && send(ClientboundPackets1_9.CUSTOM_SOUND, p -> {
            p.write(Types.STRING, sound);
            p.write(Types.VAR_INT, name.startsWith("mob.") ? HOSTILE : PLAYERS);
            p.write(Types.INT, x);
            p.write(Types.INT, y);
            p.write(Types.INT, z);
            p.write(Types.FLOAT, volume);
            p.write(Types.UNSIGNED_BYTE, (short) pitch);
        });
    }

    /** Sends a 1.9 level event (doors); false when the client is older. */
    boolean event(final int event, final int x, final int y, final int z) {
        return send(ClientboundPackets1_9.LEVEL_EVENT, p -> {
            p.write(Types.INT, event);
            p.write(Types.BLOCK_POSITION1_8, new BlockPosition(x, y, z));
            p.write(Types.INT, 0);
            p.write(Types.BOOLEAN, false);
        });
    }

    private UserConnection user() {
        final ProxyConnection proxy = ProxyConnection.fromChannel(this.channel);
        return proxy == null ? null : proxy.getUserConnection();
    }

    private boolean has(final Class<? extends Protocol> protocol) {
        final UserConnection user = user();
        return user != null && user.getProtocolInfo().getPipeline().contains(protocol);
    }

    private boolean send(final ClientboundPackets1_9 type, final Consumer<PacketWrapper> content) {
        try {
            if (!has(Protocol1_8To1_9.class)) return false;
            final UserConnection user = user();
            if (user.getProtocolInfo().getServerState() != State.PLAY || user.getProtocolInfo().getClientState() != State.PLAY) return false;
            final PacketWrapper p = PacketWrapper.create(type, user);
            content.accept(p);
            p.send(Protocol1_8To1_9.class);
            return true;
        } catch (Throwable t) {
            Logger.LOGGER.warn("LCE: could not play a sound: " + t);
            return false;
        }
    }
}
