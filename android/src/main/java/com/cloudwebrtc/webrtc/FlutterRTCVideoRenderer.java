package com.cloudwebrtc.webrtc;

import android.util.Log;
import android.graphics.SurfaceTexture;
import android.view.Surface;

import com.cloudwebrtc.webrtc.utils.AnyThreadSink;
import com.cloudwebrtc.webrtc.utils.ConstraintsMap;
import com.cloudwebrtc.webrtc.utils.EglUtils;

import java.util.List;

import org.webrtc.EglBase;
import org.webrtc.JniCommon;
import org.webrtc.MediaStream;
import org.webrtc.RendererCommon.RendererEvents;
import org.webrtc.VideoTrack;

import io.flutter.plugin.common.EventChannel;
import io.flutter.view.TextureRegistry;

public class FlutterRTCVideoRenderer implements EventChannel.StreamHandler {

    private static final String TAG = FlutterWebRTCPlugin.TAG;
    private final TextureRegistry.SurfaceProducer producer;
    private int id = -1;
    private String mediaStreamId;

    private String ownerTag;

    public void Dispose() {
        setVideoTrack(null);
        if (surfaceTextureRenderer != null) {
            surfaceTextureRenderer.release();
        }
        if (eventChannel != null)
            eventChannel.setStreamHandler(null);

        eventSink = null;
        producer.release();
    }

    /**
     * The {@code RendererEvents} which listens to rendering events reported by
     * {@link #surfaceTextureRenderer}.
     */
    private RendererEvents rendererEvents;

    private void listenRendererEvents() {
        rendererEvents = new RendererEvents() {
            private int _rotation = -1;
            private int _width = 0, _height = 0;

            @Override
            public void onFirstFrameRendered() {
                ConstraintsMap params = new ConstraintsMap();
                params.putString("event", "didFirstFrameRendered");
                params.putInt("id", id);
                if (eventSink != null) {
                    eventSink.success(params.toMap());
                }
            }

            @Override
            public void onFrameResolutionChanged(
                    int videoWidth, int videoHeight,
                    int rotation) {

                if (eventSink != null) {
                    if (_width != videoWidth || _height != videoHeight) {
                        ConstraintsMap params = new ConstraintsMap();
                        params.putString("event", "didTextureChangeVideoSize");
                        params.putInt("id", id);
                        params.putDouble("width", (double) videoWidth);
                        params.putDouble("height", (double) videoHeight);
                        _width = videoWidth;
                        _height = videoHeight;
                        eventSink.success(params.toMap());
                    }

                    if (_rotation != rotation) {
                        ConstraintsMap params2 = new ConstraintsMap();
                        params2.putString("event", "didTextureChangeRotation");
                        params2.putInt("id", id);
                        params2.putInt("rotation", rotation);
                        _rotation = rotation;
                        eventSink.success(params2.toMap());
                    }
                }
            }
        };
    }

    private final SurfaceTextureRenderer surfaceTextureRenderer;

    /**
     * The {@code VideoTrack}, if any, rendered by this {@code FlutterRTCVideoRenderer}: the wrapper the caller
     * handed in. It is used for identity comparisons only. The sink is attached to {@link #sinkTrack}.
     */
    private VideoTrack videoTrack;
    private String videoTrackId;

