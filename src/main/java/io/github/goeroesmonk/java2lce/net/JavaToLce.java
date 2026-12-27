package io.github.goeroesmonk.java2lce.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

/**
 * Translates Java 1.6.4 client packets (as produced by ViaLegacy) to LCE packets.
 */
public final class JavaToLce {

    private final ByteBufAllocator alloc;
    private final LceToJava ids;

    public JavaToLce(final ByteBufAllocator alloc, final LceToJava ids) {
        this.alloc = alloc;
        this.ids = ids;
    }

    private ByteBuf pkt(final int id) {
        final ByteBuf b = this.alloc.buffer();
        b.writeByte(id);
        return b;
    }

    private short clickId = 20000;
    /** The window of the drag that went over a crafting grid slot, -1 = none. */
    private int dragWindow = -1;

    /**
     * Swaps a slot of the player's inventory with a hotbar slot (number key). It claims a wrong item like the crafting
     * clicks below, so the server sends the whole window afterwards: the client did not do this click itself.
     */
    ByteBuf swapWithHotbar(final int slot, final int hotbar) {
        final ByteBuf b = pkt(0x66);
        b.writeByte(0).writeShort(slot).writeByte(hotbar).writeShort(this.clickId++).writeByte(2);
        b.writeShort(1).writeByte(1).writeShort(99).writeShort(-1);
        return b;
    }

    public ByteBuf chat(final String message) {
        final ByteBuf b = pkt(0x03);
        b.writeShort(0);        // e_ChatCustom
        b.writeShort(1 << 4);   // 1 string, 0 ints
        Types.writeString(b, message);
        return b;
    }

