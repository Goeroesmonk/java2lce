package io.github.goeroesmonk.java2lce.net;

import com.viaversion.nbt.io.NBTIO;
import com.viaversion.nbt.tag.CompoundTag;
import com.viaversion.nbt.tag.ListTag;
import com.viaversion.nbt.tag.NumberTag;
import com.viaversion.nbt.tag.Tag;
import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.protocol.Protocol;
import com.viaversion.viaversion.protocols.v1_19_3to1_19_4.Protocol1_19_3To1_19_4;
import com.viaversion.viaversion.protocols.v1_20_5to1_21.Protocol1_20_5To1_21;
import com.viaversion.viaversion.protocols.v1_20_5to1_21.storage.EfficiencyAttributeStorage;
import com.viaversion.viaversion.protocols.v1_20_5to1_21.storage.ProtocolStorables1_21;
import com.viaversion.viaversion.protocols.v1_8to1_9.Protocol1_8To1_9;
import io.netty.buffer.ByteBuf;
import net.raphimc.viaproxy.util.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.util.Arrays;
import java.util.function.Supplier;

/**
 * The items of the player (the inventory window, the cursor and the selected hotbar slot), for things newer clients leave
 * to the server and old servers do not send. ViaVersion has most of them, but only in its Bukkit plugin:
 * <ul>
 *     <li>1.9+: the armor points (the armor bar), see {@link #takeArmor()}</li>
 *     <li>1.21+: the mining speed of Efficiency and Aqua Affinity</li>
 *     <li>the item in the hand (blocking with a sword) and pick block: {@link ItemProviders}</li>
 *     <li>putting on armor with a right click: {@link #wearSlot()}</li>
 * </ul>
 * The methods may be called from the threads of both connections.
 */
final class PlayerItems {

    private static final int EFFICIENCY = 32;
    private static final int AQUA_AFFINITY = 6;
    static final int HELMET = 5, BOOTS = 8, MAIN = 9, HOTBAR = 36, SLOTS = 45;

    /** Armor points: leather, chain, iron, diamond, gold (item ids 298 - 317), each helmet to boots. */
    private static final int[] ARMOR = {1, 3, 2, 1, 2, 5, 4, 1, 2, 6, 5, 2, 3, 8, 6, 3, 2, 5, 3, 1};

    /** An item as the LCE server sends it; nbt is null when there is none. */
    record Item(int id, int count, int damage, byte[] nbt, int efficiency, int aquaAffinity) {
        boolean empty() {
            return this.id < 0 || this.count <= 0;
        }

        boolean armor() {
            return this.id >= 298 && this.id < 298 + ARMOR.length;
        }

        boolean sword() {
            return this.id == 267 || this.id == 268 || this.id == 272 || this.id == 276 || this.id == 283;
        }

        /** The slot of the inventory window a piece of armor is worn in. */
        int armorSlot() {
            return HELMET + (this.id - 298) % 4;
        }

        /** Tools, weapons and armor: they do not stack. */
        boolean single() {
            return this.id >= 256 && this.id <= 259 || this.id == 261 || this.id >= 267 && this.id <= 279 || this.id >= 283 && this.id <= 286
                    || this.id >= 290 && this.id <= 294 || armor() || this.id == 346 || this.id == 359 || this.id == 398;
        }

        boolean stacksWith(final Item o) {
            return !single() && this.id == o.id && this.damage == o.damage && Arrays.equals(this.nbt, o.nbt);
        }

        Item count(final int count) {
            return count <= 0 ? EMPTY : new Item(this.id, count, this.damage, this.nbt, this.efficiency, this.aquaAffinity);
        }

        /** As LCE item data. */
        void write(final ByteBuf out) {
            if (empty()) {
                out.writeShort(-1);
                return;
            }
            out.writeShort(this.id).writeByte(this.count).writeShort(this.damage);
            if (this.nbt == null) out.writeShort(-1);
            else out.writeShort(this.nbt.length).writeBytes(this.nbt);
        }
    }

    static final Item EMPTY = new Item(-1, 0, 0, null, 0, 0);

    private final Supplier<UserConnection> user;
    private final boolean debug;
    private final Item[] slots = new Item[SLOTS];
    private Item cursor = EMPTY;
    private int selected;
    private int sentArmor = -1;
    private boolean broken;

    PlayerItems(final Supplier<UserConnection> user, final boolean debug) {
        this.user = user;
        this.debug = debug;
        Arrays.fill(this.slots, EMPTY);
    }

    // ------------------------------------------------------------------ what happens to the items

    /** The server set one slot; {@code in} is at the LCE item and is not moved. */
    synchronized void serverSlot(final int window, final int slot, final ByteBuf in) {
        if (window == -1) {
            this.cursor = read(in.duplicate(), false);
        } else if (window == 0 && slot >= 0 && slot < SLOTS) {
            set(slot, read(in.duplicate(), false));
        }
    }

