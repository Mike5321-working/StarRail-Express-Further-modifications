package com.habitrain.core.game.sre.replay.cold;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.timeout.ReadTimeoutHandler;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerConnectionListener;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Netty protocol sniffer that cleanly multiplexes HBRC v1 cold replay transfers onto the
 * Minecraft server port (coexisting with Vanilla MC, Legacy Ping, HAProxy, and AutoModpack)
 * as well as handling standalone dedicated cold transfer port connections.
 *
 * <p>On byte 0 mismatch ({@code byte0 != 0xFF}), immediately removes itself from the pipeline so
 * {@link ByteToMessageDecoder} forwards all unread bytes untouched to downstream handlers.</p>
 */
public final class ReplayColdProtocolSniffer extends ByteToMessageDecoder {
    public static final String HANDLER_NAME = "habitrain_cold_replay_sniffer";
    private static final int SESSION_READ_TIMEOUT_SECONDS = 120;

    private final boolean standaloneMode;
    private final Supplier<@Nullable ReplayColdTransferServer> transferServerSupplier;
    private final Supplier<@Nullable MinecraftServer> mcServerSupplier;

    private ReplayColdProtocolSniffer(
            boolean standaloneMode,
            Supplier<@Nullable ReplayColdTransferServer> transferServerSupplier,
            Supplier<@Nullable MinecraftServer> mcServerSupplier
    ) {
        this.standaloneMode = standaloneMode;
        this.transferServerSupplier = transferServerSupplier;
        this.mcServerSupplier = mcServerSupplier;
    }

    public static ReplayColdProtocolSniffer multiplexed() {
        return new ReplayColdProtocolSniffer(
                false,
                ReplayColdTransferServer::activeInstance,
                ReplayColdTransferServer::activeServer
        );
    }

    public static ReplayColdProtocolSniffer multiplexed(
            Supplier<@Nullable ReplayColdTransferServer> transferServerSupplier,
            Supplier<@Nullable MinecraftServer> mcServerSupplier
    ) {
        return new ReplayColdProtocolSniffer(false, transferServerSupplier, mcServerSupplier);
    }

    public static ReplayColdProtocolSniffer standalone(ReplayColdTransferServer transferServer) {
        return new ReplayColdProtocolSniffer(true, () -> transferServer, () -> null);
    }

    /**
     * Hook invoked by {@code ReplayColdPortMultiplexMixin} at the end of
     * {@code ServerConnectionListener$1#initChannel(Channel)}.
     */
    public static void attachToMinecraftChannel(Channel channel) {
        if (channel == null) return;
        ChannelPipeline pipeline = channel.pipeline();
        if (pipeline.get(HANDLER_NAME) == null) {
            pipeline.addFirst(HANDLER_NAME, multiplexed());
        }
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        int readable = in.readableBytes();
        if (readable <= 0) {
            return;
        }
        int baseIdx = in.readerIndex();
        int checkLen = Math.min(readable, ReplayColdProtocol.MAGIC.length);
        for (int i = 0; i < checkLen; i++) {
            if (in.getByte(baseIdx + i) != ReplayColdProtocol.MAGIC[i]) {
                if (standaloneMode) {
                    in.skipBytes(readable);
                    ctx.close();
                } else {
                    // Immediate zero-copy passthrough to Minecraft / AutoModpack
                    ctx.pipeline().remove(this);
                }
                return;
            }
        }
        if (readable < ReplayColdProtocol.MAGIC.length) {
            return; // Wait for the remaining magic bytes (max 8 bytes total)
        }

        // Full 8-byte HBRC v1 magic matched — take over this TCP channel!
        in.skipBytes(ReplayColdProtocol.MAGIC.length);

        ReplayColdTransferServer server = transferServerSupplier.get();
        if (!standaloneMode) {
            detachMinecraftConnection(ctx.pipeline());
        }
        stripOtherHandlers(ctx.pipeline());

        if (server == null) {
            ctx.writeAndFlush(ReplayColdProtocol.encodeJson(
                    ctx,
                    ReplayColdProtocol.TYPE_ERROR,
                    "{\"code\":\"SERVICE_UNAVAILABLE\",\"message\":\"Replay archive service is not ready\"}"
            )).addListener(io.netty.channel.ChannelFutureListener.CLOSE);
            ctx.pipeline().remove(this);
            return;
        }

        ctx.pipeline()
                .addLast("habitrain_cold_timeout", new ReadTimeoutHandler(SESSION_READ_TIMEOUT_SECONDS))
                .addLast("habitrain_cold_frame_decoder", new ReplayColdProtocol.FrameDecoder())
                .addLast("habitrain_cold_session", server.createSessionHandler(!standaloneMode));
        ctx.pipeline().remove(this);
    }

    private void detachMinecraftConnection(ChannelPipeline pipeline) {
        ChannelHandler packetHandler = pipeline.get("packet_handler");
        if (!(packetHandler instanceof Connection mcConnection)) {
            return;
        }
        MinecraftServer mcServer = mcServerSupplier.get();
        if (mcServer == null) {
            return;
        }
        ServerConnectionListener listener = mcServer.getConnection();
        if (listener == null) {
            return;
        }
        List<Connection> connections = listener.getConnections();
        if (connections != null) {
            synchronized (connections) {
                connections.remove(mcConnection);
            }
        }
    }

    private void stripOtherHandlers(ChannelPipeline pipeline) {
        List<String> names = new ArrayList<>(pipeline.names());
        for (String name : names) {
            ChannelHandler handler = pipeline.get(name);
            if (handler != null && handler != this) {
                try {
                    pipeline.remove(handler);
                } catch (Exception ignored) {
                    // Handler may have been removed concurrently
                }
            }
        }
    }
}
