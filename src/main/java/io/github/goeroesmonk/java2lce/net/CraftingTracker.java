package io.github.goeroesmonk.java2lce.net;

import io.github.goeroesmonk.java2lce.net.RecipePlacer.Stack;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import net.raphimc.viaproxy.util.logging.Logger;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Keeps track of the inventory window and the crafting table, so crafting does not have to wait for the server.
 * <p>
 * An LCE server answers a click with "right" or "wrong", depending on the item the client says it clicked. "Right": it sends
 * nothing else, also not the crafting result (LCE clients work that out themselves). "Wrong": it sends the whole window and
 * ignores all clicks until the client confirmed that. 1.17+ clients do not even send the clicked item. So this works out what
 * a click does ({@link CraftingMenu}), claims the right item and shows the result to the client. When it does not know, it
 * claims a wrong item on purpose and the server sends the window.
 * <p>
 * {@code base} is what the server has confirmed; the clicks it has not answered yet are done again on a copy of that.
 * All on the event loop of the connection.
 */
final class CraftingTracker {

    /** Never the clicked item. */
    static final Stack WRONG = new Stack(1, 1, 99, new byte[]{-1, -1});

    static java.util.function.LongSupplier clock = System::currentTimeMillis;

    private static final int CLICK = 0, CONFIRM = 1, CLOSE = 2;
    private static final long NO_ANSWER_MS = 3000, SETTLED_MS = 400;
    /** Java allows other stack sizes than LCE: spawn eggs, cakes, doors. The client may do something else with these. */
    private static boolean otherSize(final Stack s) {
        return s != null && (s.id() == 383 || s.id() == 354 || s.id() == 324 || s.id() == 330);
    }

    private record Sent(int type, int slot, int button, int mode, int uid, Stack claim, long time) {
    }

    private static final class Window {
        final int id;
        CraftingMenu base;
        boolean known;
        /** The server refused a click and ignores the next ones until the client confirmed it. */
        boolean ignoring;
        int refusedUid;
        /** The refused click was answered, its window is on the way. */
        boolean waiting;
        final ArrayDeque<Sent> sent = new ArrayDeque<>();

        Window(final int id, final CraftingMenu.Kind kind) {
            this.id = id;
            this.base = new CraftingMenu(kind);
            this.base.sure = false;
        }

        /** After an event at the head of the list nothing of before it is on the way any more. */
        void settle() {
            for (Sent s; (s = this.sent.peek()) != null; this.sent.poll()) {
                if (s.type == CONFIRM) {
                    if (this.ignoring && s.uid == this.refusedUid) this.ignoring = false;
                } else if (s.type == CLOSE) {
                    this.base.closed();
                } else if (!this.ignoring) {
                    return;
                }
            }
        }

        boolean clicksOnTheWay() {
            for (Sent s : this.sent) if (s.type == CLICK) return true;
            return false;
        }
    }

    /** What the window will be once the server did everything that is on the way. */
    record Prediction(CraftingMenu menu, boolean ignoring) {
        boolean usable() {
            return this.menu.sure && !this.ignoring;
        }
    }

    private final ByteBufAllocator alloc;
    private final Consumer<ByteBuf> toClient, toServer;
    private final java.util.concurrent.ScheduledExecutorService executor;
    private final PlayerItems items;
    private final boolean debug;
    /** A recipe may be waiting for a window. */
    Runnable ready = () -> {
    };

    private final Window inventory = new Window(0, CraftingMenu.Kind.INVENTORY);
    /** The open crafting table or furnace. */
    private Window table;
    /** The open window: 0 = the inventory. */
    private int open;

    // what the client has to be shown: 1 = the result, 2 = the window
    private int show;
    private boolean showing;
    private long windowShown, resultShown;
    /** The server sent a window that is closed already, its cursor comes next. */
    private boolean closedWindow;
    private int checkUid = 24000, checks;

    CraftingTracker(final ByteBufAllocator alloc, final Consumer<ByteBuf> toClient, final Consumer<ByteBuf> toServer,
                    final java.util.concurrent.ScheduledExecutorService executor, final PlayerItems items, final boolean debug) {
        this.alloc = alloc;
        this.toClient = toClient;
        this.toServer = toServer;
        this.executor = executor;
        this.items = items;
        this.debug = debug;
    }

