package com.cloudwebrtc.webrtc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

import com.cloudwebrtc.webrtc.CameraEventsHandler.WaitResult;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
    public void closedOrDisconnectedAloneIsAFailedOpen() throws Exception {
        CameraEventsHandler closed = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        fireLater(20, closed::onCameraClosed);
        assertEquals(WaitResult.FAILED, closed.waitForCameraOpen());

        CameraEventsHandler disconnected = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        fireLater(20, disconnected::onCameraDisconnected);
        assertEquals(WaitResult.FAILED, disconnected.waitForCameraOpen());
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

    // ---- Non-blocking paths used by GetUserMediaImpl: the calling (main) thread never waits. ----

    /** Stands in for the main-thread Handler: records the delivering thread and the result. */
    private static final class Delivery {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<WaitResult> result = new AtomicReference<>();
        final AtomicReference<Thread> thread = new AtomicReference<>();
        final ExecutorService main = Executors.newSingleThreadExecutor();

        CameraEventsHandler.OpenCallback callback() {
            return r -> {
                thread.set(Thread.currentThread());
                result.set(r);
                done.countDown();
            };
        }
    }

    @Test(timeout = 10_000)
    public void openAsyncReturnsBeforeTheCameraOpensAndDeliversOnTheMainExecutor() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        Delivery d = new Delivery();
        AtomicReference<Thread> startThread = new AtomicReference<>();
        CountDownLatch release = new CountDownLatch(1);
        try {
            long start = System.nanoTime();
            h.openAsync(worker, d.main, () -> {
                startThread.set(Thread.currentThread());
                // The camera opens only once the caller has returned: proof that the caller did not wait.
                new Thread(() -> {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        return;
                    }
                    h.onCameraOpening("1");
                    h.onFirstFrameAvailable();
                }).start();
            }, d.callback());
            long callerMs = elapsedMs(start);
            assertEquals("delivered before the camera opened", 1, d.done.getCount());
            assertTrue("the caller blocked " + callerMs + " ms", callerMs < 500);
            release.countDown();

            assertTrue(d.done.await(5, TimeUnit.SECONDS));
            assertEquals(WaitResult.OPENED, d.result.get());
            assertNotSame(Thread.currentThread(), startThread.get());
            assertNotSame(Thread.currentThread(), d.thread.get());
            assertNotSame("delivered on the worker, not the main executor", startThread.get(), d.thread.get());
        } finally {
            worker.shutdownNow();
            d.main.shutdownNow();
        }
    }

    @Test(timeout = 10_000)
    public void openAsyncDeliversFailedForErrorThenClosed() throws Exception {
        CameraEventsHandler h = new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        Delivery d = new Delivery();
        try {
            long start = System.nanoTime();
            h.openAsync(worker, d.main, () -> fireLater(20, () -> {
                h.onCameraError("CameraService: access restricted (-13)");
                h.onCameraClosed();
            }), d.callback());
            assertTrue(d.done.await(5, TimeUnit.SECONDS));
            assertEquals(WaitResult.FAILED, d.result.get());
            assertTrue(elapsedMs(start) < LONG_BOUND_MS / 2);
        } finally {
            worker.shutdownNow();
            d.main.shutdownNow();
        }
    }

    @Test(timeout = 10_000)
    public void openAsyncDeliversTimedOutAndAThrowingStartAsFailed() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Delivery silent = new Delivery();
            new CameraEventsHandler(SHORT_BOUND_MS, SHORT_BOUND_MS)
                    .openAsync(worker, silent.main, () -> { }, silent.callback());
            assertTrue(silent.done.await(5, TimeUnit.SECONDS));
            assertEquals(WaitResult.TIMED_OUT, silent.result.get());
            silent.main.shutdownNow();

            Delivery throwing = new Delivery();
            new CameraEventsHandler(LONG_BOUND_MS, LONG_BOUND_MS).openAsync(worker, throwing.main, () -> {
                throw new IllegalStateException("capturer disposed");
            }, throwing.callback());
            assertTrue(throwing.done.await(5, TimeUnit.SECONDS));
            assertEquals(WaitResult.FAILED, throwing.result.get());
            throwing.main.shutdownNow();
        } finally {
            worker.shutdownNow();
        }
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
            h.closeAsync(worker, () -> fireLater(100, h::onCameraClosed), () -> {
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
            silent.closeAsync(worker, () -> { }, disposedAnyway::countDown);
            assertTrue(disposedAnyway.await(5, TimeUnit.SECONDS));

            // stopCapture throws: dispose still runs.
            CameraEventsHandler throwing = new CameraEventsHandler(SHORT_BOUND_MS, SHORT_BOUND_MS);
            CountDownLatch disposedAfterThrow = new CountDownLatch(1);
            throwing.closeAsync(worker, () -> {
                throw new InterruptedException("stop interrupted");
            }, disposedAfterThrow::countDown);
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
                bad.closeAsync(watched, () -> { }, () -> {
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
