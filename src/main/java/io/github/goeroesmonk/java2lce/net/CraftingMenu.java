package io.github.goeroesmonk.java2lce.net;

import io.github.goeroesmonk.java2lce.net.RecipePlacer.Stack;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The inventory window, a crafting table or a furnace, with what an LCE server does on a click (AbstractContainerMenu::clicked,
 * CraftingMenu, InventoryMenu, ResultSlot, Recipes::getItemFor). What can't be worked out here makes it not {@link #sure}.
 */
final class CraftingMenu {

    static final int OUTSIDE = -999;

    enum Kind {
        /** 0 = result, 1 - 4 grid, 5 - 8 armor. */
        INVENTORY(45, 0, 4),
        /** 0 = result, 1 - 9 grid. */
        TABLE(46, 0, 9),
        /** 0 = what is smelted, 1 = fuel, 2 = result. */
        FURNACE(39, 2, 0);

        final int slots, result, grid;

        Kind(final int slots, final int result, final int grid) {
            this.slots = slots;
            this.result = result;
            this.grid = grid;
        }
    }

    final Kind kind;
    private final boolean inventory;
    /** The slots above, then 27 slots and the hotbar. */
    final Stack[] slots;
    Stack cursor;
    /** False after a click whose outcome only the server knows. */
    boolean sure = true;
    // a drag: 0 = none, 1 = collecting slots
    private int drag, dragType;
    private List<Integer> dragSlots = List.of();

    CraftingMenu(final Kind kind) {
        this.kind = kind;
        this.inventory = kind == Kind.INVENTORY;
        this.slots = new Stack[kind.slots];
    }

    CraftingMenu copy() {
        final CraftingMenu m = new CraftingMenu(this.kind);
        System.arraycopy(this.slots, 0, m.slots, 0, this.slots.length);
        m.cursor = this.cursor;
        m.sure = this.sure;
        m.drag = this.drag;
        m.dragType = this.dragType;
        m.dragSlots = this.dragSlots;
        return m;
    }

    int gridSize() {
        return this.kind.grid;
    }

    /** The first slot of the player's own items. */
    int first() {
        return this.slots.length - 36;
    }

    boolean inGrid(final int slot) {
        return this.kind != Kind.FURNACE && slot >= 0 && slot <= gridSize();
    }

    boolean dragging() {
        return this.drag != 0;
    }

    boolean dragOverGrid() {
        for (int slot : this.dragSlots) if (inGrid(slot)) return true;
        return false;
    }

    boolean gridEmpty() {
        for (int i = 1; i <= gridSize(); i++) if (this.slots[i] != null) return false;
        return true;
    }

    /** The same grid and result. */
    boolean sameGrid(final CraftingMenu o) {
        for (int i = 0; i <= gridSize(); i++) if (!equal(this.slots[i], o.slots[i])) return false;
        return true;
    }

    static boolean equal(final Stack a, final Stack b) {
        return a == null ? b == null : a.same(b) && a.count() == b.count();
    }

    /** The server drops what is in the grid and on the cursor. */
    void closed() {
        if (this.kind != Kind.FURNACE) for (int i = 0; i <= gridSize(); i++) this.slots[i] = null;
        this.cursor = null;
    }

    // ------------------------------------------------------------------ clicks

    /** Does a click; returns the item the server says was clicked (what the client has to claim). */
    Stack click(final int slot, final int button, final int mode) {
        if ((slot < 0 && slot != OUTSIDE) || slot >= this.slots.length) return null;
        final Stack[] before = Arrays.copyOf(this.slots, gridSize() + 1);
        final Stack clicked = clicked(slot, button, mode);
        boolean changed = false;
        for (int i = 1; i <= gridSize(); i++) changed |= !equal(before[i], this.slots[i]);
        if (changed) result();
        return clicked;
    }

    private Stack clicked(final int slot, final int button, final int mode) {
        if (mode == 5) {
            drag(slot, button);
            return null;
        }
        if (this.drag != 0) { // a click cuts a drag off, and does nothing else
            endDrag();
            return null;
        }
        if ((mode == 0 || mode == 1) && (button == 0 || button == 1)) {
            if (slot == OUTSIDE) {
                if (this.cursor != null) this.cursor = this.cursor.count(button == 0 ? 0 : this.cursor.count() - 1);
                return null;
            }
            return mode == 0 ? pickUp(slot, button) : quickMove(slot);
        }
        if (slot == OUTSIDE) return null;
        final Stack item = this.slots[slot];
        switch (mode) {
            case 2 -> {
                if (button >= 0 && button < 9) swap(slot, this.slots.length - 9 + button);
            }
            case 3 -> {
                if (this.cursor == null && item != null) this.sure = false; // creative only
            }
            case 4 -> {
                if (this.cursor != null || item == null) return null;
                if (slot == this.kind.result) this.sure = false;
                else this.slots[slot] = item.count(button == 0 ? item.count() - 1 : 0);
            }
            case 6 -> {
                // The server sends the changed slots by itself in the middle of this one: let it send everything.
                if (this.cursor != null && item == null) this.sure = false;
            }
            default -> {
            }
        }
        return null;
    }

