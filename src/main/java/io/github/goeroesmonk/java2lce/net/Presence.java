package io.github.goeroesmonk.java2lce.net;

import io.github.goeroesmonk.java2lce.LceMessages;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Join / leave messages made by the plugin. LCE servers can turn the join / leave chat off, but they send every player's
 * PlayerInfo (small id + entity id, no name) once every 10 seconds (PlayerList::tick): a new small id is a join, one
 * that stops coming is a leave. Names come from player spawns.
 * <p>
 * It also keeps the tab list: every player the server reports stays in it (named "Player N" until the player was near
 * once, like on LCE), not only the players near us.
 */
final class Presence {

    private static final long FIRST_CYCLE_MS = 12_000; // small ids in the first cycle are players who were already there
    private static final long LEAVE_MS = 15_000;       // not seen for this long while the others are seen: left
    private static final long LEAVE_ALONE_MS = 25_000; // not seen for this long at all: left (nobody else to compare with)
    private static final long NAME_WAIT_MS = 10_000;   // wait this long for the name of a joining player
    private static final long FORK_LEAVE_MS = 60_000;  // fork server: a player it never named, not seen this long: left
    private static final long ANNOUNCED_MS = 30_000;   // the server's own join / leave chat counts this long

    private static final class Player {
        int smallId;
        int entity = -1;
        long lastSeen;
        String name;
        boolean joinPending;
        long joinAt;
    }

    private final LceMessages messages; // null: no join / leave messages
    private final PlayerSkins tab;      // null: no tab list entries
    private final long start = System.currentTimeMillis();
    private final Map<Integer, String> names = new HashMap<>(); // entity id -> name (also after despawn)
    private final Map<Integer, Player> players = new HashMap<>(); // small id -> player
    int selfSmallId = -1;
    private long lastTick;
    private long lastAny; // when the last PlayerInfo of any player came
    /** The server is a fork server: it sends MC|ForkPLeave when a player leaves, so leaves are not guessed. */
    private boolean fork;
    private final Map<String, Long> serverJoined = new HashMap<>(); // name -> when the server's own join chat came
    private final Map<String, Long> serverLeft = new HashMap<>();   // name -> when the server's own leave chat came

    void forkServer() {
        this.fork = true;
    }

    /** The server's own join (joined true) or leave chat for this name: no second message from the plugin. */
    void serverChat(final String name, final boolean joined) {
        if (name == null || name.isEmpty()) return;
        (joined ? this.serverJoined : this.serverLeft).put(name.toLowerCase(java.util.Locale.ROOT), System.currentTimeMillis());
    }

    private static boolean recent(final Map<String, Long> map, final String name, final long now) {
        if (name == null) return false;
        map.values().removeIf(t -> now - t > ANNOUNCED_MS);
        return map.containsKey(name.toLowerCase(java.util.Locale.ROOT));
    }

    /** MC|ForkPLeave: this player left the server. */
    void left(final String name, final java.util.function.Consumer<String> out) {
        this.fork = true;
        final long now = System.currentTimeMillis();
        for (Iterator<Player> it = this.players.values().iterator(); it.hasNext(); ) {
            final Player p = it.next();
            if (p.name == null || !p.name.equalsIgnoreCase(name)) continue;
            it.remove();
            forget(p);
            if (this.tab != null) this.tab.unlisted(p.smallId);
            if (!p.joinPending && !recent(this.serverLeft, name, now)) add(out, msg("leave", p.name));
            return;
        }
    }

    Presence(final LceMessages messages, final PlayerSkins tab) {
        this.messages = messages;
        this.tab = tab;
    }

    void spawned(final int entity, final String name) {
        this.names.put(entity, name);
        for (Player p : this.players.values()) {
            if (p.entity == entity && !name.equals(p.name)) {
                p.name = name;
                list(p);
            }
        }
    }

    /** PlayerInfo (0xC9). */
    void info(final int smallId, final int entity) {
        if (smallId == this.selfSmallId) return;
        final long now = System.currentTimeMillis();
        Player p = this.players.get(smallId);
        final boolean added = p == null;
        if (added) {
            p = new Player();
            p.smallId = smallId;
            this.players.put(smallId, p);
            if (now - this.start > FIRST_CYCLE_MS) {
                p.joinPending = true;
                p.joinAt = now;
            }
        }
        p.lastSeen = now;
        this.lastAny = now;
        if (entity >= 0 && entity != p.entity) {
            forget(p); // the server may give the old id to another player
            p.entity = entity;
            final String name = this.names.get(entity);
            if (name != null && !name.equals(p.name)) {
                p.name = name;
                if (!added) list(p);
            }
        }
        if (added) list(p);
    }

    private void forget(final Player p) {
        if (p.name != null) this.names.remove(p.entity, p.name);
    }

    private void list(final Player p) {
        if (this.tab != null) this.tab.listed(p.smallId, p.name);
    }


    /** Called with every server packet: the messages to show now. */
    void tick(final java.util.function.Consumer<String> out) {
        final long now = System.currentTimeMillis();
        final long before = this.lastTick;
        this.lastTick = now;
        if (this.players.isEmpty()) return;
        // the connection stalled (no packet at all for a while): the time did not count, nobody left because of it
        if (before != 0 && now - before > 3000) {
            final long gap = now - before;
            this.lastAny += gap;
            for (Player p : this.players.values()) p.lastSeen += gap;
        }
        for (Iterator<Player> it = this.players.values().iterator(); it.hasNext(); ) {
            final Player p = it.next();
            if (p.joinPending && (p.name != null || now - p.joinAt > NAME_WAIT_MS)) {
                p.joinPending = false;
                if (!recent(this.serverJoined, p.name, now)) {
                    add(out, p.name == null ? msg("join-unknown", null) : msg("join", p.name));
                }
            }
            if (this.fork) {
                // the server says who left (left()); only a player it never named can be lost without a word
                if (p.name == null && now - p.lastSeen > FORK_LEAVE_MS) {
                    it.remove();
                    if (this.tab != null) this.tab.unlisted(p.smallId);
                }
                continue;
            }
            // the server (or the connection) stalling delays everybody's PlayerInfo: a player left when the others
            // kept coming and his did not
            if (this.lastAny - p.lastSeen > LEAVE_MS || now - p.lastSeen > LEAVE_ALONE_MS) {
                it.remove();
                forget(p);
                if (this.tab != null) this.tab.unlisted(p.smallId);
                if (!p.joinPending && !recent(this.serverLeft, p.name, now)) {
                    add(out, p.name == null ? msg("leave-unknown", null) : msg("leave", p.name));
                }
            }
        }
    }

    private String msg(final String key, final String name) {
        return this.messages == null ? null : this.messages.get(key, name);
    }

    private void add(final java.util.function.Consumer<String> out, final String message) {
        if (this.messages != null && message != null && !message.isEmpty()) out.accept(message);
    }

}
