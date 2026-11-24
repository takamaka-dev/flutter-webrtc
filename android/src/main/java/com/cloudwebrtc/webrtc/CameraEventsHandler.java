package com.cloudwebrtc.webrtc;

import android.util.Log;

import org.webrtc.CameraVideoCapturer;

import java.util.concurrent.Executor;

/**
 * Tracks the camera events of ONE capturer (one handler per {@code createCapturer}) and lets a worker thread wait,
 * with a bound, for the camera to open or to close.
 *
 * <p>The callbacks arrive on the camera thread. The blocking waits are for a worker thread only:
 * {@code GetUserMediaImpl} goes through {@link CameraOpenCoordinator} and {@link #closeAsync}, so the Android main
 * thread (= Flutter's UI thread in the host apps) never waits for the camera. Every state change happens under
 * {@link #lock} and wakes the waiters, so no event can be missed between two polls: the old implementation slept
 * 1 ms between non-volatile reads, missed an ERROR that was followed by CLOSED in the same millisecond (a refused
 * camera open: CameraService «access restricted») and spun on the main thread forever (ANR).
 *
 * <p>What libwebrtc's CameraCapturer sends (tkm.10, read with javap): every failed attempt of its built-in
 * 3-attempt open retry ends with onCameraClosed; onCameraError / onCameraDisconnected come only with the FINAL
 * failure, from inside its state lock, so a stopCapture() that was waiting for the open returns after them;
 * onFirstFrameAvailable comes with the first frame of a session.
 */
class CameraEventsHandler implements CameraVideoCapturer.CameraEventsHandler {
    public enum CameraState {
        NEW,
        OPENING,
        OPENED,
        CLOSED,
        DISCONNECTED,
        ERROR,
        FREEZED
    }

    /** The outcome of a bounded wait. */
    public enum WaitResult {
        /** {@link #waitForCameraOpen}: the first frame arrived. */
        OPENED,
        /** The close waits: the camera reported closed. */
        CLOSED,
        /** The camera reported ERROR / DISCONNECTED instead. */
        FAILED,
        /** No outcome within the bound (or the waiting thread was interrupted). */
        TIMED_OUT
    }

    /** How long getUserMedia waits (on a worker thread) for the first frame before it fails. */
    static final long DEFAULT_OPEN_TIMEOUT_MS = 3000;
    static final long DEFAULT_CLOSE_TIMEOUT_MS = 3000;

    private final static String TAG = FlutterWebRTCPlugin.TAG;

    private final Object lock = new Object();
    private final long openTimeoutMs;
    private final long closeTimeoutMs;

    // Guarded by lock.
    private CameraState state = CameraState.NEW;
    /**
     * The open outcome: the first of OPENED, ERROR, DISCONNECTED; sticky, first one wins. CLOSED is not an
     * outcome: it also ends each failed attempt of the capturer's open retry.
     */
    private CameraState openOutcome = null;
    /** How many ERROR / CLOSED / DISCONNECTED events have arrived. */
    private long closeEvents = 0;
    /** How many CLOSED events have arrived. */
    private long closedEvents = 0;
    /** An ERROR / DISCONNECTED arrived after the last OPENING / OPENED: no session can be up. */
    private boolean failedSinceOpening = false;

    CameraEventsHandler() {
        this(DEFAULT_OPEN_TIMEOUT_MS, DEFAULT_CLOSE_TIMEOUT_MS);
    }

    /** Tests inject short bounds. */
    CameraEventsHandler(long openTimeoutMs, long closeTimeoutMs) {
        this.openTimeoutMs = openTimeoutMs;
        this.closeTimeoutMs = closeTimeoutMs;
    }

    public CameraState getState() {
        synchronized (lock) {
            return state;
        }
    }

    /**
     * Waits, at most the open bound, for the first frame. ERROR and DISCONNECTED (the capturer's final failure)
     * end the wait as {@link WaitResult#FAILED}; the first outcome wins, so ERROR followed at once by CLOSED is
     * still a failure, and an outcome that arrived before this call is not missed. CLOSED alone keeps waiting:
     * the capturer may be retrying the open.
     */
    public WaitResult waitForCameraOpen() {
        Log.d(TAG, "CameraEventsHandler.waitForCameraOpen");
        final long deadline = System.nanoTime() + openTimeoutMs * 1_000_000L;
        synchronized (lock) {
            while (openOutcome == null) {
                if (!waitUntil(deadline)) {
                    Log.e(TAG, "CameraEventsHandler.waitForCameraOpen: timed out after " + openTimeoutMs
                            + " ms (state=" + state + ")");
                    return WaitResult.TIMED_OUT;
                }
            }
            if (openOutcome == CameraState.OPENED) {
                return WaitResult.OPENED;
            }
            Log.e(TAG, "CameraEventsHandler.waitForCameraOpen: camera failed to open (" + openOutcome + ")");
            return WaitResult.FAILED;
        }
    }