    private Stack pickUp(final int slot, final int button) {
        final Stack item = this.slots[slot], held = this.cursor;
        if (slot == this.kind.result) {
            if (item == null) return null;
            if (held == null && button == 1 && this.kind == Kind.FURNACE) { // half of it, as with other slots
                this.cursor = item.count((item.count() + 1) / 2);
                this.slots[slot] = item.count(item.count() / 2);
                return item;
            }
            if (held == null) this.cursor = item;
            else if (stacks(item, held) && held.max() > 1 && item.count() + held.count() <= held.max()) this.cursor = held.count(held.count() + item.count());
            else return item;
            take(item);
            return item;
        }
        if (item == null) {
            if (held != null && fits(slot, held)) {
                final int n = Math.min(button == 0 ? held.count() : 1, slotMax(slot));
                this.slots[slot] = held.count(n);
                this.cursor = held.count(held.count() - n);
            }
        } else if (button == 1 && combines(item, held)) {
            this.sure = false; // dyes or repairs it
        } else if (held == null) {
            final int n = button == 0 ? item.count() : (item.count() + 1) / 2;
            this.cursor = item.count(n);
            this.slots[slot] = item.count(item.count() - n);
        } else if (fits(slot, held)) {
            if (!item.same(held)) {
                if (held.count() <= slotMax(slot)) {
                    this.slots[slot] = held;
                    this.cursor = item;
                }
            } else {
                final int n = Math.min(button == 0 ? held.count() : 1, Math.min(slotMax(slot), held.max()) - item.count());
                if (n < 0) {
                    this.sure = false;
                } else {
                    this.slots[slot] = item.count(item.count() + n);
                    this.cursor = held.count(held.count() - n);
                }
            }
        } else if (stacks(item, held) && held.max() > 1 && item.count() + held.count() <= held.max()) {
            this.cursor = held.count(held.count() + item.count());
            this.slots[slot] = null;
        }
        return item;
    }

    /** The result was taken: one of everything in the grid is used. */
    private void take(final Stack result) {
        this.slots[this.kind.result] = null;
        if (result.id() == 358) this.sure = false; // the server gives a map its number
        for (int i = 1; i <= gridSize(); i++) {
            final Stack s = this.slots[i];
            if (s == null) continue;
            if (s.id() == 326 || s.id() == 327 || s.id() == 335) this.sure = false; // the empty bucket goes somewhere
            this.slots[i] = s.count(s.count() - 1);
        }
    }

    private Stack quickMove(final int slot) {
        final Stack clicked = this.slots[slot];
        if (clicked == null) return null;
        if (slot == 0 || this.kind == Kind.FURNACE) {
            this.sure = false; // the result: as often as possible
            return null;
        }
        boolean moved = false;
        while (this.slots[slot] != null && moveOnce(slot)) moved = true;
        return moved ? clicked : null;
    }

    private boolean moveOnce(final int slot) {
        final int first = first(), hotbar = this.slots.length - 9, end = this.slots.length;
        final Stack item = this.slots[slot];
        if (slot >= first && this.inventory && armor(item.id()) && this.slots[5 + (item.id() - 298) % 4] == null) {
            final int to = 5 + (item.id() - 298) % 4;
            return move(slot, to, to + 1);
        }
        if (slot >= hotbar) return move(slot, first, hotbar);
        if (slot >= first) return move(slot, hotbar, end);
        return move(slot, first, end);
    }

    private boolean move(final int slot, final int from, final int to) {
        Stack item = this.slots[slot];
        final int start = item.count();
        if (item.max() > 1) {
            for (int i = from; i < to && item != null; i++) {
                final Stack target = this.slots[i];
                if (target == null || !stacks(item, target) || target.count() >= item.max()) continue;
                final int n = Math.min(item.count(), item.max() - target.count());
                this.slots[i] = target.count(target.count() + n);
                item = item.count(item.count() - n);
            }
        }
        for (int i = from; i < to && item != null; i++) {
            if (this.slots[i] != null) continue;
            this.slots[i] = item;
            item = null;
        }
        this.slots[slot] = item;
        return item == null || item.count() != start;
    }