    /**
     * The wrapper that {@link #surfaceTextureRenderer} is attached to as a sink.
     *
     * For a local track ({@code ownerTag} "local") this is {@link #videoTrack} itself, as before.
     *
     * For a track of a peer connection this is a wrapper that this renderer owns: a new
     * {@code org.webrtc.VideoTrack} over the same native track, holding one native reference of its own
     * (see {@link #newOwnedWrapper}). The reason is the Y2 SIGSEGV (2026-11-27,
     * app_images/2026-11-27-wallet-2.0.6-audio-99/devices/phase2/Y2-ANALYSIS.md). A remote track's wrapper belongs
     * to its {@code MediaStream} (or {@code RtpReceiver}). When the track goes away, the signaling thread runs
     * {@code MediaStream.removeVideoTrack} → {@code VideoTrack.dispose()}, which walks the wrapper's unsynchronized
     * sink map and frees every native sink. At the same time the main thread can be detaching this renderer
     * ({@code removeSink} on the same wrapper frees the same native sink). If the two overlap, the sink is freed
     * twice and the app crashes in {@code VideoTrack.dispose}. With an owned wrapper, this renderer's sink is never
     * in the stream wrapper's map, so the stream's dispose cannot free it. Only this renderer touches the owned
     * wrapper, and always on the main thread.
     *
     * Reference rule: every owned wrapper is created with exactly one {@code JniCommon.nativeAddRef} and disposed
     * exactly once ({@code VideoTrack.dispose()} → {@code JniCommon.nativeReleaseRef}), in
     * {@link #removeRendererFromVideoTrack}. That runs when this renderer switches to another track, is set to
     * null, or is disposed ({@link #Dispose()}, also from the plugin's own dispose).
     */
    private VideoTrack sinkTrack;
    /** Whether {@link #sinkTrack} is a wrapper owned (and so disposed) by this renderer. */
    private boolean ownsSinkTrack;

    EventChannel eventChannel;
    EventChannel.EventSink eventSink;

    public FlutterRTCVideoRenderer(TextureRegistry.SurfaceProducer producer) {
        this.surfaceTextureRenderer = new SurfaceTextureRenderer("");
        listenRendererEvents();
        surfaceTextureRenderer.init(EglUtils.getRootEglBaseContext(), rendererEvents);
        surfaceTextureRenderer.surfaceCreated(producer);

        this.eventSink = null;
        this.producer = producer;
        this.ownerTag = null;
    }

    public void setEventChannel(EventChannel eventChannel) {
        this.eventChannel = eventChannel;
    }

    public void setId(int id) {
        this.id = id;
    }

    @Override
    public void onListen(Object o, EventChannel.EventSink sink) {
        eventSink = new AnyThreadSink(sink);
    }

    @Override
    public void onCancel(Object o) {
        eventSink = null;
    }

    /**
     * Stops rendering {@link #videoTrack} and releases the associated acquired
     * resources (if rendering is in progress).
     */
    private void removeRendererFromVideoTrack() {
        VideoTrack track = sinkTrack;
        boolean owned = ownsSinkTrack;
        sinkTrack = null;
        ownsSinkTrack = false;
        if (track == null) {
            return;
        }
        try {
            track.removeSink(surfaceTextureRenderer);
        } catch (IllegalStateException e) {
            Log.w(TAG, "VideoTrack was disposed before its renderer was removed");
        }
        if (owned) {
            // Y2: release this renderer's own native reference (see sinkTrack). Nobody else disposes this wrapper.
            track.dispose();
        }
    }

    /**
     * Y2 (see {@link #sinkTrack}): returns a new wrapper over the native track of {@code track}, holding one native
     * reference of its own, or null when {@code track} has already been disposed.
     *
     * Between reading the pointer and taking the reference, another thread may dispose {@code track}. The native
     * track still stays alive: the native {@code VideoRtpReceiver} holds the same track for its whole life
     * ({@code const track_}, pc/video_rtp_receiver.h:155) and adds exactly that pointer to its streams
     * (video_rtp_receiver.cc:262-276). So dropping the stream wrapper's reference does not free the track while
     * the receiver lives. On a rebind to the same native track, {@link #setVideoTrack(VideoTrack, boolean)} takes
     * the new reference before it releases the old one.
     */
    private static VideoTrack newOwnedWrapper(VideoTrack track) {
        final long nativeTrack;
        try {
            nativeTrack = track.getNativeVideoTrack();
        } catch (IllegalStateException e) {
            return null;
        }
        JniCommon.nativeAddRef(nativeTrack);
        return new VideoTrack(nativeTrack);
    }

    /** A track handed in with this owner tag comes from a peer connection, not from {@code getUserMedia}. */
    private static boolean isPeerConnectionOwner(String ownerTag) {
        return ownerTag != null && !ownerTag.isEmpty() && !"local".equals(ownerTag);
    }

