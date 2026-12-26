package io.github.goeroesmonk.java2lce.net;

import com.viaversion.viaversion.api.Via;
import com.viaversion.viaversion.api.type.Types;
import com.viaversion.viaversion.protocols.v1_12to1_12_1.Protocol1_12To1_12_1;
import com.viaversion.viaversion.protocols.v1_12to1_12_1.packet.ServerboundPackets1_12_1;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import net.raphimc.viaproxy.util.logging.Logger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Puts the items of a recipe into the crafting grid when the player clicks it in the recipe book. The Java client asks
 * the server to do that; LCE servers can't, so the plugin moves the items with normal clicks:
 * <ol>
 *     <li>a click that changes nothing and claims a wrong item: the server answers with the whole window</li>
 *     <li>the clicks, worked out from that window. Each claims the right item, so the server does them one after another</li>
 *     <li>the click of 1. again: the client gets the window with the result</li>
 * </ol>
 * All on the event loop of the connection. The server's answers to these clicks are not for the client.
 */
final class RecipePlacer {

    private static final int FIRST_UID = 25000, LAST_UID = 32000;
    private static final int OUTSIDE = -999;
    private static final long TIMEOUT_MS = 3000;

    /** An item as LCE sends it; rest: the length of the NBT and the NBT. */
    record Stack(int id, int count, int damage, byte[] rest) {
        Stack count(final int n) {
            return n <= 0 ? null : new Stack(this.id, n, this.damage, this.rest);
        }

        boolean same(final Stack o) {
            return o != null && this.id == o.id && this.damage == o.damage && Arrays.equals(this.rest, o.rest);
        }

        boolean plain() {
            return this.rest.length == 2; // no NBT: not renamed, not enchanted
        }

        int max() {
            return switch (this.id) {
                case 261, 325, 326, 327, 328, 333, 335, 346, 355 -> 1; // bow, buckets, minecart, boat, milk, fishing rod, bed
                case 323, 332, 344, 368 -> 16; // sign, snowball, egg, ender pearl
                default -> 64;
            };
        }
    }

    record Click(int slot, int button, int mode, Stack claim) {
    }

    /** The end of a drag that never started: nothing happens and nothing is clicked, so claiming a stone is wrong. */
    private static final Click ASK = new Click(OUTSIDE, 2, 5, new Stack(1, 1, 0, new byte[]{-1, -1}));

    private final ByteBufAllocator alloc;
    private final Consumer<ByteBuf> toServer;
    /** Shows a recipe in the grid that the player has not enough items for. */
    private final IntConsumer ghost;
    private final boolean debug;

    private int uid = FIRST_UID;
    // the recipe that waits for the window
    private RecipeBook.Recipe recipe;
    private int recipeId, window;
    private boolean all;
    private long until;
    /** The click the server refused (so it sends the window): the last one that was not answered yet, -1 = none. */
    private int refused = -1;
    private boolean refusedArrived;
    private Stack[] slots;
    private int ghostAfter = -1;

    RecipePlacer(final ByteBufAllocator alloc, final Consumer<ByteBuf> toServer, final IntConsumer ghost, final boolean debug) {
        this.alloc = alloc;
        this.toServer = toServer;
        this.ghost = ghost;
        this.debug = debug;
    }

    private static boolean installed;

    interface Handler {
        void place(com.viaversion.viaversion.api.connection.UserConnection user, int window, int recipe, boolean all);
    }

    /** ViaVersion drops the packet of a recipe click for servers before 1.12. */
    static synchronized void install(final Handler handler) {
        if (installed) return;
        installed = true;
        try {
            final Protocol1_12To1_12_1 protocol = Via.getManager().getProtocolManager().getProtocol(Protocol1_12To1_12_1.class);
            protocol.registerServerbound(ServerboundPackets1_12_1.PLACE_RECIPE, null, wrapper -> {
                final int window = wrapper.read(Types.BYTE);
                final int recipe = wrapper.read(Types.VAR_INT);
                final boolean all = wrapper.read(Types.BOOLEAN);
                wrapper.cancel();
                handler.place(wrapper.user(), window, recipe, all);
            }, true);
        } catch (Throwable t) {
            Logger.LOGGER.warn("LCE: clicking a recipe in the recipe book will not work: " + t);
        }
    }

