package io.github.goeroesmonk.java2lce.net;

import io.github.goeroesmonk.java2lce.LceConfig;
import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.minecraft.GameProfile;
import net.raphimc.vialegacy.protocol.release.r1_7_6_10tor1_8.Protocolr1_7_6_10Tor1_8;
import net.raphimc.vialegacy.protocol.release.r1_7_6_10tor1_8.storage.TablistStorage;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import net.raphimc.viaproxy.util.logging.Logger;

import java.util.concurrent.TimeUnit;

/**
 * Sits between the socket and ViaProxy's "sizer" (in place of ViaLegacy's pre-netty splitter).
 * <p>
 * Wire format of the LCE Windows64 / Revelations network layer:
 * <ul>
 *     <li>server -> client: one byte "small id" right after the TCP connection is accepted</li>
 *     <li>then both directions: frames of [u32 big endian length][bytes]; the frames together form a stream of
 *     LCE packets (1 byte id + fields, Java 1.6.4 style, no length prefix)</li>
 * </ul>
 * Login: client PreLogin(2) -> server PreLogin(2) -> client Login(1) -> server Login(1) -> play.
 */
public final class LceCodec extends ChannelDuplexHandler {

    public static final String NAME = "lce-codec";

    private static final int MAX_FRAME = 4 * 1024 * 1024;
    private static final int MAX_PENDING = 32 * 1024 * 1024;
    private static final int JAVA_PROTOCOL = 78; // 1.6.4

    private enum State {HANDSHAKE, PRE_LOGIN, LOGIN, PLAY, PING, CLOSED}

    private final LceConfig config;
    private ByteBuf net;
    private ByteBuf stream;
    private boolean gotSmallId;
    private State state = State.HANDSHAKE;
    private String userName = "Player";
    private LceToJava toJava;
    private JavaToLce toLce;

    // skin sent to the server (Java -> LCE)
    private JavaSkin.Skin skin;
    private boolean loginHadSkin;
    private boolean skinAnnounced;

    // the last server packets, for the log when the stream gets out of sync
    private static final int HISTORY = 32;
    private final int[] historyIds = new int[HISTORY];
    private final byte[][] historyBytes = new byte[HISTORY][];
    private final int[] historyLens = new int[HISTORY];
    private int historyPos;

    public LceCodec(final LceConfig config) {
        this.config = config;
    }

    @Override
    public void handlerAdded(final ChannelHandlerContext ctx) {
        this.ctx = ctx;
        this.net = ctx.alloc().buffer();
        this.stream = ctx.alloc().buffer();
        this.toJava = new LceToJava(ctx.alloc(), this.config.debug());
        if (this.config.locatorBar()) this.toJava.locator = new Locator(ctx.channel(), this.config.debug());
        this.toJava.lceSkins = this.config.lceSkins();
        this.toJava.skins = new PlayerSkins(ctx.channel(), this.config.debug()); // also the tab list
        if (this.config.worldBorder()) this.toJava.edge = new WorldEdge(ctx.channel(), ctx.alloc(), this.config.debug());
        this.toJava.presence = new Presence(this.config.joinLeaveMessages() ? io.github.goeroesmonk.java2lce.LcePlugin.messages() : null,
                this.toJava.skins);
        this.toJava.toServer = packet -> toServer(ctx, packet);
        this.toJava.sendLater = () -> sendLaterChunks(ctx);
        this.toJava.sounds = new ClientSounds(ctx.channel());
        this.toLce = new JavaToLce(ctx.alloc(), this.toJava);
        this.toJava.items = new PlayerItems(() -> {
            final ProxyConnection proxy = ProxyConnection.fromChannel(ctx.channel());
            return proxy == null ? null : proxy.getUserConnection();
        }, this.config.debug());
        this.toJava.crafting = new CraftingTracker(ctx.alloc(), packet -> {
            if (this.state == State.PLAY && ctx.channel().isActive()) toVia(ctx, packet);
            else packet.release();
        }, packet -> toServer(ctx, packet), ctx.executor(), this.toJava.items, this.config.debug());
        this.toJava.recipes = new RecipePlacer(ctx.alloc(), this.toJava.crafting, packet -> toServer(ctx, packet),
                // after the packets of this read: the client drops it when the window comes later
                (window, recipe) -> ctx.executor().schedule(() -> {
                    if (ctx.channel().isActive()) RecipeBook.ghost(ctx.channel(), window, recipe);
                }, 50, TimeUnit.MILLISECONDS), this.config.debug());
    }

    @Override
    public void handlerRemoved(final ChannelHandlerContext ctx) {
        release();
    }

