package com.habitrain.core.client.title;

import java.util.Objects;

/**
 * Synchronizes custom {@code ConnectScreen} ESC cancellation against the same monitor lock used by
 * Minecraft 1.21.1's connect thread and native Cancel button, while switching screens outside the lock.
 */
public final class ConnectScreenAbortSync {
    private ConnectScreenAbortSync() {}

    public static void abort(Object connectScreenMonitor,
                             Runnable markAborted,
                             Runnable cancelChannelFuture,
                             Runnable disconnectConnection,
                             Runnable switchToParentScreen) {
        Objects.requireNonNull(connectScreenMonitor, "connectScreenMonitor");
        Objects.requireNonNull(markAborted, "markAborted");
        Objects.requireNonNull(cancelChannelFuture, "cancelChannelFuture");
        Objects.requireNonNull(disconnectConnection, "disconnectConnection");
        Objects.requireNonNull(switchToParentScreen, "switchToParentScreen");

        synchronized (connectScreenMonitor) {
            markAborted.run();
            cancelChannelFuture.run();
            disconnectConnection.run();
        }
        switchToParentScreen.run();
    }
}