    /**
     * Sets the {@code MediaStream} to be rendered by this {@code FlutterRTCVideoRenderer}.
     * The implementation renders the first {@link VideoTrack}, if any, of the
     * specified {@code mediaStream}.
     *
     * @param mediaStream The {@code MediaStream} to be rendered by this
     *                    {@code FlutterRTCVideoRenderer} or {@code null}.
     */
    public void setStream(MediaStream mediaStream, String ownerTag) {
        VideoTrack videoTrack;
        this.mediaStreamId = mediaStream == null ? null : mediaStream.getId();
        this.ownerTag = ownerTag;
        if (mediaStream == null) {
            videoTrack = null;
        } else {
            List<VideoTrack> videoTracks = mediaStream.videoTracks;

            videoTrack = videoTracks.isEmpty() ? null : videoTracks.get(0);
        }

        setVideoTrack(videoTrack, isPeerConnectionOwner(ownerTag));
    }
   /**
     * Sets the {@code MediaStream} to be rendered by this {@code FlutterRTCVideoRenderer}.
     * The implementation renders the first {@link VideoTrack}, if any, of the
     * specified trackId
     *
     * @param mediaStream The {@code MediaStream} to be rendered by this
     *                    {@code FlutterRTCVideoRenderer} or {@code null}.
     * @param trackId The {@code trackId} to be rendered by this
     *                    {@code FlutterRTCVideoRenderer} or {@code null}.
     */
    public void setStream(MediaStream mediaStream,String trackId, String ownerTag) {
        VideoTrack videoTrack;
        // L-1: the id asked for, kept only when that very track was found (a fallback to the first track
        // answers to its own id, read in setVideoTrack).
        String requested = null;
        this.mediaStreamId = mediaStream == null ? null : mediaStream.getId();
        this.ownerTag = ownerTag;
        if (mediaStream == null) {
            videoTrack = null;
        } else {
            List<VideoTrack> videoTracks = mediaStream.videoTracks;

            videoTrack = videoTracks.isEmpty() ? null : videoTracks.get(0);

            for (VideoTrack track : videoTracks){
                if (track.id().equals(trackId)){
                    videoTrack = track;
                    requested = trackId;
                }
            }
        }

        setVideoTrack(videoTrack, isPeerConnectionOwner(ownerTag), requested);
    }

    /**
     * Sets a video track already resolved from its owning PeerConnection.
     *
     * The stream id is retained only for renderer lifecycle bookkeeping. The
     * MediaStream wrapper itself may be replaced or disposed by a Unified Plan
     * renegotiation while the logical stream and track ids remain unchanged.
     */
    public void setTrack(
            VideoTrack videoTrack, String mediaStreamId, String ownerTag) {
        this.mediaStreamId = mediaStreamId;
        this.ownerTag = ownerTag;
        setVideoTrack(videoTrack, isPeerConnectionOwner(ownerTag));
    }

    /**
     * Sets the {@code VideoTrack} to be rendered by this {@code FlutterRTCVideoRenderer}.
     * The sink goes on {@code videoTrack} itself: use it for local tracks (and null) only.
     *
     * @param videoTrack The {@code VideoTrack} to be rendered by this
     *                   {@code FlutterRTCVideoRenderer} or {@code null}.
     */
    public void setVideoTrack(VideoTrack videoTrack) {
        setVideoTrack(videoTrack, false);
    }

    private void setVideoTrack(VideoTrack videoTrack, boolean ownWrapper) {
        setVideoTrack(videoTrack, ownWrapper, null);
    }

    /**
     * L-1 (Iris §7.219): the id this renderer answers to in {@link #checkVideoTrack} after a bind. The bound
     * wrapper's id when there is one; otherwise the id that was ASKED for, so a later {@code onRemoteTrackAdded}
     * for that same track id still finds this renderer and rebinds it (without it, a track disposed between the
     * request and the ref leaves the renderer black until Dart rebinds). Null only for an explicit unbind (no
     * track asked for).
     */
    static String boundTrackId(String boundId, String requestedId) {
        return boundId != null ? boundId : requestedId;
    }

