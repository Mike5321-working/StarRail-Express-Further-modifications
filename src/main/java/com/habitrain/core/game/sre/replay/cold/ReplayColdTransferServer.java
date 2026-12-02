package com.habitrain.core.game.sre.replay.cold;

import com.google.gson.*;
import com.habitrain.core.game.sre.replay.ReplayColdPolicy;
import com.habitrain.core.game.sre.replay.ReplayScramAuth;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.*;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.util.concurrent.GlobalEventExecutor;
import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Server-side controller for HBRC v1 cold replay export sessions.
 *
 * <p>Supports both Minecraft port multiplexing (via {@link ReplayColdProtocolSniffer}) and an
 * optional standalone Netty TCP port, enforces SCRAM-SHA-256 authentication with per-IP
 * brute-force backoff, checks schedule window / online player count / active match state,
 * packages cold batches into {@code .tar.gz} on a low-priority background thread, streams with
 * backpressure & bandwidth throttling, and deletes cold rounds only after verified SHA-256 ACK.</p>
 */
public final class ReplayColdTransferServer {
    private static final Logger LOG = LoggerFactory.getLogger(ReplayColdTransferServer.class);
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private static final int MAX_AUTH_FAILURES = 5;
    private static final long AUTH_FAILURE_WINDOW_MS = TimeUnit.MINUTES.toMillis(5);
    private static final long AUTH_BLOCK_MS = TimeUnit.SECONDS.toMillis(60);
    private static final int MAX_TRACKED_IPS = 256;
    private static final long MANUAL_PASS_DURATION_MS = TimeUnit.MINUTES.toMillis(10);
    private static final int MAX_CLIENT_ID_LEN = 64;
    private static final int MAX_NONCE_LEN = 128;

    private static volatile @Nullable ReplayColdTransferServer activeInstance;
    private static volatile @Nullable MinecraftServer activeServer;

    public enum GateState {
        READY(0),
        DISABLED(1),
        NO_PASSWORD(2),
        OUTSIDE_WINDOW(3),
        PLAYERS_ONLINE(4),
        MATCH_ACTIVE(5),
        NO_COLD_DATA(6),
        TRANSFERRING(7);

        public final int wireId;

        GateState(int wireId) {
            this.wireId = wireId;
        }

        public static GateState fromWireId(int id) {
            for (GateState s : values()) {
                if (s.wireId == id) return s;
            }
            return DISABLED;
        }
    }

    public record ColdStats(long coldUsed, long coldLimit, int coldRoundCount) {}

    public record SelectedBatch(LocalDate batchDate, List<ReplayColdTarPackager.RoundInput> rounds,
                                Map<String, Path> mapFiles, long rawBytes) {}

    public record RuntimeTelemetry(
            GateState gateState,
            boolean standaloneListening,
            int effectivePort,
            int manualPassRemainingSec,
            long lastTransferEpochMs,
            long totalTransferredRounds,
            long totalTransferredBytes,
            String lastError
    ) {}

    public interface Backend {
        ReplayColdPolicy policy();
        int onlinePlayerCount();
        boolean isMatchActive();
        int minecraftPort();
        ColdStats coldStats();
        CompletableFuture<@Nullable SelectedBatch> selectColdBatch(long maxBatchBytes, ZoneId zone);
        CompletableFuture<Integer> deleteColdRounds(Collection<UUID> ids);
        CompletableFuture<Void> unpinColdRounds(Collection<UUID> ids);
        Path stagingDir();
        String serverVersion();
    }

    private static final class IpFailureRecord {
        int count;
        long windowStartMs;
        long blockedUntilMs;
    }

    private record PendingBatch(
            String batchId,
            String batchToken,
            String sha256,
            List<UUID> roundIds,
            long archiveBytes,
            @Nullable Path stagingFile
    ) {}

    private final Backend backend;
    private final Clock clock;
    private final ExecutorService worker;
    private final ChannelGroup activeChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private final AtomicBoolean transferInProgress = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, IpFailureRecord> ipFailures = new ConcurrentHashMap<>();

    private final Object listenerLock = new Object();
    private @Nullable EventLoopGroup standaloneBoss;
    private @Nullable EventLoopGroup standaloneWorker;
    private @Nullable Channel standaloneChannel;
    private volatile int standaloneBoundPort = -1;

    private final AtomicLong manualPassUntilMs = new AtomicLong(0L);
    private final AtomicLong lastTransferEpochMs = new AtomicLong(0L);
    private final AtomicLong totalTransferredRounds = new AtomicLong(0L);
    private final AtomicLong totalTransferredBytes = new AtomicLong(0L);
    private volatile String lastError = "";

    public ReplayColdTransferServer(Backend backend) {
        this(backend, Clock.systemUTC());
    }

