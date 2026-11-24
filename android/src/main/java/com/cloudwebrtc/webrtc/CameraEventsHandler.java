package com.cloudwebrtc.webrtc;

import android.util.Log;

import org.webrtc.CameraVideoCapturer;

import java.util.concurrent.Executor;

/**
 * Tracks the camera events of ONE capturer (one handler per {@code createCapturer}) and lets the caller wait,
 * with a bound, for the camera to open or to close.
 *
 * <p>The callbacks arrive on the camera thread. The blocking waits are for a worker thread only:
 * {@code GetUserMediaImpl} goes through {@link #openAsync} / {@link #closeAsync}, so the Android main thread
 * (= Flutter's UI thread in the host apps) never waits for the camera. Every state change happens under {@link #lock} and wakes the waiters, so no event can be missed
 * between two polls: the old implementation slept 1 ms between non-volatile reads, missed an ERROR that was
 * followed by CLOSED in the same millisecond (a refused camera open: CameraService «access restricted») and
 * spun on the main thread forever (ANR).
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
        /** {@link #waitForCameraClosed}: the camera reported closed. */
        CLOSED,
        /** The camera reported ERROR / DISCONNECTED (or, for the open wait, CLOSED) instead. */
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
    /** The first terminal open outcome (OPENED, ERROR, CLOSED or DISCONNECTED); sticky, first one wins. */
    private CameraState openOutcome = null;
    /** How many ERROR / CLOSED / DISCONNECTED events have arrived. */
    private long closeEvents = 0;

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
     * Waits, at most the open bound, for the first frame. ERROR, CLOSED and DISCONNECTED end the wait as
     * {@link WaitResult#FAILED}; the first terminal event wins, so ERROR followed at once by CLOSED is still a
     * failure, and an event that arrived before this call is not missed.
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

    /** Receives the outcome of {@link #openAsync}. */
    interface OpenCallback {
        void onResult(WaitResult result);
    }

    /**
     * Non-blocking open: runs {@code start} (e.g. {@code startCapture}) and then the bounded
     * {@link #waitForCameraOpen} on {@code worker}, and hands the outcome to {@code callback} on
     * {@code deliver} (the main-thread Handler in production). The calling thread returns at once. A
     * RuntimeException from {@code start} is a {@link WaitResult#FAILED} open.
     */
    void openAsync(Executor worker, final Executor deliver, final Runnable start, final OpenCallback callback) {
        worker.execute(() -> {
            WaitResult result;
            try {
                start.run();
                result = waitForCameraOpen();
            } catch (RuntimeException e) {
                Log.e(TAG, "CameraEventsHandler.openAsync: start failed: " + e);
                result = WaitResult.FAILED;
            }
            final WaitResult outcome = result;
            deliver.execute(() -> callback.onResult(outcome));
        });
    }

    /**
     * Non-blocking close: runs {@code stop} (e.g. {@code stopCapture}), the bounded
     * {@link #waitForCameraClosed} (a timeout is logged) and then {@code dispose}, always, on {@code worker}.
     * The calling thread returns at once.
     */
    void closeAsync(Executor worker, final StopAction stop, final Runnable dispose) {
        worker.execute(() -> {
            try {
                stop.stop();
                if (waitForCameraClosed() == WaitResult.TIMED_OUT) {
                    Log.w(TAG, "CameraEventsHandler.closeAsync: close not confirmed in time, disposing anyway");
                }
            } catch (InterruptedException e) {
                Log.e(TAG, "CameraEventsHandler.closeAsync: interrupted while stopping the capturer");
            } catch (RuntimeException e) {
                Log.e(TAG, "CameraEventsHandler.closeAsync: stop failed: " + e);
            } finally {
                try {
                    dispose.run();
                } catch (RuntimeException e) {
                    // An uncaught exception on a worker thread would kill the app.
                    Log.e(TAG, "CameraEventsHandler.closeAsync: dispose failed: " + e);
                }
            }
        });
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
                case OPENED:
                    if (openOutcome == null) openOutcome = newState;
                    break;
                case ERROR:
                case CLOSED:
                case DISCONNECTED:
                    if (openOutcome == null) openOutcome = newState;
                    closeEvents++;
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
