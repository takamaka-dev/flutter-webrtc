package com.cloudwebrtc.webrtc;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;

import org.junit.Test;
import org.webrtc.MediaStream;
import org.webrtc.VideoTrack;

/**
 * R33 (Iris §7.225 §1, LOW on 3da7a6a): an explicit unbind right after a FAILED ref must clear the track id.
 *
 * A failed ref (the remote track was disposed before the renderer took its own reference) leaves
 * {@code videoTrack == null} but keeps the requested id (L-1). The unbind that follows (for example
 * {@code videoRendererSetSrcObject} for the same peer connection with a stream that is gone, so
 * {@code setStream(null, ownerTag)}) also asks for {@code null}. Before the fix, {@code oldValue (null) == null}
 * skipped the whole update, the stale id stayed, and a later {@code onRemoteTrackAdded} for it could rebind a renderer
 * that Dart had pointed elsewhere.
 *
 * These tests drive the renderer's real {@code setTrack} / {@code setStream} / {@code setVideoTrack} paths. The
 * constructor needs a SurfaceTexture, EGL and the native libraries, so the renderer is allocated without it; the
 * paths exercised here never touch the surface renderer (nothing is ever bound).
 */
public class RendererNullUnbindTest {
  private static final String PC = "pc1";

  /** A peer-connection track whose wrapper was disposed between the request and the renderer's ref. */
  private static final class DisposedBeforeRefTrack extends VideoTrack {
    private final String id;

    DisposedBeforeRefTrack(String id) {
      super(1L); // never reaches native code: the ref attempt below fails first
      this.id = id;
    }

    @Override
    public String id() {
      return id;
    }

    @Override
    public long getNativeVideoTrack() {
      throw new IllegalStateException("MediaStreamTrack has been disposed.");
    }
  }

  private static FlutterRTCVideoRenderer rendererWithoutSurface() throws Exception {
    Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
    f.setAccessible(true);
    Object unsafe = f.get(null);
    return (FlutterRTCVideoRenderer)
        unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, FlutterRTCVideoRenderer.class);
  }

  /** The state of 3da7a6a's L-1: nothing bound, the requested id kept for the rebind. */
  private static FlutterRTCVideoRenderer afterFailedRef(String trackId) throws Exception {
    FlutterRTCVideoRenderer r = rendererWithoutSurface();
    r.setTrack(new DisposedBeforeRefTrack(trackId), "s1", PC);
    assertTrue("L-1: a failed ref keeps the requested id", r.checkVideoTrack(trackId, PC));
    return r;
  }

  @Test
  public void setStreamNullAfterAFailedRefClearsTheId() throws Exception {
    FlutterRTCVideoRenderer r = afterFailedRef("v1");
    r.setStream(null, PC); // videoRendererSetSrcObject, same pc, the stream is gone
    assertFalse("a later onRemoteTrackAdded(\"v1\") must not rebind this renderer", r.checkVideoTrack("v1", PC));
  }

  @Test
  public void setStreamNullWithATrackIdAfterAFailedRefClearsTheId() throws Exception {
    FlutterRTCVideoRenderer r = afterFailedRef("v1");
    r.setStream((MediaStream) null, "v1", PC); // trackId given, the track and the stream are both gone
    assertFalse(r.checkVideoTrack("v1", PC));
  }

  @Test
  public void setVideoTrackNullAfterAFailedRefClearsTheId() throws Exception {
    FlutterRTCVideoRenderer r = afterFailedRef("v1");
    r.setVideoTrack(null);
    assertFalse(r.checkVideoTrack("v1", PC));
  }

  @Test
  public void aSecondFailedRefAnswersToTheNewIdOnly() throws Exception {
    // A non-null transition: unchanged by the fix (L-1 as on 3da7a6a).
    FlutterRTCVideoRenderer r = afterFailedRef("v1");
    r.setTrack(new DisposedBeforeRefTrack("v2"), "s1", PC);
    assertTrue(r.checkVideoTrack("v2", PC));
    assertFalse(r.checkVideoTrack("v1", PC));
  }
}