    /**
     * Waits, at most the close bound, for the camera to stop: CLOSED is {@link WaitResult#CLOSED}; ERROR or
     * DISCONNECTED is {@link WaitResult#FAILED} (the camera is not running either way). Returns at once when
     * the camera is already in one of those states.
     */
    public WaitResult waitForCameraClosed() {
        Log.d(TAG, "CameraEventsHandler.waitForCameraClosed");
        final long deadline = System.nanoTime() + closeTimeoutMs * 1_000_000L;
        synchronized (lock) {
            final long eventsAtEntry = closeEvents;
            while (!isStopped(state) && closeEvents == eventsAtEntry) {
                if (!waitUntil(deadline)) {
                    Log.e(TAG, "CameraEventsHandler.waitForCameraClosed: timed out after " + closeTimeoutMs
                            + " ms (state=" + state + ")");
                    return WaitResult.TIMED_OUT;
                }
            }
            return state == CameraState.CLOSED ? WaitResult.CLOSED : WaitResult.FAILED;
        }
    }

    /**
     * Worker thread only. Runs {@code stop} (stopCapture) and then makes sure the session stop that stopCapture()
     * queued on the camera thread has really run before the caller disposes the SurfaceTextureHelper (whose
     * dispose quits that thread and would drop the queued stop, leaving the camera device open).
     *
     * <p>With a {@code drain} (production: a marker posted to the SurfaceTextureHelper's handler, see
     * {@link CameraThreadDrain}) the guarantee is ORDERING, not events: stopCapture() posts the session stop
     * before it returns, Camera2Session/Camera1Session.stop() close the device synchronously on that thread, so
     * once the marker has run the device is closed, whatever events arrived meanwhile. Events are only logged.
     *
     * <p>Without a drain (fallback): waits for a CLOSED that arrives AFTER this call started. An ERROR during the
     * stop does not end the wait: CameraCapturer's own 10 s open timeout sends onCameraError while stopCapture is
     * still waiting for the open, and the session may come up after it (review N1). A stale CLOSED of a failed
     * open attempt does not count. Returns at once when no session can be up: the final ERROR / DISCONNECTED
     * came before the call.
     */
    WaitResult stopAndAwaitClosed(StopAction stop, CameraThreadDrain drain) throws InterruptedException {
        final long closedBefore;
        final boolean noSession;
        synchronized (lock) {
            closedBefore = closedEvents;
            noSession = state == CameraState.ERROR || state == CameraState.DISCONNECTED
                    || (state == CameraState.CLOSED && failedSinceOpening);
        }
        stop.stop();
        if (drain != null) {
            if (!drain.drain(closeTimeoutMs)) {
                Log.w(TAG, "CameraEventsHandler.stopAndAwaitClosed: the camera thread did not drain within "
                        + closeTimeoutMs + " ms (state=" + getState() + ")");
                return WaitResult.TIMED_OUT;
            }
            Log.d(TAG, "CameraEventsHandler.stopAndAwaitClosed: camera thread drained (state=" + getState() + ")");
            return WaitResult.CLOSED;
        }
        if (noSession) {
            return WaitResult.FAILED;
        }
        final long deadline = System.nanoTime() + closeTimeoutMs * 1_000_000L;
        synchronized (lock) {
            while (closedEvents == closedBefore) {
                if (!waitUntil(deadline)) {
                    Log.w(TAG, "CameraEventsHandler.stopAndAwaitClosed: no close within " + closeTimeoutMs
                            + " ms (state=" + state + ")");
                    return WaitResult.TIMED_OUT;
                }
            }
            return WaitResult.CLOSED;
        }
    }

    /** The event-only form ({@code drain} = null): tests and callers without a camera-thread handle. */
    WaitResult stopAndAwaitClosed(StopAction stop) throws InterruptedException {
        return stopAndAwaitClosed(stop, null);
    }

