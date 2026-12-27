package io.github.goeroesmonk.java2lce.net;

import com.viaversion.viaversion.api.protocol.version.ProtocolVersion;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import net.raphimc.netminecraft.constants.MCPipeline;
import net.raphimc.netminecraft.packet.impl.login.S2CLoginCompressionPacket;
import net.raphimc.viaproxy.ViaProxy;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;
import net.raphimc.viaproxy.util.logging.Logger;

import java.util.Stack;
import java.util.concurrent.TimeUnit;

/**
 * Keeps joins from hanging.
 * <p>
 * When the login is done ViaProxy stops reading from the server twice right after each other: until the client has the
 * compression packet and until it has the login packet. The client's thread starts it again both times
 * (ChannelUtil.disableAutoRead / restoreAutoRead: a stack of what it was before). When the first start comes in the middle
 * of the second stop, "stopped" is remembered as what it was before, and nothing from the server arrives any more.
 */
final class JoinGuard {

    /** ViaProxy's ChannelUtil.LAST_AUTO_READ. */
    private static final AttributeKey<Stack<Boolean>> LAST_AUTO_READ = AttributeKey.valueOf("last-auto-read");
    private static final long CHECK_MS = 100, WATCH_MS = 60_000;

    private JoinGuard() {
    }

    /**
     * Turns on the compression to the client before the login goes to ViaProxy, as it would do itself, so that it only
     * stops reading once.
     *
     * @param done called (on any thread) when the client has it
     * @return false when there is nothing to wait for
     */
    static boolean compress(final Channel server, final Runnable done) {
        try {
            final ProxyConnection proxy = ProxyConnection.fromChannel(server);
            if (proxy == null || proxy.getClientVersion().olderThan(ProtocolVersion.v1_8) || optionsInLogin(proxy.getClientVersion())) return false;
            final int threshold = compressionThreshold();
            final Channel client = proxy.getC2P();
            if (threshold < 0 || client.attr(MCPipeline.COMPRESSION_THRESHOLD_ATTRIBUTE_KEY).get() != -1) return false;
            client.writeAndFlush(new S2CLoginCompressionPacket(threshold)).addListener(f -> {
                if (f.isSuccess()) client.attr(MCPipeline.COMPRESSION_THRESHOLD_ATTRIBUTE_KEY).set(threshold);
                done.run();
            });
            return true;
        } catch (Throwable otherViaProxy) { // then ViaProxy does it, and watch() helps when it hangs
            return false;
        }
    }

    /** The setting is in another place in newer ViaProxy versions. */
    private static int compressionThreshold() throws ReflectiveOperationException {
        Object config = ViaProxy.getConfig();
        try {
            config = config.getClass().getMethod("getFrontend").invoke(config);
        } catch (NoSuchMethodException older) {
            // in the config itself
        }
        return (int) config.getClass().getMethod("getCompressionThreshold").invoke(config);
    }

    /** 26.4+ clients get the compression in another way. */
    private static boolean optionsInLogin(final ProtocolVersion client) throws ReflectiveOperationException {
        try {
            return client.newerThanOrEqualTo((ProtocolVersion) ProtocolVersion.class.getField("v26_4").get(null));
        } catch (NoSuchFieldException olderViaVersion) {
            return false;
        }
    }

    /** Looks for a while whether reading was stopped with nobody left to start it, and starts it then. */
    static void watch(final Channel server) {
        final long end = System.currentTimeMillis() + WATCH_MS;
        server.eventLoop().schedule(() -> check(server, end, false, false), CHECK_MS, TimeUnit.MILLISECONDS);
    }

    private static void check(final Channel server, final long end, final boolean serverBefore, final boolean clientBefore) {
        if (!server.isActive() || System.currentTimeMillis() > end) return;
        final ProxyConnection proxy = ProxyConnection.fromChannel(server);
        final Channel client = proxy == null ? null : proxy.getC2P();
        final boolean serverStuck = stuck(server), clientStuck = client != null && stuck(client);
        // twice in a row: it is like that for a moment in every start
        if (serverStuck && serverBefore) start(server, "server");
        if (clientStuck && clientBefore) start(client, "client");
        server.eventLoop().schedule(() -> check(server, end, serverStuck, clientStuck), CHECK_MS, TimeUnit.MILLISECONDS);
    }

    private static boolean stuck(final Channel channel) {
        final Stack<Boolean> before = channel.attr(LAST_AUTO_READ).get();
        return before != null && before.isEmpty() && !channel.config().isAutoRead();
    }

    private static void start(final Channel channel, final String side) {
        Logger.LOGGER.info("LCE: the join was stuck (nothing was read from the " + side + "), going on");
        channel.config().setAutoRead(true);
    }
}