    /** The server set the whole window; {@code in} is at the first LCE item and is not moved. */
    synchronized void serverWindow(final int window, final int count, final ByteBuf in) {
        if (window != 0) return;
        final ByteBuf items = in.duplicate();
        for (int i = 0; i < count && i < SLOTS; i++) this.slots[i] = read(items, false);
        update();
    }

    /** The hotbar slot was changed, by the server or the client. */
    synchronized void select(final int slot) {
        if (slot < 0 || slot > 8) return;
        this.selected = slot;
        update();
    }

    /** Creative inventory; {@code in} is at the 1.6.4 item and is not moved. */
    synchronized void creativeSlot(final int slot, final ByteBuf in) {
        if (slot >= 0 && slot < SLOTS) set(slot, read(in.duplicate(), true));
    }

    synchronized void set(final int slot, final Item item) {
        this.slots[slot] = item;
        update();
    }

    /** The client closed a window: what was on the cursor is thrown out. */
    synchronized void closed() {
        this.cursor = EMPTY;
    }

    /** The client has a new player: it may have forgotten its attributes. */
    synchronized void respawned() {
        this.sentArmor = -1;
    }

    /**
     * A click in the player's inventory: the server does not send the slots again when the client was right. Exact for tools
     * and armor (they do not stack); the server sends the slot of a used item again anyway. Other windows do not need this:
     * the server sends the changed slots when they are closed.
     */
    synchronized void click(final int window, final int slot, final int button, final int mode) {
        if (window != 0) return;
        if (slot == -999) {
            if (mode == 0) this.cursor = this.cursor.count(button == 1 ? this.cursor.count - 1 : 0); // thrown out of the window
            return;
        }
        if (slot < 1 || slot >= SLOTS) return; // 0 is the crafting result
        final Item item = this.slots[slot];
        switch (mode) {
            case 0 -> pickOrPlace(slot, button);
            case 1 -> { // shift click: armor goes on when nothing is worn there, the rest between the hotbar and the inventory
                if (!item.single()) return;
                int to = -1;
                if (slot >= MAIN && item.armor() && this.slots[item.armorSlot()].empty()) {
                    to = item.armorSlot();
                } else {
                    final int end = slot >= HOTBAR ? HOTBAR : SLOTS;
                    for (int i = slot >= HOTBAR || slot < MAIN ? MAIN : HOTBAR; i < end && to < 0; i++) {
                        if (this.slots[i].empty()) to = i;
                    }
                }
                if (to < 0) return;
                this.slots[to] = item;
                this.slots[slot] = EMPTY;
            }
            case 2 -> { // number key
                if (button < 0 || button > 8) return;
                final Item hotbar = this.slots[HOTBAR + button];
                if (!hotbar.empty() && !fits(slot, hotbar)) return;
                this.slots[slot] = hotbar;
                this.slots[HOTBAR + button] = item;
            }
            case 4 -> this.slots[slot] = item.count(button == 1 ? 0 : item.count - 1); // drop key
            default -> {
                return;
            }
        }
        update();
    }

    private void pickOrPlace(final int slot, final int button) {
        final Item item = this.slots[slot];
        if (this.cursor.empty()) { // pick up all or half of it
            final int taken = button == 1 ? (item.count + 1) / 2 : item.count;
            this.cursor = item.count(taken);
            this.slots[slot] = item.count(item.count - taken);
            return;
        }
        if (!fits(slot, this.cursor)) return;
        if (item.empty() || item.stacksWith(this.cursor)) { // put down all or one of it
            final int have = item.empty() ? 0 : item.count;
            final int put = Math.max(0, Math.min(button == 1 ? 1 : this.cursor.count, 64 - have));
            this.slots[slot] = this.cursor.count(have + put);
            this.cursor = this.cursor.count(this.cursor.count - put);
            return;
        }
        this.slots[slot] = this.cursor;
        this.cursor = item;
    }

    private static boolean fits(final int slot, final Item item) {
        if (slot < HELMET || slot > BOOTS) return true;
        if (item.armor()) return item.armorSlot() == slot;
        return slot == HELMET && (item.id == 86 || item.id == 397); // pumpkin, head
    }

    // ------------------------------------------------------------------ questions

    synchronized Item get(final int slot) {
        return this.slots[slot];
    }

    synchronized Item held() {
        return this.slots[HOTBAR + this.selected];
    }

    synchronized int selected() {
        return this.selected;
    }

    /** The slot of an item (damage -1: any), in the hotbar first; -1 when the player has none. */
    synchronized int find(final int id, final int damage) {
        for (int i = 0; i < SLOTS - MAIN; i++) {
            final int slot = i < 9 ? HOTBAR + i : i;
            final Item item = this.slots[slot];
            if (!item.empty() && item.id == id && (damage < 0 || item.damage == damage)) return slot;
        }
        return -1;
    }

