package io.github.goeroesmonk.java2lce.net;

import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.minecraft.item.DataItem;
import com.viaversion.viaversion.api.minecraft.item.Item;
import com.viaversion.viaversion.api.protocol.packet.PacketWrapper;
import com.viaversion.viaversion.api.protocol.packet.State;
import com.viaversion.viaversion.api.type.Types;
import com.viaversion.viaversion.protocols.v1_12_2to1_13.Protocol1_12_2To1_13;
import com.viaversion.viaversion.protocols.v1_12_2to1_13.packet.ClientboundPackets1_13;
import io.netty.channel.Channel;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;
import net.raphimc.viaproxy.util.logging.Logger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Fills the recipe book of 1.13+ clients. Their server tells them the recipes, LCE servers don't (LCE clients have the
 * list built in), so the book was empty. The list is what LCE can craft and smelt, see lce_recipes.txt.
 */
final class RecipeBook {

    /** Slots are "-" (empty) or "id:data,id:data" (any of these), results "id:data". */
    record Recipe(String type, int width, int height, String result, int count, float experience, List<String> slots) {
    }

    private static List<Recipe> recipes;

    private RecipeBook() {
    }

    static synchronized List<Recipe> recipes() throws IOException {
        if (recipes != null) return recipes;
        final List<Recipe> list = new ArrayList<>();
        try (InputStream in = RecipeBook.class.getResourceAsStream("/lce_recipes.txt")) {
            if (in == null) throw new IOException("lce_recipes.txt is missing");
            final BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            for (String line; (line = reader.readLine()) != null; ) {
                if (line.isBlank() || line.startsWith("#")) continue;
                final String[] p = line.split(" ");
                list.add(switch (p[0]) {
                    case "shaped" -> new Recipe("crafting_shaped", Integer.parseInt(p[1]), Integer.parseInt(p[2]), p[3], Integer.parseInt(p[4]), 0, slots(p, 5));
                    case "shapeless" -> new Recipe("crafting_shapeless", 0, 0, p[1], Integer.parseInt(p[2]), 0, slots(p, 3));
                    case "smelting" -> new Recipe("smelting", 0, 0, p[1], 1, Float.parseFloat(p[2]), slots(p, 3));
                    default -> throw new IOException("lce_recipes.txt: " + line);
                });
            }
        }
        return recipes = list;
    }

    private static List<String> slots(final String[] parts, final int from) {
        return List.of(parts).subList(from, parts.length);
    }

    /** Sends the recipes once the client is in the game (1.20.2+ clients configure first). */
    static void send(final Channel channel, final boolean debug) {
        channel.eventLoop().schedule(() -> {
            if (!channel.isActive()) return;
            final ProxyConnection proxy = ProxyConnection.fromChannel(channel);
            final UserConnection user = proxy == null ? null : proxy.getUserConnection();
            if (user == null || !user.getProtocolInfo().getPipeline().contains(Protocol1_12_2To1_13.class)) return;
            if (user.getProtocolInfo().getServerState() != State.PLAY || user.getProtocolInfo().getClientState() != State.PLAY) {
                send(channel, debug);
                return;
            }
            try {
                final int count = send(user);
                if (debug) Logger.LOGGER.info("[LCE] Recipe book: " + count + " recipes");
            } catch (Throwable t) {
                Logger.LOGGER.warn("LCE: could not fill the recipe book: " + t);
            }
        }, 1, TimeUnit.SECONDS);
    }

    private static int send(final UserConnection user) throws Exception {
        final List<Recipe> list = recipes();
        final String[] names = new String[list.size()];
        final PacketWrapper p = PacketWrapper.create(ClientboundPackets1_13.UPDATE_RECIPES, user);
        p.write(Types.VAR_INT, list.size());
        for (int i = 0; i < names.length; i++) {
            final Recipe r = list.get(i);
            names[i] = "viaversion:legacy/" + i; // the names ViaVersion turns back into numbers (RecipePlacer)
            p.write(Types.STRING, names[i]);
            p.write(Types.STRING, r.type);
            if (r.width > 0) {
                p.write(Types.VAR_INT, r.width);
                p.write(Types.VAR_INT, r.height);
            }
            p.write(Types.STRING, ""); // group
            if (r.type.equals("crafting_shapeless")) p.write(Types.VAR_INT, r.slots.size());
            for (String slot : r.slots) p.write(Types.ITEM1_13_ARRAY, items(slot));
            p.write(Types.ITEM1_13, item(r.result, r.count));
            if (r.type.equals("smelting")) {
                p.write(Types.FLOAT, r.experience);
                p.write(Types.VAR_INT, 200); // ticks
            }
        }
        p.send(Protocol1_12_2To1_13.class);

        final PacketWrapper unlock = PacketWrapper.create(ClientboundPackets1_13.RECIPE, user);
        unlock.write(Types.VAR_INT, 0); // all at once, without a message for each
        for (int i = 0; i < 4; i++) unlock.write(Types.BOOLEAN, false); // book closed, show all: crafting, furnace
        unlock.write(Types.STRING_ARRAY, names);
        unlock.write(Types.STRING_ARRAY, new String[0]); // none highlighted as new
        unlock.send(Protocol1_12_2To1_13.class);
        return names.length;
    }

    /** Shows a recipe in the grid without its items (the player has not enough of them). */
    static void ghost(final Channel channel, final int window, final int recipe) {
        try {
            final ProxyConnection proxy = ProxyConnection.fromChannel(channel);
            final UserConnection user = proxy == null ? null : proxy.getUserConnection();
            if (user == null) return;
            final PacketWrapper p = PacketWrapper.create(ClientboundPackets1_13.PLACE_GHOST_RECIPE, user);
            p.write(Types.BYTE, (byte) window);
            p.write(Types.STRING, "viaversion:legacy/" + recipe);
            p.send(Protocol1_12_2To1_13.class);
        } catch (Throwable t) {
            Logger.LOGGER.warn("LCE: could not show a recipe: " + t);
        }
    }

    private static Item[] items(final String slot) {
        if (slot.equals("-")) return new Item[0];
        final String[] any = slot.split(",");
        final Item[] items = new Item[any.length];
        for (int i = 0; i < any.length; i++) items[i] = item(any[i], 1);
        return items;
    }

    /** An old id:data as a 1.13 item. */
    private static Item item(final String idAndData, final int count) {
        final int colon = idAndData.indexOf(':');
        final int id = Integer.parseInt(idAndData.substring(0, colon)), data = Integer.parseInt(idAndData.substring(colon + 1));
        if (id == 355) return new DataItem(Protocol1_12_2To1_13.MAPPINGS.getItemMappings().getNewId(355 << 4 | 14), (byte) count, null); // ViaVersion shows old beds as red
        final int item = Protocol1_12_2To1_13.MAPPINGS.getItemMappings().getNewId(id << 4 | data);
        if (item == -1) throw new IllegalArgumentException("no 1.13 item for " + idAndData);
        return new DataItem(item, (byte) count, null);
    }
}