    /** The player clicked a recipe; craftingWindow: the open crafting table, -1 = none. */
    void place(final int window, final int id, final boolean all, final int craftingWindow) throws Exception {
        final List<RecipeBook.Recipe> recipes = RecipeBook.recipes();
        if (id < 0 || id >= recipes.size() || (window != 0 && window != craftingWindow) || (window == 0 && craftingWindow >= 0)) return;
        final long now = System.currentTimeMillis();
        if (this.refused >= 0 && now < this.until) return; // still busy with the last one
        final RecipeBook.Recipe r = recipes.get(id);
        if (cells(r, window == 0 ? 2 : 3) == null) return;
        this.recipe = r;
        this.recipeId = id;
        this.window = window;
        this.all = all;
        this.until = now + TIMEOUT_MS;
        askWindow();
    }

    /** Asks again when the server did not answer: it ignores clicks until the client confirmed a wrong one. */
    void retry() {
        // the same number again: when the first one did arrive, the server ignores this one and its answer still fits
        if (this.recipe != null && this.refused >= 0 && !this.refusedArrived) send(ASK, this.refused);
    }

    void closed() {
        this.recipe = null;
        this.refused = -1;
        this.refusedArrived = false;
        this.slots = null;
        this.ghostAfter = -1;
    }

    private void askWindow() {
        this.refusedArrived = false;
        this.slots = null;
        this.refused = nextUid();
        send(ASK, this.refused);
    }

    private int nextUid() {
        if (++this.uid >= LAST_UID) this.uid = FIRST_UID;
        return this.uid;
    }

    private void send(final Click c, final int uid) {
        final ByteBuf b = this.alloc.buffer(16);
        b.writeByte(0x66).writeByte(this.window).writeShort(c.slot).writeByte(c.button).writeShort(uid).writeByte(c.mode);
        if (c.claim == null) b.writeShort(-1);
        else b.writeShort(c.claim.id).writeByte(c.claim.count).writeShort(c.claim.damage).writeBytes(c.claim.rest);
        this.toServer.accept(b);
    }

    // ------------------------------------------------------------------ from the server

    /** The server's answer to a click; true when it was one of ours (the client does not know it). */
    boolean answer(final int window, final int uid, final boolean accepted) {
        if (uid < FIRST_UID || uid > LAST_UID) return false;
        if (accepted) return true;
        if (uid != this.refused) {
            // One of the moves went wrong (the server knew something else than we thought) and the rest is ignored: the
            // server sends the window now, the client shows how far it got.
            if (this.debug) Logger.LOGGER.info("[LCE] Recipe: the server refused a click");
            this.recipe = null;
            this.ghostAfter = -1;
            this.refused = uid;
        }
        this.refusedArrived = true;
        return true;
    }

    /** The whole window, items as LCE sends them. */
    void window(final int window, final int count, final ByteBuf in) {
        if (!this.refusedArrived || window != this.window) return;
        final Stack[] all = new Stack[count];
        for (int i = 0; i < count; i++) all[i] = read(in);
        this.slots = all;
    }

    /** The item on the cursor: comes after the window, now everything is known. */
    void cursor(final ByteBuf in) {
        if (!this.refusedArrived || this.slots == null) return;
        final Stack cursor = read(in);
        final Stack[] slots = this.slots;
        this.slots = null;
        // the server ignores clicks until it is told that the window arrived
        this.toServer.accept(this.alloc.buffer(5).writeByte(0x6A).writeByte(this.window).writeShort(this.refused).writeByte(1));
        this.refused = -1;
        this.refusedArrived = false;
        if (this.recipe == null) { // the last window
            if (this.ghostAfter >= 0) this.ghost.accept(this.ghostAfter);
            this.ghostAfter = -1;
            return;
        }
        final RecipeBook.Recipe r = this.recipe;
        this.recipe = null;
        final Plan plan = new Plan(slots, cursor, this.window == 0);
        final boolean enough = plan.recipe(r, this.all);
        if (this.debug) {
            Logger.LOGGER.info("[LCE] Recipe " + this.recipeId + (this.all ? " (all)" : "") + ": " + (enough ? "" : "not enough items, ") + plan.clicks.size() + " clicks");
        }
        if (!enough) this.ghostAfter = this.recipeId;
        for (Click c : plan.clicks) send(c, nextUid());
        this.until = System.currentTimeMillis() + TIMEOUT_MS;
        askWindow();
    }