    /** The first empty slot of the main inventory, -1 when it is full. */
    synchronized int freeMainSlot() {
        for (int i = MAIN; i < HOTBAR; i++) if (this.slots[i].empty()) return i;
        return -1;
    }

    /** The hotbar slot (0 - 8) a picked item goes to, like Java: an empty one, then one without an enchanted item. */
    synchronized int pickTarget() {
        for (int i = 0; i < 9; i++) {
            final int s = (this.selected + i) % 9;
            if (this.slots[HOTBAR + s].empty()) return s;
        }
        for (int i = 0; i < 9; i++) {
            final int s = (this.selected + i) % 9;
            if (this.slots[HOTBAR + s].nbt == null) return s;
        }
        return this.selected;
    }

    /**
     * The client uses the item in its hand: the inventory slot when that puts on armor, else -1. The LCE server has no right
     * click for armor, so clients showed armor the server did not know about. 1.19.4+ clients also swap worn armor.
     */
    synchronized int wearSlot() {
        final Item held = held();
        if (held.empty() || !held.armor()) return -1;
        final int slot = held.armorSlot();
        return this.slots[slot].empty() || has(Protocol1_19_3To1_19_4.class) ? slot : -1;
    }

    /** The armor points when the client does not know them yet, else -1. 1.9+ clients do not work them out themselves. */
    synchronized int takeArmor() {
        int armor = 0;
        for (int i = HELMET; i <= BOOTS; i++) if (!this.slots[i].empty() && this.slots[i].armor()) armor += ARMOR[this.slots[i].id - 298];
        if (armor == this.sentArmor) return -1;
        this.sentArmor = armor;
        if (!has(Protocol1_8To1_9.class)) return -1;
        if (this.debug) Logger.LOGGER.info("[LCE] Armor points: " + armor);
        return armor;
    }

    private boolean has(final Class<? extends Protocol> protocol) {
        final UserConnection connection = this.user.get();
        return connection != null && connection.getProtocolInfo().getPipeline().contains(protocol);
    }

    /** 1.21+: Efficiency and Aqua Affinity are player attributes there, ViaVersion sends them when it knows the levels. */
    private void update() {
        if (this.broken) return;
        try {
            if (!has(Protocol1_20_5To1_21.class)) return;
            final UserConnection connection = this.user.get();
            final ProtocolStorables1_21 storables = connection.storables(Protocol1_20_5To1_21.class);
            if (storables == null) return;
            final EfficiencyAttributeStorage storage = storables.efficiencyAttributes();
            final EfficiencyAttributeStorage.ActiveEnchants active = storage.activeEnchants();
            final int efficiency = held().efficiency, aqua = this.slots[HELMET].aquaAffinity;
            if (active.efficiency().level() == efficiency && active.aquaAffinity().level() == aqua) return;
            storage.setEnchants(-1, connection, active.efficiency(efficiency).aquaAffinity(aqua)); // -1: keep the entity id
            if (this.debug) Logger.LOGGER.info("[LCE] Efficiency of the tool in the hand: " + efficiency + ", Aqua Affinity: " + aqua);
        } catch (Throwable t) { // another ViaVersion version
            this.broken = true;
            Logger.LOGGER.warn("LCE: could not set the mining speed for Efficiency: " + t);
        }
    }

    // ------------------------------------------------------------------ reading

    private static Item read(final ByteBuf in, final boolean gzipped) {
        final int id = in.readShort();
        if (id < 0) return EMPTY;
        final int count = in.readByte(), damage = in.readShort();
        final int len = in.readShort();
        if (len <= 0) return new Item(id, count, damage, null, 0, 0);
        byte[] nbt = new byte[len];
        in.readBytes(nbt);
        if (gzipped) nbt = Types.gunzip(nbt);
        int efficiency = 0, aqua = 0;
        try {
            final CompoundTag tag = NBTIO.reader(CompoundTag.class).named().read((java.io.DataInput) new DataInputStream(new ByteArrayInputStream(nbt)));
            if (tag.get("ench") instanceof ListTag<?> list) {
                for (Tag t : list) {
                    if (!(t instanceof CompoundTag e) || !(e.get("id") instanceof NumberTag ench) || !(e.get("lvl") instanceof NumberTag lvl)) continue;
                    final int level = Math.max(0, Math.min(lvl.asInt(), 255));
                    if (ench.asInt() == EFFICIENCY) efficiency = level;
                    else if (ench.asInt() == AQUA_AFFINITY) aqua = level;
                }
            }
        } catch (Exception ignored) {
            // an item with odd data has no enchantments
        }
        return new Item(id, count, damage, nbt, efficiency, aqua);
    }

}
