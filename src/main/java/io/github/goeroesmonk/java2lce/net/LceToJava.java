package io.github.goeroesmonk.java2lce.net;

import io.github.goeroesmonk.java2lce.data.LceSounds;
import io.github.goeroesmonk.java2lce.data.LceText;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Translates one LCE server packet into zero or more Java 1.6.4 server packets.
 * <p>
 * All reads of a packet happen before any state is changed, so a packet that is not complete yet
 * (IndexOutOfBoundsException) can be retried later without side effects.
 */
public final class LceToJava {

    private static final String[] ATTRIBUTES = {
            "generic.maxHealth", "generic.followRange", "generic.knockbackResistance", "generic.movementSpeed",
            "generic.attackDamage", "horse.jumpStrength", "zombie.spawnReinforcements"
    };

    /**
     * The UUIDs of Java's attribute modifiers, by LCE's ids. They have to be the real ones: a Java client that stops
     * sprinting takes its own sprint modifier away, one with another UUID stayed (too fast until the server answered).
     */
    static final UUID[] MODIFIERS = {
            null,                                                    // anonymous
            UUID.fromString("CB3F55D3-645C-4F38-A497-9C13A33DB5CF"), // item damage
            UUID.fromString("E199AD21-BA8A-4C53-8D13-6182D5C69D3A"), // fleeing
            UUID.fromString("662A6B8D-DA3E-4C1C-8813-96EA6097278D"), // sprinting
            UUID.fromString("020E0DFB-87AE-4653-9556-831010E291A0"), // angry enderman
            UUID.fromString("49455A49-7EC5-45BA-B886-3B90B23A1718"), // angry zombie pigman
            UUID.fromString("5CD17E52-A79A-43D3-A529-90FDE04B181E"), // drinking witch
            UUID.fromString("B9766B59-9566-4402-BC1F-2EE2A276D836"), // baby zombie
            UUID.fromString("648D7064-6A60-4F59-8ABE-C2C23A6DD7A9"), // strength
            UUID.fromString("5D6F0BA2-1186-46AC-B896-C61C5CEE99CC"), // health boost
            UUID.fromString("91AEAA56-376B-4498-935B-2F7F68070635"), // speed
            UUID.fromString("7107DE5E-7CE8-4030-940E-514C1F160890"), // slowness
            UUID.fromString("22653B89-116E-49DC-9B6B-9971489B5BE5"), // weakness
    };

    private static final String[] CONTAINER_TITLES = {
            "container.chest", "container.crafting", "container.furnace", "container.dispenser", "container.enchant",
            "container.brewing", "entity.Villager.name", "container.beacon", "container.repair", "container.hopper",
            "container.dropper", "", "container.crafting", "container.chest", "container.chestDouble", "container.enderchest",
            "container.minecart", "container.hopper"
    };

    private final ByteBufAllocator alloc;
    private final boolean debug;
    private final Map<Integer, byte[]> rotations = new HashMap<>();
    /** Server entity ids that were spawned and not removed (to repair 11 bit ids). */
    private final java.util.Set<Integer> spawned = new java.util.HashSet<>();
    private final java.util.Set<Integer> bats = new java.util.HashSet<>();
    /** Locator bar for 1.21.6+ clients, null when off. */
    Locator locator;
    /** Tab list entries (with the skins) of the players. */
    PlayerSkins skins;
    /** Show the skins of LCE players (see LceSkins). */
    boolean lceSkins;
    /** Join / leave messages, null when off. */
    Presence presence;
    /** The server sent MC|ForkHello: it tells every client who left (MC|ForkPLeave), and their clients show it. */
    boolean forkServer;
    /** Id of the open crafting table window, -1 if none. */
    int craftingWindow = -1;
    /** World border and the sea outside the world, null when off. */
    WorldEdge edge;
    /** The items of the player, for what newer clients leave to the server. */
    PlayerItems items;
    /** Sounds of newer clients. */
    ClientSounds sounds;
    /** Recipe book clicks. */
    RecipePlacer recipes;
    /** What is in the inventory and the crafting table. */
    CraftingTracker crafting;
    /** 0 survival, 1 creative, 2 adventure. */
    int gameMode;
    /** Our user name (for our own player list entry). */
    String selfName;
    /** Run before / after the translated packets went to ViaLegacy. */
    private final java.util.ArrayDeque<Runnable> before = new java.util.ArrayDeque<>();
    private final java.util.ArrayDeque<Runnable> after = new java.util.ArrayDeque<>();

    private static final int BAT = 65;
    /** ChatPacket::e_ChatActionBar */
    private static final int CHAT_ACTION_BAR = 77;
    /** the server sent a chat message that crashes LCE clients (see {@link LceText#crashesLce}) */
    boolean crashText;

    /** "<name>" in chat, where the server may color the name. */
    private static final java.util.regex.Pattern CHAT_NAME = java.util.regex.Pattern.compile("<([^<>]{1,96})>");

    /** Entity id the Java client has for itself (from Login, never changes). */
    int playerEntityId = -1;
    /** Entity id the LCE server currently uses for us (changes on respawn). */
    int serverEntityId = -1;
    int dimension = 0;

    private static final int ALIAS = 0x40000000;

    /**
     * LCE gives the player a new entity id on respawn, Java can't change its own id. Map server ids to client ids.
     */
    int eid(final int serverId) {
        if (serverId == this.serverEntityId) return this.playerEntityId;
        if (serverId == this.playerEntityId) return serverId | ALIAS; // another entity got our old id
        return serverId;
    }

    /**
     * Client id -> server id.
     */
    int serverEid(final int clientId) {
        if (clientId == this.playerEntityId) return this.serverEntityId;
        if ((clientId & ALIAS) != 0) return clientId & ~ALIAS;
        return clientId;
    }

    public LceToJava(final ByteBufAllocator alloc, final boolean debug) {
        this.alloc = alloc;
        this.debug = debug;
        if (debug) debugOn = true;
    }

    /** The armor bar of 1.9+ clients (an attribute 1.6.4 does not have; ViaLegacy and ViaVersion pass it on). */
    private ByteBuf armorPoints(final int armor) {
        final ByteBuf b = pkt(0x2C);
        b.writeInt(this.playerEntityId);
        b.writeInt(1);
        Types.writeString(b, "generic.armor");
        b.writeDouble(0);
        b.writeShort(1);
        final UUID uuid = UUID.fromString("2AD3F246-FEE1-4E67-B886-69FD380BB150"); // like ViaVersion's Bukkit plugin
        b.writeLong(uuid.getMostSignificantBits());
        b.writeLong(uuid.getLeastSignificantBits());
        b.writeDouble(armor);
        b.writeByte(0);
        return b;
    }

    /** Villager trades: LCE has the uses of each trade in it (1.6.4 does not), and its own item data. */
    static byte[] tradesLceToJava(final ByteBufAllocator alloc, final byte[] data) {
        final ByteBuf in = io.netty.buffer.Unpooled.wrappedBuffer(data);
        final ByteBuf b = alloc.buffer(data.length + 16);
        try {
            b.writeInt(in.readInt()); // window
            final int count = in.readUnsignedByte();
            b.writeByte(count);
            for (int i = 0; i < count; i++) {
                Types.itemLceToJava(in, b); // wants
                Types.itemLceToJava(in, b); // sells
                final boolean second = in.readBoolean();
                b.writeBoolean(second);
                if (second) Types.itemLceToJava(in, b);
                b.writeBoolean(in.readBoolean()); // sold out
                in.skipBytes(4 + 4); // uses, max uses
            }
            final byte[] java = new byte[b.readableBytes()];
            b.readBytes(java);
            return java;
        } finally {
            b.release();
        }
    }

    private static int levelIdxToDimension(final int idx) {
        return idx == 1 ? -1 : (idx == 2 ? 1 : 0);
    }

    private boolean sameLevel(final int levelIdx) {
        return levelIdxToDimension(levelIdx) == this.dimension;
    }

    /** After a teleport: the position the client's moves must have before they go to the server (until tpUntil). */
    double tpX, tpY, tpZ;
    long tpUntil;
    /** true until the chunks around the teleport position are there: the client's moves are not sent to the server */
    boolean tpHold;
    private static final long QUICK_WAIT_MS = 2000;
    /** a small correction: the client's moves are dropped for a moment only (tpUntil) */
    boolean tpQuick;

    /** Sends a packet to the LCE server (set by LceCodec). */
    java.util.function.Consumer<ByteBuf> toServer;

    private ByteBuf pkt(final int id) {
        final ByteBuf b = this.alloc.buffer();
        b.writeByte(id);
        return b;
    }

    /**
     * Pre-built Java Login (0x01) from the LCE Login response.
     */
    public ByteBuf javaLogin(final int entityId, final String levelType, final int gameMode, final int dimension, final int difficulty, final int maxPlayers) {
        this.playerEntityId = entityId;
        this.serverEntityId = entityId;
        this.dimension = dimension;
        this.gameMode = gameMode & 7;
        final ByteBuf b = pkt(0x01);
        b.writeInt(entityId);
        Types.writeString(b, levelType.isEmpty() ? "default" : levelType);
        b.writeByte(gameMode);
        b.writeByte(dimension);
        b.writeByte(difficulty);
        b.writeByte(0);
        b.writeByte(Math.min(maxPlayers & 0xFF, 127));
        return b;
    }

    public static ByteBuf kick(final ByteBufAllocator alloc, final String reason) {
        final ByteBuf b = alloc.buffer();
        b.writeByte(0xFF);
        Types.writeString(b, reason);
        return b;
    }

    public ByteBuf chat(final String text) {
        // 1.6.4 chat is a JSON object; § formatting inside "text" is converted by ViaLegacy
        final com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("text", text);
        final ByteBuf b = pkt(0x03);
        Types.writeString(b, o.toString());
        return b;
    }

    /**
     * @return false if the packet id is unknown (stream can't continue)
     */
    /** Frees the buffers kept between packets (the connection closed). */
    void release() {
        if (this.spawnPosition != null) {
            this.spawnPosition.release();
            this.spawnPosition = null;
        }
        if (this.dismountPosition != null) {
            this.dismountPosition.release();
            this.dismountPosition = null;
        }
    }

    public boolean translate(final int id, final ByteBuf in, final Consumer<ByteBuf> out) throws Exception {
        final List<ByteBuf> list = new ArrayList<>(2);
        try {
            if (!this.translate0(id, in, list)) {
                for (ByteBuf b : list) b.release();
                return false;
            }
        } catch (Exception | Error e) {
            for (ByteBuf b : list) b.release();
            this.before.clear();
            this.after.clear();
            throw e;
        }
        if (this.spawnPosition != null) {
            if (System.currentTimeMillis() - this.spawnAt > SPAWN_CHECK_MS) checkSpawn(list, true);
            else if (this.tpHold) checkSpawn(list, false); // after a teleport the chunks may be there already
        }
        this.lastServerPacket = System.currentTimeMillis();
        debugStatus();
        if (this.presence != null && this.playerEntityId != -1) this.presence.tick(line -> list.add(chat(line)));
        if (this.items != null && this.playerEntityId != -1) {
            final int armor = this.items.takeArmor();
            if (armor >= 0) list.add(armorPoints(armor));
        }
        Runnable r;
        while ((r = this.before.poll()) != null) r.run();
        for (ByteBuf b : list) this.chunkCache.watch(this.dimension, b); // block changes etc. into the kept chunks
        for (ByteBuf b : list) turnPortals(b); // after all of them: a new portal comes as six blocks
        for (ByteBuf b : list) out.accept(b);
        while ((r = this.after.poll()) != null) r.run();
        return true;
    }

    /** The direction of the portal blocks in a block change packet, see {@link ChunkConverter#portalAxis}. */
    private void turnPortals(final ByteBuf b) {
        final int r = b.readerIndex(), id = b.getUnsignedByte(r);
        if (id == 0x35) {
            if (b.getShort(r + 10) == ChunkConverter.PORTAL) b.setByte(r + 12, portalAxis(b.getInt(r + 1), b.getUnsignedByte(r + 5), b.getInt(r + 6)));
        } else if (id == 0x34) {
            final int x = b.getInt(r + 1) << 4, z = b.getInt(r + 5) << 4, count = b.getUnsignedShort(r + 9);
            for (int i = r + 15; i < r + 15 + count * 4; i += 4) {
                final int rec = b.getInt(i);
                if (((rec >>> 4) & 0xFFF) != ChunkConverter.PORTAL) continue;
                b.setInt(i, rec & ~15 | portalAxis(x + (rec >>> 28), (rec >>> 16) & 0xFF, z + ((rec >>> 24) & 15)));
            }
        }
    }

    private int portalAxis(final int x, final int y, final int z) {
        return ChunkConverter.portalAxis(blockId(x - 1, y, z), blockId(x + 1, y, z), blockId(x, y, z - 1), blockId(x, y, z + 1));
    }

    private static final int DRAGON_FIREBALL_SPLASH = 9001; // LCE level event

    private ByteBuf sound(final String name, final int x, final int y, final int z, final float volume, final int pitch) {
        final ByteBuf b = pkt(0x3E);
        Types.writeString(b, name);
        b.writeInt(x);
        b.writeInt(y);
        b.writeInt(z);
        b.writeFloat(volume);
        b.writeByte(pitch);
        return b;
    }