    private static Stack read(final ByteBuf in) {
        final int id = in.readShort();
        if (id < 0) return null;
        final int count = in.readByte(), damage = in.readShort(), length = in.getShort(in.readerIndex());
        final byte[] rest = new byte[2 + Math.max(length, 0)];
        in.readBytes(rest);
        return new Stack(id, count, damage, rest);
    }

    // ------------------------------------------------------------------ the clicks

    /** The items each slot of the grid takes ("-" = none), null when the recipe does not fit. */
    private static String[] cells(final RecipeBook.Recipe r, final int size) {
        final String[] cells = new String[size * size];
        Arrays.fill(cells, "-");
        final List<String> slots = r.slots();
        if (r.type().equals("crafting_shaped")) {
            if (r.width() > size || r.height() > size) return null;
            for (int i = 0; i < slots.size(); i++) cells[i / r.width() * size + i % r.width()] = slots.get(i);
        } else if (r.type().equals("crafting_shapeless")) {
            if (slots.size() > cells.length) return null;
            for (int i = 0; i < slots.size(); i++) cells[i] = slots.get(i);
        } else {
            return null; // furnace
        }
        return cells;
    }

    /** Works on a copy of the window and does what the server will do with each click. */
    static final class Plan {

        final List<Click> clicks = new ArrayList<>();
        final Stack[] slots;
        Stack cursor;
        private final int size, first;

        Plan(final Stack[] slots, final Stack cursor, final boolean inventory) {
            this.slots = slots;
            this.cursor = cursor;
            this.size = inventory ? 2 : 3;
            this.first = inventory ? 9 : 10; // after the grid (and the armor): 27 slots and the hotbar
        }

        /** False when there are not enough items (or no room for what was in the grid). */
        boolean recipe(final RecipeBook.Recipe r, final boolean all) {
            final String[] cells = cells(r, this.size);
            if (cells == null || this.slots.length < this.first + 36) return false;
            if (this.cursor != null && !putAway()) return false;
            if (!all && inGrid(cells)) return add(cells);
            for (int i = 1; i <= cells.length; i++) {
                if (this.slots[i] == null) continue;
                left(i);
                if (!putAway()) {
                    left(i); // back into the grid
                    return false;
                }
            }
            // as often as the items allow
            Stack[] choice = null;
            int times = 0;
            for (int n = all ? 64 : 1; n > 0 && choice == null; n--) {
                choice = choose(cells, n);
                times = n;
            }
            if (choice == null) return false;
            fill(choice, times);
            return true;
        }

        /** The recipe is in the grid already: one more of everything, as on a Java server. */
        private boolean add(final String[] cells) {
            final Stack[] choice = new Stack[cells.length];
            for (int i = 0; i < cells.length; i++) {
                final Stack s = this.slots[i + 1];
                if (s == null) continue;
                if (s.count >= s.max()) return true; // full
                choice[i] = s;
            }
            for (Stack s : choice) {
                if (s == null) continue;
                int need = 0;
                for (Stack o : choice) if (s.same(o)) need++;
                if (available(s) < need) return true; // nothing to add, the recipe stays
            }
            fill(choice, 1);
            return true;
        }

        private boolean inGrid(final String[] cells) {
            for (int i = 0; i < cells.length; i++) {
                final Stack s = this.slots[i + 1];
                if (s == null ? !cells[i].equals("-") : !fits(cells[i], s)) return false;
            }
            return true;
        }

        private static boolean fits(final String cell, final Stack s) {
            if (!s.plain()) return false;
            final String item = s.id + ":" + s.damage;
            for (String any : cell.split(",")) if (any.equals(item)) return true;
            return false;
        }

        private int available(final Stack s) {
            int n = 0;
            for (int i = this.first; i < this.first + 36; i++) if (s.same(this.slots[i])) n += this.slots[i].count;
            return n;
        }