    private Window window(final int id) {
        if (id != this.open) return null;
        return id == 0 ? this.inventory : this.table;
    }

    // ------------------------------------------------------------------ from the server

    /** kind: null for other windows. */
    void opened(final int id, final CraftingMenu.Kind kind) {
        this.open = id;
        this.table = kind == null ? null : new Window(id, kind);
    }

    /** A new player: everything is new. */
    void respawned() {
        this.open = 0;
        this.table = null;
        forget(this.inventory);
    }

    void closedByServer() {
        if (this.open == 0) return;
        this.open = 0;
        this.table = null;
        this.inventory.base.cursor = null;
    }

    private static void forget(final Window w) {
        w.known = false;
        w.ignoring = w.waiting = false;
        w.sent.clear();
        w.base = new CraftingMenu(w.base.kind);
        w.base.sure = false;
    }

    /** The player changed its inventory in the creative menu. */
    void creative() {
        this.inventory.known = this.inventory.base.sure = false;
    }

    /** False when the client must not get it: the cursor of a window it closed already. */
    boolean serverSlot(final int id, final int slot, final ByteBuf in) {
        if (id == -1) {
            if (this.closedWindow) {
                this.closedWindow = false;
                return false;
            }
            final Window w = window(this.open);
            if (w == null) return true;
            w.base.cursor = read(in);
            if (w.waiting) windowDone(w);
            return true;
        }
        final Window w = id == 0 ? this.inventory : window(id);
        if (w != null && slot >= 0 && slot < w.base.slots.length) {
            w.base.slots[slot] = read(in);
            if (w.id == this.open) {
                this.windowShown = clock.getAsLong();
                if (w.clicksOnTheWay()) show(2); // from before these clicks, the client did them already
            }
        }
        return true;
    }

    /** The whole window; the cursor comes right after it. */
    void serverWindow(final int id, final int count, final ByteBuf in) {
        this.closedWindow = id != 0 && id != this.open;
        final Window w = id == 0 ? this.inventory : window(id);
        if (w == null || count != w.base.slots.length) return;
        for (int i = 0; i < count; i++) w.base.slots[i] = read(in);
        w.waiting = true;
        this.windowShown = clock.getAsLong();
    }

    private void windowDone(final Window w) {
        w.waiting = false;
        w.known = w.base.sure = true;
        for (Sent s : w.sent) if (s.type != CONFIRM) show(2); // the client did more since then
        if (w.ignoring && own(w.refusedUid)) { // the client does not know of this click
            this.toServer.accept(this.alloc.buffer(5).writeByte(0x6A).writeByte(w.id).writeShort(w.refusedUid).writeByte(1));
        }
        w.settle();
        if (w.id == 0) toItems(w);
        this.executor.execute(this.ready);
    }

    /** The server's answer to a click. */
    void answer(final int id, final int uid, final boolean accepted) {
        final Window w = window(id);
        if (w == null) return;
        w.settle();
        final Sent s = w.sent.poll();
        if (s == null) return;
        if (accepted) {
            w.base.click(s.slot, s.button, s.mode);
            if (!w.base.sure) w.known = false;
            w.settle();
            if (this.show != 0 && !w.clicksOnTheWay()) flushSoon();
        } else {
            if (this.debug && s.claim != WRONG) {
                Logger.LOGGER.info("[LCE] Click refused: window " + id + " slot " + s.slot + " button " + s.button + " mode " + s.mode + ", claimed " + text(s.claim));
            }
            w.base.click(s.slot, s.button, s.mode); // the items come with the window, but it may have ended a drag
            w.known = false;
            w.ignoring = true;
            w.refusedUid = uid;
        }
    }

    // ------------------------------------------------------------------ from the client

    /** What to claim for a click of the client; null: leave what it says (claims nothing for "no item"). */
    record Claim(Stack item) {
    }