    private void swap(final int slot, final int hotbar) {
        final Stack item = this.slots[slot], current = this.slots[hotbar];
        if (slot == this.kind.result) {
            if (item != null) this.sure = false;
            return;
        }
        if (item == null) {
            if (current != null && fits(slot, current)) {
                this.slots[hotbar] = null;
                this.slots[slot] = current;
            }
            return;
        }
        if (current == null || (slot >= (this.inventory ? 5 : first()) && fits(slot, current))) {
            this.slots[hotbar] = item;
            if (slot != hotbar) this.slots[slot] = current;
        } else {
            this.sure = false; // the hotbar item goes to a free slot, if there is one
        }
    }

    private void drag(final int slot, final int button) {
        final int expected = this.drag, now = button & 3;
        this.drag = now;
        if (((expected != 1 || now != 2) && expected != now) || this.cursor == null || now == 3) {
            endDrag();
        } else if (now == 0) {
            this.dragType = button >> 2 & 3;
            this.dragSlots = List.of();
            this.drag = this.dragType <= 1 ? 1 : 0;
        } else if (now == 1) {
            if (slot != OUTSIDE && canDrag(slot) && this.cursor.count() > this.dragSlots.size() && !this.dragSlots.contains(slot)) {
                final List<Integer> more = new ArrayList<>(this.dragSlots); // copies of this menu share the list
                more.add(slot);
                this.dragSlots = more;
            }
        } else {
            final Stack held = this.cursor;
            int left = held.count();
            for (int s : this.dragSlots) {
                if (!canDrag(s) || held.count() < this.dragSlots.size()) continue;
                final int have = this.slots[s] == null ? 0 : this.slots[s].count();
                final int n = Math.min(have + (this.dragType == 0 ? held.count() / this.dragSlots.size() : 1), Math.min(held.max(), slotMax(s)));
                left -= n - have;
                this.slots[s] = held.count(n);
            }
            this.cursor = held.count(left);
            endDrag();
        }
    }

    private void endDrag() {
        this.drag = 0;
        this.dragSlots = List.of();
    }

    private boolean canDrag(final int slot) {
        final Stack s = this.slots[slot];
        return slot != this.kind.result && fits(slot, this.cursor) && (s == null || s.same(this.cursor) && s.count() <= this.cursor.max());
    }

    private boolean armorSlot(final int slot) {
        return this.inventory && slot >= 5 && slot <= 8;
    }

    private int slotMax(final int slot) {
        return armorSlot(slot) ? 1 : 64;
    }

    private boolean fits(final int slot, final Stack s) {
        if (!armorSlot(slot)) return true;
        if (armor(s.id())) return 5 + (s.id() - 298) % 4 == slot;
        return slot == 5 && (s.id() == 86 || s.id() == 397); // pumpkin, head
    }

    private boolean combines(final Stack a, final Stack b) {
        if (!this.inventory || b == null) return false;
        if (a.id() >= 298 && a.id() <= 301) return b.id() == 351; // leather armor and dye
        return !armor(a.id()) && a.id() == b.id() && a.count() == 1 && b.count() == 1 && wears(a.id()) && (a.damage() > 0 || b.damage() > 0)
                && a.plain() && b.plain();
    }

    /** Merging two stacks by shift clicks or from the result; items that are not told apart by their data stay a question. */
    private boolean stacks(final Stack a, final Stack b) {
        if (a.id() != b.id() || !Arrays.equals(a.rest(), b.rest())) return false;
        if (a.damage() == b.damage()) return true;
        if (a.max() > 1 && a.id() >= 256 && a.id() != 263 && a.id() != 322 && a.id() != 351 && a.id() != 358 && a.id() != 383 && a.id() != 397) this.sure = false;
        return false;
    }

    static boolean armor(final int id) {
        return id >= 298 && id <= 317;
    }

    /** Items that wear out: tools, weapons, armor. */
    static boolean wears(final int id) {
        return id >= 256 && id <= 259 || id == 261 || id >= 267 && id <= 279 || id >= 283 && id <= 286 || id >= 290 && id <= 294 || armor(id)
                || id == 346 || id == 359 || id == 398;
    }

    // ------------------------------------------------------------------ the result