    /** The id of {@code track}, or null when its wrapper is already disposed. */
    private static String idOrNull(VideoTrack track) {
        try {
            return track.id();
        } catch (IllegalStateException e) {
            return null;
        }
    }

    /**
     * @param ownWrapper true for a track of a peer connection: the sink goes on a wrapper owned by this renderer,
     *                   never on {@code videoTrack} itself (Y2, see {@link #sinkTrack}).
     * @param requestedId the track id the caller asked for, or null: then the input wrapper's own id, read before
     *                    the ref attempt (L-1, see {@link #boundTrackId}).
     */
    private void setVideoTrack(VideoTrack videoTrack, boolean ownWrapper, String requestedId) {
        VideoTrack oldValue = this.videoTrack;

        if (oldValue != videoTrack) {
            // L-1: read the id BEFORE the ref attempt (the wrapper may be disposed by then).
            final String wantedId =
                    videoTrack == null ? null : (requestedId != null ? requestedId : idOrNull(videoTrack));
            // Y2: take the new reference first, so a rebind to the same native track never lets it drop to zero.
            VideoTrack newSinkTrack = videoTrack;
            if (videoTrack != null && ownWrapper) {
                newSinkTrack = newOwnedWrapper(videoTrack);
                if (newSinkTrack == null) {
                    Log.w(TAG, "FlutterRTCVideoRenderer.setVideoTrack, the track was disposed before it could be rendered");
                    videoTrack = null;
                }
            }

            if (oldValue != null) {
                removeRendererFromVideoTrack();
            }

            this.videoTrack = videoTrack;
            this.sinkTrack = newSinkTrack;
            this.ownsSinkTrack = ownWrapper && newSinkTrack != null;
            this.videoTrackId = boundTrackId(newSinkTrack == null ? null : newSinkTrack.id(), wantedId);

            if (videoTrack != null) {
                try {
                    Log.w(TAG, "FlutterRTCVideoRenderer.setVideoTrack, set video track to " + videoTrackId);
                    tryAddRendererToVideoTrack();
                } catch (Exception e) {
                    Log.e(TAG, "tryAddRendererToVideoTrack " + e);
                }
            } else {
                Log.w(TAG, "FlutterRTCVideoRenderer.setVideoTrack, set video track to null");
            }
        } else if (videoTrack == null) {
            // R33 (Iris §7.225 §1): an explicit unbind right after a FAILED ref (videoTrack already null, but L-1
            // kept the requested id) must still clear the id, or a later onRemoteTrackAdded for it would rebind a
            // renderer that Dart has since pointed elsewhere or cleared.
            this.videoTrackId = null;
        }
    }

    /**
     * Starts rendering {@link #videoTrack} if rendering is not in progress and
     * all preconditions for the start of rendering are met.
     */
    private void tryAddRendererToVideoTrack() throws Exception {
        if (sinkTrack != null) {
            EglBase.Context sharedContext = EglUtils.getRootEglBaseContext();

            if (sharedContext == null) {
                // If SurfaceViewRenderer#init() is invoked, it will throw a
                // RuntimeException which will very likely kill the application.
                Log.e(TAG, "Failed to render a VideoTrack!");
                return;
            }

            surfaceTextureRenderer.release();
            listenRendererEvents();
            surfaceTextureRenderer.init(sharedContext, rendererEvents);
            surfaceTextureRenderer.surfaceCreated(producer);

            sinkTrack.addSink(surfaceTextureRenderer);
        }
    }

    public boolean checkMediaStream(String id, String ownerTag) {
        if (null == id || null == mediaStreamId || ownerTag == null || !ownerTag.equals(this.ownerTag)) {
            return false;
        }
        return id.equals(mediaStreamId);
    }

    public boolean checkVideoTrack(String id, String ownerTag) {
        if (null == id || null == videoTrackId || ownerTag == null || !ownerTag.equals(this.ownerTag)) {
            return false;
        }
        return id.equals(videoTrackId);
    }
}