    Claim claim(final int id, final int slot, final int button, final int mode) {
        final Window w = window(id);
        if (w == null) return null;
        final Sent oldest = w.sent.peek();
        if (oldest != null && clock.getAsLong() - oldest.time > NO_ANSWER_MS) forget(w);
        final Prediction p = predict(w);
        final boolean overGrid = w.base.kind == CraftingMenu.Kind.FURNACE || w.base.inGrid(slot) || mode == 6 || (mode == 5 && (button & 3) == 2 && p.menu.dragOverGrid());
        final boolean dragPart = mode == 5 && (button & 3) != 2;
        if (p.ignoring) {
            show(2); // the server will not do this one: back to what it has
            return new Claim(null);
        }
        if (dragPart) return new Claim(null); // the server never says anything was clicked
        if (!p.menu.sure) return overGrid || mode == 5 ? new Claim(WRONG) : null;
        final CraftingMenu after = p.menu.copy();
        final Stack clicked = after.click(slot, button, mode);
        if (!after.sure) return overGrid ? new Claim(WRONG) : null;
        // 1.17+ clients put shift clicked items into the grid first, LCE does not
        final boolean other = mode == 1 || mode == 2 || mode == 5 || slot == 0 || otherSize(p.menu.cursor) || otherSize(clicked)
                || clock.getAsLong() - this.windowShown < 250; // it may have come after this click
        if (other) show(2);
        else if (!after.sameGrid(p.menu)) show(1);
        return new Claim(clicked);
    }

    /** Every packet to the server comes by here, in order. */
    void sent(final ByteBuf packet) {
        final int r = packet.readerIndex(), type = packet.getUnsignedByte(r);
        if (type == 0x66) {
            final Window w = window(packet.getUnsignedByte(r + 1));
            if (w == null) return;
            final int mode = packet.getByte(r + 7);
            w.sent.add(new Sent(CLICK, packet.getShort(r + 2), packet.getByte(r + 4), mode, packet.getShort(r + 5), read(packet.duplicate().readerIndex(r + 8)), clock.getAsLong()));
            if (!own(packet.getShort(r + 5))) done(w);
        } else if (type == 0x6A) {
            final Window w = window(packet.getUnsignedByte(r + 1));
            if (w == null) return;
            w.sent.add(new Sent(CONFIRM, 0, 0, 0, packet.getShort(r + 2), null, clock.getAsLong()));
            if (!w.waiting) settleIdle(w);
        } else if (type == 0x65) {
            this.show = 0;
            if (clock.getAsLong() - Math.max(this.windowShown, this.resultShown) < 1000) { // it may have come after the client closed its window
                if (this.open == 0) show(2);
                else this.toClient.accept(this.alloc.buffer().writeByte(0x67).writeByte(-1).writeShort(-1).writeShort(-1));
            }
            this.open = 0;
            this.table = null;
            this.inventory.sent.add(new Sent(CLOSE, 0, 0, 0, 0, null, clock.getAsLong()));
            settleIdle(this.inventory);
        }
    }

    /** After the last click of the client, or of a recipe. */
    void done(final int id) {
        final Window w = window(id);
        if (w == null) return;
        done(w);
        final Prediction p = predict(w);
        if (!p.menu.sure && !p.ignoring) askWindow(w);
    }

    private void askWindow(final Window w) {
        if (++this.checkUid >= 24900) this.checkUid = 24000;
        this.toServer.accept(ask(w.id, this.checkUid));
    }

    private void done(final Window w) {
        if (w.id == 0) toItems(w);
        if (w.base.kind != CraftingMenu.Kind.FURNACE) check(w);
    }

    /** With no click on the way, the rest of the list is done. */
    private void settleIdle(final Window w) {
        if (w.ignoring || !w.clicksOnTheWay()) w.settle();
        if (this.show != 0) flushSoon();
        this.executor.execute(this.ready); // later: packets of the client may still be on the way out
    }

    private Prediction predict(final Window w) {
        final CraftingMenu m = w.base.copy();
        if (!w.known) m.sure = false;
        boolean ignoring = w.ignoring;
        int refused = w.refusedUid;
        for (Sent s : w.sent) {
            switch (s.type) {
                case CONFIRM -> {
                    if (ignoring && s.uid == refused) ignoring = false;
                }
                case CLOSE -> m.closed();
                default -> {
                    if (ignoring) continue;
                    final Stack clicked = m.click(s.slot, s.button, s.mode);
                    if (WRONG.same(s.claim) || (m.sure && !CraftingMenu.equal(clicked, s.claim))) {
                        ignoring = true;
                        refused = s.uid;
                    }
                }
            }
        }
        return new Prediction(m, ignoring);
    }

