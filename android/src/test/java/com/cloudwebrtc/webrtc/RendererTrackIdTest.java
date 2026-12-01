package com.cloudwebrtc.webrtc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * L-1 (Iris §7.219): the id a renderer answers to in {@code checkVideoTrack} after a bind. The renderer itself
 * needs a SurfaceTexture and the native libraries, so only its id rule runs here.
 */
public class RendererTrackIdTest {
  @Test
  public void boundWrapperIdWins() {
    assertEquals("v1", FlutterRTCVideoRenderer.boundTrackId("v1", "v1"));
    // A fallback to another track of the stream answers to the track actually bound.
    assertEquals("v2", FlutterRTCVideoRenderer.boundTrackId("v2", null));
  }

  @Test
  public void trackDisposedBeforeTheRefKeepsTheRequestedIdForTheRebind() {
    // newOwnedWrapper returned null: nothing is bound, but a later onRemoteTrackAdded for "v1" must still find
    // this renderer (before L-1 the id became null and the renderer stayed black).
    assertEquals("v1", FlutterRTCVideoRenderer.boundTrackId(null, "v1"));
  }

  @Test
  public void explicitUnbindClearsTheId() {
    assertNull(FlutterRTCVideoRenderer.boundTrackId(null, null));
  }
}
