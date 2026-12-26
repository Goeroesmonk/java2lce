package io.github.goeroesmonk.java2lce.net;

import com.viaversion.viaversion.api.Via;
import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.minecraft.BlockPosition;
import com.viaversion.viaversion.api.minecraft.item.DataItem;
import com.viaversion.viaversion.api.minecraft.item.Item;
import com.viaversion.viaversion.protocols.v1_21_2to1_21_4.provider.PickItemProvider;
import com.viaversion.viaversion.protocols.v1_8to1_9.provider.HandItemProvider;
import io.netty.channel.Channel;
import net.raphimc.viaproxy.util.logging.Logger;

/**
 * Things ViaVersion asks the platform for and ViaProxy has no answer to: the item in the player's hand (1.9 - 1.21.3
 * clients need it to block with a sword) and pick block (1.21.4+ clients ask the server for it).
 */
public final class ItemProviders {

    private static boolean installed;

    private ItemProviders() {
    }

    public static synchronized void install() {
        if (installed) return;
        installed = true;
        installRecipes();
        try {
            Via.getManager().getProviders().use(HandItemProvider.class, new Hand());
        } catch (Throwable t) {
            Logger.LOGGER.warn("LCE: blocking with a sword will not work: " + t);
        }
        try {
            Via.getManager().getProviders().use(PickItemProvider.class, new Pick());
        } catch (Throwable t) { // ViaVersion before 1.21.4
            Logger.LOGGER.warn("LCE: pick block will not work: " + t);
        }
    }

    private static void installRecipes() {
        RecipePlacer.install((user, window, recipe, all) -> {
            final LceCodec codec = codec(user);
            if (codec != null) user.getChannel().eventLoop().execute(() -> codec.placeRecipe(window, recipe, all));
        });
    }

    /** The codec of a connection to an LCE server, null for others. */
    private static LceCodec codec(final UserConnection user) {
        final Channel channel = user.getChannel();
        return channel == null ? null : (LceCodec) channel.pipeline().get(LceCodec.NAME);
    }

    private static final class Hand extends HandItemProvider {
        @Override
        public Item getHandItem(final UserConnection user) {
            final LceCodec codec = codec(user);
            final PlayerItems items = codec == null ? null : codec.items();
            if (items != null) {
                final PlayerItems.Item held = items.held();
                // only swords: for other items the server sends the slot again when the item is not the right one, which
                // keeps the client right
                if (held.sword()) return new DataItem(held.id(), (byte) 1, (short) held.damage(), null);
            }
            return super.getHandItem(user);
        }
    }

    private static final class Pick extends PickItemProvider {
        @Override
        public void pickItemFromBlock(final UserConnection user, final BlockPosition pos, final boolean includeData) {
            final LceCodec codec = codec(user);
            if (codec != null) user.getChannel().eventLoop().execute(() -> codec.pickBlock(pos.x(), pos.y(), pos.z()));
        }
    }

    /** The item pick block gives for a block: id << 16 | damage, damage 0xFFFF for any; -1 for none. */
    static int itemOf(final int id, final int data) {
        return switch (id) {
            case 0, 8, 9, 10, 11, 36, 51, 52, 90, 119, 122 -> -1; // air, liquids, moving pistons, fire, spawner, portals, egg
            case 5, 24, 31, 35, 97, 98, 139, 159, 171 -> id << 16 | data;
            case 6, 17, 18 -> id << 16 | data & 3;
            case 44, 126 -> id << 16 | data & 7;
            case 43, 125 -> id + 1 << 16 | data & 7; // double slabs
            case 145 -> id << 16 | data >> 2 & 3;    // anvil
            case 155 -> id << 16 | Math.min(data, 2); // quartz: the pillar lies in 3 directions
            case 127 -> 351 << 16 | 3;               // cocoa beans
            case 144 -> 397 << 16 | 0xFFFF;          // head: the kind is not in the block
            case 34 -> ((data & 8) != 0 ? 29 : 33) << 16; // piston head
            case 26 -> 355 << 16;
            case 55 -> 331 << 16;
            case 59 -> 295 << 16;
            case 60 -> 3 << 16;
            case 62 -> 61 << 16;
            case 63, 68 -> 323 << 16;
            case 64 -> 324 << 16;
            case 71 -> 330 << 16;
            case 74 -> 73 << 16;
            case 75 -> 76 << 16;
            case 83 -> 338 << 16;
            case 92 -> 354 << 16;
            case 93, 94 -> 356 << 16;
            case 99 -> 39 << 16;
            case 100 -> 40 << 16;
            case 104 -> 361 << 16;
            case 105 -> 362 << 16;
            case 115 -> 372 << 16;
            case 117 -> 379 << 16;
            case 118 -> 380 << 16;
            case 124 -> 123 << 16;
            case 132 -> 287 << 16;
            case 140 -> 390 << 16;
            case 141 -> 391 << 16;
            case 142 -> 392 << 16;
            case 149, 150 -> 404 << 16;
            default -> id << 16;
        };
    }

}
