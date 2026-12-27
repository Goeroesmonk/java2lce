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

/**
 * Puts the items of a recipe into the crafting grid or the furnace when the player clicks it in the recipe book. The Java
 * client asks the server to do that; LCE servers can't, so the plugin moves the items with normal clicks. It needs to know
 * what is in the window for that: {@link CraftingTracker} does, or the server is asked first.
 * All on the event loop of the connection.
 */
final class RecipePlacer {

    private static final int FIRST_UID = 25000, LAST_UID = 32000;
    private static final int OUTSIDE = CraftingMenu.OUTSIDE;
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
                // soup, doors, buckets, minecarts, saddle, boat, bed, potion, books, enchanted book, horse armor
                case 282, 324, 326, 327, 328, 329, 330, 333, 335, 342, 343, 355, 373, 386, 387, 403, 407, 408, 417, 418, 419 -> 1;
                case 323, 325, 332, 344, 368, 383 -> 16; // sign, empty bucket, snowball, egg, ender pearl, spawn egg
                default -> CraftingMenu.wears(this.id) || this.id >= 2256 && this.id <= 2267 ? 1 : 64; // tools, records
            };
        }
    }

    record Click(int slot, int button, int mode, Stack claim) {
    }

    interface Ghost {
        void show(int window, int recipe);
    }

    private final ByteBufAllocator alloc;
    private final CraftingTracker tracker;
    private final Consumer<ByteBuf> toServer;
    /** Shows a recipe in the grid that the player has not enough items for. */
    private final Ghost ghost;
    private final boolean debug;

    private int uid = FIRST_UID;
    // the recipe that waits for the window
    private RecipeBook.Recipe recipe;
    private int recipeId, window;
    private boolean all;
    private long until;
    /** The click that asks for the window, -1 = not asked. */
    private int asked = -1;

    RecipePlacer(final ByteBufAllocator alloc, final CraftingTracker tracker, final Consumer<ByteBuf> toServer, final Ghost ghost, final boolean debug) {
        this.alloc = alloc;
        this.tracker = tracker;
        this.toServer = toServer;
        this.ghost = ghost;
        this.debug = debug;
        tracker.ready = this::next;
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

    /** The player clicked a recipe. */
    void place(final int window, final int id, final boolean all) throws Exception {
        final List<RecipeBook.Recipe> recipes = RecipeBook.recipes();
        final CraftingTracker.Prediction p = this.tracker.predict(window);
        if (p == null || id < 0 || id >= recipes.size() || cells(recipes.get(id), p.menu().kind) == null) return;
        final long now = CraftingTracker.clock.getAsLong();
        if (this.recipe != null && now < this.until) return; // still busy with the last one
        this.recipe = recipes.get(id);
        this.recipeId = id;
        this.window = window;
        this.all = all;
        this.until = now + TIMEOUT_MS;
        this.asked = -1;
        next();
    }

    /** Asks again when the server did not answer: it ignores clicks until the client confirmed a wrong one. */
    void retry() {
        // the same number again: when the first one did arrive, the server ignores this one and its answer still fits
        if (this.recipe != null && this.asked >= 0) this.toServer.accept(this.tracker.ask(this.window, this.asked));
    }

    void closed() {
        this.recipe = null;
        this.asked = -1;
    }

    /** Fills the recipe in as soon as it is known what is in the window. */
    private void next() {
        if (this.recipe == null) return;
        final CraftingTracker.Prediction p = this.tracker.predict(this.window);
        if (p == null || CraftingTracker.clock.getAsLong() > this.until) {
            closed();
            return;
        }
        if (p.ignoring()) return; // comes back when the server listens again
        // the furnace works while its window is open: always ask what is in there
        if (!p.menu().sure || p.menu().dragging() || (this.asked < 0 && p.menu().kind == CraftingMenu.Kind.FURNACE)) {
            this.asked = nextUid();
            this.toServer.accept(this.tracker.ask(this.window, this.asked));
            return;
        }
        final RecipeBook.Recipe r = this.recipe;
        closed();
        final Plan plan = new Plan(p.menu().slots, p.menu().cursor, p.menu().kind);
        final boolean enough = plan.recipe(r, this.all);
        if (this.debug) {
            Logger.LOGGER.info("[LCE] Recipe " + this.recipeId + (this.all ? " (all)" : "") + ": " + (enough ? "" : "not enough items, ") + plan.clicks.size() + " clicks");
        }
        for (Click c : plan.clicks) send(c, nextUid());
        this.tracker.done(this.window);
        this.tracker.show(2);
        if (!enough) this.ghost.show(this.window, this.recipeId);
    }

    private int nextUid() {
        if (++this.uid >= LAST_UID) this.uid = FIRST_UID;
        return this.uid;
    }

    private void send(final Click c, final int uid) {
        final ByteBuf b = this.alloc.buffer(16);
        b.writeByte(0x66).writeByte(this.window).writeShort(c.slot).writeByte(c.button).writeShort(uid).writeByte(c.mode);
        CraftingTracker.write(c.claim, b);
        this.toServer.accept(b);
    }

    // ------------------------------------------------------------------ the clicks

    /** The items each slot of the grid takes ("-" = none), null when the recipe does not fit. */
    private static String[] cells(final RecipeBook.Recipe r, final CraftingMenu.Kind kind) {
        if (kind == CraftingMenu.Kind.FURNACE) return r.type().equals("smelting") ? new String[]{r.slots().get(0)} : null;
        final int size = kind == CraftingMenu.Kind.INVENTORY ? 2 : 3;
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
            return null; // only in the furnace
        }
        return cells;
    }

    /** Works on a copy of the window and does what the server will do with each click. */
    static final class Plan {

        final List<Click> clicks = new ArrayList<>();
        final Stack[] slots;
        Stack cursor;
        private final CraftingMenu.Kind kind;
        /** The first slots of the grid (or what is smelted) and of the player's items. */
        private final int grid, first;

        Plan(final Stack[] slots, final Stack cursor, final CraftingMenu.Kind kind) {
            this.slots = slots;
            this.cursor = cursor;
            this.kind = kind;
            this.grid = kind == CraftingMenu.Kind.FURNACE ? 0 : 1;
            this.first = kind.slots - 36;
        }

        /** False when there are not enough items (or no room for what was in the grid). */
        boolean recipe(final RecipeBook.Recipe r, final boolean all) {
            final String[] cells = cells(r, this.kind);
            if (cells == null || this.slots.length < this.first + 36) return false;
            if (this.cursor != null && !putAway()) return false;
            if (!all && inGrid(cells)) return add(cells);
            for (int i = this.grid; i < this.grid + cells.length; i++) {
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
                final Stack s = this.slots[this.grid + i];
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
                final Stack s = this.slots[this.grid + i];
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
                open.add(this.grid + i);
                least = Math.min(least, need[i]);
            }
            final int each = this.cursor.count / open.size();
            if (open.size() > 1 && each >= 1 && each <= least) {
                drag(open, each);
                for (int slot : open) need[slot - this.grid] -= each;
                return;
            }
            final int target = most(need);
            if (this.cursor.count <= need[target]) {
                need[target] -= this.cursor.count;
                left(this.grid + target);
            } else {
                need[target]--;
                right(this.grid + target);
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