        /** An item for each slot of the grid with enough for n of it in each, null when there is not enough. */
        private Stack[] choose(final String[] cells, final int n) {
            final Stack[] choice = new Stack[cells.length];
            for (int i = 0; i < cells.length; i++) {
                if (cells[i].equals("-")) continue;
                int most = n - 1;
                for (int k = this.first; k < this.first + 36; k++) {
                    final Stack s = this.slots[k];
                    if (s == null || s.max() < n || !fits(cells[i], s)) continue;
                    int left = available(s);
                    for (int j = 0; j < i; j++) if (s.same(choice[j])) left -= n;
                    if (left > most) {
                        most = left;
                        choice[i] = s;
                    }
                }
                if (choice[i] == null) return null;
            }
            return choice;
        }

        private void fill(final Stack[] choice, final int times) {
            for (int i = 0; i < choice.length; i++) {
                final Stack item = choice[i];
                boolean done = item == null;
                for (int j = 0; j < i && !done; j++) done = item.same(choice[j]);
                if (done) continue;
                final int[] need = new int[choice.length];
                for (int j = i; j < choice.length; j++) if (item.same(choice[j])) need[j] = times;
                for (int k = this.first; k < this.first + 36 && most(need) >= 0; k++) {
                    if (!item.same(this.slots[k])) continue;
                    left(k);
                    while (this.cursor != null && most(need) >= 0) put(need);
                    if (this.cursor != null) left(k); // what is left goes back
                }
            }
        }

        private static int most(final int[] need) {
            int best = -1;
            for (int i = 0; i < need.length; i++) if (need[i] > 0 && (best < 0 || need[i] > need[best])) best = i;
            return best;
        }

        /** Puts some of the cursor into the grid with as few clicks as possible. */
        private void put(final int[] need) {
            final List<Integer> open = new ArrayList<>();
            int least = 64;
            for (int i = 0; i < need.length; i++) {
                if (need[i] <= 0) continue;
                open.add(i + 1);
                least = Math.min(least, need[i]);
            }
            final int each = this.cursor.count / open.size();
            if (open.size() > 1 && each >= 1 && each <= least) {
                drag(open, each);
                for (int slot : open) need[slot - 1] -= each;
                return;
            }
            final int target = most(need);
            if (this.cursor.count <= need[target]) {
                need[target] -= this.cursor.count;
                left(target + 1);
            } else {
                need[target]--;
                right(target + 1);
            }
        }

        /** The cursor goes into the inventory; false (and nothing done) without room. */
        private boolean putAway() {
            for (int i = this.first; i < this.first + 36; i++) {
                final Stack s = this.slots[i];
                if (s != null && s.same(this.cursor) && (s.count > 1 || this.cursor.count > 1 || s.id < 256) && s.count + this.cursor.count <= room(s)) {
                    left(i);
                    return true;
                }
            }
            for (int i = this.first; i < this.first + 36; i++) {
                if (this.slots[i] == null) {
                    left(i);
                    return true;
                }
            }
            return false;
        }

        /** How many of an item go into a slot for sure: 64 for blocks and when there are more than 16 already. */
        private int room(final Stack s) {
            return Math.min(s.max(), s.id < 256 || Math.max(s.count, this.cursor.count) > 16 ? 64 : 16);
        }

        /** Picks up all, or puts all down (only where it fits). */
        private void left(final int slot) {
            final Stack s = this.slots[slot];
            this.clicks.add(new Click(slot, 0, 0, s));
            if (this.cursor == null) {
                this.cursor = s;
                this.slots[slot] = null;
            } else {
                this.slots[slot] = this.cursor.count(this.cursor.count + (s == null ? 0 : s.count));
                this.cursor = null;
            }
        }

        /** Puts one down. */
        private void right(final int slot) {
            final Stack s = this.slots[slot];
            this.clicks.add(new Click(slot, 1, 0, s));
            this.slots[slot] = this.cursor.count(1 + (s == null ? 0 : s.count));
            this.cursor = this.cursor.count(this.cursor.count - 1);
        }

        /** Spreads the cursor over slots, the server claims nothing for a drag. */
        private void drag(final List<Integer> over, final int each) {
            this.clicks.add(new Click(OUTSIDE, 0, 5, null));
            for (int slot : over) this.clicks.add(new Click(slot, 1, 5, null));
            this.clicks.add(new Click(OUTSIDE, 2, 5, null));
            for (int slot : over) {
                final Stack s = this.slots[slot];
                this.slots[slot] = this.cursor.count(each + (s == null ? 0 : s.count));
            }
            this.cursor = this.cursor.count(this.cursor.count - each * over.size());
        }
    }
}
