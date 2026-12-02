package com.habitrain.core.client.title;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for #25: ESC abort during ConnectScreen must synchronize on the ConnectScreen
 * monitor lock so a racing connect thread whose ChannelFuture already finished can never leave an
 * undisconnected live Connection behind, and screen switching must run outside the lock.
 */
class ConnectScreenAbortSyncTest {

    private static final class FakeConnection {
        final AtomicBoolean disconnected = new AtomicBoolean(false);
        void disconnect() { disconnected.set(true); }
    }

    @Test
    void switchScreenRunsOutsideMonitorLockAndDisconnectsPublishedConnection() {
        Object monitor = new Object();
        AtomicBoolean aborted = new AtomicBoolean(false);
        AtomicBoolean futureCancelled = new AtomicBoolean(false);
        FakeConnection live = new FakeConnection();
        AtomicBoolean heldLockDuringSwitch = new AtomicBoolean(true);
        AtomicBoolean switched = new AtomicBoolean(false);

        ConnectScreenAbortSync.abort(
                monitor,
                () -> {
                    assertTrue(Thread.holdsLock(monitor));
                    aborted.set(true);
                },
                () -> {
                    assertTrue(Thread.holdsLock(monitor));
                    futureCancelled.set(true);
                },
                () -> {
                    assertTrue(Thread.holdsLock(monitor));
                    live.disconnect();
                },
                () -> {
                    heldLockDuringSwitch.set(Thread.holdsLock(monitor));
                    switched.set(true);
                }
        );

        assertTrue(aborted.get());
        assertTrue(futureCancelled.get());
        assertTrue(live.disconnected.get());
        assertTrue(switched.get());
        assertFalse(heldLockDuringSwitch.get(), "Screen switch must execute outside the ConnectScreen monitor");
    }

    @Test
    void racingConnectThreadWithCompletedFutureNeverLeavesLiveConnectionAfterAbort() throws Exception {
        for (int round = 0; round < 200; round++) {
            Object monitor = new Object();
            AtomicBoolean aborted = new AtomicBoolean(false);
            AtomicReference<FakeConnection> publishedConnection = new AtomicReference<>();
            FakeConnection createdByConnectThread = new FakeConnection();
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);

            // Simulate Minecraft ConnectScreen connect thread after channelFuture already completed
            Thread connectThread = new Thread(() -> {
                ready.countDown();
                try {
                    go.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                synchronized (monitor) {
                    if (aborted.get()) {
                        createdByConnectThread.disconnect();
                        return;
                    }
                    publishedConnection.set(createdByConnectThread);
                }
            }, "test-connect-race-" + round);
            connectThread.start();

            Thread abortThread = new Thread(() -> {
                ready.countDown();
                try {
                    go.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                ConnectScreenAbortSync.abort(
                        monitor,
                        () -> aborted.set(true),
                        () -> { /* channelFuture already completed: cancel(true) is a no-op */ },
                        () -> {
                            FakeConnection conn = publishedConnection.get();
                            if (conn != null) {
                                conn.disconnect();
                            }
                        },
                        () -> assertFalse(Thread.holdsLock(monitor))
                );
            }, "test-abort-race-" + round);
            abortThread.start();

            assertTrue(ready.await(2, TimeUnit.SECONDS));
            go.countDown();
            connectThread.join(2000);
            abortThread.join(2000);

            assertTrue(createdByConnectThread.disconnected.get(),
                    "Round " + round + ": racing connect thread left an active undisconnected connection");
        }
    }
}
