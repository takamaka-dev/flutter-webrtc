package com.cloudwebrtc.webrtc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.cloudwebrtc.webrtc.CameraEventsHandler.WaitResult;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The bounded camera waits (PROD ANR: waitForCameraOpen spun forever on the main thread after a refused camera
 * open reported ERROR then CLOSED in the same millisecond). Every test carries a JUnit timeout so a regression
 * fails instead of hanging the suite.
 */
public class CameraEventsHandlerTest {
    private static final long LONG_BOUND_MS = 3000;
    private static final long SHORT_BOUND_MS = 150;

    /** Runs the events on another thread (the camera thread in production) after a short delay. */
    private static Thread fireLater(long delayMs, Runnable events) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                return;
            }
            events.run();
        }, "test-camera-thread");
        t.start();
        return t;
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    @Test(timeout = 10_000)
    public void errorThenClosedInTheSameInstantFailsPromptly() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        Thread camera = fireLater(50, () -> {
            h.onCameraOpening("1");
            h.onCameraError("CameraService: access restricted (-13)");
            h.onCameraClosed();
        });
        long start = System.nanoTime();
        WaitResult r = h.waitForCameraOpen();
        long ms = elapsedMs(start);
        camera.join();
        assertEquals(WaitResult.FAILED, r);
        assertTrue("returned after " + ms + " ms", ms < LONG_BOUND_MS / 2);
        assertEquals(CameraEventsHandler.CameraState.CLOSED, h.getState());
    }

    @Test(timeout = 10_000)
    public void errorThenClosedBeforeTheWaitStartsIsNotMissed() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        Thread camera = fireLater(0, () -> {
            h.onCameraError("refused");
            h.onCameraClosed();
        });
        camera.join();
        long start = System.nanoTime();
        assertEquals(WaitResult.FAILED, h.waitForCameraOpen());
        assertTrue(elapsedMs(start) < LONG_BOUND_MS / 2);
    }

    @Test(timeout = 10_000)
    public void disconnectedAloneIsAFailedOpen() throws Exception {
        CameraEventsHandler disconnected = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        fireLater(20, disconnected::onCameraDisconnected);
        assertEquals(WaitResult.FAILED, disconnected.waitForCameraOpen());
    }

    /** F2: each failed attempt of CameraCapturer's 3-attempt open retry ends with CLOSED; it must not fail the open. */
    @Test(timeout = 10_000)
    public void closedAloneKeepsWaitingAndTimesOutAtTheBound() throws Exception {
        CameraEventsHandler closed = new CameraEventsHandler(SHORT_BOUND_MS, SHORT_BOUND_MS);
        fireLater(20, () -> {
            closed.onCameraOpening("1");
            closed.onCameraClosed();
        });
        long start = System.nanoTime();
        assertEquals(WaitResult.TIMED_OUT, closed.waitForCameraOpen());
        assertTrue(elapsedMs(start) >= SHORT_BOUND_MS);
    }

    /** F2: attempt 1 fails (CLOSED), the capturer's retry succeeds. */
    @Test(timeout = 10_000)
    public void closedThenOpenedIsOpened() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        Thread camera = fireLater(20, () -> {
            h.onCameraOpening("1");
            h.onCameraClosed();
            try {
                Thread.sleep(100); // OPEN_CAMERA_DELAY_MS stand-in
            } catch (InterruptedException e) {
                return;
            }
            h.onCameraOpening("1");
            h.onFirstFrameAvailable();
        });
        assertEquals(WaitResult.OPENED, h.waitForCameraOpen());
        camera.join();
    }

    /** F2: after a retried attempt the final failure still fails at once, also when CLOSED follows it. */
    @Test(timeout = 10_000)
    public void closedThenErrorThenClosedFailsPromptly() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        fireLater(20, () -> {
            h.onCameraOpening("1");
            h.onCameraClosed();
            h.onCameraOpening("1");
            h.onCameraError("CameraService: access restricted (-13)");
            h.onCameraClosed();
        });
        long start = System.nanoTime();
        assertEquals(WaitResult.FAILED, h.waitForCameraOpen());
        assertTrue(elapsedMs(start) < LONG_BOUND_MS / 2);
    }

    @Test(timeout = 10_000)
    public void firstFrameIsSuccess() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        Thread camera = fireLater(50, () -> {
            h.onCameraOpening("1");
            h.onFirstFrameAvailable();
        });
        long start = System.nanoTime();
        WaitResult r = h.waitForCameraOpen();
        long ms = elapsedMs(start);
        camera.join();
        assertEquals(WaitResult.OPENED, r);
        assertTrue("returned after " + ms + " ms", ms < LONG_BOUND_MS / 2);
    }

    @Test(timeout = 10_000)
    public void noCallbackTimesOutAfterTheBound() {
        CameraEventsHandler h = new CameraEventsHandler(SHORT_BOUND_MS, SHORT_BOUND_MS);
        long start = System.nanoTime();
        assertEquals(WaitResult.TIMED_OUT, h.waitForCameraOpen());
        long ms = elapsedMs(start);
        assertTrue("returned after " + ms + " ms", ms >= SHORT_BOUND_MS && ms < SHORT_BOUND_MS + 2000);
    }

    @Test(timeout = 10_000)
    public void openingAndFreezeAreNotTerminal() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(SHORT_BOUND_MS, SHORT_BOUND_MS);
        fireLater(10, () -> {
            h.onCameraOpening("1");
            h.onCameraFreezed("no frames");
        });
        assertEquals(WaitResult.TIMED_OUT, h.waitForCameraOpen());
    }

    @Test(timeout = 10_000)
    public void closeWaitReturnsOnClosedFromTheCameraThread() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        h.onCameraOpening("1");
        h.onFirstFrameAvailable();
        assertEquals(WaitResult.OPENED, h.waitForCameraOpen());

        Thread camera = fireLater(50, h::onCameraClosed);
        long start = System.nanoTime();
        WaitResult r = h.waitForCameraClosed();
        long ms = elapsedMs(start);
        camera.join();
        assertEquals(WaitResult.CLOSED, r);
        assertTrue("returned after " + ms + " ms", ms < LONG_BOUND_MS / 2);
    }

    @Test(timeout = 10_000)
    public void closeWaitReturnsAtOnceWhenAlreadyClosedOrFailed() {
        CameraEventsHandler closed = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        closed.onFirstFrameAvailable();
        closed.onCameraClosed();
        long start = System.nanoTime();
        assertEquals(WaitResult.CLOSED, closed.waitForCameraClosed());
        assertTrue(elapsedMs(start) < LONG_BOUND_MS / 2);

        CameraEventsHandler failed = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        failed.onFirstFrameAvailable();
        failed.onCameraError("gone");
        assertEquals(WaitResult.FAILED, failed.waitForCameraClosed());
    }

    @Test(timeout = 10_000)
    public void closeWaitTimesOutWhenTheCameraNeverReportsClosed() {
        CameraEventsHandler h = new CameraEventsHandler(SHORT_BOUND_MS, SHORT_BOUND_MS);
        h.onFirstFrameAvailable();
        long start = System.nanoTime();
        assertEquals(WaitResult.TIMED_OUT, h.waitForCameraClosed());
        assertTrue(elapsedMs(start) >= SHORT_BOUND_MS);
    }

    // ---- stopAndAwaitClosed (F1): the session stop that stopCapture queues must have run before the dispose. ----

    @Test(timeout = 10_000)
    public void stopWaitsForTheCloseQueuedByStop() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        h.onCameraOpening("1");
        h.onFirstFrameAvailable();
        AtomicBoolean closed = new AtomicBoolean();
        WaitResult r = h.stopAndAwaitClosed(() -> fireLater(100, () -> {
            closed.set(true);
            h.onCameraClosed();
        }));
        assertEquals(WaitResult.CLOSED, r);
        assertTrue("returned before the queued close ran", closed.get());
    }

    @Test(timeout = 10_000)
    public void staleClosedOfAFailedAttemptDoesNotEndTheStopWait() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        // Attempt 1 failed (CLOSED); the retry is still opening when the open wait timed out.
        h.onCameraOpening("1");
        h.onCameraClosed();
        h.onCameraOpening("1");
        AtomicBoolean closed = new AtomicBoolean();
        // stopCapture: the retry's session comes up, then its stop runs later on the camera thread.
        WaitResult r = h.stopAndAwaitClosed(() -> fireLater(100, () -> {
            closed.set(true);
            h.onCameraClosed();
        }));
        assertEquals(WaitResult.CLOSED, r);
        assertTrue("the stale CLOSED ended the wait", closed.get());
    }

    @Test(timeout = 10_000)
    public void stopReturnsAtOnceAfterTheFinalFailure() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        h.onCameraOpening("1");
        h.onCameraError("refused");
        h.onCameraClosed();
        AtomicBoolean stopped = new AtomicBoolean();
        long start = System.nanoTime();
        assertEquals(WaitResult.FAILED, h.stopAndAwaitClosed(() -> stopped.set(true)));
        assertTrue(stopped.get());
        assertTrue(elapsedMs(start) < LONG_BOUND_MS / 2);
    }

    @Test(timeout = 10_000)
    public void stopEndsOnTheCloseThatFollowsAFinalFailureWhileStopping() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        h.onCameraOpening("1");
        long start = System.nanoTime();
        // stopCapture waits for the open, whose last attempt fails: Camera2Session.reportError closes the device
        // (onCameraClosed follows) and ERROR is sent before stopCapture returns.
        assertEquals(WaitResult.CLOSED, h.stopAndAwaitClosed(() -> {
            h.onCameraError("in use");
            fireLater(20, h::onCameraClosed);
        }));
        assertTrue(elapsedMs(start) < LONG_BOUND_MS / 2);
    }

    // Review N1 (83's probe, kept as the regression test): CameraCapturer's own 10 s open timeout sends
    // onCameraError while stopCapture is still waiting on sessionOpening; the session then comes up, stopCapture
    // queues its stop. That ERROR must not end the close wait.
    @Test(timeout = 10_000)
    public void reviewerProbeTimeoutErrorDuringStopThenSessionUp() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        h.onCameraOpening("1");
        AtomicBoolean closed = new AtomicBoolean();
        WaitResult r = h.stopAndAwaitClosed(() -> {
            h.onCameraError("Camera failed to start within timeout.");
            fireLater(100, () -> {
                closed.set(true);
                h.onCameraClosed();
            });
        });
        assertTrue("returned (" + r + ") before the queued session stop ran", closed.get());
    }

    /** N1, the production form: a camera thread (single-thread executor) and a drain marker posted to it. */
    @Test(timeout = 10_000)
    public void drainRunsAfterTheSessionStopQueuedByStopWhateverTheEvents() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        h.onCameraOpening("1");
        ExecutorService cameraThread = Executors.newSingleThreadExecutor();
        AtomicBoolean sessionStopped = new AtomicBoolean();
        try {
            WaitResult r = h.stopAndAwaitClosed(() -> {
                // The 10 s timeout ERROR, then the session comes up and stopCapture queues its stop.
                h.onCameraError("Camera failed to start within timeout.");
                cameraThread.execute(() -> {
                    try {
                        Thread.sleep(100); // CameraDevice.close() in the HAL
                    } catch (InterruptedException e) {
                        return;
                    }
                    sessionStopped.set(true);
                });
            }, timeoutMs -> {
                CountDownLatch marker = new CountDownLatch(1);
                cameraThread.execute(marker::countDown);
                return marker.await(timeoutMs, TimeUnit.MILLISECONDS);
            });
            assertEquals(WaitResult.CLOSED, r);
            assertTrue("returned before the queued session stop ran", sessionStopped.get());
        } finally {
            cameraThread.shutdownNow();
        }
    }

    @Test(timeout = 10_000)
    public void aDrainThatDoesNotRunInTimeIsATimeout() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(SHORT_BOUND_MS, SHORT_BOUND_MS);
        h.onFirstFrameAvailable();
        long start = System.nanoTime();
        assertEquals(WaitResult.TIMED_OUT, h.stopAndAwaitClosed(() -> { }, timeoutMs -> {
            Thread.sleep(timeoutMs);
            return false;
        }));
        assertTrue(elapsedMs(start) >= SHORT_BOUND_MS);
    }

    @Test(timeout = 10_000)
    public void stopTimesOutWhenNoCloseComes() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(SHORT_BOUND_MS, SHORT_BOUND_MS);
        h.onFirstFrameAvailable();
        long start = System.nanoTime();
        assertEquals(WaitResult.TIMED_OUT, h.stopAndAwaitClosed(() -> { }));
        assertTrue(elapsedMs(start) >= SHORT_BOUND_MS);
    }


    @Test(timeout = 10_000)
    public void closeAsyncReturnsAtOnceAndDisposesAfterTheCloseOrTheBound() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            // Closed by the camera thread after the caller has returned.
            CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
            h.onFirstFrameAvailable();
            CountDownLatch disposed = new CountDownLatch(1);
            AtomicReference<CameraEventsHandler.CameraState> stateAtDispose = new AtomicReference<>();
            long start = System.nanoTime();
            h.closeAsync(worker, () -> fireLater(100, h::onCameraClosed), null, () -> {
                stateAtDispose.set(h.getState());
                disposed.countDown();
            });
            assertTrue("the caller blocked", elapsedMs(start) < 100);
            assertTrue(disposed.await(5, TimeUnit.SECONDS));
            assertEquals(CameraEventsHandler.CameraState.CLOSED, stateAtDispose.get());

            // Never closed: dispose still runs, after the bound.
            CameraEventsHandler silent = new CameraEventsHandler(SHORT_BOUND_MS, SHORT_BOUND_MS);
            silent.onFirstFrameAvailable();
            CountDownLatch disposedAnyway = new CountDownLatch(1);
            silent.closeAsync(worker, () -> { }, null, disposedAnyway::countDown);
            assertTrue(disposedAnyway.await(5, TimeUnit.SECONDS));

            // stopCapture throws: dispose still runs.
            CameraEventsHandler throwing = new CameraEventsHandler(SHORT_BOUND_MS, SHORT_BOUND_MS);
            CountDownLatch disposedAfterThrow = new CountDownLatch(1);
            throwing.closeAsync(worker, () -> {
                throw new InterruptedException("stop interrupted");
            }, null, disposedAfterThrow::countDown);
            assertTrue(disposedAfterThrow.await(5, TimeUnit.SECONDS));

            // dispose throws: swallowed (an uncaught worker exception would kill the app), worker keeps going.
            AtomicReference<Throwable> uncaught = new AtomicReference<>();
            ExecutorService watched = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r);
                t.setUncaughtExceptionHandler((th, ex) -> uncaught.set(ex));
                return t;
            });
            try {
                CameraEventsHandler bad = new CameraEventsHandler(SHORT_BOUND_MS, SHORT_BOUND_MS);
                bad.onCameraClosed();
                bad.closeAsync(watched, () -> { }, null, () -> {
                    throw new IllegalStateException("already disposed");
                });
                CountDownLatch next = new CountDownLatch(1);
                watched.execute(next::countDown);
                assertTrue(next.await(5, TimeUnit.SECONDS));
                assertEquals(null, uncaught.get());
            } finally {
                watched.shutdownNow();
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @Test(timeout = 10_000)
    public void defaultBoundsStayUnderTheAnrThreshold() {
        assertTrue(CameraEventsHandler.DEFAULT_OPEN_TIMEOUT_MS <= 3000);
        assertTrue(CameraEventsHandler.DEFAULT_CLOSE_TIMEOUT_MS <= 3000);
    }
}