    @Override
    public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
        release();
        super.channelInactive(ctx);
    }

    private void release() {
        if (this.net != null) {
            this.net.release();
            this.net = null;
        }
        if (this.stream != null) {
            this.stream.release();
            this.stream = null;
        }
        if (this.toJava != null) this.toJava.release();
        if (this.pendingAbort != null) {
            this.pendingAbort.release();
            this.pendingAbort = null;
        }
        cancelStopRetry();
        this.acks.clear();
        this.ackForNextPacket = null;
        for (final HeldChange h : this.heldChanges.values()) {
            h.timer.cancel(false);
            h.release();
        }
        this.heldChanges.clear();
    }

    // ------------------------------------------------------------------ digging

    private static final long ABORT_HOLD_MS = 120;
    /** An "abort digging" packet (LCE) held back for a moment, see handleClientPacket. */
    private ByteBuf pendingAbort;
    private int abortX, abortY, abortZ;

    /** Sends the held abort now (into out, to keep the order, or on its own when out is null). */
    private void flushAbort(final ChannelHandlerContext ctx, final ByteBuf out) {
        final ByteBuf abort = this.pendingAbort;
        if (abort == null) return;
        this.pendingAbort = null;
        if (out != null) {
            out.writeInt(abort.readableBytes());
            out.writeBytes(abort);
            abort.release();
        } else if (this.state == State.PLAY && ctx.channel().isActive()) {
            toServer(ctx, abort);
        } else {
            abort.release();
        }
    }

    // ================================================================== server -> proxy

    @Override
    public void channelRead(final ChannelHandlerContext ctx, final Object msg) throws Exception {
        if (!(msg instanceof ByteBuf buf)) {
            super.channelRead(ctx, msg);
            return;
        }
        try {
            if (this.net == null || this.state == State.CLOSED) {
                return;
            }
            this.net.writeBytes(buf);
        } finally {
            buf.release();
        }
        process(ctx);
    }

    /** Parses the buffered server data (also called again after waiting for our skin at login). */
    private void process(final ChannelHandlerContext ctx) {
        if (this.net == null || this.state == State.CLOSED) return;
        try {
            if (!this.gotSmallId) {
                if (!this.net.isReadable()) return;
                final int smallId = this.net.readUnsignedByte();
                this.gotSmallId = true;
                if (this.config.debug()) Logger.LOGGER.info("[LCE] Assigned small id " + smallId);
                if (this.toJava.presence != null) this.toJava.presence.selfSmallId = smallId;
            }
            while (this.net.readableBytes() >= 4) {
                final int len = this.net.getInt(this.net.readerIndex());
                if (len <= 0 || len > MAX_FRAME) {
                    throw new IllegalStateException("Invalid LCE frame length " + len);
                }
                if (this.net.readableBytes() < 4 + len) break;
                this.net.skipBytes(4);
                this.stream.writeBytes(this.net, len);
            }
            this.net.discardSomeReadBytes();

            while (this.stream.isReadable() && this.state != State.CLOSED) {
                this.stream.markReaderIndex();
                final int start = this.stream.readerIndex();
                final int id = this.stream.readUnsignedByte();
                try {
                    if (!handleServerPacket(ctx, id)) {
                        throw new IllegalStateException("Unknown LCE packet id " + id + " (0x" + Integer.toHexString(id) + ")" + history());
                    }
                } catch (IndexOutOfBoundsException incomplete) {
                    this.stream.resetReaderIndex();
                    if (incomplete instanceof LceToJava.VelocityWait && !this.retryScheduled) {
                        // the server may send nothing more for a while: decide after the wait anyway
                        this.retryScheduled = true;
                        ctx.executor().schedule(() -> {
                            this.retryScheduled = false;
                            process(ctx);
                        }, LceToJava.velocityWaitMs() + 5, TimeUnit.MILLISECONDS);
                    }
                    if (this.config.debug() && this.stream.readableBytes() > 256 * 1024) {
                        Logger.LOGGER.info("[LCE] still waiting for packet 0x" + Integer.toHexString(id) + " with " + this.stream.readableBytes() + " bytes buffered: " + incomplete);
                    }
                    // no packet is this big: a misread length, the game would just freeze
                    if (this.stream.readableBytes() > MAX_PENDING) {
                        this.stream.skipBytes(1); // history() expects to be right after the id
                        throw new IllegalStateException("LCE packet " + id + " (0x" + Integer.toHexString(id) + ") never completes, stream out of sync" + history());
                    }
                    break;
                }
                if (this.stream != null) remember(id, start);
            }
            if (this.stream != null) this.stream.discardSomeReadBytes();
        } catch (Throwable t) {
            String last = "";
            // those with a message of their own have it already
            if (this.stream != null && !String.valueOf(t.getMessage()).contains("Last packets")) {
                try {
                    last = history();
                } catch (Throwable ignored) {
                }
            }
            Logger.LOGGER.error("LCE connection error" + last, t);
            fail(ctx, "§cLCE protocol error: " + t.getMessage());
        }
    }

    private void remember(final int id, final int start) {
        final int len = Math.max(Math.min(this.stream.readerIndex() - start, 96), 0);
        byte[] b = this.historyBytes[this.historyPos];
        if (b == null) b = this.historyBytes[this.historyPos] = new byte[96]; // reused: no allocation per packet
        this.stream.getBytes(start, b, 0, len);
        this.historyIds[this.historyPos] = id;
        this.historyLens[this.historyPos] = len;
        this.historyPos = (this.historyPos + 1) % HISTORY;
    }

    private String history() {
        final StringBuilder sb = new StringBuilder("\nLast packets before it (oldest first, max 96 bytes each):");
        for (int i = 0; i < HISTORY; i++) {
            final int k = (this.historyPos + i) % HISTORY;
            if (this.historyBytes[k] == null) continue;
            sb.append("\n  0x").append(Integer.toHexString(this.historyIds[k])).append(": ").append(ByteBufUtil.hexDump(this.historyBytes[k], 0, this.historyLens[k]));
        }
        final int r = this.stream.readerIndex() - 1;
        final int n = Math.min(this.stream.writerIndex() - r, 96);
        sb.append("\n  unknown: ").append(ByteBufUtil.hexDump(this.stream, r, Math.max(n, 0)));
        return sb.toString();
    }

    /**
     * @return false for unknown packet ids
     */
    private boolean handleServerPacket(final ChannelHandlerContext ctx, final int id) throws Exception {
        if ((id == 0x9A || id == 0xA0) && this.state != State.PING) {
            return handleTextureRequest(ctx, id);
        }
        switch (this.state) {
            case PLAY -> {
                final boolean known = this.toJava.translate(id, this.stream, b -> toVia(ctx, b));
                if (this.toJava.crashText) {
                    this.toJava.crashText = false;
                    if (this.config.chatCrash()) { // no disconnect packet to the server, like a real crash
                        Logger.LOGGER.info("LCE: left the server, this chat message crashes LCE clients (chat-crash in the config)");
                        fail(ctx, "§cMinecraft has crashed\n§7std::out_of_range: stoi argument out of range");
                    }
                }
                return known;
            }
            case PRE_LOGIN, PING -> {
                if (id == 0x02) {
                    this.stream.readShort(); // netcode version
                    Types.readString(this.stream);
                    this.stream.skipBytes(1 + 4);
                    final int players = this.stream.readUnsignedByte();
                    this.stream.skipBytes(players * 8 + 14 + 4 + 1 + 4);
                    if (this.state == State.PING) {
                        answerPing(ctx, "§aLCE Revelations server", players);
                    } else {
                        sendLogin(ctx);
                    }
                    return true;
                }
                return handleLoginPhase(ctx, id);
            }
            case LOGIN -> {
                if (id == 0x01) {
                    if (waitForSkin(ctx)) throw new IndexOutOfBoundsException("waiting for our skin");
                    if (!this.compressed) {
                        if (!this.compressing) {
                            this.compressing = JoinGuard.compress(ctx.channel(), () -> ctx.executor().execute(() -> {
                                this.compressed = true;
                                process(ctx);
                            }));
                            this.compressed = !this.compressing;
                        }
                        if (!this.compressed) throw new IndexOutOfBoundsException("waiting for the compression");
                    }
                    JoinGuard.watch(ctx.channel());
                    final int entityId = this.stream.readInt();
                    Types.readString(this.stream); // user name (empty)
                    final String levelType = Types.readString(this.stream);
                    this.stream.readLong(); // seed
                    final int gameMode = this.stream.readInt();
                    final int dimension = this.stream.readByte();
                    this.stream.readByte(); // map height
                    final int maxPlayers = this.stream.readUnsignedByte();
                    this.stream.skipBytes(8 + 8 + 1 + 4);
                    final int difficulty = this.stream.readByte();
                    this.stream.skipBytes(4 + 1 + 4 + 4 + 1); // instance, player index, skin, cape, guest
                    final boolean newSeaLevel = this.stream.readBoolean();
                    final int privileges = this.stream.readInt();
                    final int xzSize = this.stream.readShort();
                    final int hellScale = this.stream.readUnsignedByte();
                    if (this.toJava.edge != null) this.toJava.edge.world(xzSize, hellScale, newSeaLevel, levelType.equalsIgnoreCase("flat"));
                    this.state = State.PLAY;
                    logPrivileges(privileges);
                    Logger.LOGGER.info("LCE: joined as " + this.userName + " (entity " + entityId + ", game mode " + gameMode + ", dimension " + dimension + ")");
                    installTablist(ctx);
                    toVia(ctx, this.toJava.javaLogin(entityId, levelType, gameMode & 0x7, dimension, difficulty, maxPlayers));
                    RecipeBook.send(ctx.channel(), this.config.debug());
                    this.toJava.selfName = this.userName;
                    if (this.toJava.skins != null) this.toJava.skins.self(this.userName);
                    if (this.skin != null && !this.loginHadSkin) announceSkin(ctx);
                    return true;
                }
                return handleLoginPhase(ctx, id);
            }
            default -> {
                // HANDSHAKE: the server should not talk before our PreLogin; skip known harmless packets
                return handleLoginPhase(ctx, id);
            }
        }
    }

    private boolean handleLoginPhase(final ChannelHandlerContext ctx, final int id) throws Exception {
        switch (id) {
            case 0x00 -> { // keep alive: answer it ourselves
                final int value = this.stream.readInt();
                final ByteBuf b = ctx.alloc().buffer(5);
                b.writeByte(0x00);
                b.writeInt(value);
                toServer(ctx, b);
                return true;
            }
            case 0xFF -> {
                final int reason = this.stream.readInt();
                final String text = io.github.goeroesmonk.java2lce.data.LceText.disconnect(reason);
                if (this.state == State.PING) {
                    answerPing(ctx, "§c" + text, 0);
                } else {
                    fail(ctx, "§c" + text);
                }
                return true;
            }
            case 0xFA -> {
                Types.readString(this.stream);
                final int len = this.stream.readShort();
                if (len > 0 && len < Short.MAX_VALUE) this.stream.skipBytes(len);
                return true;
            }
            default -> {
                // Anything else before the login finished: translate and drop (keeps the stream in sync)
                return this.toJava.translate(id, this.stream, ByteBuf::release);
            }
        }
    }

    private void sendLogin(final ChannelHandlerContext ctx) {
        final long xuid = this.config.xuidFor(this.userName);
        final ByteBuf b = ctx.alloc().buffer();
        b.writeByte(0x01);
        b.writeInt(JAVA_PROTOCOL);
        Types.writeString(b, this.userName);
        Types.writeString(b, "");   // level type
        b.writeLong(0);             // seed
        b.writeInt(0);              // game type
        b.writeByte(0);             // dimension
        b.writeByte(0);             // map height
        b.writeByte(0);             // max players
        b.writeLong(xuid);          // offline xuid
        b.writeLong(xuid);          // online xuid
        b.writeBoolean(false);      // friends only UGC
        b.writeInt(0);              // UGC players version
        b.writeByte(1);             // difficulty
        b.writeInt(0);              // multiplayer instance id
        b.writeByte(0);             // player index
        b.writeInt(this.skin != null ? this.skin.skinId() : 0); // skin
        this.loginHadSkin = this.skin != null;
        b.writeInt(0);              // cape
        b.writeBoolean(false);      // guest
        b.writeBoolean(false);      // new sea level
        b.writeInt(0);              // game privileges
        b.writeShort(320);          // xz size
        b.writeByte(8);             // hell scale
        toServer(ctx, b);
        this.state = State.LOGIN;
    }

    /**
     * The host's per player privileges (Player::EPlayerGamePrivileges). They only apply when the host turned "Trust
     * Players" off, and belong to the XUID: with xuid=auto the server sees a new player.
     */
    private void logPrivileges(final int p) {
        final StringBuilder no = new StringBuilder();
        if ((p & 1) != 0) no.append(" mine,");
        if ((p & (1 << 1)) != 0) no.append(" build,");
        if ((p & (1 << 11)) == 0) no.append(" use doors / switches,");
        if ((p & (1 << 12)) == 0) no.append(" use containers,");
        Logger.LOGGER.info("LCE: privileges 0x" + Integer.toHexString(p) + (no.length() == 0 ? ""
                : " - if the host has \"Trust Players\" off you can't" + no.substring(0, no.length() - 1)
                + " (the host can change this; privileges belong to your xuid, see the config)"));
    }

    /** Our player list storage in ViaLegacy (keeps our own entry, with our skin). */
    private void installTablist(final ChannelHandlerContext ctx) {
        try {
            final ProxyConnection proxy = ProxyConnection.fromChannel(ctx.channel());
            final UserConnection user = proxy == null ? null : proxy.getUserConnection();
            if (user == null || !user.getProtocolInfo().getPipeline().contains(Protocolr1_7_6_10Tor1_8.class)) return;
            final TablistStorage old =
                    user.get(TablistStorage.class);
            // ViaLegacy looks it up by its own class
            user.getStoredObjects().put(TablistStorage.class, new LceTablist(user, old, () -> this.selfTexture != null
                    ? new GameProfile.Property("textures", this.selfTexture[0], this.selfTexture[1]) : null,
                    () -> this.toJava != null && this.toJava.skins != null));
        } catch (Throwable t) {
            Logger.LOGGER.warn("LCE: could not set up the player list: " + t);
        }
    }

    // ------------------------------------------------------------------ skin

    /**
     * The client keeps the first player list entry it gets for itself, so the login waits (up to 3 s) until our skin
     * was looked up.
     */
    private boolean waitForSkin(final ChannelHandlerContext ctx) {
        if (this.skinDone) return false;
        final long now = System.currentTimeMillis();
        if (this.loginWaitStart == 0) {
            this.loginWaitStart = now;
            ctx.executor().schedule(() -> process(ctx), SKIN_WAIT_MS + 50, TimeUnit.MILLISECONDS);
        }
        return now - this.loginWaitStart < SKIN_WAIT_MS;
    }

    private static final long SKIN_WAIT_MS = 2000;
    private boolean retryScheduled;
    private static final java.util.BitSet NOISY = new java.util.BitSet(256);
    static {
        for (int id : new int[]{0x00, 0x04, 0x18, 0x1c, 0x1d, 0x1f, 0x20, 0x21, 0x22, 0x23, 0x28, 0x2c, 0x33}) NOISY.set(id);
    }
    private boolean skinDone;
    /** The client is told about the compression / knows about it, see JoinGuard. */
    private boolean compressing, compressed;
    /** Our signed Mojang textures (value, signature) for our own player list entry, or null. */
    private String[] selfTexture;
    private long loginWaitStart;

    private void onSkin(final ChannelHandlerContext ctx, final JavaSkin.Skin skin) {
        this.skinDone = true;
        if (this.state == State.CLOSED || !ctx.channel().isActive()) return;
        if (skin != null && skin.texture() != null) {
            this.selfTexture = skin.texture();
            if (this.toJava.skins != null) this.toJava.skins.selfTexture(skin.texture()[0], skin.texture()[1]);
        }
        final boolean upload = skin != null && skin.png() != null; // skin=none: only shown to ourselves
        if (upload) {
            this.skin = skin;
            Logger.LOGGER.info("LCE: sending your skin to the server as " + skin.path() + " (" + skin.png().length + " bytes)");
        }
        if (this.state == State.LOGIN && this.loginWaitStart != 0) {
            process(ctx); // the login waited for it (and announces the skin)
        } else if (upload && this.state == State.PLAY) {
            announceSkin(ctx);
        }
        // HANDSHAKE / PRE_LOGIN: the login packet carries it; LOGIN: announced when the login finishes
    }

    /**
     * TextureChange: tells the server (and through it everybody) our skin; the server then asks for the image.
     */
    private void announceSkin(final ChannelHandlerContext ctx) {
        if (this.skinAnnounced) return;
        this.skinAnnounced = true;
        final ByteBuf b = ctx.alloc().buffer();
        b.writeByte(0x9D);
        b.writeInt(this.toJava.serverEntityId);
        b.writeByte(0); // e_TextureChange_Skin
        Types.writeJavaUtf(b, this.skin.path());
        toServer(ctx, b);
    }

    /**
     * Texture (0x9A) / TextureAndGeometry (0xA0). With no data it is a request: answer it when it asks for our skin.
     * Images of other players are dropped (Java clients can't use them).
     */
    private boolean handleTextureRequest(final ChannelHandlerContext ctx, final int id) {
        final String name = Types.readJavaUtf(this.stream);
        if (id == 0x9A) {
            final int n = this.stream.readShort();
            if (n > 0) this.stream.skipBytes(n);
            if (n == 0) answerTexture(ctx, id, name);
        } else {
            this.stream.readInt(); // skin id
            final int n = this.stream.readShort();
            if (n > 0) this.stream.skipBytes(n);
            this.stream.readInt(); // anim override
            final int boxes = this.stream.readShort();
            if (boxes > 0) this.stream.skipBytes(boxes * (2 + 8 * 4));
            if (n == 0) answerTexture(ctx, id, name);
        }
        return true;
    }

    private void answerTexture(final ChannelHandlerContext ctx, final int id, final String name) {
        if (this.skin == null || !name.equals(this.skin.path())) {
            if (this.config.debug()) Logger.LOGGER.info("[LCE] server asked for unknown texture " + name);
            return;
        }
        if (this.config.debug()) Logger.LOGGER.info("[LCE] server asked for our skin " + name + ", sending it");
        final byte[] png = this.skin.png();
        final ByteBuf b = ctx.alloc().buffer(png.length + 32);
        b.writeByte(id);
        Types.writeJavaUtf(b, name);
        if (id == 0xA0) b.writeInt(this.skin.skinId());
        b.writeShort(png.length);
        b.writeBytes(png);
        if (id == 0xA0) {
            b.writeInt(0);   // anim override
            b.writeShort(0); // no extra boxes
        }
        toServer(ctx, b);
    }

    private void sendPreLogin(final ChannelHandlerContext ctx, final String name) {
        final ByteBuf b = ctx.alloc().buffer();
        b.writeByte(0x02);
        b.writeShort(this.config.netcodeVersion());
        Types.writeString(b, name);
        b.writeByte(0);             // friends only bits
        b.writeInt(0);              // UGC players version
        b.writeByte(0);             // player xuid count
        b.writeZero(14);            // unique save name
        b.writeInt(0);              // server settings
        b.writeByte(0);             // host index
        b.writeInt(0);              // texture pack id
        toServer(ctx, b);
    }

    private void answerPing(final ChannelHandlerContext ctx, final String motd, final int players) {
        final String response = "§1\0" + JAVA_PROTOCOL + "\0" + "LCE Revelations" + "\0" + motd + "\0" + players + "\0" + 8;
        toVia(ctx, LceToJava.kick(ctx.alloc(), response));
        this.state = State.CLOSED;
        ctx.channel().close();
    }

    private void fail(final ChannelHandlerContext ctx, final String reason) {
        if (this.state == State.CLOSED) return;
        final State old = this.state;
        this.state = State.CLOSED;
        if (old == State.PING) {
            toVia(ctx, LceToJava.kick(ctx.alloc(), "§1\0" + JAVA_PROTOCOL + "\0LCE Revelations\0" + reason + "\00\00"));
        } else {
            toVia(ctx, LceToJava.kick(ctx.alloc(), reason));
        }
        ctx.channel().close();
    }

    /**
     * Hands a 1.6.4 packet (id + data) to ViaProxy, with the VarInt length the "sizer" expects.
     */
    private void toVia(final ChannelHandlerContext ctx, final ByteBuf packet) {
        try {
            if (this.config.debug()) {
                final int pid = packet.getUnsignedByte(packet.readerIndex());
                // not the packets that come hundreds of times a second: the log itself would make the game lag
                if (!NOISY.get(pid)) Logger.LOGGER.info("[LCE] -> via 0x" + Integer.toHexString(pid) + " (" + packet.readableBytes() + " bytes)");
            }
            // Via reads the packet id as a VarInt, pre-netty ids are one unsigned byte
            final int id = packet.readUnsignedByte();
            final boolean doorTop = id == 0x35 && isDoorTop(packet);
            final ByteBuf pots = pots(id, packet);
            long changeKey = 0;
            boolean changeAir = false;
            if (id == 0x35 && packet.readableBytes() >= 12) {
                final int ri = packet.readerIndex();
                changeKey = blockKey(packet.getInt(ri), packet.getUnsignedByte(ri + 4), packet.getInt(ri + 5));
                changeAir = packet.getShort(ri + 9) == 0;
            }
            final int idLen = id >= 0x80 ? 2 : 1;
            final ByteBuf framed = ctx.alloc().buffer(packet.readableBytes() + idLen + 5);
            Types.writeVarInt(framed, packet.readableBytes() + idLen);
            Types.writeVarInt(framed, id);
            framed.writeBytes(packet);
            if (id == 0x09) otherWorld();
            if (id == 0x35 && !doorTop) noteBlockUpdate(changeKey, changeAir);
            if (id == 0x35) {
                if (changeAir) this.finished.remove(changeKey);
                if (changeAir && this.retryStop != null && this.retryKey == changeKey) cancelStopRetry();
                final HeldChange old = this.heldChanges.remove(changeKey);
                if (old != null) {
                    old.timer.cancel(false);
                    old.release();
                }
                final Long stopAt = this.stopped.get(changeKey);
                if (!changeAir && stopAt != null && System.currentTimeMillis() - stopAt < STOP_WINDOW_MS) {
                    // The client broke this block and the server did not (yet): it sends the block back, and breaks it a
                    // moment later. Java clients showed the block again for that moment. Hold the old block back, an air
                    // update in the meantime replaces it.
                    final long key = changeKey;
                    final HeldChange held = new HeldChange(framed, pots);
                    held.timer = ctx.executor().schedule(() -> {
                        if (this.heldChanges.get(key) == held) {
                            this.heldChanges.remove(key);
                            if (ctx.channel().isActive() && this.state == State.PLAY) {
                                ctx.fireChannelRead(held.packet);
                                if (held.pots != null) ctx.fireChannelRead(held.pots);
                            } else {
                                held.release();
                            }
                        }
                    }, HOLD_BLOCK_MS, TimeUnit.MILLISECONDS);
                    this.heldChanges.put(key, held);
                    refused(ctx, key);
                    if (this.config.debug()) Logger.LOGGER.info("[LCE] dig: block that comes back held for a moment");
                    return;
                }
            }
            if (doorTop || id == 0x85) {
                // Sign editor (0x85): the LCE server opens it before it sends the placed sign block, and newer clients
                // close a sign editor right away when there is no sign. Hand it over after the block.
                // Door top (0x35): LCE answers a click on a door's top half with that (unchanged) top half first and sends the changed
                // bottom half a tick later. Java clients draw the door from the bottom half, so the door flicked back.
                // Hand the top half over after the bottom half.
                final int world = this.worlds;
                ctx.executor().schedule(() -> {
                    if (ctx.channel().isActive() && this.state == State.PLAY && world == this.worlds) {
                        ctx.fireChannelRead(framed);
                    } else {
                        framed.release();
                    }
                }, doorTop ? DOOR_TOP_DELAY_MS : SIGN_EDITOR_DELAY_MS, TimeUnit.MILLISECONDS);
                return;
            }
            if (id == 0x34) noteChunkUpdate(framed);
            ctx.fireChannelRead(framed);
            if (pots != null) ctx.fireChannelRead(pots);
            if (id == 0x35 || id == 0x34) flushAcks(); // after the update: the client has the server's block then
        } finally {
            packet.release();
        }
    }

    /** The plants of the flower pots in a block change packet (after the id), with their lengths for ViaProxy; null when there are none. */
    private ByteBuf pots(final int id, final ByteBuf p) {
        if (id != 0x35 && id != 0x34) return null;
        final int r = p.readerIndex();
        ByteBuf all = null;
        if (id == 0x35) {
            if (p.readableBytes() < 12 || p.getShort(r + 9) != FlowerPots.POT) return null;
            all = frame(all, FlowerPots.packet(this.ctx.alloc(), p.getInt(r), p.getUnsignedByte(r + 4), p.getInt(r + 5), p.getUnsignedByte(r + 11)));
        } else {
            final int x = p.getInt(r) << 4, z = p.getInt(r + 4) << 4, count = p.getUnsignedShort(r + 8);
            for (int i = r + 14; i < r + 14 + count * 4; i += 4) {
                final int rec = p.getInt(i);
                if ((rec >>> 4 & 0xFFF) != FlowerPots.POT) continue;
                all = frame(all, FlowerPots.packet(this.ctx.alloc(), x + (rec >>> 28), rec >>> 16 & 0xFF, z + (rec >>> 24 & 15), rec & 15));
            }
        }
        return all;
    }

    private ByteBuf frame(final ByteBuf to, final ByteBuf packet) {
        final ByteBuf out = to == null ? this.ctx.alloc().buffer() : to;
        final int id = packet.readUnsignedByte();
        Types.writeVarInt(out, packet.readableBytes() + (id >= 0x80 ? 2 : 1));
        Types.writeVarInt(out, id);
        out.writeBytes(packet);
        packet.release();
        return out;
    }

    /** Counts the respawns. */
    private int worlds;

    /** A respawn or another dimension: what was dug in the old one is not to be dug or shown in the new one. */
    private void otherWorld() {
        this.worlds++;
        cancelStopRetry();
        if (this.pendingAbort != null) {
            this.pendingAbort.release();
            this.pendingAbort = null;
        }
        for (final HeldChange h : this.heldChanges.values()) {
            h.timer.cancel(false);
            h.release();
        }
        this.heldChanges.clear();
        this.stopped.clear();
        this.finished.clear();
        this.openDig = null;
    }

    private boolean sendingLater;

    /** The kept chunks around a respawn point: a few at a time, so other packets get through in between. */
    private void sendLaterChunks(final ChannelHandlerContext ctx) {
        if (this.sendingLater) return;
        this.sendingLater = true;
        ctx.executor().schedule(() -> {
            this.sendingLater = false;
            if (this.state != State.PLAY || !ctx.channel().isActive()) return;
            final java.util.List<ByteBuf> out = new java.util.ArrayList<>();
            boolean more = true;
            try {
                more = this.toJava.laterChunks(8, out);
            } catch (Exception e) {
                Logger.LOGGER.warn("LCE: could not send a kept chunk again: " + e);
            }
            for (ByteBuf b : out) toVia(ctx, b);
            if (more) sendLaterChunks(ctx);
        }, 20, TimeUnit.MILLISECONDS);
    }

    private static final long DOOR_TOP_DELAY_MS = 120;
    private static final long STOP_WINDOW_MS = 1500;
    private static final long HOLD_BLOCK_MS = 2200;
    private static final long STOP_RETRY_MS = 150;
    private static final int STOP_RETRIES = 12;

    private static final class HeldChange {
        final ByteBuf packet;
        java.util.concurrent.ScheduledFuture<?> timer;

        final ByteBuf pots; // null: none

        HeldChange(final ByteBuf packet, final ByteBuf pots) {
            this.packet = packet;
            this.pots = pots;
        }

        void release() {
            this.packet.release();
            if (this.pots != null) this.pots.release();
        }
    }

    /** Blocks the client finished breaking (key -> time), and block updates held back for them. */
    private final java.util.Map<Long, Long> stopped = new java.util.HashMap<>();
    private final java.util.Map<Long, HeldChange> heldChanges = new java.util.HashMap<>();

    /** The last "finished breaking" packet, sent again while the server has not broken the block. */
    private ByteBuf retryStop;
    private long retryKey;
    private int retryCount;

    private void cancelStopRetry() {
        if (this.retryStop != null) {
            this.retryStop.release();
            this.retryStop = null;
        }
    }

    private void startStopRetry(final ChannelHandlerContext ctx, final ByteBuf lce) {
        cancelStopRetry();
        final int ri = lce.readerIndex();
        this.retryKey = blockKey(lce.getInt(ri + 2), lce.getUnsignedByte(ri + 6), lce.getInt(ri + 7));
        final ByteBuf mine = lce.copy();
        this.retryStop = mine;
        this.retryCount = 0;
        ctx.executor().schedule(() -> retryStop(ctx, mine), STOP_RETRY_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * The Java client finishes a block a little before the LCE server thinks it is done and the server drops that. Tell it
     * again until it has broken the block (an air update, see toVia) or a new block was started.
     */
    private void retryStop(final ChannelHandlerContext ctx, final ByteBuf mine) {
        if (this.retryStop != mine || this.state != State.PLAY || !ctx.channel().isActive()) return;
        if (++this.retryCount > STOP_RETRIES) {
            cancelStopRetry();
            return;
        }
        if (this.config.debug()) Logger.LOGGER.info("[LCE] dig: block not broken yet, finish sent again (" + this.retryCount + ")");
        this.stopped.put(this.retryKey, System.currentTimeMillis()); // the server answers with the old block again: hold that back too
        toServer(ctx, mine.copy());
        ctx.executor().schedule(() -> retryStop(ctx, mine), STOP_RETRY_MS, TimeUnit.MILLISECONDS);
    }

    private static final long LATE_MS = 200, LATE_MAX_MS = 2000;

    private static final class Finished {
        final byte[] dig; // 1.6.4 "finished digging" (after the id)
        final long at = System.currentTimeMillis();
        long next; // when to dig it again, 0: the server did not refuse it

        Finished(final byte[] dig) {
            this.dig = dig;
        }
    }

    /** Blocks the client finished that are not broken yet. */
    private final java.util.Map<Long, Finished> finished = new java.util.LinkedHashMap<>();

    /** The server sent a finished block back: it breaks it a moment later, or dropped it. */
    private void refused(final ChannelHandlerContext ctx, final long key) {
        final Finished f = this.finished.get(key);
        if (f == null || f.next != 0) return;
        f.next = System.currentTimeMillis() + LATE_MS;
        ctx.executor().schedule(() -> digLateIdle(ctx), LATE_MS + 5, TimeUnit.MILLISECONDS);
    }

    /**
     * The server finishes only one block later than the client; the others it refuses meanwhile are dropped, and came
     * back. Dig them once more. Only while the client is not digging: the server knows one block at a time.
     */
    private void digLateAgain(final ByteBuf out) {
        final long now = System.currentTimeMillis();
        this.finished.values().removeIf(f -> now - f.at > LATE_MAX_MS);
        for (final Finished f : this.finished.values()) {
            if (f.next == 0 || now < f.next) continue;
            f.next = now + LATE_MS;
            for (int action = 0; action <= 2; action += 2) {
                out.writeInt(1 + f.dig.length).writeByte(0x0E).writeByte(action).writeBytes(f.dig, 1, f.dig.length - 1);
            }
            this.stopped.put(blockKey(io.netty.buffer.Unpooled.wrappedBuffer(f.dig).getInt(1), f.dig[5] & 0xFF, io.netty.buffer.Unpooled.wrappedBuffer(f.dig).getInt(6)), now);
            return; // one at a time
        }
    }

    private void digLateIdle(final ChannelHandlerContext ctx) {
        if (this.state != State.PLAY || !ctx.channel().isActive()) return;
        if (this.openDig == null && this.pendingAbort == null) {
            final ByteBuf out = ctx.alloc().buffer();
            digLateAgain(out);
            if (out.isReadable()) ctx.writeAndFlush(out);
            else out.release();
        }
        for (final Finished f : this.finished.values()) {
            if (f.next == 0) continue;
            if (!this.lateScheduled) {
                this.lateScheduled = true;
                ctx.executor().schedule(() -> {
                    this.lateScheduled = false;
                    digLateIdle(ctx);
                }, 50, TimeUnit.MILLISECONDS);
            }
            return;
        }
    }

    private boolean lateScheduled;

    /** The dig the client started and neither finished nor aborted yet (1.6.4 packet after the id), null when none. */
    private byte[] openDig;

    /**
     * A client that breaks a block at once only says that it started. When the server thinks the block takes longer, it
     * waited for the rest and the block came back (or stayed there, invisible). A client that starts another block without
     * finishing or aborting the last one broke that one: tell the server it is finished. It ignores that when the block is
     * gone already.
     */
    private void finishInstantBreak(final ChannelHandlerContext ctx, final ByteBuf packet, final ByteBuf out) {
        final int r = packet.readerIndex();
        final byte[] last = this.openDig;
        final byte[] dig = new byte[11];
        packet.getBytes(r, dig);
        this.openDig = dig[0] == 0 ? dig : null;
        if (dig[0] == 2) this.finished.put(blockKey(packet.getInt(r + 1), packet.getUnsignedByte(r + 5), packet.getInt(r + 6)), new Finished(dig));
        if (dig[0] != 0 || this.toJava.gameMode == 1) return;
        if (last != null) finishLast(ctx, packet, out, last);
        digLateAgain(out);
    }

    private void finishLast(final ChannelHandlerContext ctx, final ByteBuf packet, final ByteBuf out, final byte[] last) {
        final int r = packet.readerIndex();
        final ByteBuf old = io.netty.buffer.Unpooled.wrappedBuffer(last);
        final long key = blockKey(old.getInt(1), old.getUnsignedByte(5), old.getInt(6));
        if (key == blockKey(packet.getInt(r + 1), packet.getUnsignedByte(r + 5), packet.getInt(r + 6))) return;
        flushAbort(ctx, out); // keep the order
        last[0] = 2;
        out.writeInt(1 + last.length).writeByte(0x0E).writeBytes(last);
        this.finished.put(key, new Finished(last));
        this.stopped.put(key, System.currentTimeMillis()); // the server may send the block back before it breaks it
        for (final PendingAck a : this.acks) {
            if (a.kind == PendingAck.START && a.clicked == key && !a.done) a.kind = PendingAck.FINISH; // only air answers it
        }
    }

    private static long blockKey(final int x, final int y, final int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | (y & 0xFFF);
    }
    private static final long BLOCK_ACK_MAX_MS = 2500;
    private static final long ACK_GRACE_MS = 1500;
    private ChannelHandlerContext ctx;

    /**
     * A click the client waits for a confirmation of. The client predicts what a click does (a broken block, a placed
     * block, an open door) and, when it gets the confirmation, shows the last block the server sent for it, or the old
     * block when the server sent nothing yet. A confirmation also counts for every older click, so it may only be sent when
     * the server answered all of them.
     */
    private static final class PendingAck {
        static final int UNKNOWN = 0, NOTHING = 1, PLACE = 2, START = 3, FINISH = 4;
        final Runnable ack;
        final long deadline;
        int kind = UNKNOWN;
        long clicked, placed;
        boolean done, clickedSeen;

        PendingAck(final Runnable ack, final long deadline) {
            this.ack = ack;
            this.deadline = deadline;
        }
    }

    private final java.util.ArrayDeque<PendingAck> acks = new java.util.ArrayDeque<>();
    /** The confirmation whose client packet comes next (see handleClientPacket). */
    private PendingAck ackForNextPacket;

    /** Called on the event loop by {@link DelayedBlockAck}. */
    void queueBlockAck(final Runnable ack) {
        final PendingAck p = new PendingAck(ack, System.currentTimeMillis() + BLOCK_ACK_MAX_MS);
        this.acks.add(p);
        this.ackForNextPacket = p;
        if (this.ctx != null) this.ctx.executor().schedule(this::flushAcks, BLOCK_ACK_MAX_MS + 20, TimeUnit.MILLISECONDS);
    }

    /** Sends the newest confirmation whose click and all older clicks are answered (or waited for long enough). */
    private void flushAcks() {
        final long now = System.currentTimeMillis();
        PendingAck last = null;
        while (!this.acks.isEmpty()) {
            final PendingAck p = this.acks.peek();
            if (!p.done && now < p.deadline) break;
            this.acks.poll();
            if (p == this.ackForNextPacket) this.ackForNextPacket = null;
            last = p;
        }
        if (last != null) last.ack.run();
    }

    /** The 1.6.4 client packet that came with a confirmation: what it waits for. */
    private void classifyAck(final PendingAck a, final int id, final ByteBuf p) {
        final int r = p.readerIndex();
        a.kind = PendingAck.NOTHING;
        if (id == 0x0F && p.readableBytes() >= 11) { // use item (on a block)
            final int x = p.getInt(r), y = p.getUnsignedByte(r + 4), z = p.getInt(r + 5), face = p.getUnsignedByte(r + 9);
            if (face == 255) { // eating, a bow, ...: no block change
                a.done = true;
                return;
            }
            final int dx = face == 4 ? -1 : face == 5 ? 1 : 0, dy = face == 0 ? -1 : face == 1 ? 1 : 0, dz = face == 2 ? -1 : face == 3 ? 1 : 0;
            a.kind = PendingAck.PLACE;
            a.clicked = blockKey(x, y, z);
            a.placed = blockKey(x + dx, y + dy, z + dz);
        } else if (id == 0x0E && p.readableBytes() >= 11) { // dig
            final int status = p.getUnsignedByte(r);
            final long key = blockKey(p.getInt(r + 1), p.getUnsignedByte(r + 5), p.getInt(r + 6));
            if (status == 0) {
                a.kind = PendingAck.START;
                a.clicked = key;
            } else if (status == 2) {
                a.kind = PendingAck.FINISH;
                a.clicked = key;
            } else if (status == 1) {
                // stopped digging: the start of that block is not waiting for anything any more
                for (final PendingAck o : this.acks) if (o.kind == PendingAck.START && o.clicked == key) o.done = true;
            }
        }
        a.done = a.kind == PendingAck.NOTHING;
    }

    /** A block update from the server (before it goes to the client): which clicks it answers. */
    private void noteBlockUpdate(final long key, final boolean air) {
        for (final PendingAck a : this.acks) {
            if (a.done) continue;
            switch (a.kind) {
                case PendingAck.PLACE -> {
                    if (key == a.placed) {
                        a.done = true;
                    } else if (key == a.clicked && !a.clickedSeen) {
                        // A door, a lever, ... change the clicked block only. When something was placed the server sends the
                        // clicked block first and the placed block after it, sometimes a second later.
                        a.clickedSeen = true;
                        if (this.ctx != null) this.ctx.executor().schedule(() -> {
                            a.done = true;
                            flushAcks();
                        }, ACK_GRACE_MS, TimeUnit.MILLISECONDS);
                    }
                }
                case PendingAck.START -> {
                    if (key == a.clicked) a.done = true;
                }
                case PendingAck.FINISH -> {
                    // only air answers it: an old block means the server has not broken it yet (see retryStop)
                    if (key == a.clicked && air) {
                        a.done = true;
                        for (final PendingAck o : this.acks) if (o.kind == PendingAck.START && o.clicked == key) o.done = true;
                    }
                }
                default -> {
                }
            }
        }
    }

    private void noteChunkUpdate(final ByteBuf framed) {
        if (this.acks.isEmpty()) return;
        final ByteBuf b = framed.duplicate();
        Types.readVarInt(b); // length
        Types.readVarInt(b); // id
        final int cx = b.readInt(), cz = b.readInt(), count = b.readShort();
        b.readInt(); // data size
        for (int n = 0; n < count; n++) {
            final int rec = b.readInt();
            noteBlockUpdate(blockKey((cx << 4) + ((rec >>> 28) & 15), (rec >>> 16) & 0xFF, (cz << 4) + ((rec >>> 24) & 15)), ((rec >>> 4) & 0xFFF) == 0);
        }
    }

    private static final long SIGN_EDITOR_DELAY_MS = 200;

    /**
     * 1.6.4 block change (after the id): int x, byte y, int z, short block, byte meta.
     */
    private static boolean isDoorTop(final ByteBuf p) {
        final int i = p.readerIndex();
        if (p.readableBytes() < 12) return false;
        final int block = p.getShort(i + 9);
        final int meta = p.getUnsignedByte(i + 11);
        return (block == 64 || block == 71) && (meta & 8) != 0;
    }

    private void toServer(final ChannelHandlerContext ctx, final ByteBuf packet) {
        if (this.toJava.crafting != null) this.toJava.crafting.sent(packet);
        ctx.writeAndFlush(frame(ctx, packet));
    }

    private static ByteBuf frame(final ChannelHandlerContext ctx, final ByteBuf packet) {
        try {
            final ByteBuf framed = ctx.alloc().buffer(packet.readableBytes() + 4);
            framed.writeInt(packet.readableBytes());
            framed.writeBytes(packet);
            return framed;
        } finally {
            packet.release();
        }
    }

    // ================================================================== proxy -> server

    // ------------------------------------------------------------------ the plugin's commands (/lce ...)

    private boolean exporting;

    private void say(final ChannelHandlerContext ctx, final String text) {
        if (ctx.channel().isActive()) toVia(ctx, this.toJava.chat(text));
    }

    private void command(final ChannelHandlerContext ctx, final String args) {
        if (!args.equals("export")) {
            say(ctx, "\u00A7e/lce export\u00A77: save the chunks you have seen as a Java world (plugins/java2lce/worlds)");
            return;
        }
        if (this.exporting) {
            say(ctx, "\u00A77The world is being saved already.");
            return;
        }
        final java.util.List<ChunkCache.Snapshot> snapshot = this.toJava.chunkCache.snapshot();
        if (snapshot.isEmpty()) {
            say(ctx, "\u00A7cNo chunks to save yet.");
            return;
        }
        this.exporting = true;
        final String name = "lce-" + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
        final java.io.File dir = new java.io.File(new java.io.File(io.github.goeroesmonk.java2lce.LcePlugin.dataFolder(), "worlds"), name);
        final int x = (int) Math.floor(this.toJava.clientX), y = (int) Math.ceil(this.toJava.clientY), z = (int) Math.floor(this.toJava.clientZ);
        say(ctx, "\u00A77Saving " + snapshot.size() + " chunks...");
        final Thread t = new Thread(() -> {
            String result;
            try {
                final int n = WorldExport.write(dir, name, ChunkCache.columns(snapshot), x, y, z);
                result = "\u00A7aSaved " + n + " chunks to plugins/java2lce/worlds/" + name + "\u00A77 (copy it into your saves folder)";
                Logger.LOGGER.info("LCE: saved " + n + " chunks to " + dir);
            } catch (Throwable e) {
                Logger.LOGGER.error("LCE: could not save the world", e);
                result = "\u00A7cCould not save the world: " + e;
            }
            final String message = result;
            ctx.executor().execute(() -> {
                this.exporting = false;
                say(ctx, message);
            });
        }, "java2lce world export");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ pick block

    PlayerItems items() {
        return this.toJava == null ? null : this.toJava.items;
    }

    /** 1.21.4+ clients: pick block is the server's work. */
    void pickBlock(final int x, final int y, final int z) {
        if (this.state != State.PLAY || !this.ctx.channel().isActive()) return;
        final int block = this.toJava.chunkCache.blockAt(this.toJava.dimension, x, y, z);
        final int item = block < 0 ? -1 : ItemProviders.itemOf(block >> 4, block & 15);
        if (this.config.debug()) Logger.LOGGER.info("[LCE] pick block " + x + " " + y + " " + z + ": " + (block >> 4) + ":" + (block & 15));
        if (item < 0) return;
        final int id = item >> 16, damage = (item & 0xFFFF) == 0xFFFF ? -1 : item & 0xFFFF;
        final PlayerItems items = this.toJava.items;
        final int slot = items.find(id, damage);
        if (slot >= 0) {
            pick(slot);
            return;
        }
        if (this.toJava.gameMode != 1) return;
        final int target = items.pickTarget();
        final PlayerItems.Item old = items.get(PlayerItems.HOTBAR + target);
        final int free = items.freeMainSlot();
        if (!old.empty() && free >= 0) creativeSlot(free, old);
        creativeSlot(PlayerItems.HOTBAR + target, new PlayerItems.Item(id, 1, Math.max(damage, 0), null, 0, 0));
        selectHotbar(target);
    }

    /** Takes the item of an inventory slot into the hand. */
    private void pick(final int slot) {
        if (slot >= PlayerItems.HOTBAR) {
            selectHotbar(slot - PlayerItems.HOTBAR);
            return;
        }
        final int target = this.toJava.items.pickTarget();
        selectHotbar(target);
        toServer(this.ctx, this.toLce.swapWithHotbar(slot, target)); // the server sends the changed slots
    }

    /** 1.13 - 1.21.3 clients find the slot themselves and ask the server to take it into the hand. */
    private boolean pickSlot(final ChannelHandlerContext ctx, final ByteBuf payload) {
        if (!Types.readString(payload).equals("MC|PickItem")) return false;
        if (payload.readShort() < 1) return true;
        final int slot = Types.readVarInt(payload);
        if (slot >= 0 && slot < PlayerItems.HOTBAR) {
            final int windowSlot = slot < 9 ? PlayerItems.HOTBAR + slot : slot;
            ctx.executor().execute(() -> {
                if (this.state == State.PLAY && ctx.channel().isActive()) pick(windowSlot);
            });
        }
        return true;
    }

    /** A click in the recipe book. */
    void placeRecipe(final int window, final int recipe, final boolean all) {
        if (this.state != State.PLAY || !this.ctx.channel().isActive()) return;
        final RecipePlacer recipes = this.toJava.recipes;
        try {
            recipes.place(window, recipe, all);
        } catch (Exception e) {
            Logger.LOGGER.warn("LCE: could not place a recipe: " + e);
            return;
        }
        for (int ms = 500; ms <= 1500; ms += 500) this.ctx.executor().schedule(recipes::retry, ms, TimeUnit.MILLISECONDS);
    }

    private void selectHotbar(final int slot) {
        if (slot == this.toJava.items.selected()) return;
        this.toJava.items.select(slot);
        toServer(this.ctx, this.ctx.alloc().buffer(3).writeByte(0x10).writeShort(slot));
        toVia(this.ctx, this.ctx.alloc().buffer(3).writeByte(0x10).writeShort(slot));
    }

    private void creativeSlot(final int slot, final PlayerItems.Item item) {
        this.toJava.items.set(slot, item);
        final ByteBuf server = this.ctx.alloc().buffer().writeByte(0x6B).writeShort(slot);
        item.write(server);
        final ByteBuf client = this.ctx.alloc().buffer().writeByte(0x67).writeByte(0).writeShort(slot);
        Types.itemLceToJava(server.duplicate().skipBytes(3), client);
        toServer(this.ctx, server);
        toVia(this.ctx, client);
    }

    // ------------------------------------------------------------------ goodbye message

    private boolean goodbyeSent;
    /** The client's disconnect, held back until after the goodbye message. */
    private boolean quitPending;
    private static final long GOODBYE_DELAY_MS = 300;

    /** Sends the held back disconnect (once); closes with {@code promise} afterwards when given. */
    private boolean sendQuit(final ChannelHandlerContext ctx, final ChannelPromise promise) {
        if (!this.quitPending || !ctx.channel().isActive()) return false;
        this.quitPending = false;
        final ByteBuf quit = ctx.alloc().buffer(9);
        quit.writeInt(5).writeByte(0xFF).writeInt(1); // disconnect: quitting
        if (promise != null) {
            ctx.writeAndFlush(quit).addListener(g -> ctx.close(promise));
        } else {
            ctx.writeAndFlush(quit);
        }
        return true;
    }

    /** The goodbye chat message (config goodbye-message), once, while playing. */
    private void writeGoodbye(final ChannelHandlerContext ctx, final ByteBuf out) {
        if (this.goodbyeSent || this.state != State.PLAY || !this.config.goodbyeMessage()) return;
        // a fork server tells every client who left and their clients show a leave message: a goodbye would be a second one
        if (this.toJava.forkServer) return;
        this.goodbyeSent = true;
        final io.github.goeroesmonk.java2lce.LceMessages messages = io.github.goeroesmonk.java2lce.LcePlugin.messages();
        final String text = messages == null ? "" : messages.get("goodbye", this.userName);
        if (text.isEmpty()) return;
        final ByteBuf chat = this.toLce.chat(text);
        out.writeInt(chat.readableBytes());
        out.writeBytes(chat);
        chat.release();
    }

    @Override
    public void close(final ChannelHandlerContext ctx, final ChannelPromise promise) throws Exception {
        // the Java client left without a disconnect packet: say goodbye first
        if (!this.goodbyeSent && this.state == State.PLAY && this.config.goodbyeMessage() && !this.toJava.forkServer && ctx.channel().isActive()) {
            final ByteBuf out = ctx.alloc().buffer();
            writeGoodbye(ctx, out);
            if (out.isReadable()) {
                ctx.writeAndFlush(out).addListener(f -> ctx.executor().schedule(() -> ctx.close(promise), GOODBYE_DELAY_MS, TimeUnit.MILLISECONDS));
                return;
            }
            out.release();
        }
        // ViaProxy closes right after writing the client's last packets (disconnect, goodbye) without flushing them;
        // Netty drops unflushed data on close, so flush first. After a goodbye wait a little, so the server handles
        // the chat message before the disconnect.
        if (ctx.channel().isActive()) {
            final long delay = this.goodbyeSent ? GOODBYE_DELAY_MS : 0;
            ctx.writeAndFlush(io.netty.buffer.Unpooled.EMPTY_BUFFER).addListener(f -> ctx.executor().schedule(() -> {
                if (!sendQuit(ctx, promise)) ctx.close(promise);
            }, delay, TimeUnit.MILLISECONDS));
            return;
        }
        super.close(ctx, promise);
    }

    @Override
    public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) throws Exception {
        if (!(msg instanceof ByteBuf buf)) {
            super.write(ctx, msg, promise);
            return;
        }
        final ByteBuf out = ctx.alloc().buffer();
        try {
            while (buf.isReadable()) {
                final int len = Types.readVarInt(buf);
                final ByteBuf packet = buf.readSlice(len);
                final int id = Types.readVarInt(packet);
                this.handleClientPacket(ctx, id, packet, out);
            }
        } catch (Throwable t) {
            out.release();
            buf.release();
            Logger.LOGGER.error("LCE: could not translate client packet", t);
            promise.setFailure(t);
            return;
        }
        buf.release();
        if (out.isReadable() && this.state != State.CLOSED) {
            ctx.write(out, promise);
        } else {
            out.release();
            promise.setSuccess();
        }
    }

    private void handleClientPacket(final ChannelHandlerContext ctx, final int id, final ByteBuf packet, final ByteBuf out) {
        if (this.state == State.HANDSHAKE) {
            if (id == 0x02) {
                packet.readUnsignedByte(); // protocol
                this.userName = Types.readString(packet);
                this.state = State.PRE_LOGIN;
                JavaSkin.load(this.config.skin(), this.userName)
                        .thenAccept(s -> ctx.channel().eventLoop().execute(() -> onSkin(ctx, s)));
                ctx.channel().eventLoop().execute(() -> sendPreLogin(ctx, this.userName));
            } else if (id == 0xFE) {
                this.state = State.PING;
                ctx.channel().eventLoop().execute(() -> sendPreLogin(ctx, "ViaProxy"));
            }
            return;
        }
        if (this.state != State.PLAY) {
            return;
        }
        if (id == 0x03 && packet.readableBytes() >= 2) {
            final String message = Types.readString(packet.duplicate()).trim();
            if (message.equalsIgnoreCase("/lce") || message.toLowerCase(java.util.Locale.ROOT).startsWith("/lce ")) {
                command(ctx, message.substring(4).trim().toLowerCase(java.util.Locale.ROOT)); // the plugin's own: not to the server
                return;
            }
        }
        if (this.toJava.edge != null && (id == 0x0B || id == 0x0D) && packet.readableBytes() >= 32) {
            final int r = packet.readerIndex();
            this.toJava.edge.playerAt(this.toJava.dimension, packet.getDouble(r), packet.getDouble(r + 24), b -> toVia(ctx, b));
        }
        final boolean refused = id == 0x0F && SelfPlacement.insidePlayer(this.toJava, packet);
        if (this.ackForNextPacket != null && (id == 0x0F || id == 0x0E)) {
            classifyAck(this.ackForNextPacket, id, packet);
            if (refused) this.ackForNextPacket.done = true;
            this.ackForNextPacket = null;
            ctx.executor().execute(this::flushAcks); // after this packet went to the server
        }
        if (refused) {
            if (this.config.debug()) Logger.LOGGER.info("[LCE] place: the block would be inside the player, not sent");
            return;
        }
        if (id == 0x0E && packet.readableBytes() >= 11 && packet.getByte(packet.readerIndex()) <= 2) finishInstantBreak(ctx, packet, out);
        if (id == 0x0E && packet.readableBytes() >= 10 && packet.getByte(packet.readerIndex()) == 2) {
            final int ri = packet.readerIndex();
            final long now = System.currentTimeMillis();
            this.stopped.values().removeIf(t -> now - t > STOP_WINDOW_MS);
            this.stopped.put(blockKey(packet.getInt(ri + 1), packet.getUnsignedByte(ri + 5), packet.getInt(ri + 6)), now);
        }
        if (id == 0xFF && !this.goodbyeSent) {
            writeGoodbye(ctx, out); // leaving: the goodbye message goes first...
            if (out.isReadable()) {
                // ...and the disconnect a moment later, so the server shows the message first. ViaProxy waits for the
                // server to close the connection after the disconnect, so send it ourselves.
                this.quitPending = true;
                ctx.executor().schedule(() -> sendQuit(ctx, null), GOODBYE_DELAY_MS, TimeUnit.MILLISECONDS);
                return;
            }
        }
        if (this.pendingAbort != null) {
            if (id == 0x0E && packet.readableBytes() >= 10 && packet.getByte(packet.readerIndex()) == 0
                    && packet.getInt(packet.readerIndex() + 1) == this.abortX && packet.getUnsignedByte(packet.readerIndex() + 5) == this.abortY
                    && packet.getInt(packet.readerIndex() + 6) == this.abortZ) {
                // The Java client aborts and starts again right away when the item in its hand changed (the server sends
                // the tool again after every block). The server answers an abort by sending the block back, which showed
                // a broken block again for a moment: the abort is not sent when the same block is started again.
                this.pendingAbort.release();
                this.pendingAbort = null;
                if (this.config.debug()) Logger.LOGGER.info("[LCE] dig: abort of the block that is started again dropped");
            } else if (id != 0x0A && id != 0x0B && id != 0x0C && id != 0x0D && id != 0x00 && id != 0x12) {
                flushAbort(ctx, out); // keep the order
            }
        }
        if (id == 0xFA && pickSlot(ctx, packet.duplicate())) return;
        ByteBuf translated = this.toLce.translate(id, packet);
        if (id == 0x0F && translated != null && translated.getUnsignedByte(translated.readerIndex() + 10) == 255) {
            final int wear = this.toJava.items.wearSlot();
            if (wear >= 0) { // the LCE server can't put on armor with a right click: do it in the inventory
                translated.release();
                translated = this.toLce.swapWithHotbar(wear, this.toJava.items.selected());
            }
        }
        final ByteBuf lce = translated;
        if (lce != null && id == 0x0E && lce.readableBytes() >= 11 && lce.getByte(lce.readerIndex() + 1) == 1) {
            // an abort: hold it back for a moment
            flushAbort(ctx, out);
            this.pendingAbort = lce;
            this.abortX = lce.getInt(lce.readerIndex() + 2);
            this.abortY = lce.getUnsignedByte(lce.readerIndex() + 6);
            this.abortZ = lce.getInt(lce.readerIndex() + 7);
            final ByteBuf held = lce;
            ctx.executor().schedule(() -> {
                if (this.pendingAbort == held) flushAbort(ctx, null);
            }, ABORT_HOLD_MS, TimeUnit.MILLISECONDS);
            return;
        }
        if (id == 0x0E && lce != null && lce.readableBytes() >= 12) {
            final int status = lce.getByte(lce.readerIndex() + 1);
            if (status == 0) cancelStopRetry();
            else if (status == 2) startStopRetry(ctx, lce);
        }
        if (this.config.debug() && id != 0x0A && id != 0x0B && id != 0x0C && id != 0x0D && id != 0x00) {
            Logger.LOGGER.info("[LCE] client 0x" + Integer.toHexString(id) + (lce == null ? " dropped" : " -> LCE " + ByteBufUtil.hexDump(lce, lce.readerIndex(), Math.min(lce.readableBytes(), 48))));
        }
        if (lce != null) {
            if (this.toJava.crafting != null) this.toJava.crafting.sent(lce);
            out.writeInt(lce.readableBytes());
            out.writeBytes(lce);
            lce.release();
        }
    }

}
