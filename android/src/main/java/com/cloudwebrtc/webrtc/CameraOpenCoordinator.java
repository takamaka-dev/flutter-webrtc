package com.cloudwebrtc.webrtc;

import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * The in-flight camera opens of getUserMedia(video). Android-free so it is JVM-tested.
 *
 * <p>Threading: every public method, and every Reply / Registrar / Sharer callback, runs on the MAIN thread
 * (production: the main Handler; the maps are not synchronised). The camera work (start, the bounded open wait,
 * stop, the bounded close wait, dispose) runs on the ONE camera thread, in submission order, so a release always
 * finishes before a later open of the same camera starts.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>One session per camera: a second request for a camera whose open is in flight joins it and gets a track
 *       shared from the first ({@link Sharer}), or the same failure; it never starts a second Camera2 session.</li>
 *   <li>Exactly one reply per request on every path: success, failure, open timeout, reply watchdog, engine
 *       detach, a throwing registrar / sharer / reply.</li>
 *   <li>A reply watchdog per open, counted from enqueue ({@link #DEFAULT_REPLY_TIMEOUT_MS}): if the camera thread
 *       is wedged (stopCapture waits forever on an open that never calls back), every waiter gets the failure; the
 *       open is cancelled: a start that has not run yet is skipped, and a late OPENED is released, never
 *       registered.</li>
 *   <li>A camera that did not open, or that opened for a cancelled request, is released with the session stop
 *       confirmed BEFORE the dispose ({@link CameraEventsHandler#stopAndAwaitClosed}).</li>
 * </ul>
 */
final class CameraOpenCoordinator<T> {
    static final long DEFAULT_REPLY_TIMEOUT_MS = 9000;

    private static final String TAG = FlutterWebRTCPlugin.TAG;

    /** Schedules {@code task} on the main thread after {@code delayMs}; returns a canceller. */
    interface Scheduler {
        Runnable schedule(Runnable task, long delayMs);
    }

    /** The reply to one request. Called exactly once, on the main thread. */
    interface Reply<T> {
        void success(T value);

        void failure(String message);
    }

    /** One capturer that has been created and initialised on the main thread but not started. */
    interface Camera {
        /** Camera thread: startCapture. */
        void start();

        /** Camera thread: stopCapture. */
        void stop() throws InterruptedException;

        /**
         * Worker thread: waits, at most {@code timeoutMs}, until everything already queued on the capturer's
         * camera thread (the session stop that stopCapture queued) has run. See
         * {@link CameraEventsHandler.CameraThreadDrain}.
         */
        boolean drainCameraThread(long timeoutMs) throws InterruptedException;

        /** Camera thread: dispose the capturer, its SurfaceTextureHelper and its VideoSource. */
        void dispose();
    }

    /** Main thread, after OPENED: creates and registers the track; returns the opener's value. May throw. */
    interface Registrar<T> {
        T register();
    }

    /** Main thread, after the registrar: builds a joiner's track on the registered camera. May throw. */
    interface Sharer<T> {
        T share();
    }

    private static final class Waiter<T> {
        final Sharer<T> sharer; // null for the request that opened the camera
        final Reply<T> reply;
        boolean replied;

        Waiter(Sharer<T> sharer, Reply<T> reply) {
            this.sharer = sharer;
            this.reply = reply;
        }
    }

    private final class PendingOpen {
        final String cameraName;
        final CameraEventsHandler events;
        final Camera camera;
        final Registrar<T> registrar;
        final List<Waiter<T>> waiters = new ArrayList<>();
        /** Set on main (watchdog, detach); read on the camera thread before the start and after the wait. */
        volatile boolean cancelled;
        Runnable cancelWatchdog;
        boolean done;

        PendingOpen(String cameraName, CameraEventsHandler events, Camera camera, Registrar<T> registrar) {
            this.cameraName = cameraName;
            this.events = events;
            this.camera = camera;
            this.registrar = registrar;
        }
    }

    private final Executor cameraThread;
    private final Executor mainThread;
    private final Scheduler mainScheduler;
    private final long replyTimeoutMs;
    private final Map<String, PendingOpen> pending = new HashMap<>();
    private boolean disposed;

    CameraOpenCoordinator(Executor cameraThread, Executor mainThread, Scheduler mainScheduler, long replyTimeoutMs) {
        this.cameraThread = cameraThread;
        this.mainThread = mainThread;
        this.mainScheduler = mainScheduler;
        this.replyTimeoutMs = replyTimeoutMs;
    }

    /**
     * Main thread. If {@code cameraName} is opening for another request, this request waits for it: on OPENED
     * it gets {@code sharer}'s track, else the same failure. Returns false when no open is in flight (the caller
     * then opens the camera itself).
     */
    boolean joinIfOpening(String cameraName, Sharer<T> sharer, Reply<T> reply) {
        PendingOpen p = pending.get(cameraName);
        if (p == null) {
            return false;
        }
        Waiter<T> w = new Waiter<>(sharer, reply);
        if (p.cancelled) {
            // A timed-out open of this camera is still being released on the camera thread.
            fail(w, "camera " + cameraName + " is still releasing a timed-out open");
            return true;
        }
        p.waiters.add(w);
        return true;
    }

    /**
     * Main thread. Starts {@code camera} on the camera thread and replies once the first frame has arrived
     * ({@code registrar}'s value), or the open failed, timed out, or the reply watchdog fired (failure).
     */
    void open(String cameraName, CameraEventsHandler events, Camera camera, Registrar<T> registrar, Reply<T> reply) {
        final PendingOpen p = new PendingOpen(cameraName, events, camera, registrar);
        p.waiters.add(new Waiter<>(null, reply));
        if (disposed) {
            p.cancelled = true;
            failAll(p, "the plugin was disposed");
            cameraThread.execute(() -> disposeQuietly(camera));
            return;
        }
        pending.put(cameraName, p);
        p.cancelWatchdog = mainScheduler.schedule(() -> onWatchdog(p), replyTimeoutMs);
        cameraThread.execute(() -> runOpen(p));
    }

    /** Main thread, engine detach: every in-flight request fails now; a late OPENED is released. */
    void dispose() {
        disposed = true;
        for (PendingOpen p : new ArrayList<>(pending.values())) {
            p.cancelled = true;
            failAll(p, "the plugin was disposed");
        }
    }

    boolean isOpening(String cameraName) {
        return pending.containsKey(cameraName);
    }

    // ---- camera thread ----

    private void runOpen(final PendingOpen p) {
        if (p.cancelled) {
            // Never started: nothing to stop, no session stop queued.
            disposeQuietly(p.camera);
            mainThread.execute(() -> onOutcome(p, CameraEventsHandler.WaitResult.FAILED, true));
            return;
        }
        CameraEventsHandler.WaitResult result;
        try {
            p.camera.start();
            result = p.events.waitForCameraOpen();
        } catch (RuntimeException e) {
            Log.e(TAG, "CameraOpenCoordinator: start failed: " + e);
            result = CameraEventsHandler.WaitResult.FAILED;
        }
        boolean released = false;
        if (result != CameraEventsHandler.WaitResult.OPENED || p.cancelled) {
            // Release here, before the camera thread takes its next task: the stop is confirmed before the dispose.
            p.events.closeNow(p.camera::stop, p.camera::drainCameraThread, () -> disposeQuietly(p.camera));
            released = true;
        }
        final CameraEventsHandler.WaitResult outcome = result;
        final boolean wasReleased = released;
        mainThread.execute(() -> onOutcome(p, outcome, wasReleased));
    }

    private static void disposeQuietly(Camera camera) {
        try {
            camera.dispose();
        } catch (RuntimeException e) {
            Log.e(TAG, "CameraOpenCoordinator: dispose failed: " + e);
        }
    }

    // ---- main thread ----

    private void onOutcome(PendingOpen p, CameraEventsHandler.WaitResult result, boolean released) {
        p.done = true;
        if (pending.get(p.cameraName) == p) {
            pending.remove(p.cameraName);
        }
        if (p.cancelWatchdog != null) {
            p.cancelWatchdog.run();
        }
        if (released) {
            failAll(p, "camera " + p.cameraName + " did not open (" + (p.cancelled ? "cancelled" : result) + ")");
            return;
        }
        // OPENED and the camera is running.
        if (p.cancelled || disposed) {
            releaseLater(p);
            failAll(p, "camera " + p.cameraName + " opened after its request was cancelled");
            return;
        }
        final T value;
        try {
            value = p.registrar.register();
        } catch (RuntimeException e) {
            Log.e(TAG, "CameraOpenCoordinator: could not register camera " + p.cameraName + ": " + e);
            releaseLater(p);
            failAll(p, "could not create the track: " + e);
            return;
        }
        for (Waiter<T> w : p.waiters) {
            if (w.sharer == null) {
                succeed(w, value);
                continue;
            }
            final T shared;
            try {
                shared = w.sharer.share();
            } catch (RuntimeException e) {
                fail(w, "could not share camera " + p.cameraName + ": " + e);
                continue;
            }
            succeed(w, shared);
        }
    }

    private void releaseLater(PendingOpen p) {
        final Camera camera = p.camera;
        p.events.closeAsync(cameraThread, camera::stop, camera::drainCameraThread, () -> disposeQuietly(camera));
    }

    private void onWatchdog(PendingOpen p) {
        if (p.done || p.cancelled) {
            return;
        }
        Log.e(TAG, "CameraOpenCoordinator: camera " + p.cameraName + " gave no outcome within " + replyTimeoutMs
                + " ms, failing its requests");
        p.cancelled = true;
        // p stays in the map until its outcome: a new request for this camera fails at once instead of opening a
        // second session next to one that may still come up.
        failAll(p, "camera " + p.cameraName + " did not answer within " + replyTimeoutMs + " ms");
    }

    private void failAll(PendingOpen p, String message) {
        for (Waiter<T> w : p.waiters) {
            fail(w, message);
        }
    }

    private void succeed(Waiter<T> w, T value) {
        if (w.replied) {
            return;
        }
        w.replied = true;
        try {
            w.reply.success(value);
        } catch (RuntimeException e) {
            // An exception on the main Handler would crash the app.
            Log.e(TAG, "CameraOpenCoordinator: reply.success threw: " + e);
        }
    }

    private void fail(Waiter<T> w, String message) {
        if (w.replied) {
            return;
        }
        w.replied = true;
        try {
            w.reply.failure(message);
        } catch (RuntimeException e) {
            Log.e(TAG, "CameraOpenCoordinator: reply.failure threw: " + e);
        }
    }
}