    /** The player clicks a block. */
    void clicked(final int x, final int y, final int z, final int face) {
        if (this.sounds == null || this.items == null || face < 0 || face > 5) return;
        final PlayerItems.Item held = this.items.held(); // 1.9+ clients do not say what they hold
        this.sounds.clicked(x, y, z, face, blockId(x, y, z), held == null || held.empty() ? 0 : held.id());
    }

    private int blockId(final int x, final int y, final int z) {
        final int block = this.chunkCache.blockAt(this.dimension, x, y, z);
        return block < 0 ? -1 : block >> 4;
    }

    private boolean translate0(final int id, final ByteBuf in, final List<ByteBuf> out) throws Exception {
        switch (id) {
            case 0x00 -> { // keep alive
                final ByteBuf b = pkt(0x00);
                b.writeInt(in.readInt());
                out.add(b);
            }
            case 0x01, 0x02 -> { // login / pre-login after the handshake: ignore
                if (id == 0x01) skipLogin(in);
                else skipPreLogin(in);
            }
            case 0x03 -> { // chat
                final int type = in.readShort();
                final int counts = in.readShort();
                final List<String> strings = new ArrayList<>();
                final List<Integer> ints = new ArrayList<>();
                for (int i = 0; i < ((counts >> 4) & 0xF); i++) strings.add(Types.readString(in));
                for (int i = 0; i < (counts & 0xF); i++) ints.add(in.readInt());
                // only free text (chat and action bar) goes through the code that crashes
                if ((type == 0 || type == CHAT_ACTION_BAR) && !strings.isEmpty() && LceText.crashesLce(strings.get(0))) this.crashText = true;
                final String text = LceText.chat(type, strings, ints);
                if (this.presence != null && (type == 7 || type == 8 || type == 9) && !strings.isEmpty()) {
                    this.presence.serverChat(strings.get(0), type == 8); // the server's own left / joined / kicked chat
                }
                if (text != null && !text.isEmpty()) {
                    out.add(chat(text));
                    if (this.skins != null) {
                        final java.util.regex.Matcher m = CHAT_NAME.matcher(text);
                        while (m.find()) {
                            final String colored = m.group(1);
                            final String plain = colored.replaceAll("\u00A7.", "");
                            if (colored.indexOf('\u00A7') >= 0 && plain.matches("[A-Za-z0-9_ ]{1,16}")) {
                                this.after.add(() -> this.skins.coloredName(plain, colored));
                            }
                        }
                    }
                }
            }
            case 0x04 -> copy(in, out, id, "ll");
            case 0x05 -> { // equipment
                final ByteBuf b = pkt(0x05);
                b.writeInt(eid(in.readInt()));
                b.writeShort(in.readShort());
                Types.itemLceToJava(in, b);
                out.add(b);
            }
            case 0x06 -> copy(in, out, id, "iii");
            case 0x07 -> copy(in, out, id, "iib");
            case 0x08 -> { // health (+ LCE damage source byte)
                final float health = in.readFloat();
                final int food = in.readShort();
                final float saturation = in.readFloat();
                in.readByte();
                if (!(health >= 0 && health <= 2048) || food < 0 || food > 1024 || !(saturation >= 0 && saturation <= 1024)) {
                    // garbage: a negative or NaN health would kill us for nothing (as the LCE client, todd-client)
                    garbage("health " + health + ", food " + food + ", saturation " + saturation);
                    return true;
                }
                final ByteBuf b = pkt(0x08);
                b.writeFloat(health);
                b.writeShort(food);
                b.writeFloat(saturation);
                out.add(b);
            }
            case 0x09 -> { // respawn
                final int dim = in.readByte();
                final int gm = in.readByte();
                final int height = in.readShort();
                final String lt = Types.readString(in);
                in.readLong(); // seed
                final int diff = in.readByte();
                in.readBoolean(); // new sea level
                final int newEid = in.readUnsignedShort();
                final int xzSize = in.readShort();
                final int hellScale = in.readUnsignedByte();
                if (dim < -1 || dim > 1 || diff < 0 || diff > 3 || (gm != -1 && ((gm & ~8) < 0 || (gm & ~8) > 3))
                        || height < 0 || height > 1024 || xzSize <= 0 || xzSize > 5120 || hellScale <= 0 || hellScale > 16) {
                    // garbage that looks like a respawn would throw the whole world away (as the LCE client, todd-client)
                    garbage("respawn (dimension " + dim + ", difficulty " + diff + ", game mode " + gm + ", height " + height + ", size " + xzSize + ")");
                    return true;
                }
                this.dimension = dim;
                if (gm != -1) this.gameMode = gm & 7; // + 8: hardcore, -1: as it was
                if (this.items != null) this.items.respawned();
                if (this.crafting != null) this.crafting.respawned();
                this.expectSpawn = true;
                this.loadedChunks.clear();
                if (this.edge != null) this.edge.respawn();
                this.rotations.clear();
                this.spawned.clear();
                this.lastMoved.clear();
                this.bats.clear();
                this.vehiclePos.clear();
                this.resting.clear();
                this.laterChunks.clear();
                this.vehicleTop.clear();
                this.riding = -1;
                if (this.dismountPosition != null) this.dismountPosition.release();
                this.dismountPosition = null;
                if (this.locator != null) this.locator.clear();
                if (this.skins != null) {
                    this.skins.clear();
                    if (this.selfName != null) this.skins.self(this.selfName);
                }
                if (newEid > 0) {
                    if (this.debug && newEid != this.serverEntityId) {
                        debugLog("Respawn: server entity id " + this.serverEntityId + " -> " + newEid + " (client keeps " + this.playerEntityId + ")");
                    }
                    this.serverEntityId = newEid & 0xFFFF;
                }
                final ByteBuf b = pkt(0x09);
                b.writeInt(dim);
                b.writeByte(diff);
                b.writeByte(this.gameMode);
                b.writeShort(height <= 0 ? 256 : height);
                Types.writeString(b, lt.isEmpty() ? "default" : lt);
                out.add(b);
            }
            case 0x0A -> copy(in, out, id, "b");
            case 0x0B -> copy(in, out, id, "ddddb");
            case 0x0C -> copy(in, out, id, "ffb");
            case 0x0D -> {
                final List<ByteBuf> one = new ArrayList<>(1);
                copy(in, one, id, "ddddffb");
                final ByteBuf b = one.get(0);
                if (!(Double.isFinite(b.getDouble(1)) && Double.isFinite(b.getDouble(9)) && Double.isFinite(b.getDouble(17)) && Double.isFinite(b.getDouble(25))
                        && Float.isFinite(b.getFloat(33)) && Float.isFinite(b.getFloat(37)))) {
                    // a NaN / infinite position would leave us stuck for good (as the LCE client, todd-client)
                    garbage("player position " + b.getDouble(1) + " " + b.getDouble(17) + " " + b.getDouble(25));
                    b.release();
                    return true;
                }
                if (this.debug) {
                    debugLog("Server position " + b.getDouble(1) + " " + b.getDouble(17) + " " + b.getDouble(25) + (this.riding >= 0 ? " (riding)" : "")
                            + (this.clientMoved ? ", client was at " + this.clientX + " " + this.clientY + " " + this.clientZ : "")
                            + ", server blocks id:data (x-1..x+1, rows z-1 | z | z+1):" + blocksAround(b.getDouble(1), b.getDouble(17), b.getDouble(25)));
                }
                final boolean spawnPosition = this.expectSpawn;
                if (this.expectSpawn) {
                    // the spawn position: comes before the chunks around it, the client may sink in a bit
                    this.expectSpawn = false;
                    if (this.spawnPosition != null) this.spawnPosition.release();
                    this.spawnPosition = b.copy();
                    this.spawnAt = System.currentTimeMillis();
                    this.spawnWaitMs = 1000;
                    this.clientMoved = false;
                }
                if (this.riding >= 0) {
                    // getting out: the server puts us next to the vehicle (findStandUpPosition) before it tells us we
                    // stopped riding, while the client still sits in the vehicle; repeat it after the dismount
                    if (this.dismountPosition != null) this.dismountPosition.release();
                    this.dismountPosition = b.copy();
                    this.dismountPositionAt = System.currentTimeMillis();
                }
                out.add(b);
                if (!spawnPosition && this.riding < 0 && this.toServer != null) {
                    // A teleport: the server ignores clicks and sends no chunks until it gets this exact position back
                    // (PlayerConnection::synched). Give it right away instead of waiting for the Java client to.
                    final ByteBuf echo = pkt(0x0D);
                    echo.writeDouble(b.getDouble(1));       // x
                    echo.writeDouble(b.getDouble(1 + 16));  // feet
                    echo.writeDouble(b.getDouble(1 + 8));   // eyes
                    echo.writeDouble(b.getDouble(1 + 24));  // z
                    echo.writeFloat(b.getFloat(1 + 32));
                    echo.writeFloat(b.getFloat(1 + 36));
                    echo.writeByte(0);
                    this.toServer.accept(echo);
                    this.tpX = b.getDouble(1);
                    this.tpY = b.getDouble(1 + 16);
                    this.tpZ = b.getDouble(1 + 24);
                    final double dx = this.clientX - this.tpX, dy = this.clientY - this.tpY, dz = this.clientZ - this.tpZ;
                    if (this.clientMoved && dx * dx + dy * dy + dz * dz < 8 * 8) {
                        // a small correction while walking (the server did not like a move): the client keeps playing;
                        // the moves it had already sent are dropped, until it answers with exactly this position. Each
                        // old move that got through made the server put the player back once more.
                        this.tpQuick = true;
                        this.tpHold = false;
                        this.tpUntil = System.currentTimeMillis() + QUICK_WAIT_MS;
                    } else {
                        // A real teleport. The client falls through the destination until its chunks are there, and the
                        // server teleports a player back whose moves it does not like (and does it again for every
                        // move): hold the client's moves back until the chunks are there, and put the client back
                        // where it should be.
                        this.tpQuick = false;
                        if (this.spawnPosition != null) this.spawnPosition.release();
                        this.spawnPosition = b.copy();
                        this.spawnAt = System.currentTimeMillis();
                        this.spawnWaitMs = 400;
                        this.clientMoved = false;
                        this.tpHold = true;
                        this.tpUntil = this.spawnAt + SPAWN_CHECK_MS + 500;
                    }
                    if (this.debug) debugLog("Teleport: echoed the position to the server, holding client moves until they match");
                }
            }
            case 0x10 -> { // held item
                final int held = in.getShort(in.readerIndex());
                copy(in, out, id, "s");
                if (this.items != null) this.items.select(held);
            }
            case 0x11 -> copy(in, out, id, "ebibi");
            case 0x12 -> copy(in, out, id, "eb");
            case 0x14 -> { // named entity spawn
                final int eid = in.readInt();
                final String name = Types.readString(in);
                final int x = in.readInt(), y = in.readInt(), z = in.readInt();
                final byte yaw = in.readByte(), pitch = in.readByte(), head = in.readByte();
                final short item = in.readShort();
                in.skipBytes(8 + 8); // xuids
                final int playerIndex = in.readUnsignedByte();
                final int skinId = in.readInt();
                in.skipBytes(4 + 4); // cape, privileges
                if (this.debug) debugLog("Player " + name + " is entity " + eid + " at " + x / 32.0 + " " + y / 32.0 + " " + z / 32.0);
                final ByteBuf meta = this.alloc.buffer();
                try {
                    Types.metadataLceToJava(in, meta);
                } catch (Exception | Error e) {
                    meta.release();
                    throw e;
                }
                if (eid == this.serverEntityId) {
                    meta.release();
                    break; // the Java client never gets a spawn packet for itself
                }
                this.rotations.put(eid, new byte[]{yaw, pitch});
                this.spawned.add(eid);
                this.lastMoved.put(eid, ++this.moveCounter); // a new player / mob: counts as moved
                final String javaName = name.length() > 16 ? name.substring(0, 16) : name;
                if (this.lceSkins) io.github.goeroesmonk.java2lce.skin.LceSkins.register(javaName, skinId, playerIndex);
                if (this.skins != null) {
                    this.before.add(() -> this.skins.beforeSpawn(eid, javaName));
                    this.after.add(() -> this.skins.afterSpawn(eid, javaName));
                }
                if (this.locator != null) this.locator.add(eid, javaName, x, y, z); // after register: same UUID as the list entry
                if (this.presence != null) this.presence.spawned(eid, javaName);
                final ByteBuf b = pkt(0x14);
                b.writeInt(eid(eid));
                Types.writeString(b, javaName);
                b.writeInt(x);
                b.writeInt(y);
                b.writeInt(z);
                b.writeByte(yaw);
                b.writeByte(pitch);
                b.writeShort(item);
                b.writeBytes(meta);
                meta.release();
                out.add(b);
                final ByteBuf h = pkt(0x23);
                h.writeInt(eid(eid));
                h.writeByte(head);
                out.add(h);
            }
            case 0x16 -> copy(in, out, id, "ee");
            case 0x17 -> { // object / vehicle spawn
                final int eid = in.readShort() & 0xFFFF;
                final byte type = in.readByte();
                final int x = in.readInt(), y = in.readInt(), z = in.readInt();
                final byte yaw = in.readByte(), pitch = in.readByte();
                final int data = in.readInt();
                short vx = 0, vy = 0, vz = 0;
                if (data > -1) {
                    vx = in.readShort();
                    vy = in.readShort();
                    vz = in.readShort();
                }
                this.rotations.put(eid, new byte[]{yaw, pitch});
                this.spawned.add(eid);
                trackVehicle(eid, type == 10 ? 0.35 : type == 1 ? 0.3 : -1, x, y, z); // minecart / boat
                if (type == 2) this.resting.put(eid, new int[]{x, y, z}); // dropped item
                else this.resting.remove(eid);
                final ByteBuf b = pkt(0x17);
                b.writeInt(eid(eid));
                b.writeByte(type);
                b.writeInt(x);
                b.writeInt(type == 2 ? surface(y) : y);
                b.writeInt(z);
                b.writeByte(pitch);
                b.writeByte(yaw);
                // arrows, fishing hooks and fireballs carry their owner's entity id
                final boolean owner = type == 60 || type == 90 || type == 63 || type == 64 || type == 66;
                b.writeInt(owner && data > 0 ? eid(data) : data);
                if (data > 0) {
                    b.writeShort(vx);
                    b.writeShort(vy);
                    b.writeShort(vz);
                }
                out.add(b);
            }
            case 0x18 -> { // mob spawn
                final int eid = in.readShort() & 0xFFFF;
                final int type = in.readUnsignedByte();
                final int x = in.readInt(), y = in.readInt(), z = in.readInt();
                final byte yaw = in.readByte(), pitch = in.readByte(), head = in.readByte();
                final short vx = in.readShort(), vy = in.readShort(), vz = in.readShort();
                final ByteBuf meta = this.alloc.buffer();
                try {
                    Types.metadataLceToJava(in, meta, type == BAT);
                } catch (Exception | Error e) {
                    meta.release();
                    throw e;
                }
                this.rotations.put(eid, new byte[]{yaw, pitch});
                this.spawned.add(eid);
                this.lastMoved.put(eid, ++this.moveCounter); // a new player / mob: counts as moved
                if (type == BAT) this.bats.add(eid);
                else this.bats.remove(eid);
                trackVehicle(eid, type == 90 ? 0.9 : type == 100 ? 1.6 : -1, x, y, z); // pig / horse
                final ByteBuf b = pkt(0x18);
                b.writeInt(eid(eid));
                b.writeByte(type);
                b.writeInt(x);
                b.writeInt(y);
                b.writeInt(z);
                b.writeByte(yaw);
                b.writeByte(pitch);
                b.writeByte(head);
                b.writeShort(vx);
                b.writeShort(vy);
                b.writeShort(vz);
                b.writeBytes(meta);
                meta.release();
                out.add(b);
            }
            case 0x19 -> { // spawn (painting / xp orb / lightning): remember the entity
                final int spawnedId = in.getInt(in.readerIndex());
                copy(in, out, id, "eSiiii");
                this.spawned.add(spawnedId);
            }
            case 0x1A -> { // spawn (painting / xp orb / lightning): remember the entity
                final int orb = in.readInt(), x = in.readInt(), y = in.readInt(), z = in.readInt(), value = in.readShort();
                this.resting.put(orb, new int[]{x, y, z});
                out.add(pkt(0x1A).writeInt(eid(orb)).writeInt(x).writeInt(surface(y)).writeInt(z).writeShort(value));
                this.spawned.add(orb);
            }
            case 0x1B -> copy(in, out, id, "ffbb");
            case 0x1C -> { // velocity
                final int idAndFlag = in.readShort() & 0xFFFF;
                int eid = smallId(idAndFlag);
                final int vx, vy, vz;
                if ((idAndFlag & 0x800) != 0 && isBrokenVelocity(idAndFlag, in)) {
                    // LCE server bug: an entity id >= 2048 sets the "small values" flag by itself, the values are shorts.
                    // (LCE clients crash on this packet.)
                    eid = idAndFlag;
                    vx = in.readShort();
                    vy = in.readShort();
                    vz = in.readShort();
                } else if ((idAndFlag & 0x800) != 0) {
                    vx = in.readByte() * 16;
                    vy = in.readByte() * 16;
                    vz = in.readByte() * 16;
                } else {
                    vx = in.readShort();
                    vy = in.readShort();
                    vz = in.readShort();
                }
                final ByteBuf b = pkt(0x1C);
                b.writeInt(eid(eid));
                b.writeShort(vx);
                b.writeShort(vy);
                b.writeShort(vz);
                out.add(b);
            }
            case 0x1D -> { // destroy
                final int count = in.readByte();
                final int[] ids = new int[Math.max(count, 0)];
                for (int i = 0; i < ids.length; i++) ids[i] = in.readInt();
                final ByteBuf b = pkt(0x1D);
                b.writeByte(ids.length);
                for (int e : ids) {
                    b.writeInt(eid(e));
                    this.resting.remove(e);
                    if (this.debug && e == this.riding) debugLog("Riding: the server removed the vehicle " + e + " we sit in");
                    this.rotations.remove(e);
                    this.spawned.remove(e);
                    this.lastMoved.remove(e);
                    if (this.locator != null) this.locator.remove(e);
                    if (this.skins != null) this.skins.remove(e);
                    this.bats.remove(e);
                    trackVehicle(e, -1, 0, 0, 0);
                }
                out.add(b);
            }
            case 0x1E -> entityOnly(in.readShort() & 0xFFFF, out);
            case 0x1F -> {
                final int eid = in.readShort() & 0xFFFF;
                final byte dx = in.readByte(), dy = in.readByte(), dz = in.readByte();
                this.lastMoved.put(eid, ++this.moveCounter);
                relMove(eid, dx, dy, dz, out);
            }
            case 0x20 -> {
                final int eid = in.readShort() & 0xFFFF;
                final byte dy = in.readByte(), dp = in.readByte();
                this.lastMoved.put(eid, ++this.moveCounter);
                look(eid, dy, dp, out);
            }
            case 0x21 -> {
                final int eid = in.readShort() & 0xFFFF;
                final byte dx = in.readByte(), dyy = in.readByte(), dz = in.readByte(), dy = in.readByte(), dp = in.readByte();
                this.lastMoved.put(eid, ++this.moveCounter);
                lookMove(eid, dx, dyy, dz, dy, dp, out);
            }
            case 0x22 -> { // teleport
                final int eid = in.readShort() & 0xFFFF;
                final int x = in.readInt(), y = in.readInt(), z = in.readInt();
                final byte yaw = in.readByte(), pitch = in.readByte();
                this.lastMoved.put(eid, ++this.moveCounter);
                this.rotations.put(eid, new byte[]{yaw, pitch});
                this.spawned.add(eid);
                if (this.locator != null) this.locator.teleport(eid, x, y, z);
                moveVehicle(eid, x, y, z, true);
                final boolean item = this.resting.containsKey(eid);
                if (item) this.resting.put(eid, new int[]{x, y, z});
                final ByteBuf b = pkt(0x22);
                b.writeInt(eid(eid));
                b.writeInt(x);
                b.writeInt(item ? surface(y) : y);
                b.writeInt(z);
                b.writeByte(yaw);
                b.writeByte(pitch);
                out.add(b);
            }
            case 0x23 -> copy(in, out, id, "eb");
            case 0x26 -> copy(in, out, id, "eb");
            case 0x27 -> { // attach entity (riding / leash)
                final int rider = in.readInt(), vehicle = in.readInt();
                final byte type = in.readByte();
                final ByteBuf b = pkt(0x27);
                b.writeInt(eid(rider));
                b.writeInt(vehicle < 0 ? vehicle : eid(vehicle));
                b.writeByte(type);
                out.add(b);
                if (rider == this.serverEntityId && type == 0) {
                    if (this.debug) {
                        final int[] vp = vehicle >= 0 ? this.vehiclePos.get(vehicle) : null;
                        debugLog("Riding: " + (vehicle < 0 ? "got out of " + this.riding : "got into " + vehicle
                                + (vp == null ? " (not a known minecart or boat)" : String.format(" at %.1f %.1f %.1f", vp[0] / 32.0, vp[1] / 32.0, vp[2] / 32.0))));
                    }
                    if (vehicle >= 0) {
                        this.riding = vehicle;
                        if (this.dismountPosition != null) this.dismountPosition.release();
                        this.dismountPosition = null;
                    } else {
                        dismount(out);
                    }
                }
            }
            case 0x28 -> { // metadata
                final ByteBuf b = pkt(0x28);
                try {
                    final int eid = in.readInt();
                    b.writeInt(eid(eid));
                    Types.metadataLceToJava(in, b, this.bats.contains(eid));
                } catch (Exception | Error e) {
                    b.release();
                    throw e;
                }
                out.add(b);
            }
            case 0x29 -> copy(in, out, id, "ebbs");
            case 0x2A -> copy(in, out, id, "eb");
            case 0x2B -> copy(in, out, id, "fss");
            case 0x2C -> { // attributes: LCE uses ids instead of names and modifier ids instead of UUIDs
                final int eid = in.readInt();
                final int count = in.readInt();
                final ByteBuf body = this.alloc.buffer();
                int written = 0;
                try {
                    for (int i = 0; i < count; i++) {
                        final int attr = in.readShort();
                        final double base = in.readDouble();
                        final int mods = in.readShort();
                        final ByteBuf modBuf = this.alloc.buffer();
                        try {
                            for (int j = 0; j < mods; j++) {
                                final int modId = in.readInt();
                                final double amount = in.readDouble();
                                final byte op = in.readByte();
                                final UUID uuid = modId > 0 && modId < MODIFIERS.length ? MODIFIERS[modId]
                                        : UUID.nameUUIDFromBytes(("LCEModifier" + modId + (j == 0 ? "" : "." + j)).getBytes());
                                modBuf.writeLong(uuid.getMostSignificantBits());
                                modBuf.writeLong(uuid.getLeastSignificantBits());
                                modBuf.writeDouble(amount);
                                modBuf.writeByte(op);
                            }
                            if (attr >= 0 && attr < ATTRIBUTES.length) {
                                Types.writeString(body, ATTRIBUTES[attr]);
                                body.writeDouble(base);
                                body.writeShort(mods);
                                body.writeBytes(modBuf);
                                written++;
                            }
                        } finally {
                            modBuf.release(); // also when the packet is not complete yet
                        }
                    }
                } catch (Exception | Error e) {
                    body.release();
                    throw e;
                }
                if (written > 0) {
                    final ByteBuf b = pkt(0x2C);
                    b.writeInt(eid(eid));
                    b.writeInt(written);
                    b.writeBytes(body);
                    out.add(b);
                }
                body.release();
            }
            case 0x32 -> { // chunk visibility
                final int cx = in.readInt(), cz = in.readInt();
                final boolean visible = in.readUnsignedByte() != 0;
                if (cx < -4096 || cx > 4096 || cz < -4096 || cz > 4096) {
                    garbage("chunk visibility (" + cx + ", " + cz + ")"); // no world is this big
                } else if (this.edge != null && this.edge.drawsSea(this.dimension, cx, cz)) {
                    // outside the world: the plugin shows the sea there
                } else if (!visible) {
                    out.add(ChunkConverter.unloadChunk(this.alloc, cx, cz));
                    this.loadedChunks.remove(chunkKey(cx, cz));
                    this.laterChunks.remove(chunkKey(cx, cz));
                    this.statChunksOut++;
                } else if (!this.loadedChunks.contains(chunkKey(cx, cz))
                        && this.chunkCache.restore(this.dimension, cx, cz, this.alloc, out)) {
                    // the server sends a chunk only once: it shows one it sent before again, so send the kept one
                    this.loadedChunks.add(chunkKey(cx, cz));
                    this.statChunksIn++;
                    this.statRestored++;
                }
            }
            case 0x33 -> blockRegion(in, out);
            case 0x34 -> { // chunk tiles update
                final int xc = in.readShort();
                final int zc = in.readShort();
                final int countAndFlags = in.readUnsignedByte();
                final boolean dataAllZero = (countAndFlags & 0x80) != 0;
                final int levelIdx = (countAndFlags >> 5) & 3;
                final int count = countAndFlags & 0x1F;
                final int[] records = new int[count];
                int block = -1;
                for (int i = 0; i < count; i++) {
                    final int xzAndFlag = in.readShort() & 0xFFFF;
                    final int y = in.readUnsignedByte();
                    if ((xzAndFlag & 0x80) != 0) block = in.readUnsignedByte();
                    final int data = dataAllZero ? 0 : in.readUnsignedByte();
                    final int x = (xzAndFlag >> 12) & 15, z = (xzAndFlag >> 8) & 15;
                    records[i] = (x << 28) | (z << 24) | (y << 16) | ((block & 0xFFF) << 4) | (data & 0xF);
                    if (this.debug && (block == 64 || block == 71)) {
                        debugLog("door in chunk update " + ((xc << 4) + x) + " " + y + " " + ((zc << 4) + z) + " id " + block + " data " + (data & 0xF));
                    }
                }
                if (count > 0 && count <= 8 && sameLevel(levelIdx)) {
                    // A few blocks: as single block changes, so they are handled like them (a block that is sent back after the
                    // client broke it, doors, the confirmation of a click).
                    for (int r : records) {
                        final ByteBuf b = pkt(0x35);
                        final int bx = (xc << 4) + ((r >>> 28) & 15), bz = (zc << 4) + ((r >>> 24) & 15);
                        b.writeInt(bx);
                        b.writeByte((r >>> 16) & 0xFF);
                        b.writeInt(bz);
                        b.writeShort((r >>> 4) & 0xFFF);
                        b.writeByte(r & 0xF);
                        if (this.debug) debugLog("block change (in a chunk update) " + bx + " " + ((r >>> 16) & 0xFF) + " " + bz + " id " + ((r >>> 4) & 0xFFF) + " data " + (r & 0xF));
                        out.add(b);
                    }
                } else if (count > 0 && sameLevel(levelIdx)) {
                    final ByteBuf b = pkt(0x34);
                    b.writeInt(xc);
                    b.writeInt(zc);
                    b.writeShort(count);
                    b.writeInt(count * 4);
                    for (int r : records) b.writeInt(r);
                    out.add(b);
                }
            }
            case 0x35 -> { // block change
                final int x = in.readInt();
                final int y = in.readUnsignedByte();
                final int z = in.readInt();
                int block = in.readShort() & 0xFFFF;
                int dataLevel = in.readUnsignedByte();
                if (block == 255) { // "destroyed in creative": air, and the LCE client draws the breaking (handleTileUpdate)
                    block = 0;
                    dataLevel &= 0xF0;
                }
                if (this.debug) debugLog((block == 64 || block == 71 ? "door " : "") + "block change " + x + " " + y + " " + z + " id " + block + " data " + (dataLevel & 0xF));
                if (sameLevel((dataLevel >> 4) & 0xF)) {
                    final ByteBuf b = pkt(0x35);
                    b.writeInt(x);
                    b.writeByte(y);
                    b.writeInt(z);
                    b.writeShort(block);
                    b.writeByte(dataLevel & 0xF);
                    out.add(b);
                }
            }
            case 0x36 -> copy(in, out, id, "isibbs");
            case 0x37 -> copy(in, out, id, "eiiib");
            case 0x3C -> { // explosion (+ LCE knockback only flag)
                final boolean knockbackOnly = in.readBoolean();
                double x = 0, y = -1000, z = 0;
                float r = 0;
                byte[] records = new byte[0];
                if (!knockbackOnly) {
                    x = in.readDouble();
                    y = in.readDouble();
                    z = in.readDouble();
                    r = in.readFloat();
                    final int count = in.readInt();
                    records = new byte[count * 3];
                    in.readBytes(records);
                }
                final float kx = in.readFloat(), ky = in.readFloat(), kz = in.readFloat();
                final ByteBuf b = pkt(0x3C);
                b.writeDouble(x);
                b.writeDouble(y);
                b.writeDouble(z);
                b.writeFloat(r);
                b.writeInt(records.length / 3);
                b.writeBytes(records);
                b.writeFloat(kx);
                b.writeFloat(ky);
                b.writeFloat(kz);
                out.add(b);
            }
            case 0x3D -> { // level event
                final int r = in.readerIndex();
                if (in.readableBytes() < 18) throw new IndexOutOfBoundsException("level event not complete yet"); // a sound would play again
                if (in.getInt(r) == DoorSounds.EVENT && this.sounds != null) {
                    final int x = in.getInt(r + 4), y = in.getUnsignedByte(r + 8), z = in.getInt(r + 9);
                    final int event = DoorSounds.event(this.chunkCache.blockAt(this.dimension, x, y, z), this.chunkCache.blockAt(this.dimension, x, y - 1, z));
                    if (this.sounds.event(event, x, y, z)) {
                        in.skipBytes(18);
                        return true;
                    }
                }
                if (in.getInt(r) == DRAGON_FIREBALL_SPLASH) { // only LCE has it: the sound of it
                    final int x = in.getInt(r + 4), y = in.getUnsignedByte(r + 8), z = in.getInt(r + 9);
                    in.skipBytes(18);
                    out.add(sound("random.explode", x * 8 + 4, y * 8 + 4, z * 8 + 4, 1, 60));
                    return true;
                }
                copy(in, out, id, "iibiib");
            }
            case 0x3E -> { // sound: LCE sends an id and a float pitch
                final int sound = in.readInt();
                final int x = in.readInt(), y = in.readInt(), z = in.readInt();
                final float volume = in.readFloat();
                final float pitch = in.readFloat();
                final String name = LceSounds.name(sound);
                if (name != null) {
                    final int p = Math.max(0, Math.min(255, (int) (pitch * 63.0F)));
                    if (this.sounds != null && (this.sounds.playedByClient(name, x, y, z, volume) || this.sounds.play(name, x, y, z, volume, p))) return true;
                    out.add(sound(name, x, y, z, volume, p));
                } else if (this.debug) {
                    debugLog("Unknown sound id " + sound);
                }
            }
            case 0x3F -> copy(in, out, id, "Sfffffffi");
            case 0x46 -> { // game event
                final int event = in.getByte(in.readerIndex()), value = in.getByte(in.readerIndex() + 1);
                copy(in, out, id, "bb");
                if (event == 3) this.gameMode = value & 7;
            }
            case 0x47 -> { // spawn (painting / xp orb / lightning): remember the entity
                final int spawnedId = in.getInt(in.readerIndex());
                if (this.sounds != null) this.sounds.lightning(in.getInt(in.readerIndex() + 5), in.getInt(in.readerIndex() + 13));
                copy(in, out, id, "ebiii");
                this.spawned.add(spawnedId);
            }
            case 0x64 -> { // open window
                final int windowId = in.readUnsignedByte();
                final int type = in.readUnsignedByte();
                final int size = in.readUnsignedByte();
                final boolean customName = in.readBoolean();
                int entityId = 0;
                if (type == 11) entityId = in.readInt();
                final String title = customName ? Types.readString(in) : null;
                int javaType = type;
                if (type == 12) javaType = 1;
                else if (type >= 13 && type <= 16) javaType = 0;
                else if (type == 17) javaType = 9;
                this.craftingWindow = javaType == 1 ? windowId : (this.craftingWindow == windowId ? -1 : this.craftingWindow);
                if (this.recipes != null) this.recipes.closed();
                if (this.crafting != null) {
                    this.crafting.opened(windowId, javaType == 1 ? CraftingMenu.Kind.TABLE : javaType == 2 ? CraftingMenu.Kind.FURNACE : null);
                }
                final ByteBuf b = pkt(0x64);
                b.writeByte(windowId);
                b.writeByte(javaType);
                Types.writeString(b, title != null ? title : (type < CONTAINER_TITLES.length ? CONTAINER_TITLES[type] : ""));
                b.writeByte(size);
                b.writeBoolean(title != null);
                if (javaType == 11) b.writeInt(eid(entityId));
                out.add(b);
            }
            case 0x65 -> {
                if (in.getUnsignedByte(in.readerIndex()) == this.craftingWindow) this.craftingWindow = -1;
                if (this.recipes != null) this.recipes.closed();
                if (this.crafting != null) this.crafting.closedByServer();
                copy(in, out, id, "b");
            }
            case 0x67 -> {
                final ByteBuf b = pkt(0x67);
                try {
                    final int window = in.readByte(), slot = in.readShort();
                    b.writeByte(window);
                    b.writeShort(slot);
                    final int item = in.readerIndex();
                    Types.itemLceToJava(in, b); // first: throws when the packet is not all there
                    if (this.items != null) this.items.serverSlot(window, slot, in.duplicate().readerIndex(item));
                    if (this.crafting != null && !this.crafting.serverSlot(window, slot, in.duplicate().readerIndex(item))) {
                        b.release();
                        return true;
                    }
                } catch (Exception | Error e) {
                    b.release();
                    throw e;
                }
                out.add(b);
            }
            case 0x68 -> {
                final ByteBuf b = pkt(0x68);
                try {
                    final int window = in.readByte();
                    b.writeByte(window);
                    final int count = in.readShort();
                    b.writeShort(count);
                    final int items = in.readerIndex();
                    for (int i = 0; i < count; i++) Types.itemLceToJava(in, b);
                    if (this.items != null) this.items.serverWindow(window, count, in.duplicate().readerIndex(items));
                    if (this.crafting != null) this.crafting.serverWindow(window, count, in.duplicate().readerIndex(items));
                } catch (Exception | Error e) {
                    b.release();
                    throw e;
                }
                out.add(b);
            }
            case 0x69 -> copy(in, out, id, "bss");
            case 0x6A -> { // answer to a click
                final int window = in.readByte(), uid = in.readShort(), accepted = in.readByte();
                if (this.crafting != null) {
                    this.crafting.answer(window, uid, accepted != 0);
                    if (CraftingTracker.own(uid)) return true; // the client does not know this click
                }
                out.add(pkt(0x6A).writeByte(window).writeShort(uid).writeByte(accepted));
            }
            case 0x6B -> {
                final ByteBuf b = pkt(0x6B);
                try {
                    b.writeShort(in.readShort());
                    Types.itemLceToJava(in, b);
                } catch (Exception | Error e) {
                    b.release();
                    throw e;
                }
                out.add(b);
            }
            case 0x6C -> copy(in, out, id, "bb");
            case 0x82 -> { // sign (+ LCE verified / censored flags)
                final int x = in.readInt();
                final short y = in.readShort();
                final int z = in.readInt();
                in.readBoolean();
                in.readBoolean();
                final String[] lines = new String[4];
                for (int i = 0; i < 4; i++) lines[i] = Types.readString(in);
                final ByteBuf b = pkt(0x82);
                b.writeInt(x);
                b.writeShort(y);
                b.writeInt(z);
                for (String l : lines) Types.writeString(b, l.length() > 15 ? l.substring(0, 15) : l);
                out.add(b);
            }
            case 0x83 -> { // map data
                final short type = in.readShort(), itemId = in.readShort();
                final int len = in.readUnsignedShort();
                final byte[] data = new byte[len];
                in.readBytes(data);
                final ByteBuf b = pkt(0x83);
                b.writeShort(type);
                b.writeShort(itemId);
                b.writeShort(len);
                b.writeBytes(data);
                out.add(b);
            }
            case 0x84 -> { // tile entity data
                final ByteBuf b = pkt(0x84);
                try {
                    b.writeInt(in.readInt());
                    b.writeShort(in.readShort());
                    b.writeInt(in.readInt());
                    b.writeByte(in.readByte());
                    Types.nbtLceToJava(in, b);
                } catch (Exception | Error e) {
                    b.release();
                    throw e;
                }
                out.add(b);
            }
            case 0x85 -> copy(in, out, id, "biii");
            case 0xC8 -> { // award stat (LCE: id + param blob) - not shown
                in.readInt();
                final int len = in.readInt();
                if (len > 0) in.skipBytes(len);
            }
            case 0xC9 -> { // LCE player info (small id / colour / privileges / entity): used for join / leave messages
                final int smallId = in.readUnsignedByte();
                in.skipBytes(2 + 4);
                final int entity = in.readInt();
                if (this.presence != null && entity != this.serverEntityId) this.presence.info(smallId, entity);
            }
            case 0xCA -> { // abilities: flags, flying speed, walking speed
                final int flags = in.readByte();
                final float fly = in.readFloat(), walk = in.readFloat();
                if (!realSpeed(fly) || !realSpeed(walk)) {
                    garbage("abilities (flying speed " + fly + ", walking speed " + walk + ")");
                    return true;
                }
                final ByteBuf b = pkt(0xCA);
                b.writeByte(flags);
                b.writeFloat(fly);
                b.writeFloat(walk);
                out.add(b);
            }
            case 0xCE -> copy(in, out, id, "SSb");
            case 0xCF -> {
                final String owner = Types.readString(in);
                final byte method = in.readByte();
                String objective = null;
                int score = 0;
                if (method != 1) {
                    objective = Types.readString(in);
                    score = in.readInt();
                }
                final ByteBuf b = pkt(0xCF);
                Types.writeString(b, owner);
                b.writeByte(method);
                if (objective != null) {
                    Types.writeString(b, objective);
                    b.writeInt(score);
                }
                out.add(b);
            }
            case 0xD0 -> copy(in, out, id, "bS");
            case 0xD1 -> { // teams
                final String name = Types.readString(in);
                final byte method = in.readByte();
                final ByteBuf b = pkt(0xD1);
                try {
                    Types.writeString(b, name);
                    b.writeByte(method);
                    if (method == 0 || method == 2) {
                        Types.writeString(b, Types.readString(in));
                        Types.writeString(b, Types.readString(in));
                        Types.writeString(b, Types.readString(in));
                        b.writeByte(in.readByte());
                    }
                    if (method == 0 || method == 3 || method == 4) {
                        final int count = in.readShort();
                        b.writeShort(count);
                        for (int i = 0; i < count; i++) Types.writeString(b, Types.readString(in));
                    }
                } catch (Exception | Error e) {
                    b.release();
                    throw e;
                }
                out.add(b);
            }
            case 0xFA -> { // custom payload
                final String channel = Types.readString(in);
                final int len = in.readShort();
                byte[] data = len > 0 && len < Short.MAX_VALUE ? new byte[len] : new byte[0];
                in.readBytes(data);
                if (channel.equals("MC|TrList")) {
                    try {
                        data = tradesLceToJava(this.alloc, data);
                    } catch (RuntimeException e) { // the packet is complete: do not wait for more of it
                        net.raphimc.viaproxy.util.logging.Logger.LOGGER.warn("LCE: could not read the trades of a villager: " + e);
                        break;
                    }
                }
                if (!channel.startsWith("MC|Fork") && !channel.startsWith("MC|C")) {
                    final ByteBuf b = pkt(0xFA);
                    Types.writeString(b, channel);
                    b.writeShort(data.length);
                    b.writeBytes(data);
                    out.add(b);
                } else {
                    if (channel.equals("MC|ForkHello")) {
                        this.forkServer = true;
                        if (this.presence != null) this.presence.forkServer();
                    }
                    if (this.presence != null && channel.equals("MC|ForkPLeave") && data.length >= 2) {
                        // the name of the player who left, UTF-16LE (wchar_t on Windows)
                        final String name = new String(data, 0, data.length & ~1, java.nio.charset.StandardCharsets.UTF_16LE);
                        if (this.debug) debugLog("server: " + name + " left");
                        this.presence.left(name, line -> out.add(chat(line)));
                    }
                    if (this.debug) debugLog("Dropped server payload " + channel + " (" + data.length + " bytes)");
                }
            }
            case 0xFF -> { // disconnect: LCE sends a reason id
                out.add(kick(this.alloc, LceText.disconnect(in.readInt())));
            }

            // ---------------------------------------------------------- LCE only, dropped
            case 0x96 -> in.skipBytes(2 + 4);   // craft item
            case 0x97 -> in.skipBytes(4 + 4);   // trade item
            case 0x98 -> in.skipBytes(4);       // debug options
            case 0x99 -> in.skipBytes(1 + 4);   // server settings changed
            case 0x9A -> { // texture
                Types.skipJavaUtf(in);
                final int n = in.readShort();
                if (n > 0) in.skipBytes(n);
            }
            case 0x9B -> visibleArea(in.readInt(), in.readInt(), in.readInt(), in.readInt(), out);
            case 0x9C -> in.skipBytes(1);       // update progress
            case 0x9D -> { // texture change
                in.skipBytes(4 + 1);
                Types.skipJavaUtf(in);
            }
            case 0x9E -> { // game rule progress
                in.readInt();
                Types.readString(in);
                in.skipBytes(4 + 1 + 4);
                final int n = in.readInt();
                if (n > 0) in.skipBytes(n);
            }
            case 0x9F -> in.skipBytes(1);       // kick player (small id)
            case 0xA0 -> { // texture and geometry
                Types.skipJavaUtf(in);
                in.readInt();
                final int n = in.readShort();
                if (n > 0) in.skipBytes(n);
                in.readInt();
                final int boxes = in.readShort();
                if (boxes > 0) in.skipBytes(boxes * (2 + 8 * 4));
            }
            case 0xA1 -> { // texture and geometry change
                in.skipBytes(4 + 4);
                Types.skipJavaUtf(in);
            }

            // ---------------------------------------------------------- small entity moves
            case 0xA2 -> entityOnly(smallId(in.readShort()), out);
            case 0xA3 -> { // small pos
                final int idAndY = in.readShort();
                final int xz = in.readByte();
                final int eid = smallMoveId(idAndY);
                relMove(eid, (byte) (xz >> 4), smallField(idAndY, eid), (byte) ((xz << 28) >> 28), out);
            }
            case 0xA4 -> { // small rot (yaw delta only)
                final int idAndRot = in.readShort();
                final int eid = smallMoveId(idAndRot);
                look(eid, smallField(idAndRot, eid), (byte) 0, out);
            }
            case 0xA5 -> { // small pos + rot
                final int idAndRot = in.readShort();
                final int xyz = in.readShort();
                final byte dx = (byte) (xyz >> 11);
                final byte dy = (byte) ((xyz << 21) >> 26);
                final byte dz = (byte) ((xyz << 27) >> 27);
                final int eid = smallMoveId(idAndRot);
                lookMove(eid, dx, dy, dz, smallField(idAndRot, eid), (byte) 0, out);
            }
            case 0xA6 -> in.skipBytes(1 + 4 + 4); // XZ packet
            case 0xA7 -> { // game command
                in.readInt();
                final int n = in.readShort();
                if (n > 0 && n < Short.MAX_VALUE) in.skipBytes(n);
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    /** Packet ids an LCE server sends (Packet.cpp, receiveOnClient; of the moves 10 - 13 it only sends 13). */
    private static final java.util.BitSet SERVER_PACKETS = new java.util.BitSet(256);

    static {
        for (int id : new int[]{0, 1, 2, 3, 4, 5, 6, 8, 9, 13, 16, 17, 18, 20, 22, 23, 24, 25, 26, 28, 29, 30, 31, 32, 33, 34, 35,
                38, 39, 40, 41, 42, 43, 44, 50, 51, 52, 53, 54, 55, 60, 61, 62, 63, 70, 71, 100, 101, 103, 104, 105, 106, 107, 130, 131, 132,
                133, 153, 154, 155, 156, 157, 158, 160, 161, 162, 163, 164, 165, 166, 200, 201, 202, 206, 207, 208, 209, 250, 255}) {
            SERVER_PACKETS.set(id);
        }
    }

    /**
     * Small move / velocity packets carry only 11 bits of the entity id. Entities with ids >= 2048 arrive cut down:
     * if no entity has the short id but one with the same low 11 bits exists, it is that one.
     */
    /** An entity the client has: one the server spawned, or ourselves (our id changes and grows with each respawn). */
    private static final long VELOCITY_WAIT_MS = 150;
    private int velocityWaitAt = -1;
    private long velocityWaitSince;

    /** Entities spawned in the packets a velocity check looks ahead at. */
    private final java.util.Set<Integer> chainKnown = new java.util.HashSet<>();

    private boolean known(final int id) {
        return id == this.serverEntityId || this.spawned.contains(id) || this.chainKnown.contains(id);
    }

    /**
     * The entity of a small move packet (0xA3..0xA5). The server writes the id's high bits (id >> 11) over the 5 bit
     * value in bits 11..15 (ya or the turn), with OR: an entity whose high bits are not all set in that value cannot be
     * the one. Of the ones left, the one that moved last, as smallId.
     */
    private int smallLogged;

    private int smallMoveId(final int packed) {
        final int id = packed & 0x7FF;
        final int field = (packed >> 11) & 0x1F;
        int best = -1;
        long bestMove = -1;
        int bestSize = 99;
        for (int high = 0; high < 8; high++) {
            if ((field & high) != high) continue;
            final int full = id | (high << 11);
            if (!known(full)) continue;
            // the reading with the smaller move first (most entities rest: a high id entity that does not move looks
            // like a low id one moving up), then the one that moved last
            final int size = Math.abs(smallField(packed, full));
            final long moved = this.lastMoved.getOrDefault(full, 0L);
            if (best < 0 || size < bestSize || size == bestSize && moved > bestMove) {
                best = full;
                bestMove = moved;
                bestSize = size;
            }
        }
        if (this.debug && best >= 0 && (best >> 11) != 0 || this.debug && best >= 0 && known(id) && best != id) {
            if (this.smallLogged++ < 50) debugLog("small move 0x" + Integer.toHexString(packed & 0xFFFF) + " -> entity " + best + " (value " + smallField(packed, best) + ")");
        }
        return best < 0 ? smallId(packed) : best;
    }

    /**
     * The 5 bit value in bits 11..15 of a small move packet (ya or the turn) without the id's high bits that the server
     * ORed into it: of the values it can have been, the one nearest 0 (the moves are small, most are 0). Before this,
     * entities with an id of 2048 or more drifted up and turned wrong.
     */
    static byte smallField(final int packed, final int eid) {
        final int v = (packed << 16) >> 27; // signed 5 bits
        final int high = (eid >> 11) & 7;
        int best = v;
        for (int s = high; s != 0; s = (s - 1) & high) {
            final int t = v & ~s;
            if (Math.abs(t) < Math.abs(best)) best = t;
        }
        return (byte) best;
    }

    private int smallId(final int packed) {
        final int id = packed & 0x7FF;
        // several entities can share the low 11 bits: take the one that moved last (with a full id packet);
        // the others are often entities that never move (item frames, paintings, ...)
        int best = -1;
        long bestMove = -1;
        for (int high = 0; high < 32; high++) {
            final int full = id | (high << 11);
            if (!known(full)) continue;
            final long moved = this.lastMoved.getOrDefault(full, 0L);
            if (best < 0 || moved > bestMove) {
                best = full;
                bestMove = moved;
            }
        }
        return best < 0 ? id : best;
    }

    /** Entity id -> number of the last move packet with its full id (higher = later). */
    private final Map<Integer, Long> lastMoved = new HashMap<>();
    private long moveCounter;

    /**
     * A velocity packet with the 0x800 flag is either a small one (3 bytes follow) or one for an entity id >= 2048, where
     * the id overlaps the flag and 3 shorts follow. Decide by which entity exists, else by which reading lands on a
     * valid next packet.
     */
    /** Thrown to wait for more data; LceCodec tries again after VELOCITY_WAIT_MS even if the server sends nothing. */
    public static final class VelocityWait extends IndexOutOfBoundsException {
        VelocityWait() {
            super("velocity: waiting for more packets");
        }

        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }

    public static long velocityWaitMs() {
        return VELOCITY_WAIT_MS;
    }

    private boolean waitedLongEnough(final int r) {
        final long now = System.currentTimeMillis();
        if (this.velocityWaitAt != r) {
            this.velocityWaitAt = r;
            this.velocityWaitSince = now;
        }
        return now - this.velocityWaitSince >= VELOCITY_WAIT_MS;
    }

    private boolean isBrokenVelocity(final int idAndFlag, final ByteBuf in) {
        final int r = in.readerIndex();
        if (in.readableBytes() < 7) {
            // nothing after it yet: wait a little, then take the small form, unless what is left is just the shorts
            if (in.readableBytes() < 3 || !waitedLongEnough(r)) throw new VelocityWait();
            return in.readableBytes() == 6 && longVelocity(in, r) && known(idAndFlag & 0x7FFF)
                    && !(SERVER_PACKETS.get(in.getUnsignedByte(r + 3)) && fixedLength(in.getUnsignedByte(r + 3)) == 3 && nextPacketScore(in, r + 3) > 0);
        }
        final boolean smallFits = SERVER_PACKETS.get(in.getUnsignedByte(r + 3));
        final boolean shortsFit = SERVER_PACKETS.get(in.getUnsignedByte(r + 6));
        if (smallFits != shortsFit) return shortsFit;
        // the server only uses shorts when a value does not fit in a byte * 16 (SetEntityMotionPacket::_init)
        boolean needsShorts = false;
        for (int i = 0; i < 3; i++) {
            final int v = in.getShort(r + i * 2);
            if (v < -128 * 16 || v >= 128 * 16) needsShorts = true;
            if (v < -31200 || v > 31200) return false; // the server limits motion to 3.9 blocks a tick
        }
        if (!needsShorts) return false;
        // the shorts are written with the bare id, so that entity has to exist (as in the LCE client, MotionGuess::isSmall)
        if (!known(idAndFlag & 0x7FFF)) return false;
        // both readings land on a valid packet id: does the next packet name an entity we know?
        // (the server sends metadata / moves / velocity for the same entities in a row)
        final int limit = Math.min(in.writerIndex(), r + 6 + LOOK_AHEAD); // both readings are scored over the same bytes
        final int small = score(in, r + 3, limit), shorts = score(in, r + 6, limit);
        final boolean smallFails = small <= IMPOSSIBLE / 2, shortsFail = shorts <= IMPOSSIBLE / 2;
        if (smallFails == shortsFail && in.writerIndex() < r + 6 + 64 && Math.abs(small - shorts) < 3) {
            // not much is there yet and it is not clear: wait for more data, but not long (everything after this packet
            // waits too)
            if (!waitedLongEnough(r)) throw new VelocityWait();
        }
        this.velocityWaitAt = -1;
        if (this.debug && (smallFails || shorts > small)) {
            debugLog("velocity read as shorts 0x" + Integer.toHexString(idAndFlag) + ": bytes score " + small + ", shorts score " + shorts + " "
                    + io.netty.buffer.ByteBufUtil.hexDump(in, r, Math.min(in.readableBytes(), 24)));
        }
        if (smallFails != shortsFail) return smallFails;
        // In a long fall or a jump the byte the small reading takes for the next packet id is part of the y speed and can
        // be any id. Velocity is nearly always followed by movement: on a tie take the reading where it is.
        if (shorts == small && shorts > 0) return usual(in.getUnsignedByte(r + 6)) && !usual(in.getUnsignedByte(r + 3));
        // another tie: the small form is by far the most common
        return shorts > small;
    }

    /** Packets that come right after a velocity packet most of the time: moves, rotations, velocity, metadata, health. */
    private static boolean usual(final int id) {
        return id == 0x08 || id == 0x1C || (id >= 0x1F && id <= 0x23) || id == 0x26 || id == 0x28 || (id >= 0xA3 && id <= 0xA5);
    }

    private static final int LOOK_AHEAD = 256;
    /** The score of a reading that leads to a packet the server cannot have sent. */
    private static final int IMPOSSIBLE = -1000;
    /** Scores by position, so that several ambiguous velocities in a row do not double the work each time. */
    private final Map<Integer, Integer> chainScores = new HashMap<>();

    private int score(final ByteBuf data, final int at, final int limit) {
        final ByteBuf in = data.slice(0, data.writerIndex()); // reading past what is there throws, not returns old bytes
        this.chainKnown.clear();
        this.chainScores.clear();
        try {
            return chainScore(in, at, limit, 0x1C);
        } finally {
            this.chainKnown.clear();
            this.chainScores.clear();
        }
    }

    /**
     * How believable the packets starting at {@code at} are: follows them up to {@code limit} and adds up
     * {@link #nextPacketScore}. The right reading never leads to an impossible packet, the wrong one does so soon.
     */
    private int chainScore(final ByteBuf in, final int start, final int limit, int previous) {
        final Integer before = this.chainScores.get(start);
        if (before != null) return before;
        int total = 0, at = start;
        while (at < limit) {
            final int id = in.getUnsignedByte(at);
            if (!SERVER_PACKETS.get(id)) {
                total = IMPOSSIBLE;
                break;
            }
            if (id == 0x00 && previous == 0x00) total -= 2; // misread zeros look like keep alives (one a second)
            previous = id;
            final int score;
            try {
                score = nextPacketScore(in, at);
            } catch (IndexOutOfBoundsException end) { // not all there yet
                break;
            }
            if (score <= IMPOSSIBLE) {
                total = IMPOSSIBLE;
                break;
            }
            total += score;
            if (id == 0x1C && (in.getUnsignedShort(at + 1) & 0x800) != 0) {
                // another ambiguous velocity: follow both readings, the long one only when it can be one
                int rest = chainScore(in, at + 6, limit, id);
                if (at + 9 > limit) { // it ends here: nothing says that it is the short one
                    rest = Math.max(rest, 0);
                } else if (longVelocity(in, at + 3)) {
                    rest = Math.max(rest, chainScore(in, at + 9, limit, id) - (known(in.getUnsignedShort(at + 1) & 0x7FFF) ? 0 : 3));
                }
                total = rest <= IMPOSSIBLE / 2 ? IMPOSSIBLE : total + rest;
                break;
            }
            int len = fixedLength(id);
            if (id == 0x1C) len = 9; // velocity without the flag
            if (len == 0) len = variableLength(in, at, id);
            if (len == IMPOSSIBLE) {
                total = IMPOSSIBLE;
                break;
            }
            if (len <= 0) break;
            // spawned on the way
            if (id == 0x17 || id == 0x18) this.chainKnown.add(in.getUnsignedShort(at + 1));
            else if (id == 0x14 || id == 0x19 || id == 0x1A || id == 0x47) this.chainKnown.add(in.getInt(at + 1));
            at += len;
        }
        this.chainScores.put(start, total);
        return total;
    }

    /** The server uses shorts only when a value does not fit in a byte * 16, and limits motion to 3.9 blocks a tick. */
    private static boolean longVelocity(final ByteBuf in, final int at) {
        boolean big = false;
        for (int i = 0; i < 3; i++) {
            final int v = in.getShort(at + i * 2);
            if (v < -31200 || v > 31200) return false;
            if (v < -128 * 16 || v >= 128 * 16) big = true;
        }
        return big;
    }

    /** Length of variable size packets (with the id byte), -1 if unknown / not all there, IMPOSSIBLE when it cannot be one. */
    private static int variableLength(final ByteBuf in, final int at, final int id) {
        try {
            int p = at + 1;
            switch (id) {
                case 0x28 -> p = skipMetadata(in, p + 4);
                case 0x05 -> p = skipItem(in, p + 4 + 2);
                case 0x14 -> p = skipMetadata(in, skipString(in, p + 4, 64) + 12 + 3 + 2 + 16 + 1 + 4 + 4 + 4); // player
                case 0x19 -> p = skipString(in, p + 4, 32) + 16; // painting
                case 0x34 -> { // chunk tiles update
                    p += 4;
                    final int flags = in.getUnsignedByte(p++);
                    for (int i = 0; i < (flags & 0x1F); i++) {
                        final boolean block = (in.getShort(p) & 0x80) != 0;
                        if (i == 0 && !block) return IMPOSSIBLE;
                        p += 3 + (block ? 1 : 0) + ((flags & 0x80) != 0 ? 0 : 1);
                    }
                }
                case 0x3C -> { // explosion
                    final int only = in.getUnsignedByte(p++);
                    if (only > 1) return IMPOSSIBLE;
                    if (only == 0) {
                        final int count = in.getInt(p + 28);
                        if (count < 0 || count > 32768) return IMPOSSIBLE;
                        p += 32 + count * 3;
                    }
                    p += 12;
                }
                case 0x3F -> p = skipString(in, p, 64) + 32; // particles
                case 0x67 -> p = skipItem(in, p + 3);
                case 0x68 -> { // window
                    final int count = in.getShort(p + 1);
                    if (count < 0 || count > 256) return IMPOSSIBLE;
                    p += 3;
                    for (int i = 0; i < count; i++) p = skipItem(in, p);
                }
                case 0x82 -> { // sign
                    p += 12;
                    for (int i = 0; i < 4; i++) p = skipString(in, p, 256);
                }
                case 0x83 -> p += 6 + in.getUnsignedShort(p + 4); // map
                case 0x84 -> p += 13 + Math.max(in.getShort(p + 11), 0); // tile entity
                case 0x2C -> { // attributes
                    p += 4;
                    final int count = in.getInt(p);
                    if (count < 0 || count > 32) return IMPOSSIBLE;
                    p += 4;
                    for (int i = 0; i < count; i++) {
                        p += 2 + 8;
                        final int mods = in.getShort(p);
                        if (mods < 0 || mods > 64) return IMPOSSIBLE;
                        p += 2 + mods * (4 + 8 + 1);
                    }
                }
                case 0x03 -> { // chat
                    final int len = chatLength(in, at);
                    if (len <= 0) return len == -1 ? IMPOSSIBLE : -1;
                    p = at + len;
                }
                case 0x17 -> { // object spawn
                    p += 2 + 1 + 12 + 2;
                    final int data = in.getInt(p);
                    p += 4 + (data > -1 ? 6 : 0);
                }
                case 0x18 -> { // mob spawn
                    p += 2 + 1 + 12 + 3 + 6;
                    p = skipMetadata(in, p);
                }
                case 0x1D -> { // destroy
                    final int count = in.getByte(p);
                    if (count < 0) return IMPOSSIBLE;
                    p += 1 + count * 4;
                }
                case 0x33 -> { // chunk
                    if (in.getUnsignedByte(p) > 3) return IMPOSSIBLE;
                    p += 1 + 4 + 2 + 4 + 3;
                    final int size = in.getInt(p) & 0x3FFFFFFF;
                    if (size > 4 * 1024 * 1024) return IMPOSSIBLE;
                    p += 4 + size;
                }
                default -> {
                    return -1;
                }
            }
            return p <= in.writerIndex() ? p - at : -1;
        } catch (NotPossible e) {
            return IMPOSSIBLE;
        } catch (IndexOutOfBoundsException e) {
            return -1;
        }
    }

    /** Bytes that cannot be what they are read as. */
    private static final class NotPossible extends RuntimeException {
        NotPossible() {
            super(null, null, false, false);
        }
    }

    private static int skipString(final ByteBuf in, final int p, final int max) {
        final int len = in.getShort(p);
        if (len < 0 || len > max) throw new NotPossible();
        return p + 2 + len * 2;
    }

    /** Length of an LCE chat packet at {@code at}: -1 if not plausible, -2 if not all there. */
    private static int chatLength(final ByteBuf in, final int at) {
        final int end = in.writerIndex();
        if (at + 5 > end) return -2;
        final int type = in.getShort(at + 1), counts = in.getShort(at + 3);
        if (type < 0 || type > 100 || (counts & 0xFF00) != 0 || ((counts >> 4) & 0xF) > 4 || (counts & 0xF) > 4) return -1;
        int p = at + 5;
        for (int i = 0; i < ((counts >> 4) & 0xF); i++) {
            if (p + 2 > end) return -2;
            final int n = in.getShort(p);
            if (n < 0 || n > 1024) return -1;
            p += 2 + n * 2;
        }
        p += (counts & 0xF) * 4;
        return p > end ? -2 : p - at;
    }

    private static int skipMetadata(final ByteBuf in, int p) {
        for (int n = 0; n < 32; n++) {
            final int header = in.getUnsignedByte(p++);
            if (header == 0x7F) return p;
            switch (header >> 5) {
                case 0 -> p += 1;
                case 1 -> p += 2;
                case 2, 3 -> p += 4;
                case 4 -> {
                    final int len = in.getShort(p);
                    if (len < 0 || len > 1024) throw new NotPossible();
                    p += 2 + len * 2;
                }
                case 5 -> p = skipItem(in, p);
                case 6 -> p += 12;
                default -> throw new NotPossible();
            }
        }
        throw new NotPossible(); // no end marker: not metadata
    }

    private static int skipItem(final ByteBuf in, int p) {
        final int item = in.getShort(p);
        p += 2;
        if (item < 0) return p;
        p += 1 + 2;
        final int nbt = in.getShort(p);
        p += 2;
        if (nbt > 0) p += nbt;
        return p;
    }

    /** A block position that can be in an LCE world (they are small). */
    private static boolean inWorld(final int x, final int y, final int z) {
        return Math.abs((long) x) < 32768 && Math.abs((long) z) < 32768 && y >= 0 && y < 256;
    }

    /** An entity position (3 ints, 1/32 blocks) that can be in an LCE world. */
    private static boolean nearWorld(final ByteBuf in, final int at) {
        return Math.abs((long) in.getInt(at)) < 32768 * 32 && Math.abs((long) in.getInt(at + 4)) < 4096 * 32 && Math.abs((long) in.getInt(at + 8)) < 32768 * 32;
    }

    /** Length of packets with a fixed size (with the id byte), 0 for others. */
    private static int fixedLength(final int id) {
        return switch (id) {
            case 0x00 -> 5;          // keep alive
            case 0x10 -> 3;          // held item
            case 0x04 -> 17;         // time
            case 0x06 -> 13;         // spawn position
            case 0x08 -> 12;         // health
            case 0x32 -> 10;         // chunk visibility
            case 0x16 -> 9;          // collect item
            case 0x29 -> 9;          // mob effect
            case 0x35 -> 13;         // block change
            case 0x3D -> 19;         // level event
            case 0x3E -> 25;         // sound
            case 0x46 -> 3;          // game event
            case 0x47 -> 18;         // lightning
            case 0x12, 0x23, 0x26, 0x2A -> 6; // int entity id + byte
            case 0x1E, 0xA2, 0xA4 -> 3;
            case 0xA3 -> 4;
            case 0xA5, 0x20 -> 5;
            case 0x1F -> 6;
            case 0x21 -> 8;
            case 0x22 -> 17;
            case 0x27 -> 10;
            case 0xC9 -> 12;         // player info
            case 0x1A -> 19;         // xp orb
            case 0x2B -> 9;          // experience
            case 0x36 -> 15;         // tile event (chests, pistons, note blocks)
            case 0x37 -> 18;         // block break progress
            case 0x69 -> 6;          // window property
            case 0x0D -> 42;         // our position
            case 0x65 -> 2;          // close window
            case 0x6A -> 5;          // answer to a click
            case 0x85 -> 14;         // sign editor
            case 0x9B -> 17;         // chunk area
            case 0xCA -> 10;         // abilities
            default -> 0;
        };
    }

    /**
     * How believable a packet starting at {@code at} is: +2 if it is for an entity that exists, -1 if it names an unknown
     * entity, 0 if it has no entity id (or not enough bytes are there yet).
     */
    private int nextPacketScore(final ByteBuf in, final int at) {
        final int id = in.getUnsignedByte(at);
        final int end = in.writerIndex();
        switch (id) {
            case 0x05 -> { // equipment: entity, slot 0..4, item id (or -1)
                if (at + 9 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final int slot = in.getShort(at + 5), item = in.getShort(at + 7);
                if (slot < 0 || slot > 4 || item < -1 || item >= 4096) return IMPOSSIBLE;
                return known(in.getInt(at + 1)) ? 2 : -2;
            }
            case 0x12, 0x16, 0x23, 0x26, 0x28, 0x29, 0x2A, 0x2C -> { // int entity id
                if (at + 5 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final int e = in.getInt(at + 1);
                return known(e) ? 2 : -2;
            }
            case 0x1E, 0x1F, 0x20, 0x21, 0x22 -> { // short entity id
                if (at + 3 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final int e = in.getUnsignedShort(at + 1);
                return known(e) ? 2 : -2;
            }
            case 0x33 -> { // chunk: flags, int x, short y, int z, 3 sizes, int length, then zlib data
                if (at + 20 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                if (in.getUnsignedByte(at + 1) > 3) return IMPOSSIBLE;
                final int len = in.getInt(at + 15) & 0x3FFFFFFF;
                if (len == 0) return 1;
                return in.getUnsignedByte(at + 19) == 0x78 ? 2 : IMPOSSIBLE;
            }
            case 0x27 -> { // attach: rider and vehicle (-1 = none) must exist, type 0 / 1
                if (at + 10 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final int rider = in.getInt(at + 1), vehicle = in.getInt(at + 5), type = in.getUnsignedByte(at + 9);
                return known(rider) && (vehicle == -1 || known(vehicle)) && type <= 1 ? 2 : -2;
            }
            case 0x08 -> { // health (only ever about us): health, food 0..20, saturation 0..20, damage source
                if (at + 12 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final float health = in.getFloat(at + 1), saturation = in.getFloat(at + 7);
                final int food = in.getShort(at + 5);
                return health >= 0 && health <= 1000 && (health == 0 || health >= 0.001F) && food >= 0 && food <= 20
                        && saturation >= 0 && saturation <= 20 ? 0 : IMPOSSIBLE;
            }
            case 0x32 -> { // chunk visibility: a sensible chunk, visible 0 / 1
                if (at + 10 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final int cx = in.getInt(at + 1), cz = in.getInt(at + 5), v = in.getUnsignedByte(at + 9);
                return Math.abs(cx) < 2048 && Math.abs(cz) < 2048 && v <= 1 ? 1 : IMPOSSIBLE;
            }
            case 0x03 -> { // chat: message type, string / int counts, strings of a sensible length
                final int len = chatLength(in, at);
                if (len == -2) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                return len > 0 ? 2 : IMPOSSIBLE;
            }
            case 0x04 -> { // time: world age and day time, both small positive numbers
                if (at + 17 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final long age = in.getLong(at + 1), time = in.getLong(at + 9);
                return age >= 0 && age < (1L << 40) && Math.abs(time) < (1L << 40) ? 1 : IMPOSSIBLE;
            }
            case 0x18 -> { // mob spawn: a real mob type
                if (at + 16 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final int type = in.getUnsignedByte(at + 3);
                return type >= 48 && type <= 120 && nearWorld(in, at + 4) ? 1 : IMPOSSIBLE;
            }
            case 0x09 -> { // respawn: dimension, game mode (+ 8 hardcore), world height
                if (at + 5 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final int dim = in.getByte(at + 1), mode = in.getUnsignedByte(at + 2), height = in.getShort(at + 3);
                return dim >= -1 && dim <= 1 && (mode & ~8) <= 2 && height > 0 && height <= 512 ? 1 : IMPOSSIBLE;
            }
            case 0x36 -> { // tile event: int x, short y, int z, 2 bytes, short block
                if (at + 15 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                return inWorld(in.getInt(at + 1), in.getShort(at + 5), in.getInt(at + 7)) ? 1 : IMPOSSIBLE;
            }
            case 0x37 -> { // block break progress: int entity, int x, int y, int z, byte
                if (at + 18 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                return inWorld(in.getInt(at + 5), in.getInt(at + 9), in.getInt(at + 13)) ? 1 : IMPOSSIBLE;
            }
            case 0x17 -> { // object spawn: short entity, type, position
                if (at + 16 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final int type = in.getUnsignedByte(at + 3);
                return type >= 1 && type <= 100 && nearWorld(in, at + 4) ? 1 : IMPOSSIBLE;
            }
            case 0x1A -> { // xp orb: int entity, position, short value
                if (at + 19 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final int e = in.getInt(at + 1), value = in.getShort(at + 17);
                return e >= 0 && e < 32768 && nearWorld(in, at + 5) && value >= 0 ? 2 : IMPOSSIBLE;
            }
            case 0x14, 0x19 -> { // player / painting: int entity, then the name
                if (at + 7 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final int e = in.getInt(at + 1), name = in.getShort(at + 5);
                return e >= 0 && e < 32768 && name > 0 && name <= 32 ? 2 : IMPOSSIBLE;
            }
            case 0x1D -> { // destroy: count, int entities
                if (at + 6 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                if (in.getByte(at + 1) < 0) return IMPOSSIBLE;
                return in.getByte(at + 1) == 0 ? -1 : known(in.getInt(at + 2)) ? 2 : -2;
            }
            case 0x06 -> { // world spawn
                if (at + 13 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                return inWorld(in.getInt(at + 1), in.getInt(at + 5), in.getInt(at + 9)) ? -3 : IMPOSSIBLE; // rare
            }
            case 0x35 -> { // block change: int x, byte y, int z, short block, byte data
                if (at + 13 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                return inWorld(in.getInt(at + 1), 0, in.getInt(at + 6)) && in.getUnsignedShort(at + 10) < 256 ? 1 : IMPOSSIBLE;
            }
            case 0x34 -> { // chunk tiles update: short chunk x, z
                if (at + 6 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                return Math.abs(in.getShort(at + 1)) < 2048 && Math.abs(in.getShort(at + 3)) < 2048 ? 0 : IMPOSSIBLE;
            }
            case 0x3D -> { // level event: 1000 - 2999 and LCE's own 9000s, int x, byte y, int z, int data, bool
                if (at + 19 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final int event = in.getInt(at + 1);
                return event >= 1000 && event < 10000 && inWorld(in.getInt(at + 5), 0, in.getInt(at + 10)) && in.getUnsignedByte(at + 18) <= 1 ? 1 : IMPOSSIBLE;
            }
            case 0x3E -> { // sound: id, position in 1/8 blocks, volume, pitch
                if (at + 25 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final float volume = in.getFloat(at + 17), pitch = in.getFloat(at + 21);
                return in.getInt(at + 1) >= 0 && in.getInt(at + 1) < 1024 && volume >= 0 && volume <= 10000 && pitch >= 0 && pitch < 100 ? 2 : IMPOSSIBLE;
            }
            case 0x46 -> { // game event
                if (at + 3 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                return in.getUnsignedByte(at + 1) < 32 ? -3 : IMPOSSIBLE; // rare
            }
            case 0x10 -> { // held item
                if (at + 3 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                return in.getUnsignedShort(at + 1) < 9 ? -3 : IMPOSSIBLE; // rare
            }
            case 0xFF -> { // a disconnect in the middle of the stream is unlikely
                return -1;
            }
            case 0x1C, 0xA2, 0xA3, 0xA4, 0xA5 -> { // 11 bit entity id
                if (at + 3 > end) throw new IndexOutOfBoundsException("velocity: waiting for the next packet");
                final int e = in.getUnsignedShort(at + 1) & 0x7FF;
                return known(smallId(e)) ? 1 : -1;
            }
            case 0x01, 0x02, 0x07, 0x0A, 0x65, 0x85, 0x96, 0x97, 0x98, 0x99, 0x9C, 0x9E, 0x9F, 0xA6, 0xA7, 0xCE, 0xCF, 0xD0, 0xD1 -> {
                return -3; // rare while playing
            }
            case 0x00 -> {
                return -1;
            }
            default -> {
                return 0;
            }
        }
    }

    // ------------------------------------------------------------------ entity movement (LCE rotations are relative)

    private void entityOnly(final int eid, final List<ByteBuf> out) {
        final ByteBuf b = pkt(0x1E);
        b.writeInt(eid(eid));
        out.add(b);
    }

    /**
     * Dropped items and experience orbs -> {x, y, z} in 1/32 blocks, as the server sent them. The server rounds positions
     * down: an item on a block is at 64.12499..., sent as 1/32 lower, so for newer clients its bottom was inside the block
     * and it fell through until the server sent the position again (every 3 seconds). Block surfaces are at even 1/32: an
     * odd height is rounded up again.
     */
    private final Map<Integer, int[]> resting = new HashMap<>();

    private static int surface(final int y) {
        return y + (y & 1);
    }

    /** The y move the client gets for a move of an item; Integer.MIN_VALUE when it does not fit a move packet. */
    private int restingMove(final int[] p, final int dx, final int dy, final int dz) {
        final int before = surface(p[1]);
        p[0] += dx;
        p[1] += dy;
        p[2] += dz;
        final int move = surface(p[1]) - before;
        return move < -128 || move > 127 ? Integer.MIN_VALUE : move;
    }

    private void restingTeleport(final int eid, final int[] p, final List<ByteBuf> out) {
        final byte[] r = this.rotations.computeIfAbsent(eid, k -> new byte[2]);
        final ByteBuf b = pkt(0x22);
        b.writeInt(eid(eid));
        b.writeInt(p[0]).writeInt(surface(p[1])).writeInt(p[2]);
        b.writeByte(r[0]).writeByte(r[1]);
        out.add(b);
    }

    private void relMove(final int eid, final byte dx, final byte serverDy, final byte dz, final List<ByteBuf> out) {
        final int[] item = this.resting.get(eid);
        final int dy = item == null ? serverDy : restingMove(item, dx, serverDy, dz);
        if (dy == Integer.MIN_VALUE) {
            restingTeleport(eid, item, out);
            return;
        }
        if (this.locator != null) this.locator.move(eid, dx, dy, dz);
        moveVehicle(eid, dx, dy, dz, false);
        final ByteBuf b = pkt(0x1F);
        b.writeInt(eid(eid));
        b.writeByte(dx);
        b.writeByte(dy);
        b.writeByte(dz);
        out.add(b);
    }

    private byte[] rotate(final int eid, final byte dYaw, final byte dPitch) {
        final byte[] r = this.rotations.computeIfAbsent(eid, k -> new byte[2]);
        r[0] = (byte) (r[0] + dYaw);
        r[1] = (byte) (r[1] + dPitch);
        return r;
    }

    private void look(final int eid, final byte dYaw, final byte dPitch, final List<ByteBuf> out) {
        final byte[] r = rotate(eid, dYaw, dPitch);
        final ByteBuf b = pkt(0x20);
        b.writeInt(eid(eid));
        b.writeByte(r[0]);
        b.writeByte(r[1]);
        out.add(b);
    }

    private void lookMove(final int eid, final byte dx, final byte serverDy, final byte dz, final byte dYaw, final byte dPitch, final List<ByteBuf> out) {
        final int[] item = this.resting.get(eid);
        final int dy = item == null ? serverDy : restingMove(item, dx, serverDy, dz);
        if (dy == Integer.MIN_VALUE) {
            rotate(eid, dYaw, dPitch);
            restingTeleport(eid, item, out);
            return;
        }
        if (this.locator != null) this.locator.move(eid, dx, dy, dz);
        moveVehicle(eid, dx, dy, dz, false);
        final byte[] r = rotate(eid, dYaw, dPitch);
        final ByteBuf b = pkt(0x21);
        b.writeInt(eid(eid));
        b.writeByte(dx);
        b.writeByte(dy);
        b.writeByte(dz);
        b.writeByte(r[0]);
        b.writeByte(r[1]);
        out.add(b);
    }

    // ------------------------------------------------------------------ vehicles

    /** Vehicle entity id -> {x, y, z} in 1/32 blocks. */
    private final Map<Integer, int[]> vehiclePos = new HashMap<>();
    /** Vehicle entity id -> top of the vehicle above its position, in blocks. */
    private final Map<Integer, Double> vehicleTop = new HashMap<>();
    private int riding = -1;
    /** The last position the server sent while we were riding (where it puts us when we get out). */
    private ByteBuf dismountPosition;
    private long dismountPositionAt;
    /** The Java client's last rotation (from its move packets). */
    float clientYaw, clientPitch;

    private void trackVehicle(final int eid, final double top, final int x, final int y, final int z) {
        if (top < 0) {
            this.vehicleTop.remove(eid);
            this.vehiclePos.remove(eid);
            return;
        }
        this.vehicleTop.put(eid, top);
        this.vehiclePos.put(eid, new int[]{x, y, z});
    }

    /** debug: moves the server sent for the vehicle we ride since the last status line */
    private int statVehicleMoves;

    private void moveVehicle(final int eid, final int dx, final int dy, final int dz, final boolean absolute) {
        if (eid == this.riding) this.statVehicleMoves++;
        final int[] p = this.vehiclePos.get(eid);
        if (p == null) return;
        if (absolute) {
            p[0] = dx;
            p[1] = dy;
            p[2] = dz;
        } else {
            p[0] += dx;
            p[1] += dy;
            p[2] += dz;
        }
    }

    /**
     * Getting out of a vehicle: the LCE server does not send a new position (the LCE client puts itself on top of the
     * vehicle, Entity::ride). Java clients wait for the server, so they stayed inside the vehicle. Do what the LCE client does.
     */
    private void dismount(final List<ByteBuf> out) {
        if (this.dismountPosition != null) {
            final ByteBuf pos = this.dismountPosition;
            this.dismountPosition = null;
            this.riding = -1;
            // the stand-up teleport comes right before the dismount; an older position is from the ride, not where we stand
            if (System.currentTimeMillis() - this.dismountPositionAt < 1000) {
                // the exact spot the server teleported us to (the client must confirm it exactly, see PlayerConnection::handleMovePlayer)
                out.add(pos);
                if (this.debug) debugLog("Dismounted: placed where the server put us");
            } else {
                pos.release();
                if (this.debug) debugLog("Dismounted: no fresh position from the server, position left alone");
            }
            return;
        }
        final int[] p = this.vehiclePos.get(this.riding);
        final Double top = this.vehicleTop.get(this.riding);
        this.riding = -1;
        if (p == null || top == null) return;
        final double feet = p[1] / 32.0 + top;
        final ByteBuf b = pkt(0x0D);
        b.writeDouble(p[0] / 32.0);
        b.writeDouble(feet + 1.62);
        b.writeDouble(feet);
        b.writeDouble(p[2] / 32.0);
        b.writeFloat(this.clientYaw);
        b.writeFloat(this.clientPitch);
        b.writeBoolean(false);
        out.add(b);
        if (this.debug) debugLog("Dismounted: placed on top of the vehicle at y " + feet);
    }

    // ------------------------------------------------------------------ chunks

    /**
     * LCE sends the spawn position about 2 seconds before the chunks around it. The client gets it at once (holding it
     * left newer clients at 0,0) and starts falling meanwhile: on a slab it sank into the slab. Once the chunks around
     * the spawn are there (or after a few seconds), a client that sank below the spawn without walking away gets the
     * spawn position again.
     */
    private static final long SPAWN_CHECK_MS = 5000;
    private final java.util.Set<Long> loadedChunks = new java.util.HashSet<>();
    final ChunkCache chunkCache = new ChunkCache();
    private int statChunksIn, statChunksOut, statRestored;
    private long statAt, lastServerPacket;

    /** Debug: every 5 seconds a line with the chunks that came and went and where the client is. */
    void debugStatus() {
        if (!this.debug) return;
        final long now = System.currentTimeMillis();
        if (this.statAt == 0) this.statAt = now;
        if (now - this.statAt < 5000) return;
        final int cx = (int) Math.floor(this.clientX) >> 4, cz = (int) Math.floor(this.clientZ) >> 4;
        int missing = 0;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (!this.loadedChunks.contains(chunkKey(cx + dx, cz + dz))) missing++;
            }
        }
        debugLog(String.format("status: client at %.1f %.1f %.1f (chunk %d %d), chunks +%d (%d kept ones) -%d in %ds, %d loaded, %d kept, %d of 25 around the client missing, last server packet %dms ago%s",
                this.clientX, this.clientY, this.clientZ, cx, cz, this.statChunksIn, this.statRestored, this.statChunksOut, (now - this.statAt) / 1000,
                this.loadedChunks.size(), this.chunkCache.size(), missing, this.lastServerPacket == 0 ? -1 : now - this.lastServerPacket,
                this.tpHold ? ", teleport hold" : "") + ridingStatus());
        this.statChunksIn = 0;
        this.statVehicleMoves = 0;
        this.statChunksOut = 0;
        this.statRestored = 0;
        this.statAt = now;
    }
    private String ridingStatus() {
        if (this.riding < 0) return "";
        final int[] p = this.vehiclePos.get(this.riding);
        return ", riding " + this.riding + (p == null ? " (position unknown)" : String.format(" at %.1f %.1f %.1f", p[0] / 32.0, p[1] / 32.0, p[2] / 32.0))
                + ", " + this.statVehicleMoves + " moves of it";
    }

    /** debug only: the block ids of the chunks as the server sent them (y * 256 + z * 16 + x) */
    private final java.util.Map<Long, byte[]> debugBlocks = new java.util.HashMap<>();
    private int debugYs = 256;

    /** debug only: what the server has around a position (block ids, 3 x 3 columns from y-1 to y+2). */
    private String blocksAround(final double px, final double py, final double pz) {
        final int bx = (int) Math.floor(px), by = (int) Math.floor(py), bz = (int) Math.floor(pz);
        final StringBuilder sb = new StringBuilder();
        for (int dy = 2; dy >= -1; dy--) {
            sb.append(" y").append(by + dy).append(":");
            for (int dz = -1; dz <= 1; dz++) {
                sb.append(dz == -1 ? " " : " |");
                for (int dx = -1; dx <= 1; dx++) {
                    final int x = bx + dx, z = bz + dz, y = by + dy;
                    final byte[] c = this.debugBlocks.get(chunkKey(x >> 4, z >> 4));
                    final int i = y * 256 + (z & 15) * 16 + (x & 15);
                    if (c == null || y < 0 || i >= c.length) {
                        sb.append(" ?");
                    } else {
                        final int d = ChunkConverter.dataAt(c, this.debugYs, x & 15, z & 15, y);
                        sb.append(' ').append(c[i] & 0xFF).append(c[i] == 0 ? "" : ":" + d);
                    }
                }
            }
        }
        return sb.toString();
    }
    private boolean expectSpawn = true;
    private ByteBuf spawnPosition;
    private long spawnWaitMs = 1000;
    private long spawnAt;
    /** The client's last position (from its move packets). */
    double clientX, clientY, clientZ;
    boolean clientMoved;

    private static long chunkKey(final int cx, final int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    private void checkSpawn(final List<ByteBuf> out, final boolean timeout) {
        final ByteBuf spawn = this.spawnPosition;
        final double x = spawn.getDouble(1), feet = spawn.getDouble(1 + 16), z = spawn.getDouble(1 + 24);
        if (!timeout) {
            if (System.currentTimeMillis() - this.spawnAt < this.spawnWaitMs) return; // give the client time to fall first
            final int cx = (int) Math.floor(x) >> 4, cz = (int) Math.floor(z) >> 4;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (!this.loadedChunks.contains(chunkKey(cx + dx, cz + dz))
                            && (this.edge == null || !this.edge.drawsSea(this.dimension, cx + dx, cz + dz))) return; // not yet
                }
            }
        }
        this.spawnPosition = null;
        if (this.tpHold) { // the client's moves go on once it is at the teleport position again
            this.tpHold = false;
            this.tpUntil = System.currentTimeMillis() + 1500;
        }
        final double horizontal = (this.clientX - x) * (this.clientX - x) + (this.clientZ - z) * (this.clientZ - z);
        if (this.clientMoved && this.clientY < feet - 0.05 && horizontal < 0.25) {
            spawn.setFloat(1 + 32, this.clientYaw);   // keep where the player looks
            spawn.setFloat(1 + 36, this.clientPitch);
            out.add(spawn);
            if (this.debug) debugLog("Spawn: client sank to y " + this.clientY + ", sent the spawn position (y " + feet + ") again");
        } else {
            spawn.release();
        }
    }

    /**
     * The chunks around a (re)spawn point, all at once (PlayerChunkMap::add); the ones further out come one by one (0x32).
     * After a respawn the Java client has forgotten its chunks, and the server does not send the ones it sent before:
     * send the kept ones. Before this the area was ignored and the world around the respawn point stayed empty.
     */
    private static boolean realSpeed(final float v) {
        return v == 0 || (v >= 0.001F && v <= 1);
    }

    /** A packet with values that cannot be real: dropped, as the LCE client (todd-client) does. Logged even without debug. */
    private void garbage(final String what) {
        if (this.garbageLogged++ < 20) net.raphimc.viaproxy.util.logging.Logger.LOGGER.warn("[LCE] Ignored a garbage packet: " + what);
    }

    private int garbageLogged;

    private void visibleArea(final int minX, final int maxX, final int minZ, final int maxZ, final List<ByteBuf> out) throws Exception {
        if (minX > maxX || minZ > maxZ || (long) maxX - minX > 64 || (long) maxZ - minZ > 64) return; // not plausible
        final List<long[]> chunks = new ArrayList<>();
        final double px = this.spawnPosition != null ? this.spawnPosition.getDouble(1) : this.clientX;
        final double pz = this.spawnPosition != null ? this.spawnPosition.getDouble(1 + 24) : this.clientZ;
        for (int cz = minZ; cz <= maxZ; cz++) {
            for (int cx = minX; cx <= maxX; cx++) {
                if (!wanted(cx, cz) || !this.chunkCache.has(this.dimension, cx, cz)) continue;
                final double dx = cx * 16 + 8 - px, dz = cz * 16 + 8 - pz;
                chunks.add(new long[]{(long) (dx * dx + dz * dz), chunkKey(cx, cz)});
            }
        }
        // The closest ones now, the rest bit by bit: it takes seconds to translate them all, and what the server sent
        // after them (the inventory) had to wait.
        chunks.sort(java.util.Comparator.comparingLong(c -> c[0]));
        for (int i = 0; i < chunks.size(); i++) {
            final long key = chunks.get(i)[1];
            if (i < CHUNKS_NOW) restore(key, out);
            else this.laterChunks.add(key);
        }
        if (!this.laterChunks.isEmpty() && this.sendLater != null) this.after.add(this.sendLater);
        if (this.debug) debugLog("chunk area " + minX + ".." + maxX + " " + minZ + ".." + maxZ + ": " + chunks.size() + " kept chunks sent again");
    }

    private static final int CHUNKS_NOW = 25;
    /** Kept chunks around a respawn point that are still to be sent (closest first). */
    private final java.util.LinkedHashSet<Long> laterChunks = new java.util.LinkedHashSet<>();
    /** Starts sending the laterChunks (set by LceCodec). */
    Runnable sendLater;

    private boolean wanted(final int cx, final int cz) {
        return !this.loadedChunks.contains(chunkKey(cx, cz)) && (this.edge == null || !this.edge.drawsSea(this.dimension, cx, cz));
    }

    private void restore(final long key, final List<ByteBuf> out) throws Exception {
        final int cx = (int) (key >> 32), cz = (int) key;
        if (!wanted(cx, cz) || !this.chunkCache.restore(this.dimension, cx, cz, this.alloc, out)) return;
        this.loadedChunks.add(key);
        this.statChunksIn++;
        this.statRestored++;
    }

    /** The next few of the laterChunks; false when none are left. */
    boolean laterChunks(final int count, final List<ByteBuf> out) throws Exception {
        final java.util.Iterator<Long> it = this.laterChunks.iterator();
        for (int i = 0; i < count && it.hasNext(); i++) {
            final long key = it.next();
            it.remove();
            restore(key, out);
        }
        return !this.laterChunks.isEmpty();
    }

    /** The client's position is what the server thinks too (no teleport on the way, not in a vehicle). */
    boolean positionKnown() {
        return this.clientMoved && this.riding < 0 && !this.tpHold && this.tpUntil == 0;
    }

    private void blockRegion(final ByteBuf in, final List<ByteBuf> out) throws Exception {
        final int flags = in.readUnsignedByte();
        final int x = in.readInt();
        final int y = in.readShort();
        final int z = in.readInt();
        final int xs = in.readUnsignedByte() + 1;
        int ys = in.readUnsignedByte() + 1;
        final int zs = in.readUnsignedByte() + 1;
        final boolean full = (flags & 0x01) != 0;
        if ((flags & 0x02) != 0) ys = 0;
        int size = in.readInt();
        final int levelIdx = (size >> 30) & 3;
        size &= 0x3FFFFFFF;
        if (size > 16 * 1024 * 1024) throw new IllegalStateException("chunk data too big (" + size + " bytes), stream out of sync");
        if (in.readableBytes() < size) throw new IndexOutOfBoundsException("chunk not complete yet");
        final byte[] compressed = new byte[size];
        in.readBytes(compressed);

        if (!sameLevel(levelIdx)) {
            return;
        }
        if (this.edge != null && this.edge.drawsSea(this.dimension, x >> 4, z >> 4)) {
            return; // outside the world: the plugin shows the sea there
        }
        // all bytes are read: from here an IndexOutOfBounds is broken data, not a packet that is not complete yet
        try {
            convertRegion(x, y, z, xs, ys, zs, full, size, compressed, out);
        } catch (IndexOutOfBoundsException e) {
            throw new IllegalStateException("broken chunk data: " + e, e);
        }
    }

    private void convertRegion(final int x, final int y, final int z, final int xs, final int ys, final int zs, final boolean full,
                               final int size, final byte[] compressed, final List<ByteBuf> out) throws Exception {
        final byte[] data = size == 0 ? new byte[0] : ChunkConverter.decompress(compressed);
        if (full) {
            if (this.debug) {
                this.debugBlocks.put(chunkKey(x >> 4, z >> 4), data.clone());
                this.debugYs = ys;
            }
            out.add(ChunkConverter.fullChunk(this.alloc, x >> 4, z >> 4, ys, data, this.dimension == 0));
            FlowerPots.inChunk(this.alloc, x >> 4, z >> 4, ys, data, out);
            this.chunkCache.full(this.dimension, x >> 4, z >> 4, size == 0 ? null : compressed, ys);
            this.loadedChunks.add(chunkKey(x >> 4, z >> 4));
            this.statChunksIn++;
            if (this.spawnPosition != null) checkSpawn(out, false);
        } else {
            ChunkConverter.partialRegion(this.alloc, x, y, z, xs, ys, zs, data, out::add);
        }
    }

    // ------------------------------------------------------------------ passthrough

    /**
     * Copies a packet whose layout is the same in LCE and 1.6.4.
     * b=byte s=short i=int l=long f=float d=double S=string
     */
    private void copy(final ByteBuf in, final List<ByteBuf> out, final int id, final String spec) {
        final ByteBuf b = pkt(id);
        try {
            for (int i = 0; i < spec.length(); i++) {
                switch (spec.charAt(i)) {
                    case 'b' -> b.writeByte(in.readByte());
                    case 's' -> b.writeShort(in.readShort());
                    case 'i', 'f' -> b.writeInt(in.readInt());
                    case 'e' -> b.writeInt(eid(in.readInt()));
                    case 'l', 'd' -> b.writeLong(in.readLong());
                    case 'S' -> Types.writeString(b, Types.readString(in));
                    default -> throw new IllegalStateException("bad spec " + spec);
                }
            }
        } catch (Exception | Error e) {
            b.release();
            throw e;
        }
        out.add(b);
    }

    static void skipLogin(final ByteBuf in) {
        in.readInt();
        Types.readString(in);
        Types.readString(in);
        in.skipBytes(8 + 4 + 1 + 1 + 1 + 8 + 8 + 1 + 4 + 1 + 4 + 1 + 4 + 4 + 1 + 1 + 4 + 2 + 1);
    }

    static void skipPreLogin(final ByteBuf in) {
        in.readShort();
        Types.readString(in);
        in.skipBytes(1 + 4);
        final int players = in.readUnsignedByte();
        in.skipBytes(players * 8 + 14 + 4 + 1 + 4);
    }

    private static volatile boolean debugOn;

    static void debugLog(final String s) {
        if (debugOn) net.raphimc.viaproxy.util.logging.Logger.LOGGER.info("[LCE] " + s);
    }

}
