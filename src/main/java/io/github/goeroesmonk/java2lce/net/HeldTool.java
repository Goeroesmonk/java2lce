package io.github.goeroesmonk.java2lce.net;

import com.viaversion.nbt.io.NBTIO;
import com.viaversion.nbt.tag.CompoundTag;
import com.viaversion.nbt.tag.ListTag;
import com.viaversion.nbt.tag.NumberTag;
import com.viaversion.nbt.tag.Tag;
import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.protocols.v1_20_5to1_21.Protocol1_20_5To1_21;
import com.viaversion.viaversion.protocols.v1_20_5to1_21.storage.EfficiencyAttributeStorage;
import com.viaversion.viaversion.protocols.v1_20_5to1_21.storage.ProtocolStorables1_21;
import io.netty.buffer.ByteBuf;
import net.raphimc.viaproxy.util.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.util.Arrays;
import java.util.function.Supplier;

/**
 * Efficiency for 1.21+ clients. They do not look at the enchantment of the tool, they mine with the player attribute
 * "mining efficiency", which the server has to send. ViaVersion only does that for the armor slots (the tool is left to its
 * Bukkit plugin), so follow the hotbar here and tell ViaVersion the level of the tool in the hand.
 */
final class HeldTool {

    private static final int EFFICIENCY = 32;
    private static final int HOTBAR = 36;
    private static final int SLOTS = 45;

    /** What is in a slot of the player's inventory window: item id (-1 = empty) and Efficiency level. */
    private record Item(int id, int efficiency) {
    }

    private static final Item EMPTY = new Item(-1, 0);

    private final Supplier<UserConnection> user;
    private final boolean debug;
    private final Item[] slots = new Item[SLOTS];
    private Item cursor = EMPTY;
    private int selected;
    private boolean broken;

    HeldTool(final Supplier<UserConnection> user, final boolean debug) {
        this.user = user;
        this.debug = debug;
        Arrays.fill(this.slots, EMPTY);
    }

    /** The server set one slot; {@code in} is at the LCE item and is not moved. */
    void serverSlot(final int window, final int slot, final ByteBuf in) {
        if (window == -1) {
            this.cursor = read(in.duplicate(), false);
        } else if (window == 0 && slot >= 0 && slot < SLOTS) {
            this.slots[slot] = read(in.duplicate(), false);
            update();
        }
    }

    /** The server set the whole window; {@code in} is at the first LCE item and is not moved. */
    void serverWindow(final int window, final int count, final ByteBuf in) {
        if (window != 0) return;
        final ByteBuf items = in.duplicate();
        for (int i = 0; i < count && i < SLOTS; i++) this.slots[i] = read(items, false);
        update();
    }

    /** The hotbar slot was changed, by the server or the client. */
    void select(final int slot) {
        if (slot < 0 || slot > 8) return;
        this.selected = slot;
        update();
    }

    /** Creative inventory; {@code in} is at the 1.6.4 item and is not moved. */
    void creativeSlot(final int slot, final ByteBuf in) {
        if (slot < 0 || slot >= SLOTS) return;
        this.slots[slot] = read(in.duplicate(), true);
        update();
    }

    /**
     * A click in the player's inventory: the server does not send the slots again when the client was right. Only as exact as
     * it has to be for tools (they do not stack); the server sends the slot of a used tool again anyway. Other windows do
     * not need this: the server sends the changed slots when they are closed.
     */
    void click(final int window, final int slot, final int button, final int mode) {
        if (window != 0) return;
        if (slot == -999) {
            if (mode == 0) this.cursor = EMPTY; // thrown out of the window
            return;
        }
        if (slot < 1 || slot >= SLOTS) return; // 0 is the crafting result
        final Item item = this.slots[slot];
        switch (mode) {
            case 0 -> { // pick up / put down / swap
                if (slot >= 5 && slot <= 8 && this.cursor.efficiency > 0) return; // tools are not armor
                if (button == 1 && this.cursor.efficiency == 0 && item.efficiency == 0) return; // halves and single items
                this.slots[slot] = this.cursor;
                this.cursor = item;
            }
            case 1 -> { // shift click: between the hotbar and the rest
                if (item.efficiency == 0) return;
                final int from = slot >= HOTBAR || slot < 9 ? 9 : HOTBAR;
                final int to = slot >= HOTBAR ? HOTBAR : SLOTS;
                for (int i = from; i < to; i++) {
                    if (this.slots[i].id >= 0) continue;
                    this.slots[i] = item;
                    this.slots[slot] = EMPTY;
                    break;
                }
            }
            case 2 -> { // number key
                if (button < 0 || button > 8 || slot < 9) return;
                this.slots[slot] = this.slots[HOTBAR + button];
                this.slots[HOTBAR + button] = item;
            }
            case 4 -> { // drop key
                if (item.efficiency > 0) this.slots[slot] = EMPTY;
            }
            default -> {
                return;
            }
        }
        update();
    }

    int level() {
        return this.slots[HOTBAR + this.selected].efficiency;
    }

    private void update() {
        if (this.broken) return;
        try {
            final UserConnection connection = this.user.get();
            if (connection == null || !connection.getProtocolInfo().getPipeline().contains(Protocol1_20_5To1_21.class)) return;
            final ProtocolStorables1_21 storables = connection.storables(Protocol1_20_5To1_21.class);
            if (storables == null) return;
            final EfficiencyAttributeStorage storage = storables.efficiencyAttributes();
            final EfficiencyAttributeStorage.ActiveEnchants active = storage.activeEnchants();
            final int level = level();
            if (active.efficiency().level() == level) return;
            storage.setEnchants(-1, connection, active.efficiency(level)); // -1: keep the entity id
            if (this.debug) Logger.LOGGER.info("[LCE] Efficiency of the tool in the hand: " + level);
        } catch (Throwable t) { // another ViaVersion version
            this.broken = true;
            Logger.LOGGER.warn("LCE: could not set the mining speed for Efficiency: " + t);
        }
    }

    private static Item read(final ByteBuf in, final boolean gzipped) {
        final int id = in.readShort();
        if (id < 0) return EMPTY;
        in.skipBytes(1 + 2); // count, damage
        final int len = in.readShort();
        if (len <= 0) return new Item(id, 0);
        final byte[] nbt = new byte[len];
        in.readBytes(nbt);
        return new Item(id, efficiency(gzipped ? Types.gunzip(nbt) : nbt));
    }

    private static int efficiency(final byte[] nbt) {
        try {
            final CompoundTag tag = NBTIO.reader(CompoundTag.class).named().read((java.io.DataInput) new DataInputStream(new ByteArrayInputStream(nbt)));
            if (!(tag.get("ench") instanceof ListTag<?> list)) return 0;
            for (Tag t : list) {
                if (t instanceof CompoundTag e && e.get("id") instanceof NumberTag id && id.asInt() == EFFICIENCY
                        && e.get("lvl") instanceof NumberTag level) {
                    return Math.max(0, Math.min(level.asInt(), 255));
                }
            }
        } catch (Exception ignored) {
            // an item with odd data has no Efficiency
        }
        return 0;
    }

}