    private void result() {
        this.slots[0] = null;
        Stack a = null, b = null;
        int count = 0;
        for (int i = 1; i <= gridSize(); i++) {
            final Stack s = this.slots[i];
            if (s == null) continue;
            if (count++ == 0) a = s;
            else b = s;
        }
        if (count == 0) return;
        if (count == 2 && a.id() == b.id() && a.count() == 1 && b.count() == 1 && wears(a.id())) {
            this.sure = false; // repairs it
            return;
        }
        try {
            for (Known k : known()) {
                final int match = k.matches(this.slots, this.inventory ? 2 : 3);
                if (match == 0) continue;
                if (match < 0) { // a kind of item the list does not have (a worn fishing rod, ...)
                    this.sure = false;
                    return;
                }
                this.slots[0] = k.result;
                if (k.result.id() == 398) for (int i = 1; i <= gridSize(); i++) if (this.slots[i] != null && !this.slots[i].plain()) this.sure = false; // keeps the enchantments
                return;
            }
        } catch (IOException e) {
            this.sure = false;
        }
    }

    private static List<Known> known;
    /** Ingredients that some recipe wants with certain data. */
    private static final Set<Integer> byData = new HashSet<>();

    private static synchronized List<Known> known() throws IOException {
        if (known != null) return known;
        final List<Known> list = new ArrayList<>();
        for (RecipeBook.Recipe r : RecipeBook.recipes()) {
            if (r.type().equals("smelting")) continue;
            final int[][] items = new int[r.slots().size()][];
            for (int i = 0; i < items.length; i++) {
                if (r.slots().get(i).equals("-")) continue;
                final String[] any = r.slots().get(i).split(",");
                items[i] = new int[any.length];
                for (int k = 0; k < any.length; k++) items[i][k] = number(any[k]);
                if (any.length == 1 && (items[i][0] & 0xFFFF) != 0) byData.add(items[i][0] >> 16);
            }
            final int result = number(r.result());
            list.add(new Known(r.width(), r.height(), items, new Stack(result >> 16, r.count(), result & 0xFFFF, new byte[]{-1, -1})));
        }
        return known = list;
    }

    private static int number(final String idAndData) {
        final int colon = idAndData.indexOf(':');
        return Integer.parseInt(idAndData.substring(0, colon)) << 16 | Integer.parseInt(idAndData.substring(colon + 1));
    }

    /** A recipe; items: what each slot takes (id << 16 | data), null = nothing. Width 0: shapeless. */
    private record Known(int width, int height, int[][] items, Stack result) {

        /** 1 = yes, 0 = no, -1 = the ids fit but not the data. */
        int matches(final Stack[] slots, final int size) {
            if (this.width == 0) return shapeless(slots, size);
            int best = 0;
            for (int x = 0; x <= 3 - this.width; x++) {
                for (int y = 0; y <= 3 - this.height; y++) {
                    for (int flip = 0; flip < 2; flip++) {
                        final int m = shaped(slots, size, x, y, flip == 0);
                        if (m == 1) return 1;
                        if (m != 0) best = m;
                    }
                }
            }
            return best;
        }

        private int shaped(final Stack[] slots, final int size, final int xo, final int yo, final boolean flip) {
            int match = 1;
            for (int x = 0; x < 3; x++) {
                for (int y = 0; y < 3; y++) {
                    final int xs = x - xo, ys = y - yo;
                    final int[] want = xs < 0 || ys < 0 || xs >= this.width || ys >= this.height ? null
                            : this.items[(flip ? this.width - xs - 1 : xs) + ys * this.width];
                    final Stack have = x < size && y < size ? slots[1 + x + y * size] : null;
                    if (want == null != (have == null)) return 0;
                    if (want == null) continue;
                    final int fit = fits(want, have);
                    if (fit == 0) return 0;
                    if (fit < 0) match = -1;
                }
            }
            return match;
        }

        /** As in LCE: an item belongs to the first ingredient it fits, so a recipe with the same one twice (a book) never matches. */
        private int shapeless(final Stack[] slots, final int size) {
            int match = 1, used = 0;
            for (int i = 1; i <= size * size; i++) {
                if (slots[i] == null) continue;
                int fit = 0;
                for (int k = 0; k < this.items.length && fit == 0; k++) {
                    fit = fits(this.items[k], slots[i]);
                    if (fit != 0) used |= 1 << k;
                }
                if (fit == 0) return 0;
                if (fit < 0) match = -1;
            }
            return used == (1 << this.items.length) - 1 ? match : 0;
        }

        private static int fits(final int[] want, final Stack have) {
            if (want[0] >> 16 != have.id()) return 0;
            for (int w : want) if ((w & 0xFFFF) == have.damage()) return 1;
            // other data: dyes, wool and glass are different things, the rest may be any of its kind (a worn fishing rod)
            return want.length == 1 && byData.contains(have.id()) ? 0 : -1;
        }
    }
}