    /**
     * Runs a marker after everything already queued on the camera thread and waits for it, at most
     * {@code timeoutMs}. True once the marker ran (or the thread is gone, so nothing queued can run anymore).
     */
    interface CameraThreadDrain {
        boolean drain(long timeoutMs) throws InterruptedException;
    }

    /**
     * Non-blocking close: on {@code worker}, {@link #stopAndAwaitClosed} (a timeout is logged) and then
     * {@code dispose}, always. The calling thread returns at once.
     */
    void closeAsync(Executor worker, final StopAction stop, final CameraThreadDrain drain, final Runnable dispose) {
        worker.execute(() -> closeNow(stop, drain, dispose));
    }

    /** Worker thread only: the body of {@link #closeAsync}. Never throws. */
    void closeNow(StopAction stop, CameraThreadDrain drain, Runnable dispose) {
        try {
            if (stopAndAwaitClosed(stop, drain) == WaitResult.TIMED_OUT) {
                Log.w(TAG, "CameraEventsHandler.closeNow: close not confirmed in time, disposing anyway");
            }
        } catch (InterruptedException e) {
            Log.e(TAG, "CameraEventsHandler.closeNow: interrupted while stopping the capturer");
        } catch (RuntimeException e) {
            Log.e(TAG, "CameraEventsHandler.closeNow: stop failed: " + e);
        } finally {
            try {
                dispose.run();
            } catch (RuntimeException e) {
                // An uncaught exception on a worker thread would kill the app.
                Log.e(TAG, "CameraEventsHandler.closeNow: dispose failed: " + e);
            }
        }
    }

    /** {@code VideoCapturer.stopCapture} throws InterruptedException. */
    interface StopAction {
        void stop() throws InterruptedException;
    }

    private static boolean isStopped(CameraState s) {
        return s == CameraState.CLOSED || s == CameraState.ERROR || s == CameraState.DISCONNECTED;
    }

    /** Waits on {@link #lock} (held) until notified or the deadline; false once the deadline has passed. */
    private boolean waitUntil(long deadlineNanos) {
        final long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
            return false;
        }
        try {
            final long ms = remainingNanos / 1_000_000L;
            lock.wait(ms, (int) (remainingNanos % 1_000_000L));
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void setState(CameraState newState) {
        synchronized (lock) {
            state = newState;
            switch (newState) {
                case OPENING:
                    failedSinceOpening = false;
                    break;
                case OPENED:
                    failedSinceOpening = false;
                    if (openOutcome == null) openOutcome = newState;
                    break;
                case ERROR:
                case DISCONNECTED:
                    failedSinceOpening = true;
                    if (openOutcome == null) openOutcome = newState;
                    closeEvents++;
                    break;
                case CLOSED:
                    closeEvents++;
                    closedEvents++;
                    break;
                default:
                    break;
            }
            lock.notifyAll();
        }
    }

    // Camera error handler - invoked when camera can not be opened
    // or any camera exception happens on camera thread.
    @Override
    public void onCameraError(String errorDescription) {
        Log.d(TAG, String.format("CameraEventsHandler.onCameraError: errorDescription=%s", errorDescription));
        setState(CameraState.ERROR);
    }

    // Called when camera is disconnected.
    @Override
    public void onCameraDisconnected() {
        Log.d(TAG, "CameraEventsHandler.onCameraDisconnected");
        setState(CameraState.DISCONNECTED);
    }

    // Invoked when camera stops receiving frames
    @Override
    public void onCameraFreezed(String errorDescription) {
        Log.d(TAG, String.format("CameraEventsHandler.onCameraFreezed: errorDescription=%s", errorDescription));
        setState(CameraState.FREEZED);
    }

    // Callback invoked when camera is opening.
    @Override
    public void onCameraOpening(String cameraName) {
        Log.d(TAG, String.format("CameraEventsHandler.onCameraOpening: cameraName=%s", cameraName));
        setState(CameraState.OPENING);
    }

    // Callback invoked when first camera frame is available after camera is opened.
    @Override
    public void onFirstFrameAvailable() {
        Log.d(TAG, "CameraEventsHandler.onFirstFrameAvailable");
        setState(CameraState.OPENED);
    }

    // Callback invoked when camera closed.
    @Override
    public void onCameraClosed() {
        Log.d(TAG, "CameraEventsHandler.onCameraClosed");
        setState(CameraState.CLOSED);
    }
}