    public ReplayColdTransferServer(Backend backend, Clock clock) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.worker = Executors.newSingleThreadExecutor(task -> {
            Thread t = new Thread(task, "habitrain-replay-cold-worker");
            t.setDaemon(true);
            t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
            return t;
        });
    }

    public static void installActive(@Nullable ReplayColdTransferServer instance, @Nullable MinecraftServer server) {
        activeInstance = instance;
        activeServer = server;
    }

    public static @Nullable ReplayColdTransferServer activeInstance() {
        return activeInstance;
    }

    public static @Nullable MinecraftServer activeServer() {
        return activeServer;
    }

    public void grantManualPass() {
        grantManualPass(MANUAL_PASS_DURATION_MS);
    }

    public void grantManualPass(long durationMs) {
        long clamped = Math.max(TimeUnit.SECONDS.toMillis(10), Math.min(TimeUnit.HOURS.toMillis(1), durationMs));
        manualPassUntilMs.set(clock.millis() + clamped);
    }

    public void revokeManualPass() {
        manualPassUntilMs.set(0L);
    }

    public int manualPassRemainingSeconds() {
        long remMs = manualPassUntilMs.get() - clock.millis();
        return remMs <= 0 ? 0 : (int) Math.min(Integer.MAX_VALUE, (remMs + 999L) / 1000L);
    }

    public void reconcileListener() {
        if (shuttingDown.get()) return;
        ReplayColdPolicy policy = backend.policy();
        boolean wantStandalone = policy.transferEnabled() && !policy.multiplexMinecraftPort();
        int desiredPort = policy.standalonePort();
        synchronized (listenerLock) {
            if (!wantStandalone) {
                stopStandaloneLocked();
                return;
            }
            if (standaloneChannel != null && standaloneChannel.isActive() && standaloneBoundPort == desiredPort) {
                return;
            }
            stopStandaloneLocked();
            startStandaloneLocked(null, desiredPort);
        }
    }

    /**
     * Explicitly binds a standalone listener (used in standalone mode and automated tests).
     * Pass {@code port == 0} to bind an ephemeral port in tests.
     */
    public int startStandalone(@Nullable String bindHost, int port) throws IOException {
        synchronized (listenerLock) {
            stopStandaloneLocked();
            if (!startStandaloneLocked(bindHost, port)) {
                throw new IOException("Could not bind standalone cold replay port " + port + ": " + lastError);
            }
            return standaloneBoundPort;
        }
    }

    private boolean startStandaloneLocked(@Nullable String bindHost, int port) {
        EventLoopGroup boss = new NioEventLoopGroup(1, task -> {
            Thread t = new Thread(task, "habitrain-replay-cold-boss");
            t.setDaemon(true);
            return t;
        });
        EventLoopGroup io = new NioEventLoopGroup(2, task -> {
            Thread t = new Thread(task, "habitrain-replay-cold-io");
            t.setDaemon(true);
            return t;
        });
        try {
            ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(boss, io)
                    .channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast("timeout", new ReadTimeoutHandler(30))
                                    .addLast("habitrain_cold_sniffer", ReplayColdProtocolSniffer.standalone(ReplayColdTransferServer.this));
                        }
                    });
            ChannelFuture bound = (bindHost == null || bindHost.isBlank())
                    ? bootstrap.bind(port).sync()
                    : bootstrap.bind(bindHost, port).sync();
            standaloneBoss = boss;
            standaloneWorker = io;
            standaloneChannel = bound.channel();
            standaloneBoundPort = ((InetSocketAddress) standaloneChannel.localAddress()).getPort();
            lastError = "";
            LOG.info("HabiTrain cold replay standalone listener bound on port {}", standaloneBoundPort);
            return true;
        } catch (Exception e) {
            lastError = "Standalone bind failed on port " + port + ": " + e.getMessage();
            LOG.error("Failed to bind standalone cold replay listener on port {}", port, e);
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS);
            io.shutdownGracefully(0, 1, TimeUnit.SECONDS);
            return false;
        }
    }

    private void stopStandaloneLocked() {
        standaloneBoundPort = -1;
        Channel ch = standaloneChannel;
        standaloneChannel = null;
        if (ch != null) {
            try { ch.close().syncUninterruptibly(); } catch (Exception ignored) {}
        }
        EventLoopGroup boss = standaloneBoss;
        EventLoopGroup io = standaloneWorker;
        standaloneBoss = null;
        standaloneWorker = null;
        if (boss != null) boss.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        if (io != null) io.shutdownGracefully(0, 2, TimeUnit.SECONDS);
    }

    public int standaloneBoundPort() {
        return standaloneBoundPort;
    }

    public boolean isStandaloneListening() {
        Channel ch = standaloneChannel;
        return ch != null && ch.isActive() && standaloneBoundPort > 0;
    }

    public GateState evaluateGate(boolean checkTransferBusy) {
        ReplayColdPolicy policy = backend.policy();
        if (!policy.transferEnabled()) return GateState.DISABLED;
        if (!policy.hasPassword()) return GateState.NO_PASSWORD;
        if (checkTransferBusy && transferInProgress.get()) return GateState.TRANSFERRING;
        boolean manualActive = manualPassRemainingSeconds() > 0;
        if (!manualActive && !policy.isWithinScheduleWindow(clock.instant())) {
            return GateState.OUTSIDE_WINDOW;
        }
        if (backend.onlinePlayerCount() > policy.maxOnlinePlayers()) {
            return GateState.PLAYERS_ONLINE;
        }
        if (policy.pauseDuringActiveMatch() && backend.isMatchActive()) {
            return GateState.MATCH_ACTIVE;
        }
        ColdStats stats = backend.coldStats();
        if (stats.coldRoundCount() <= 0) {
            return GateState.NO_COLD_DATA;
        }
        return GateState.READY;
    }

    public RuntimeTelemetry telemetry() {
        ReplayColdPolicy policy = backend.policy();
        boolean standalone = isStandaloneListening();
        int effectivePort = policy.multiplexMinecraftPort()
                ? backend.minecraftPort()
                : (standalone ? standaloneBoundPort : policy.standalonePort());
        return new RuntimeTelemetry(
                evaluateGate(true),
                standalone,
                effectivePort,
                manualPassRemainingSeconds(),
                lastTransferEpochMs.get(),
                totalTransferredRounds.get(),
                totalTransferredBytes.get(),
                lastError
        );
    }

    public ChannelHandler createSessionHandler(boolean viaMultiplex) {
        return new SessionHandler(viaMultiplex);
    }

    public void shutdown() {
        if (!shuttingDown.compareAndSet(false, true)) return;
        if (activeInstance == this) {
            activeInstance = null;
            activeServer = null;
        }
        try {
            activeChannels.close().awaitUninterruptibly(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {}
        synchronized (listenerLock) {
            stopStandaloneLocked();
        }
        worker.shutdownNow();
        try {
            worker.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean isIpBlocked(String ip) {
        IpFailureRecord rec = ipFailures.get(ip);
        if (rec == null) return false;
        long now = clock.millis();
        synchronized (rec) {
            return rec.blockedUntilMs > now;
        }
    }

    private void recordAuthFailure(String ip) {
        long now = clock.millis();
        if (ipFailures.size() >= MAX_TRACKED_IPS && !ipFailures.containsKey(ip)) {
            ipFailures.entrySet().removeIf(e -> {
                synchronized (e.getValue()) {
                    return e.getValue().blockedUntilMs <= now
                            && now - e.getValue().windowStartMs > AUTH_FAILURE_WINDOW_MS;
                }
            });
            if (ipFailures.size() >= MAX_TRACKED_IPS) {
                var first = ipFailures.keySet().iterator();
                if (first.hasNext()) ipFailures.remove(first.next());
            }
        }
        IpFailureRecord rec = ipFailures.computeIfAbsent(ip, ignored -> new IpFailureRecord());
        synchronized (rec) {
            if (now - rec.windowStartMs > AUTH_FAILURE_WINDOW_MS) {
                rec.windowStartMs = now;
                rec.count = 0;
            }
            rec.count++;
            if (rec.count >= MAX_AUTH_FAILURES) {
                rec.blockedUntilMs = now + AUTH_BLOCK_MS;
                rec.count = 0;
                LOG.warn("Rate-limiting cold replay auth from {} for {}s due to repeated failures",
                        ip, AUTH_BLOCK_MS / 1000L);
            }
        }
    }

    private void clearAuthFailures(String ip) {
        ipFailures.remove(ip);
    }

    private static String remoteIp(Channel channel) {
        SocketAddress addr = channel.remoteAddress();
        if (addr instanceof InetSocketAddress inet && inet.getAddress() != null) {
            return inet.getAddress().getHostAddress();
        }
        return addr == null ? "unknown" : addr.toString();
    }

    private Map<String, Object> buildStatusPayload() {
        ReplayColdPolicy policy = backend.policy();
        ColdStats stats = backend.coldStats();
        GateState gate = evaluateGate(true);
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("gateState", gate.name());
        status.put("transferEnabled", policy.transferEnabled());
        status.put("withinWindow", policy.isWithinScheduleWindow(clock.instant()));
        status.put("manualPassRemainingSec", manualPassRemainingSeconds());
        status.put("scheduleEnabled", policy.scheduleEnabled());
        status.put("windowStart", ReplayColdPolicy.formatMinuteOfDay(policy.windowStartMinute()));
        status.put("windowEnd", ReplayColdPolicy.formatMinuteOfDay(policy.windowEndMinute()));
        status.put("zoneId", policy.resolvedZone().getId());
        status.put("onlinePlayers", backend.onlinePlayerCount());
        status.put("maxOnlinePlayers", policy.maxOnlinePlayers());
        status.put("matchActive", backend.isMatchActive());
        status.put("pauseDuringActiveMatch", policy.pauseDuringActiveMatch());
        status.put("autoDeleteAfterTransfer", policy.autoDeleteAfterTransfer());
        status.put("coldRounds", stats.coldRoundCount());
        status.put("coldBytes", stats.coldUsed());
        status.put("coldLimitBytes", stats.coldLimit());
        return status;
    }

    private boolean isInterruptedByPlayersOrMatch(ReplayColdPolicy policy) {
        if (policy.abortOnPlayerJoin() && backend.onlinePlayerCount() > policy.maxOnlinePlayers()) {
            return true;
        }
        return policy.pauseDuringActiveMatch() && backend.isMatchActive();
    }

    private final class SessionHandler extends SimpleChannelInboundHandler<ReplayColdProtocol.Frame> {
        private final boolean viaMultiplex;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private boolean authenticated;
        private boolean ownsTransferLock;
        private boolean workerActive;
        private @Nullable String authMessage;
        private @Nullable ReplayScramAuth.Verifier authVerifier;
        private @Nullable PendingBatch pendingBatch;

        SessionHandler(boolean viaMultiplex) {
            this.viaMultiplex = viaMultiplex;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            activeChannels.add(ctx.channel());
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, ReplayColdProtocol.Frame frame) {
            if (shuttingDown.get()) {
                sendErrorAndClose(ctx, "SERVER_STOPPING", "Server is shutting down");
                return;
            }
            switch (frame.type()) {
                case ReplayColdProtocol.TYPE_HELLO -> handleHello(ctx, frame);
                case ReplayColdProtocol.TYPE_AUTH_PROOF -> handleAuthProof(ctx, frame);
                case ReplayColdProtocol.TYPE_PULL_REQUEST -> handlePullRequest(ctx, frame);
                case ReplayColdProtocol.TYPE_BATCH_ACK -> handleBatchAck(ctx, frame);
                default -> sendErrorAndClose(ctx, "PROTOCOL_ERROR", "Unexpected frame type: " + frame.type());
            }
        }

        private void handleHello(ChannelHandlerContext ctx, ReplayColdProtocol.Frame frame) {
            if (authenticated || authMessage != null) {
                sendErrorAndClose(ctx, "PROTOCOL_ERROR", "Duplicate HELLO");
                return;
            }
            ReplayColdPolicy policy = backend.policy();
            if (!policy.transferEnabled()) {
                sendErrorAndClose(ctx, "SERVICE_DISABLED", "Cold replay transfer is disabled on server");
                return;
            }
            if (viaMultiplex && !policy.multiplexMinecraftPort()) {
                sendErrorAndClose(ctx, "MULTIPLEX_DISABLED", "Server is configured for dedicated transfer port");
                return;
            }
            ReplayScramAuth.Verifier verifier = policy.verifierOrNull();
            if (verifier == null) {
                sendErrorAndClose(ctx, "PASSWORD_NOT_SET", "Transfer password is not configured on server");
                return;
            }
            String ip = remoteIp(ctx.channel());
            if (isIpBlocked(ip)) {
                sendErrorAndClose(ctx, "RATE_LIMITED", "Too many failed authentication attempts; retry later");
                return;
            }
            JsonObject obj = parseJson(frame);
            if (obj == null) {
                sendErrorAndClose(ctx, "BAD_JSON", "Malformed HELLO payload");
                return;
            }
            int proto = getInt(obj, "protocol", -1);
            if (proto != ReplayColdProtocol.PROTOCOL_VERSION) {
                sendErrorAndClose(ctx, "UNSUPPORTED_PROTOCOL", "Unsupported protocol version: " + proto);
                return;
            }
            String clientId = getString(obj, "clientId", "docker-archiver");
            String clientNonce = getString(obj, "clientNonce", "");
            if (clientId.length() > MAX_CLIENT_ID_LEN || clientNonce.length() < 12 || clientNonce.length() > MAX_NONCE_LEN) {
                sendErrorAndClose(ctx, "BAD_HELLO", "Invalid clientId or clientNonce");
                return;
            }
            String serverNonce = ReplayScramAuth.generateNonce();
            this.authVerifier = verifier;
            this.authMessage = ReplayScramAuth.buildAuthMessage(
                    clientId, clientNonce, verifier.saltBase64(), verifier.iterations(), serverNonce);

            Map<String, Object> challenge = new LinkedHashMap<>();
            challenge.put("salt", verifier.saltBase64());
            challenge.put("iterations", verifier.iterations());
            challenge.put("serverNonce", serverNonce);
            challenge.put("serverVersion", backend.serverVersion());
            ctx.writeAndFlush(ReplayColdProtocol.encodeJson(ctx, ReplayColdProtocol.TYPE_CHALLENGE, GSON.toJson(challenge)));
        }

        private void handleAuthProof(ChannelHandlerContext ctx, ReplayColdProtocol.Frame frame) {
            if (authenticated || authMessage == null || authVerifier == null) {
                sendErrorAndClose(ctx, "PROTOCOL_ERROR", "AUTH_PROOF received out of order");
                return;
            }
            JsonObject obj = parseJson(frame);
            if (obj == null) {
                sendErrorAndClose(ctx, "BAD_JSON", "Malformed AUTH_PROOF payload");
                return;
            }
            String clientProof = getString(obj, "clientProof", "");
            String ip = remoteIp(ctx.channel());
            String serverSig = ReplayScramAuth.verifyClientProofAndSign(authVerifier, authMessage, clientProof);
            if (serverSig == null) {
                recordAuthFailure(ip);
                lastError = "Authentication failed from " + ip;
                Map<String, Object> fail = new LinkedHashMap<>();
                fail.put("ok", false);
                fail.put("reason", "AUTH_FAILED");
                ctx.writeAndFlush(ReplayColdProtocol.encodeJson(ctx, ReplayColdProtocol.TYPE_AUTH_RESULT, GSON.toJson(fail)))
                        .addListener(ChannelFutureListener.CLOSE);
                return;
            }
            clearAuthFailures(ip);
            authenticated = true;
            authMessage = null;
            authVerifier = null;

            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("ok", true);
            ok.put("serverSignature", serverSig);
            ok.put("status", buildStatusPayload());
            ctx.writeAndFlush(ReplayColdProtocol.encodeJson(ctx, ReplayColdProtocol.TYPE_AUTH_RESULT, GSON.toJson(ok)));
        }

        private void handlePullRequest(ChannelHandlerContext ctx, ReplayColdProtocol.Frame frame) {
            if (!authenticated) {
                sendErrorAndClose(ctx, "UNAUTHENTICATED", "Authenticate before pulling");
                return;
            }
            if (pendingBatch != null || ownsTransferLock) {
                sendError(ctx, "BATCH_PENDING", "Acknowledge or close the current batch first");
                return;
            }
            JsonObject obj = parseJson(frame);
            if (obj == null) {
                sendErrorAndClose(ctx, "BAD_JSON", "Malformed PULL_REQUEST payload");
                return;
            }
            boolean statusOnly = getBoolean(obj, "statusOnly", false);
            if (statusOnly) {
                sendNotReady(ctx, "STATUS_ONLY");
                return;
            }
            long requestedMaxBytes = getLong(obj, "maxBatchBytes", 0L);

            GateState gate = evaluateGate(false);
            if (gate != GateState.READY) {
                sendNotReady(ctx, gate.name());
                return;
            }
            if (!transferInProgress.compareAndSet(false, true)) {
                sendNotReady(ctx, GateState.TRANSFERRING.name());
                return;
            }
            ownsTransferLock = true;
            workerActive = true;
            ReplayColdPolicy policy = backend.policy();
            long serverCap = policy.maxBatchBytes();
            long effectiveCap = requestedMaxBytes > 0 ? Math.min(serverCap, Math.max(ReplayColdPolicy.MIB, requestedMaxBytes)) : serverCap;

            try {
                worker.execute(() -> runPackageAndStream(ctx, policy, effectiveCap));
            } catch (RejectedExecutionException stopped) {
                workerActive = false;
                releaseSessionTransferState();
                sendErrorAndClose(ctx, "SERVER_STOPPING", "Cold transfer worker is shutting down");
            }
        }

        private void runPackageAndStream(ChannelHandlerContext ctx, ReplayColdPolicy policy, long maxBatchBytes) {
            List<UUID> pinnedIds = List.of();
            Path stagedFile = null;
            boolean handedToPending = false;
            try {
                if (cancelled.get() || shuttingDown.get() || !ctx.channel().isActive()) return;
                if (isInterruptedByPlayersOrMatch(policy)) {
                    sendNotReady(ctx, backend.onlinePlayerCount() > policy.maxOnlinePlayers()
                            ? GateState.PLAYERS_ONLINE.name() : GateState.MATCH_ACTIVE.name());
                    return;
                }
                SelectedBatch selected = backend.selectColdBatch(maxBatchBytes, policy.resolvedZone())
                        .get(30, TimeUnit.SECONDS);
                if (selected == null || selected.rounds().isEmpty()) {
                    sendNotReady(ctx, GateState.NO_COLD_DATA.name());
                    return;
                }
                pinnedIds = selected.rounds().stream().map(ReplayColdTarPackager.RoundInput::id).toList();
                String batchId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);

                ReplayColdTarPackager.PackagedBatch packaged = ReplayColdTarPackager.packageBatch(
                        backend.stagingDir(),
                        batchId,
                        selected.batchDate(),
                        policy.resolvedZone(),
                        policy.compressionLevel(),
                        selected.rounds(),
                        selected.mapFiles(),
                        () -> cancelled.get() || shuttingDown.get() || !ctx.channel().isActive()
                                || isInterruptedByPlayersOrMatch(policy)
                );
                stagedFile = packaged.archiveFile();

                if (cancelled.get() || shuttingDown.get() || !ctx.channel().isActive()) return;
                if (isInterruptedByPlayersOrMatch(policy)) {
                    sendError(ctx, "ABORTED_BUSY", "Player joined or match became active before streaming");
                    return;
                }

                String batchToken = ReplayScramAuth.generateNonce();
                PendingBatch pending = new PendingBatch(
                        packaged.batchId(),
                        batchToken,
                        packaged.sha256Hex(),
                        pinnedIds,
                        packaged.archiveBytes(),
                        stagedFile
                );
                // Publish pendingBatch on event loop before emitting PULL_META / DATA_END
                CountDownLatch installed = new CountDownLatch(1);
                ctx.executor().execute(() -> {
                    if (!cancelled.get() && ctx.channel().isActive()) {
                        this.pendingBatch = pending;
                    }
                    installed.countDown();
                });
                installed.await(5, TimeUnit.SECONDS);
                if (cancelled.get() || !ctx.channel().isActive()) return;

                ColdStats stats = backend.coldStats();
                int remainingAfter = Math.max(0, stats.coldRoundCount() - pinnedIds.size());
                long remainingBytesAfter = Math.max(0L, stats.coldUsed() - selected.rawBytes());

                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("ready", true);
                meta.put("batchId", packaged.batchId());
                meta.put("batchToken", batchToken);
                meta.put("batchDate", packaged.batchDate().toString());
                meta.put("archiveFilename", packaged.archiveFilename());
                meta.put("archiveBytes", packaged.archiveBytes());
                meta.put("sha256", packaged.sha256Hex());
                meta.put("compressionLevel", policy.compressionLevel());
                meta.put("autoDeleteAfterTransfer", policy.autoDeleteAfterTransfer());
                meta.put("rounds", packaged.rounds());
                meta.put("remainingColdRounds", remainingAfter);
                meta.put("remainingColdBytes", remainingBytesAfter);
                writeAndAwait(ctx, ReplayColdProtocol.encodeJson(ctx, ReplayColdProtocol.TYPE_PULL_META, GSON.toJson(meta)));

                // Stream file chunks with backpressure and bandwidth throttling
                long bwLimit = policy.bandwidthLimitBytesPerSecond();
                long streamStartNs = System.nanoTime();
                long totalSent = 0L;
                byte[] buf = new byte[ReplayColdProtocol.DATA_CHUNK_BYTES];
                try (InputStream in = new BufferedInputStream(Files.newInputStream(stagedFile), ReplayColdProtocol.DATA_CHUNK_BYTES)) {
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        if (cancelled.get() || shuttingDown.get() || !ctx.channel().isActive()) {
                            return;
                        }
                        if (isInterruptedByPlayersOrMatch(policy)) {
                            lastError = "Cold transfer aborted mid-stream because players joined or match started";
                            LOG.info("Aborting cold replay batch {} mid-stream: players online or match active", packaged.batchId());
                            clearPendingOnEventLoop(ctx);
                            sendError(ctx, "ABORTED_PLAYER_JOINED", "Transfer aborted because a player joined or match started");
                            return;
                        }
                        byte[] chunk = (read == buf.length) ? Arrays.copyOf(buf, read) : Arrays.copyOf(buf, read);
                        writeAndAwait(ctx, ReplayColdProtocol.encodeFrame(ctx, ReplayColdProtocol.TYPE_DATA_CHUNK, chunk));
                        totalSent += read;
                        if (bwLimit > 0L) {
                            long expectedNs = (totalSent * 1_000_000_000L) / bwLimit;
                            long elapsedNs = System.nanoTime() - streamStartNs;
                            long sleepMs = (expectedNs - elapsedNs) / 1_000_000L;
                            if (sleepMs >= 5L) {
                                Thread.sleep(Math.min(sleepMs, 500L));
                            }
                        }
                    }
                }

                // Delete staged file now that streaming finished; rounds remain pinned until BATCH_ACK.
                deleteQuietly(stagedFile);
                stagedFile = null;

                Map<String, Object> end = new LinkedHashMap<>();
                end.put("batchId", packaged.batchId());
                end.put("archiveBytes", packaged.archiveBytes());
                end.put("sha256", packaged.sha256Hex());
                writeAndAwait(ctx, ReplayColdProtocol.encodeJson(ctx, ReplayColdProtocol.TYPE_DATA_END, GSON.toJson(end)));
                handedToPending = true;
            } catch (Exception failure) {
                if (!cancelled.get() && !shuttingDown.get()) {
                    lastError = "Cold batch transfer failed: " + failure.getMessage();
                    LOG.warn("Cold replay batch transfer failed", failure);
                    if (ctx.channel().isActive()) {
                        sendError(ctx, "TRANSFER_ERROR", "Packaging or streaming failed");
                    }
                }
            } finally {
                deleteQuietly(stagedFile);
                final boolean transferred = handedToPending;
                final List<UUID> finalPinned = pinnedIds;
                if (!transferred) {
                    if (!finalPinned.isEmpty()) {
                        try {
                            backend.unpinColdRounds(finalPinned).get(5, TimeUnit.SECONDS);
                        } catch (Exception ignored) {}
                    }
                    ctx.executor().execute(() -> {
                        workerActive = false;
                        PendingBatch p = this.pendingBatch;
                        this.pendingBatch = null;
                        if (p != null) deleteQuietly(p.stagingFile());
                        releaseTransferLockLocally();
                    });
                } else {
                    ctx.executor().execute(() -> {
                        workerActive = false;
                        if (cancelled.get() || !ctx.channel().isActive()) {
                            releaseSessionTransferState();
                        }
                    });
                }
            }
        }

        private void handleBatchAck(ChannelHandlerContext ctx, ReplayColdProtocol.Frame frame) {
            if (!authenticated) {
                sendErrorAndClose(ctx, "UNAUTHENTICATED", "Authenticate first");
                return;
            }
            PendingBatch current = this.pendingBatch;
            if (current == null) {
                sendError(ctx, "NO_PENDING_BATCH", "No pending batch awaiting ACK");
                return;
            }
            JsonObject obj = parseJson(frame);
            if (obj == null) {
                sendErrorAndClose(ctx, "BAD_JSON", "Malformed BATCH_ACK payload");
                return;
            }
            String batchId = getString(obj, "batchId", "");
            String batchToken = getString(obj, "batchToken", "");
            String sha256 = getString(obj, "sha256", "");

            boolean tokenOk = MessageDigest.isEqual(
                    current.batchToken().getBytes(StandardCharsets.UTF_8),
                    batchToken.getBytes(StandardCharsets.UTF_8));
            boolean valid = current.batchId().equals(batchId)
                    && tokenOk
                    && current.sha256().equalsIgnoreCase(sha256);

            this.pendingBatch = null;
            if (!valid) {
                lastError = "Rejected invalid BATCH_ACK for " + current.batchId();
                backend.unpinColdRounds(current.roundIds());
                releaseTransferLockLocally();
                sendError(ctx, "INVALID_ACK", "Batch token or SHA-256 mismatch; cold data preserved");
                return;
            }

            ReplayColdPolicy policy = backend.policy();
            boolean autoDelete = policy.autoDeleteAfterTransfer();
            CompletableFuture<Integer> cleanup = autoDelete
                    ? backend.deleteColdRounds(current.roundIds())
                    : backend.unpinColdRounds(current.roundIds()).thenApply(ignored -> 0);

            cleanup.whenComplete((deletedCount, failure) -> ctx.executor().execute(() -> {
                releaseTransferLockLocally();
                if (failure != null) {
                    lastError = "Post-ACK cleanup failed: " + failure.getMessage();
                    LOG.warn("Could not clean acknowledged cold replay batch {}", current.batchId(), failure);
                    if (ctx.channel().isActive()) {
                        sendError(ctx, "CLEANUP_ERROR", "Archive received, but server cleanup failed");
                    }
                    return;
                }
                int deleted = deletedCount == null ? 0 : deletedCount;
                lastTransferEpochMs.set(clock.millis());
                totalTransferredRounds.addAndGet(current.roundIds().size());
                totalTransferredBytes.addAndGet(current.archiveBytes());
                lastError = "";

                ColdStats updated = backend.coldStats();
                LOG.info("Cold replay batch {} acknowledged (rounds={}, deleted={}, archiveBytes={}, remainingCold={})",
                        current.batchId(), current.roundIds().size(), deleted, current.archiveBytes(), updated.coldRoundCount());

                if (ctx.channel().isActive()) {
                    Map<String, Object> ackRes = new LinkedHashMap<>();
                    ackRes.put("ok", true);
                    ackRes.put("batchId", current.batchId());
                    ackRes.put("deletedRounds", deleted);
                    ackRes.put("autoDeleted", autoDelete);
                    ackRes.put("remainingColdRounds", updated.coldRoundCount());
                    ackRes.put("remainingColdBytes", updated.coldUsed());
                    ctx.writeAndFlush(ReplayColdProtocol.encodeJson(ctx, ReplayColdProtocol.TYPE_ACK_RESULT, GSON.toJson(ackRes)));
                }
            }));
        }

        private void writeAndAwait(ChannelHandlerContext ctx, ByteBuf buf) throws InterruptedException, IOException {
            // Backpressure guard: wait briefly while outbound watermarks are saturated
            long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!ctx.channel().isWritable()) {
                if (!ctx.channel().isActive() || cancelled.get() || shuttingDown.get()) {
                    buf.release();
                    throw new IOException("Channel closed during write");
                }
                if (System.nanoTime() > deadlineNs) {
                    buf.release();
                    throw new IOException("Timed out waiting for writable channel");
                }
                Thread.sleep(5L);
            }
            ChannelFuture fut = ctx.writeAndFlush(buf);
            if (!fut.await(30, TimeUnit.SECONDS) || !fut.isSuccess()) {
                throw new IOException("Write failed", fut.cause());
            }
        }

        private void sendNotReady(ChannelHandlerContext ctx, String reason) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("ready", false);
            meta.put("reason", reason);
            meta.put("status", buildStatusPayload());
            ctx.writeAndFlush(ReplayColdProtocol.encodeJson(ctx, ReplayColdProtocol.TYPE_PULL_META, GSON.toJson(meta)));
        }

        private void sendError(ChannelHandlerContext ctx, String code, String message) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", code);
            err.put("message", message);
            ctx.writeAndFlush(ReplayColdProtocol.encodeJson(ctx, ReplayColdProtocol.TYPE_ERROR, GSON.toJson(err)));
        }

        private void sendErrorAndClose(ChannelHandlerContext ctx, String code, String message) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", code);
            err.put("message", message);
            ctx.writeAndFlush(ReplayColdProtocol.encodeJson(ctx, ReplayColdProtocol.TYPE_ERROR, GSON.toJson(err)))
                    .addListener(ChannelFutureListener.CLOSE);
        }

        private void clearPendingOnEventLoop(ChannelHandlerContext ctx) {
            ctx.executor().execute(() -> {
                PendingBatch p = this.pendingBatch;
                this.pendingBatch = null;
                if (p != null) {
                    deleteQuietly(p.stagingFile());
                }
            });
        }

        private void releaseTransferLockLocally() {
            if (ownsTransferLock) {
                ownsTransferLock = false;
                transferInProgress.set(false);
            }
        }

        private void releaseSessionTransferState() {
            PendingBatch p = this.pendingBatch;
            this.pendingBatch = null;
            if (p != null) {
                deleteQuietly(p.stagingFile());
                backend.unpinColdRounds(p.roundIds());
            }
            releaseTransferLockLocally();
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            cancelled.set(true);
            if (!workerActive) {
                releaseSessionTransferState();
            }
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            cancelled.set(true);
            if (!(cause instanceof ReadTimeoutException)) {
                LOG.debug("Cold replay transfer session closed with error: {}", cause.getMessage());
            }
            if (!workerActive) {
                releaseSessionTransferState();
            }
            ctx.close();
        }
    }

    private static void deleteQuietly(@Nullable Path file) {
        if (file == null) return;
        try { Files.deleteIfExists(file); } catch (IOException ignored) {}
    }

    private static @Nullable JsonObject parseJson(ReplayColdProtocol.Frame frame) {
        try {
            JsonElement el = JsonParser.parseString(frame.payloadUtf8());
            return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String getString(JsonObject obj, String key, String fallback) {
        JsonElement el = obj.get(key);
        return (el != null && el.isJsonPrimitive()) ? el.getAsString() : fallback;
    }

    private static int getInt(JsonObject obj, String key, int fallback) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return fallback;
        try { return el.getAsInt(); } catch (Exception ignored) { return fallback; }
    }

    private static long getLong(JsonObject obj, String key, long fallback) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return fallback;
        try { return el.getAsLong(); } catch (Exception ignored) { return fallback; }
    }

    private static boolean getBoolean(JsonObject obj, String key, boolean fallback) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return fallback;
        try { return el.getAsBoolean(); } catch (Exception ignored) { return fallback; }
    }
}