    Prediction predict(final int id) {
        final Window w = window(id);
        return w == null ? null : predict(w);
    }

    // ------------------------------------------------------------------ to the client

    void show(final int what) {
        this.show = Math.max(this.show, what);
        flushSoon();
    }

    private void flushSoon() {
        if (this.showing) return;
        this.showing = true;
        this.executor.execute(this::flush); // after the click went to the server
    }

    private void flush() {
        this.showing = false;
        final Window w = window(this.open);
        if (w == null || this.show == 0) return;
        final Prediction p = predict(w);
        if (!p.usable()) { // the server's window or the confirmation is still to come
            // or a change by the server made a click unclear that was sent already
            if (!p.menu.sure && !p.ignoring && !w.waiting && !w.clicksOnTheWay()) askWindow(w);
            return;
        }
        final int what = this.show;
        if (p.menu.dragging()) return; // the end of the drag shows it
        this.show = 0;
        if (what == 1) {
            final ByteBuf b = this.alloc.buffer().writeByte(0x67).writeByte(w.id).writeShort(0);
            writeJava(p.menu.slots[0], b);
            this.toClient.accept(b);
            this.resultShown = clock.getAsLong();
            return;
        }
        final ByteBuf b = this.alloc.buffer().writeByte(0x68).writeByte(w.id).writeShort(p.menu.slots.length);
        for (Stack s : p.menu.slots) writeJava(s, b);
        this.toClient.accept(b);
        final ByteBuf c = this.alloc.buffer().writeByte(0x67).writeByte(-1).writeShort(-1);
        writeJava(p.menu.cursor, c);
        this.toClient.accept(c);
        this.windowShown = clock.getAsLong();
    }

    /** Items in the grid but no recipe that the plugin knows: ask the server once the player is done. */
    private void check(final Window w) {
        final int number = ++this.checks;
        this.executor.schedule(() -> {
            if (number != this.checks || window(w.id) != w) return;
            final Prediction p = predict(w);
            if (!p.usable() || p.menu.dragging() || p.menu.gridEmpty() || p.menu.slots[0] != null) return;
            askWindow(w);
        }, SETTLED_MS, TimeUnit.MILLISECONDS);
    }

    /** The end of a drag that never started: nothing happens, and as the claim is wrong the server sends the window. */
    ByteBuf ask(final int window, final int uid) {
        final ByteBuf b = this.alloc.buffer(16).writeByte(0x66).writeByte(window).writeShort(CraftingMenu.OUTSIDE).writeByte(2).writeShort(uid).writeByte(5);
        write(WRONG, b);
        return b;
    }

    /** A click of {@link #check} or {@link RecipePlacer}: the client does not know it. */
    static boolean own(final int uid) {
        return uid >= 24000 && uid <= 32000;
    }

    private void toItems(final Window w) {
        final Prediction p = predict(w);
        if (this.items == null || !p.usable()) return;
        final ByteBuf b = this.alloc.buffer();
        try {
            for (Stack s : p.menu.slots) write(s, b);
            this.items.serverWindow(0, p.menu.slots.length, b);
            b.clear();
            write(p.menu.cursor, b);
            this.items.serverSlot(-1, -1, b);
        } finally {
            b.release();
        }
    }

    // ------------------------------------------------------------------ items

    static Stack read(final ByteBuf in) {
        final int id = in.readShort();
        if (id < 0) return null;
        final int count = in.readByte(), damage = in.readShort(), length = in.getShort(in.readerIndex());
        final byte[] rest = new byte[2 + Math.max(length, 0)];
        in.readBytes(rest);
        return new Stack(id, count, damage, rest);
    }

    static void write(final Stack s, final ByteBuf out) {
        if (s == null) out.writeShort(-1);
        else out.writeShort(s.id()).writeByte(s.count()).writeShort(s.damage()).writeBytes(s.rest());
    }

    private void writeJava(final Stack s, final ByteBuf out) {
        final ByteBuf b = this.alloc.buffer();
        try {
            write(s, b);
            Types.itemLceToJava(b, out);
        } finally {
            b.release();
        }
    }

    private static String text(final Stack s) {
        return s == null ? "nothing" : s.count() + "x " + s.id() + ":" + s.damage();
    }
}