    /**
     * @param id  1.6.4 packet id (already read)
     * @param in  rest of the packet
     * @return the LCE packet, or null to drop it
     */
    public ByteBuf translate(final int id, final ByteBuf in) {
        // remember the rotation (used when getting out of a vehicle)
        if ((id == 0x0B || id == 0x0D) && in.readableBytes() >= 32) { // position (x, feet y, stance, z)
            this.ids.clientX = in.getDouble(in.readerIndex());
            this.ids.clientY = in.getDouble(in.readerIndex() + 8);
            this.ids.clientZ = in.getDouble(in.readerIndex() + 24);
            this.ids.clientMoved = true;
            this.ids.debugStatus(); // also when the server sends nothing
        }
        if (id == 0x0C && in.readableBytes() >= 8) {
            this.ids.clientYaw = in.getFloat(in.readerIndex());
            this.ids.clientPitch = in.getFloat(in.readerIndex() + 4);
        } else if (id == 0x0D && in.readableBytes() >= 40) {
            this.ids.clientYaw = in.getFloat(in.readerIndex() + 32);
            this.ids.clientPitch = in.getFloat(in.readerIndex() + 36);
        }
        if ((id == 0x0B || id == 0x0D) && (this.ids.tpHold || this.ids.tpUntil != 0) && in.readableBytes() >= 32) {
            final long now = System.currentTimeMillis();
            if (now > this.ids.tpUntil) {
                this.ids.tpHold = false;
                this.ids.tpUntil = 0;
                if (!this.ids.tpQuick) LceToJava.debugLog("Teleport: the client did not get there in time, moves go on");
                this.ids.tpQuick = false;
            } else if (this.ids.tpQuick) {
                if (Math.abs(in.getDouble(in.readerIndex()) - this.ids.tpX) > 0.001
                        || Math.abs(in.getDouble(in.readerIndex() + 8) - this.ids.tpY) > 0.001
                        || Math.abs(in.getDouble(in.readerIndex() + 24) - this.ids.tpZ) > 0.001) {
                    return null; // a move from before the client got the correction
                }
                this.ids.tpQuick = false; // the client's answer to it
                this.ids.tpUntil = 0;
            } else if (this.ids.tpHold) {
                // The chunks are not there yet: the client falls (or walks off). The LCE server only sends the chunks of a
                // new position after it accepted a move there, so tell it the player stands at the teleport position.
                final ByteBuf b = pkt(0x0D);
                b.writeDouble(this.ids.tpX);
                b.writeDouble(this.ids.tpY);
                b.writeDouble(this.ids.tpY + 1.62);
                b.writeDouble(this.ids.tpZ);
                b.writeFloat(this.ids.clientYaw);
                b.writeFloat(this.ids.clientPitch);
                b.writeByte(1); // on the ground
                return b;
            } else if (Math.abs(in.getDouble(in.readerIndex()) - this.ids.tpX) < 3 // near it: the player may be walking already
                    && Math.abs(in.getDouble(in.readerIndex() + 8) - this.ids.tpY) < 3
                    && Math.abs(in.getDouble(in.readerIndex() + 24) - this.ids.tpZ) < 3) {
                this.ids.tpUntil = 0;
                LceToJava.debugLog("Teleport: the client is at the new position");
            } else {
                return null; // an old position
            }
        }
        switch (id) {
            case 0x00 -> {
                final ByteBuf b = pkt(0x00);
                b.writeInt(in.readInt());
                return b;
            }
            case 0x03 -> {
                return chat(Types.readString(in));
            }
            case 0x07 -> { // use entity -> interact
                final ByteBuf b = pkt(0x07);
                b.writeInt(this.ids.serverEid(in.readInt()));
                b.writeInt(this.ids.serverEid(in.readInt()));
                b.writeByte(in.readByte());
                return b;
            }
            case 0x12 -> { // animation
                final ByteBuf b = pkt(0x12);
                b.writeInt(this.ids.serverEid(in.readInt()));
                b.writeByte(in.readByte());
                return b;
            }
            case 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x10, 0x1B, 0x65, 0x6A, 0x6C, 0xCA -> {
                // same layout
                if (id == 0x65 && this.ids.items != null) this.ids.items.closed();
                if (id == 0x65 && this.ids.recipes != null) {
                    this.ids.recipes.closed();
                    this.ids.craftingWindow = -1;
                }
                if (id == 0x10 && this.ids.items != null) this.ids.items.select(in.getShort(in.readerIndex()));
                final ByteBuf b = pkt(id);
                b.writeBytes(in);
                return b;
            }
            case 0x0F -> { // place block
                final int r = in.readerIndex();
                this.ids.clicked(in.getInt(r), in.getUnsignedByte(r + 4), in.getInt(r + 5), in.getByte(r + 9), in.getShort(r + 10));
                final ByteBuf b = pkt(0x0F);
                b.writeInt(in.readInt());
                b.writeByte(in.readByte());
                b.writeInt(in.readInt());
                b.writeByte(in.readByte());
                Types.itemJavaToLce(in, b);
                b.writeByte(in.readByte());
                b.writeByte(in.readByte());
                b.writeByte(in.readByte());
                return b;
            }
            case 0x13 -> { // entity action
                final ByteBuf b = pkt(0x13);
                b.writeInt(this.ids.serverEid(in.readInt()));
                int action = in.readByte();
                if (action == 6) action = 8;      // horse jump -> RIDING_JUMP
                else if (action == 7) action = 9; // open horse inventory -> OPEN_INVENTORY
                b.writeByte(action);
                b.writeInt(in.readInt());
                return b;
            }
            case 0x66 -> { // window click
                final ByteBuf b = pkt(0x66);
                final int window = in.readUnsignedByte();
                final int slot = in.readShort();
                b.writeByte(window);
                b.writeShort(slot);
                final int button = in.readByte();
                b.writeByte(button);
                b.writeShort(in.readShort());
                final int clickType = in.readByte();
                b.writeByte(clickType);
                if (this.ids.items != null) this.ids.items.click(window, slot, button, clickType);
                final boolean inGrid = (window == 0 && slot >= 0 && slot <= 4) || (window == this.ids.craftingWindow && slot >= 0 && slot <= 9);
                // The end of a drag comes with slot -999 (as the start), not with a grid slot: remember where the drag went.
                final boolean dragEnd = clickType == 5 && (button & 3) == 2;
                final boolean gridDragEnd = dragEnd && this.dragWindow == window;
                if (clickType != 5 || (button & 3) != 1) this.dragWindow = -1; // a new drag, its end or another click
                else if (inGrid) this.dragWindow = window;
                final CraftingTracker.Claim claim = this.ids.crafting == null ? null : this.ids.crafting.claim(window, slot, button, clickType);
                if (claim != null) { // the plugin knows better what was clicked (1.17+ clients do not say it)
                    final ByteBuf ignored = this.alloc.buffer();
                    try {
                        Types.itemJavaToLce(in, ignored);
                    } finally {
                        ignored.release();
                    }
                    CraftingTracker.write(claim.item(), b);
                    return b;
                }
                if (inGrid || gridDragEnd) {
                    // The LCE server never sends the crafting result slot (its clients work it out themselves, newer Java
                    // clients don't). Claim a wrong item: the server still does the click, then sends the whole window
                    // (with the result) and waits for the client to confirm (ViaVersion: ping / pong).
                    final boolean clickedNothing = in.getShort(in.readerIndex()) < 0;
                    final ByteBuf ignored = this.alloc.buffer();
                    try {
                        Types.itemJavaToLce(in, ignored);
                    } finally {
                        ignored.release();
                    }
                    if (clickType == 5 && !dragEnd) {
                        // Dragging items over slots (start / add slot): the server answers these with nothing, so nothing is
                        // claimed. A wrong claim made it throw away the rest of the drag (it waits for our confirmation first),
                        // so the items never reached the grid. Only the end of the drag asks for the whole window.
                        b.writeShort(-1);
                    } else if (dragEnd || clickedNothing) { // (the server compares the end of a drag with nothing)
                        b.writeShort(1).writeByte(1).writeShort(0).writeShort(-1); // stone
                    } else {
                        b.writeShort(-1);
                    }
                    return b;
                }
                Types.itemJavaToLce(in, b);
                return b;
            }
            case 0x6B -> { // creative slot
                final ByteBuf b = pkt(0x6B);
                final int slot = in.readShort();
                b.writeShort(slot);
                if (this.ids.items != null) this.ids.items.creativeSlot(slot, in);
                if (this.ids.crafting != null) this.ids.crafting.creative();
                Types.itemJavaToLce(in, b);
                return b;
            }
            case 0x82 -> { // sign (+ verified / censored flags)
                final ByteBuf b = pkt(0x82);
                b.writeInt(in.readInt());
                b.writeShort(in.readShort());
                b.writeInt(in.readInt());
                b.writeBoolean(false);
                b.writeBoolean(false);
                for (int i = 0; i < 4; i++) Types.writeString(b, Types.readString(in));
                return b;
            }
            case 0xCD -> { // client status: 0 = initial spawn (LCE doesn't need it), 1 = respawn
                final int status = in.readByte();
                if (status == 1) {
                    final ByteBuf b = pkt(0xCD);
                    b.writeByte(1); // PERFORM_RESPAWN
                    return b;
                }
                return null;
            }
            case 0xFA -> { // plugin message
                final String channel = Types.readString(in);
                final int len = in.readShort();
                if (channel.equals("MC|ItemName")) { // anvil: plain UTF-8 in 1.6.4, with a length on LCE
                    final ByteBuf b = pkt(0xFA);
                    Types.writeString(b, channel);
                    final byte[] name = new byte[Math.max(len, 0)];
                    in.readBytes(name);
                    b.writeShort(2 + name.length).writeShort(name.length).writeBytes(name);
                    return b;
                }
                if (channel.startsWith("MC|") && !channel.equals("MC|Brand") && !channel.equals("MC|PingHost")) {
                    final ByteBuf b = pkt(0xFA);
                    Types.writeString(b, channel);
                    b.writeShort(len);
                    if (len > 0) b.writeBytes(in, len);
                    return b;
                }
                return null;
            }
            case 0xFF -> {
                final ByteBuf b = pkt(0xFF);
                b.writeInt(1); // eDisconnect_Quitting
                return b;
            }
            default -> {
                // tab complete (0xCB), client settings (0xCC), ... have no LCE equivalent
                return null;
            }
        }
    }

}
