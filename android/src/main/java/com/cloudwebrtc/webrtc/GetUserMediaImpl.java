package com.cloudwebrtc.webrtc;

import android.Manifest;
import android.app.Activity;
import android.app.Fragment;
import android.app.FragmentTransaction;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Point;
import android.hardware.camera2.CameraManager;
import android.media.AudioDeviceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Build.VERSION;
import android.os.Build.VERSION_CODES;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.ResultReceiver;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Pair;
import android.util.SparseArray;
import android.view.Display;
import android.view.WindowManager;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.cloudwebrtc.webrtc.audio.AudioSwitchManager;
import com.cloudwebrtc.webrtc.audio.AudioUtils;
import com.cloudwebrtc.webrtc.audio.LocalAudioTrack;
import com.cloudwebrtc.webrtc.record.AudioChannel;
import com.cloudwebrtc.webrtc.record.AudioSamplesInterceptor;
import com.cloudwebrtc.webrtc.record.MediaRecorderImpl;
import com.cloudwebrtc.webrtc.record.OutputAudioSamplesInterceptor;
import com.cloudwebrtc.webrtc.utils.Callback;
import com.cloudwebrtc.webrtc.utils.ConstraintsArray;
import com.cloudwebrtc.webrtc.utils.ConstraintsMap;
import com.cloudwebrtc.webrtc.utils.EglUtils;
import com.cloudwebrtc.webrtc.utils.MediaConstraintsUtils;
import com.cloudwebrtc.webrtc.utils.ObjectType;
import com.cloudwebrtc.webrtc.utils.PermissionUtils;
import com.cloudwebrtc.webrtc.video.LocalVideoTrack;
import com.cloudwebrtc.webrtc.video.VideoCapturerInfo;

import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.Camera1Capturer;
import org.webrtc.Camera1Enumerator;
import org.webrtc.Camera1Helper;
import org.webrtc.Camera2Capturer;
import org.webrtc.Camera2Enumerator;
import org.webrtc.Camera2Helper;
import org.webrtc.CameraEnumerator;
import org.webrtc.CameraVideoCapturer;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.Size;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.flutter.plugin.common.MethodChannel.Result;

/**
 * The implementation of {@code getUserMedia} extracted into a separate file in order to reduce
 * complexity and to (somewhat) separate concerns.
 */
public class GetUserMediaImpl {
    private static final int DEFAULT_WIDTH = 1280;
    private static final int DEFAULT_HEIGHT = 720;
    private static final int DEFAULT_FPS = 30;

    private static final String PERMISSION_AUDIO = Manifest.permission.RECORD_AUDIO;
    private static final String PERMISSION_VIDEO = Manifest.permission.CAMERA;
    private static final String PERMISSION_SCREEN = "android.permission.MediaProjection";
    private static final int CAPTURE_PERMISSION_REQUEST_CODE = 1;
    private static final String GRANT_RESULTS = "GRANT_RESULT";
    private static final String PERMISSIONS = "PERMISSION";
    private static final String PROJECTION_DATA = "PROJECTION_DATA";
    private static final String RESULT_RECEIVER = "RESULT_RECEIVER";
    private static final String REQUEST_CODE = "REQUEST_CODE";
    private static final String FULL_SCREEN_ONLY = "FULL_SCREEN_ONLY";

    static final String TAG = FlutterWebRTCPlugin.TAG;

    private final Map<String, VideoCapturerInfoEx> mVideoCapturers = new HashMap<>();
    private final Map<String, SurfaceTextureHelper> mSurfaceTextureHelpers = new HashMap<>();
    private final StateProvider stateProvider;
    private final Context applicationContext;

    /**
     * Camera opens (startCapture + the bounded first-frame wait) and closes (stopCapture + the bounded close
     * wait + dispose) run here, never on the main thread (= Flutter's UI thread in the host apps). One thread,
     * process-wide: the camera is a process-wide resource, and a close followed by an open stays ordered.
     */
    private static final ExecutorService cameraExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "flutter-webrtc-camera");
        t.setDaemon(true);
        return t;
    });
    /** Camera outcomes come back here: plugin state and MethodChannel results stay on the main thread. */
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /**
     * The in-flight camera opens (main thread): one session per camera, exactly one reply per request, a reply
     * watchdog of {@link CameraOpenCoordinator#DEFAULT_REPLY_TIMEOUT_MS} from enqueue.
     */
    private final CameraOpenCoordinator<ConstraintsMap> cameraOpens = new CameraOpenCoordinator<>(
            cameraExecutor, mainHandler::post,
            (task, delayMs) -> {
                mainHandler.postDelayed(task, delayMs);
                return () -> mainHandler.removeCallbacks(task);
            },
            CameraOpenCoordinator.DEFAULT_REPLY_TIMEOUT_MS);

    static final int minAPILevel = Build.VERSION_CODES.LOLLIPOP;

    final AudioSamplesInterceptor inputSamplesInterceptor = new AudioSamplesInterceptor();
    private OutputAudioSamplesInterceptor outputSamplesInterceptor = null;
    JavaAudioDeviceModule audioDeviceModule;
    private final SparseArray<MediaRecorderImpl> mediaRecorders = new SparseArray<>();
    private AudioDeviceInfo preferredInput = null;
    private boolean isTorchOn;
    private Intent mediaProjectionData = null;


    public void screenRequestPermissions(ResultReceiver resultReceiver) {
        screenRequestPermissions(resultReceiver, false);
    }

    public void screenRequestPermissions(ResultReceiver resultReceiver, boolean fullScreenOnly) {
        mediaProjectionData = null;
        final Activity activity = stateProvider.getActivity();
        if (activity == null) {
            // Activity went away, nothing we can do.
            return;
        }

        Bundle args = new Bundle();
        args.putParcelable(RESULT_RECEIVER, resultReceiver);
        args.putInt(REQUEST_CODE, CAPTURE_PERMISSION_REQUEST_CODE);
        args.putBoolean(FULL_SCREEN_ONLY, fullScreenOnly);

        ScreenRequestPermissionsFragment fragment = new ScreenRequestPermissionsFragment();
        fragment.setArguments(args);

        FragmentTransaction transaction =
                activity
                        .getFragmentManager()
                        .beginTransaction()
                        .add(fragment, fragment.getClass().getName());

        try {
            transaction.commit();
        } catch (IllegalStateException ise) {

        }
    }

    public void requestCapturePermission(final Result result) {
        requestCapturePermission(result, false);
    }

    public void requestCapturePermission(final Result result, final boolean fullScreenOnly) {
        screenRequestPermissions(
                new ResultReceiver(new Handler(Looper.getMainLooper())) {
                    @Override
                    protected void onReceiveResult(int requestCode, Bundle resultData) {
                        int resultCode = resultData.getInt(GRANT_RESULTS);
                        if (resultCode == Activity.RESULT_OK) {
                            mediaProjectionData = resultData.getParcelable(PROJECTION_DATA);
                            result.success(true);
                        } else {
                            result.success(false);
                        }
                    }
                },
                fullScreenOnly);
    }

    public static class ScreenRequestPermissionsFragment extends Fragment {

        private ResultReceiver resultReceiver = null;
        private int requestCode = 0;
        private final int resultCode = 0;

        private void checkSelfPermissions(boolean requestPermissions) {
            if (resultCode != Activity.RESULT_OK) {
                Activity activity = this.getActivity();
                Bundle args = getArguments();
                resultReceiver = args.getParcelable(RESULT_RECEIVER);
                requestCode = args.getInt(REQUEST_CODE);
                boolean fullScreenOnly = args.getBoolean(FULL_SCREEN_ONLY, false);
                requestStart(activity, requestCode, fullScreenOnly);
            }
        }

        public void requestStart(Activity activity, int requestCode, boolean fullScreenOnly) {
            if (android.os.Build.VERSION.SDK_INT < minAPILevel) {
                Log.w(
                        TAG,
                        "Can't run requestStart() due to a low API level. API level 21 or higher is required.");
            } else {
                MediaProjectionManager mediaProjectionManager =
                        (MediaProjectionManager) activity.getSystemService(Context.MEDIA_PROJECTION_SERVICE);

                // On Android 14+ (API 34), opt in to capturing the entire display so the
                // consent dialog no longer offers the single-app option.
                Intent captureIntent;
                if (fullScreenOnly
                        && android.os.Build.VERSION.SDK_INT
                                >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    captureIntent =
                            mediaProjectionManager.createScreenCaptureIntent(
                                    MediaProjectionConfig.createConfigForDefaultDisplay());
                } else {
                    captureIntent = mediaProjectionManager.createScreenCaptureIntent();
                }

                // call for the projection manager
                this.startActivityForResult(captureIntent, requestCode);
            }
        }

        @Override
        public void onActivityResult(int requestCode, int resultCode, Intent data) {
            super.onActivityResult(requestCode, resultCode, data);
            resultCode = resultCode;
            String[] permissions;
            if (resultCode != Activity.RESULT_OK) {
                finish();
                Bundle resultData = new Bundle();
                resultData.putString(PERMISSIONS, PERMISSION_SCREEN);
                resultData.putInt(GRANT_RESULTS, resultCode);
                resultReceiver.send(requestCode, resultData);
                return;
            }
            Bundle resultData = new Bundle();
            resultData.putString(PERMISSIONS, PERMISSION_SCREEN);
            resultData.putInt(GRANT_RESULTS, resultCode);
            resultData.putParcelable(PROJECTION_DATA, data);
            resultReceiver.send(requestCode, resultData);
            finish();
        }

        private void finish() {
            Activity activity = getActivity();
            if (activity != null) {
                activity.getFragmentManager().beginTransaction().remove(this).commitAllowingStateLoss();
            }
        }

        @Override
        public void onResume() {
            super.onResume();
            checkSelfPermissions(/* requestPermissions */ true);
        }
    }

    GetUserMediaImpl(StateProvider stateProvider, Context applicationContext) {
        this.stateProvider = stateProvider;
        this.applicationContext = applicationContext;
    }

    static private void resultError(String method, String error, Result result) {
        String errorMsg = method + "(): " + error;
        result.error(method, errorMsg, null);
        Log.d(TAG, errorMsg);
    }

    /**
     * Includes default constraints set for the audio media type.
     *
     * @param audioConstraints <tt>MediaConstraints</tt> instance to be filled with the default
     *                         constraints for audio media type.
     */
    private void addDefaultAudioConstraints(MediaConstraints audioConstraints) {
        audioConstraints.optional.add(
                new MediaConstraints.KeyValuePair("googNoiseSuppression", "true"));
        audioConstraints.optional.add(
                new MediaConstraints.KeyValuePair("googEchoCancellation", "true"));
        audioConstraints.optional.add(new MediaConstraints.KeyValuePair("echoCancellation", "true"));
        audioConstraints.optional.add(
                new MediaConstraints.KeyValuePair("googEchoCancellation2", "true"));
        audioConstraints.optional.add(
                new MediaConstraints.KeyValuePair("googDAEchoCancellation", "true"));
    }

    /**
     * Create video capturer via given facing mode
     *
     * @param enumerator a <tt>CameraEnumerator</tt> provided by webrtc it can be Camera1Enumerator or
     *                   Camera2Enumerator
     * @param isFacing   'user' mapped with 'front' is true (default) 'environment' mapped with 'back'
     *                   is false
     * @param sourceId   (String) use this sourceId and ignore facing mode if specified.
     * @return Pair of deviceName to VideoCapturer. Can invoke with <tt>startCapture</tt>/<tt>stopCapture</tt> <tt>null</tt>
     * if not matched camera with specified facing mode.
     */
    private Pair<String, VideoCapturer> createVideoCapturer(
            CameraEnumerator enumerator, boolean isFacing, String sourceId, CameraEventsHandler cameraEventsHandler) {
        VideoCapturer videoCapturer;
        // if sourceId given, use specified sourceId first
        final String[] deviceNames = enumerator.getDeviceNames();
        if (sourceId != null && !sourceId.equals("")) {
            for (String name : deviceNames) {
                if (name.equals(sourceId)) {
                    videoCapturer = enumerator.createCapturer(name, cameraEventsHandler);
                    if (videoCapturer != null) {
                        Log.d(TAG, "create user specified camera " + name + " succeeded");
                        return new Pair<>(name, videoCapturer);
                    } else {
                        Log.d(TAG, "create user specified camera " + name + " failed");
                        break; // fallback to facing mode
                    }
                }
            }
        }

        // otherwise, use facing mode
        String facingStr = isFacing ? "front" : "back";
        for (String name : deviceNames) {
            if (enumerator.isFrontFacing(name) == isFacing) {
                videoCapturer = enumerator.createCapturer(name, cameraEventsHandler);
                if (videoCapturer != null) {
                    Log.d(TAG, "Create " + facingStr + " camera " + name + " succeeded");

                    return new Pair<>(name, videoCapturer);
                } else {
                    Log.e(TAG, "Create " + facingStr + " camera " + name + " failed");
                }
            }
        }

        // falling back to the first available camera
        if (deviceNames.length > 0) {
            videoCapturer = enumerator.createCapturer(deviceNames[0], cameraEventsHandler);
            Log.d(TAG, "Falling back to the first available camera");
            return new Pair<>(deviceNames[0], videoCapturer);
        }

        return null;
    }

    /**
     * Retrieves "facingMode" constraint value.
     *
     * @param mediaConstraints a <tt>ConstraintsMap</tt> which represents "GUM" constraints argument.
     * @return String value of "facingMode" constraints in "GUM" or <tt>null</tt> if not specified.
     */
    private String getFacingMode(ConstraintsMap mediaConstraints) {
        return mediaConstraints == null ? null : mediaConstraints.getString("facingMode");
    }

    /**
     * Retrieves "sourceId" constraint value.
     *
     * @param mediaConstraints a <tt>ConstraintsMap</tt> which represents "GUM" constraints argument
     * @return String value of "sourceId" optional "GUM" constraint or <tt>null</tt> if not specified.
     */
    private String getSourceIdConstraint(ConstraintsMap mediaConstraints) {
        if (mediaConstraints != null
                && mediaConstraints.hasKey("deviceId")) {
            return mediaConstraints.getString("deviceId");
        }
        if (mediaConstraints != null
                && mediaConstraints.hasKey("optional")
                && mediaConstraints.getType("optional") == ObjectType.Array) {
            ConstraintsArray optional = mediaConstraints.getArray("optional");

            for (int i = 0, size = optional.size(); i < size; i++) {
                if (optional.getType(i) == ObjectType.Map) {
                    ConstraintsMap option = optional.getMap(i);

                    if (option.hasKey("sourceId") && option.getType("sourceId") == ObjectType.String) {
                        return option.getString("sourceId");
                    }
                }
            }
        }

        return null;
    }

    /**
     * @param audioSourceOut receives the created AudioSource (index 0), so a getUserMedia that fails later can
     *                       dispose it.
     */
    private ConstraintsMap getUserAudio(ConstraintsMap constraints, MediaStream stream, AudioSource[] audioSourceOut) {
        AudioSwitchManager.instance.start();
        MediaConstraints audioConstraints = new MediaConstraints();
        String deviceId = null;
        if (constraints.getType("audio") == ObjectType.Boolean) {
            addDefaultAudioConstraints(audioConstraints);
        } else {
            audioConstraints = MediaConstraintsUtils.parseMediaConstraints(constraints.getMap("audio"));
            deviceId = getSourceIdConstraint(constraints.getMap("audio"));
        }

        Log.i(TAG, "getUserMedia(audio): " + audioConstraints);

        String trackId = stateProvider.getNextTrackUUID();
        PeerConnectionFactory pcFactory = stateProvider.getPeerConnectionFactory();
        AudioSource audioSource = pcFactory.createAudioSource(audioConstraints);
        audioSourceOut[0] = audioSource;
        AudioTrack track = pcFactory.createAudioTrack(trackId, audioSource);
        stream.addTrack(track);

        stateProvider.putLocalTrack(track.id(), new LocalAudioTrack(track));

        ConstraintsMap trackParams = new ConstraintsMap();
        trackParams.putBoolean("enabled", track.enabled());
        trackParams.putString("id", track.id());
        trackParams.putString("kind", "audio");
        trackParams.putString("label", track.id());
        trackParams.putString("readyState", track.state().toString());
        trackParams.putBoolean("remote", false);

        if (deviceId == null) {
            if (VERSION.SDK_INT >= VERSION_CODES.M) {
                deviceId = "" + getPreferredInputDevice(preferredInput);
            }
        }

        ConstraintsMap settings = new ConstraintsMap();
        settings.putString("deviceId", deviceId);
        settings.putString("kind", "audioinput");
        settings.putBoolean("autoGainControl", true);
        settings.putBoolean("echoCancellation", true);
        settings.putBoolean("noiseSuppression", true);
        settings.putInt("channelCount", 1);
        settings.putInt("latency", 0);
        trackParams.putMap("settings", settings.toMap());

        return trackParams;
    }

    /**
     * Implements {@code getUserMedia} without knowledge whether the necessary permissions have
     * already been granted. If the necessary permissions have not been granted yet, they will be
     * requested.
     */
    void getUserMedia(
            final ConstraintsMap constraints, final Result result, final MediaStream mediaStream) {

        final ArrayList<String> requestPermissions = new ArrayList<>();

        if (constraints.hasKey("audio")) {
            switch (constraints.getType("audio")) {
                case Boolean:
                    if (constraints.getBoolean("audio")) {
                        requestPermissions.add(PERMISSION_AUDIO);
                    }
                    break;
                case Map:
                    requestPermissions.add(PERMISSION_AUDIO);
                    break;
                default:
                    break;
            }
        }

        if (constraints.hasKey("video")) {
            switch (constraints.getType("video")) {
                case Boolean:
                    if (constraints.getBoolean("video")) {
                        requestPermissions.add(PERMISSION_VIDEO);
                    }
                    break;
                case Map:
                    requestPermissions.add(PERMISSION_VIDEO);
                    break;
                default:
                    break;
            }
        }

        // According to step 2 of the getUserMedia() algorithm,
        // requestedMediaTypes is the set of media types in constraints with
        // either a dictionary value or a value of "true".
        // According to step 3 of the getUserMedia() algorithm, if
        // requestedMediaTypes is the empty set, the method invocation fails
        // with a TypeError.
        if (requestPermissions.isEmpty()) {
            resultError("getUserMedia", "TypeError, constraints requests no media types", result);
            return;
        }

        /// Only systems pre-M, no additional permission request is needed.
        if (VERSION.SDK_INT < VERSION_CODES.M) {
            getUserMedia(constraints, result, mediaStream, requestPermissions);
            return;
        }

        requestPermissions(
                requestPermissions,
                /* successCallback */ new Callback() {
                    @Override
                    public void invoke(Object... args) {
                        List<String> grantedPermissions = (List<String>) args[0];

                        getUserMedia(constraints, result, mediaStream, grantedPermissions);
                    }
                },
                /* errorCallback */ new Callback() {
                    @Override
                    public void invoke(Object... args) {
                        // According to step 10 Permission Failure of the
                        // getUserMedia() algorithm, if the user has denied
                        // permission, fail "with a new DOMException object whose
                        // name attribute has the value NotAllowedError."
                        resultError("getUserMedia", "DOMException, NotAllowedError", result);
                    }
                });
    }

    void getDisplayMedia(
            final ConstraintsMap constraints, final Result result, final MediaStream mediaStream) {
        if (mediaProjectionData == null) {
            screenRequestPermissions(
                    new ResultReceiver(new Handler(Looper.getMainLooper())) {
                        @Override
                        protected void onReceiveResult(int requestCode, Bundle resultData) {
                            Intent mediaProjectionData = resultData.getParcelable(PROJECTION_DATA);
                            int resultCode = resultData.getInt(GRANT_RESULTS);

                            if (resultCode != Activity.RESULT_OK) {
                                resultError("screenRequestPermissions", "User didn't give permission to capture the screen.", result);
                                return;
                            }
                            getDisplayMedia(result, mediaStream, mediaProjectionData);
                        }
                    });
        } else {
            getDisplayMedia(result, mediaStream, mediaProjectionData);
        }
    }

    private void getDisplayMedia(final Result result, final MediaStream mediaStream, final Intent mediaProjectionData) {
        /* Create ScreenCapture */
        VideoTrack displayTrack = null;
        VideoCapturer videoCapturer = null;
        videoCapturer =
                new OrientationAwareScreenCapturer(
                        mediaProjectionData,
                        new MediaProjection.Callback() {
                            @Override
                            public void onStop() {
                                super.onStop();
                                // After Huawei P30 and Android 10 version test, the onstop method is called, which will not affect the next process,
                                // and there is no need to call the resulterror method
                                //resultError("MediaProjection.Callback()", "User revoked permission to capture the screen.", result);
                            }
                        });
        if (videoCapturer == null) {
            resultError("screenRequestPermissions", "GetDisplayMediaFailed, User revoked permission to capture the screen.", result);
            return;
        }

        PeerConnectionFactory pcFactory = stateProvider.getPeerConnectionFactory();
        VideoSource videoSource = pcFactory.createVideoSource(true);

        String threadName = Thread.currentThread().getName() + "_texture_screen_thread";
        SurfaceTextureHelper surfaceTextureHelper =
                SurfaceTextureHelper.create(threadName, EglUtils.getRootEglBaseContext());
        videoCapturer.initialize(
                surfaceTextureHelper, applicationContext, videoSource.getCapturerObserver());

        WindowManager wm =
                (WindowManager) applicationContext.getSystemService(Context.WINDOW_SERVICE);

        Display display = wm.getDefaultDisplay();
        Point size = new Point();
        display.getRealSize(size);

        VideoCapturerInfoEx info = new VideoCapturerInfoEx();
        info.width = size.x;
        info.height = size.y;
        info.fps = DEFAULT_FPS;
        info.isScreenCapture = true;
        info.capturer = videoCapturer;

        videoCapturer.startCapture(info.width, info.height, info.fps);
        Log.d(TAG, "OrientationAwareScreenCapturer.startCapture: " + info.width + "x" + info.height + "@" + info.fps);

        String trackId = stateProvider.getNextTrackUUID();
        mVideoCapturers.put(trackId, info);

        displayTrack = pcFactory.createVideoTrack(trackId, videoSource);

        ConstraintsArray audioTracks = new ConstraintsArray();
        ConstraintsArray videoTracks = new ConstraintsArray();
        ConstraintsMap successResult = new ConstraintsMap();

        if (displayTrack  != null) {
            String id = displayTrack.id();

            LocalVideoTrack displayLocalVideoTrack = new LocalVideoTrack(displayTrack);
            videoSource.setVideoProcessor(displayLocalVideoTrack);

            stateProvider.putLocalTrack(id, displayLocalVideoTrack);

            ConstraintsMap track_ = new ConstraintsMap();
            String kind = displayTrack.kind();

            track_.putBoolean("enabled", displayTrack.enabled());
            track_.putString("id", id);
            track_.putString("kind", kind);
            track_.putString("label", kind);
            track_.putString("readyState", displayTrack.state().toString());
            track_.putBoolean("remote", false);

            videoTracks.pushMap(track_);
            mediaStream.addTrack(displayTrack);
        }

        String streamId = mediaStream.getId();

        Log.d(TAG, "MediaStream id: " + streamId);
        stateProvider.putLocalStream(streamId, mediaStream);
        successResult.putString("streamId", streamId);
        successResult.putArray("audioTracks", audioTracks.toArrayList());
        successResult.putArray("videoTracks", videoTracks.toArrayList());
        result.success(successResult.toMap());
    }

    /**
     * Implements {@code getUserMedia} with the knowledge that the necessary permissions have already
     * been granted. If the necessary permissions have not been granted yet, they will NOT be
     * requested.
     */
    private void getUserMedia(
            ConstraintsMap constraints,
            Result result,
            MediaStream mediaStream,
            List<String> grantedPermissions) {
        final ConstraintsMap[] trackParams = new ConstraintsMap[2];
        final AudioSource[] audioSource = new AudioSource[1];
        // Exactly one reply, whatever throws where (a second reply would throw "Reply already submitted").
        final OnceResult once = new OnceResult(result);

        try {
            // If we fail to create either, destroy the other one and fail.
            if (grantedPermissions.contains(PERMISSION_AUDIO)
                    && (trackParams[0] = getUserAudio(constraints, mediaStream, audioSource)) == null) {
                failGetUserMedia(mediaStream, audioSource[0], once);
                return;
            }
            if (!grantedPermissions.contains(PERMISSION_VIDEO)) {
                completeGetUserMedia(trackParams, mediaStream, audioSource[0], once);
                return;
            }
            // The camera opens asynchronously: the callback runs on the main thread once the first frame has
            // arrived, the open failed or timed out, or the reply watchdog fired; the main thread never waits
            // for the camera.
            getUserVideo(constraints, mediaStream, videoParams -> {
                if (videoParams == null) {
                    failGetUserMedia(mediaStream, audioSource[0], once);
                    return;
                }
                trackParams[1] = videoParams;
                completeGetUserMedia(trackParams, mediaStream, audioSource[0], once);
            });
        } catch (RuntimeException e) {
            // On the main thread an uncaught exception crashes the app: report it to Dart instead.
            Log.e(TAG, "getUserMedia: " + e);
            if (!once.hasReplied()) {
                failGetUserMedia(mediaStream, audioSource[0], once);
            }
        }
    }

    /**
     * Releases what this getUserMedia created (the tracks, their local-track entries, the stream, the audio
     * source) and reports the failure to Dart. Never throws.
     */
    private void failGetUserMedia(MediaStream mediaStream, @Nullable AudioSource audioSource, Result result) {
        try {
            for (MediaStreamTrack track : new ArrayList<MediaStreamTrack>(mediaStream.audioTracks)) {
                stateProvider.removeLocalTrack(track.id());
            }
            for (MediaStreamTrack track : new ArrayList<MediaStreamTrack>(mediaStream.videoTracks)) {
                stateProvider.removeLocalTrack(track.id());
                removeVideoCapturer(track.id());
            }
            // Disposes the tracks it holds, then the stream (the stream was never registered).
            mediaStream.dispose();
        } catch (RuntimeException e) {
            Log.e(TAG, "getUserMedia: releasing the failed stream: " + e);
        }
        if (audioSource != null) {
            try {
                audioSource.dispose();
            } catch (RuntimeException e) {
                Log.e(TAG, "getUserMedia: disposing the audio source: " + e);
            }
        }
        // XXX The following does not follow the getUserMedia() algorithm
        // specified by
        // https://www.w3.org/TR/mediacapture-streams/#dom-mediadevices-getusermedia
        // with respect to distinguishing the various causes of failure.
        resultError("getUserMedia", "Failed to create new track.", result);
    }

    private void completeGetUserMedia(ConstraintsMap[] trackParams, MediaStream mediaStream,
            @Nullable AudioSource audioSource, Result result) {
        final Map<String, Object> reply;
        try {
            ConstraintsArray audioTracks = new ConstraintsArray();
            ConstraintsArray videoTracks = new ConstraintsArray();
            ConstraintsMap successResult = new ConstraintsMap();

            for (ConstraintsMap trackParam : trackParams) {
                if (trackParam == null) {
                    continue;
                }
                if (trackParam.getString("kind").equals("audio")) {
                    audioTracks.pushMap(trackParam);
                } else {
                    videoTracks.pushMap(trackParam);
                }
            }

            String streamId = mediaStream.getId();
            Log.d(TAG, "MediaStream id: " + streamId);

            successResult.putString("streamId", streamId);
            successResult.putArray("audioTracks", audioTracks.toArrayList());
            successResult.putArray("videoTracks", videoTracks.toArrayList());
            reply = successResult.toMap();
        } catch (RuntimeException e) {
            Log.e(TAG, "getUserMedia: building the reply: " + e);
            failGetUserMedia(mediaStream, audioSource, result);
            return;
        }
        // Registered last: nothing after this can fail and leave a registered, disposed stream behind.
        stateProvider.putLocalStream(mediaStream.getId(), mediaStream);
        result.success(reply);
    }

    /** A MethodChannel result that forwards only the first reply; later ones are logged, never thrown. */
    private static final class OnceResult implements Result {
        private final Result delegate;
        private boolean replied;

        OnceResult(Result delegate) {
            this.delegate = delegate;
        }

        boolean hasReplied() {
            return replied;
        }

        private boolean first(String what) {
            if (replied) {
                Log.e(TAG, "getUserMedia: dropped a second reply (" + what + ")");
                return false;
            }
            replied = true;
            return true;
        }

        @Override
        public void success(@Nullable Object value) {
            if (first("success")) delegate.success(value);
        }

        @Override
        public void error(String code, @Nullable String message, @Nullable Object details) {
            if (first("error " + message)) delegate.error(code, message, details);
        }

        @Override
        public void notImplemented() {
            if (first("notImplemented")) delegate.notImplemented();
        }
    }

    private boolean isFacing = true;

    /**
     * @return Returns the integer at the key, or the `ideal` property if it is a map.
     */
    @Nullable
    private Integer getConstrainInt(@Nullable ConstraintsMap constraintsMap, String key) {
        if (constraintsMap == null) {
            return null;
        }

        if (constraintsMap.getType(key) == ObjectType.Number) {
            try {
                return constraintsMap.getInt(key);
            } catch (Exception e) {
                // Could be a double instead
                return (int) Math.round(constraintsMap.getDouble(key));
            }
        }

        if (constraintsMap.getType(key) == ObjectType.String) {
            try {
                return Integer.parseInt(constraintsMap.getString(key));
            } catch (Exception e) {
                // Could be a double instead
                return (int) Math.round(Double.parseDouble(constraintsMap.getString(key)));
            }
        }

        if (constraintsMap.getType(key) == ObjectType.Map) {
            ConstraintsMap innerMap = constraintsMap.getMap(key);
            if (constraintsMap.getType("ideal") == ObjectType.Number) {
                return innerMap.getInt("ideal");
            }
        }

        return null;
    }

    /** Receives the video track params of {@link #getUserVideo}, or null on failure; always on the main thread. */
    private interface VideoTrackCallback {
        void onVideoTrack(@Nullable ConstraintsMap trackParams);
    }

    /**
     * Creates the camera track. Everything that touches plugin state runs on the main thread; the camera open
     * itself (startCapture + the bounded wait for the first frame) runs on {@link #cameraExecutor}, so the main
     * thread never waits for the camera. {@code callback} runs on the main thread, synchronously for the early
     * failures and the shared-track case, else once the open has succeeded, failed or timed out.
     */
    private void getUserVideo(ConstraintsMap constraints, MediaStream mediaStream, VideoTrackCallback callback) {
        ConstraintsMap videoConstraintsMap = null;
        ConstraintsMap videoConstraintsMandatory = null;
        if (constraints.getType("video") == ObjectType.Map) {
            videoConstraintsMap = constraints.getMap("video");
            if (videoConstraintsMap.hasKey("mandatory")
                    && videoConstraintsMap.getType("mandatory") == ObjectType.Map) {
                videoConstraintsMandatory = videoConstraintsMap.getMap("mandatory");
            }
        }

        Log.i(TAG, "getUserMedia(video): " + videoConstraintsMap);

        // NOTE: to support Camera2, the device should:
        //   1. Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
        //   2. all camera support level should greater than LEGACY
        //   see:
        // https://developer.android.com/reference/android/hardware/camera2/CameraCharacteristics.html#INFO_SUPPORTED_HARDWARE_LEVEL
        // TODO Enable camera2 enumerator
        CameraEnumerator cameraEnumerator;

        if (Camera2Enumerator.isSupported(applicationContext)) {
            Log.d(TAG, "Creating video capturer using Camera2 API.");
            cameraEnumerator = new Camera2Enumerator(applicationContext);
        } else {
            Log.d(TAG, "Creating video capturer using Camera1 API.");
            cameraEnumerator = new Camera1Enumerator(false);
        }

        String facingMode = getFacingMode(videoConstraintsMap);
        isFacing = facingMode == null || !facingMode.equals("environment");
        String deviceId = getSourceIdConstraint(videoConstraintsMap);

        // If a camera is already active for the same facing direction, reuse its VideoSource
        // instead of opening a second Camera2 session for the same camera device.
        //
        // When the same camera is opened twice from one process, cameraserver "steals" it from
        // the first client: the first CaptureSession receives onDisconnected(), which internally
        // calls close() -> stopRepeating() -> cancelRequest(). The camera HAL returns ENOSYS
        // (-38 / "Function not implemented") for cancelRequest when the pipeline is already being
        // torn down, and Android's CameraCaptureSessionImpl does not handle that error - it
        // propagates as CameraAccessException(CAMERA_ERROR=3).
        //
        // This is reproducible on stock AOSP (Pixel) and any Android device: it is a bug in the
        // Android Camera2 framework (CameraCaptureSessionImpl.onDisconnected does not guard
        // against ENOSYS from cancelRequest), not an OEM-specific issue.
        final boolean requestedFacingFront = isFacing;
        for (Map.Entry<String, VideoCapturerInfoEx> entry : mVideoCapturers.entrySet()) {
            VideoCapturerInfoEx existing = entry.getValue();
            // Screen capturers are registered with a null cameraName, so these
            // checks must run before cameraName is dereferenced below.
            if (existing.isScreenCapture || existing.primaryTrackId != null
                    || existing.videoSource == null || existing.cameraName == null) {
                continue;
            }
            boolean sameCamera = (deviceId != null && !deviceId.isEmpty())
                    ? existing.cameraName.equals(deviceId)
                    : cameraEnumerator.isFrontFacing(existing.cameraName) == requestedFacingFront;
            if (sameCamera) {
                Log.w(TAG, "getUserMedia(video): camera already active (track=" + entry.getKey()
                        + "), reusing VideoSource to prevent concurrent camera access");
                callback.onVideoTrack(buildSharedVideoTrack(existing, entry.getKey(), mediaStream));
                return;
            }
        }
        CameraEventsHandler cameraEventsHandler = new CameraEventsHandler();
        Pair<String, VideoCapturer> result = createVideoCapturer(cameraEnumerator, isFacing, deviceId, cameraEventsHandler);

        if (result == null || result.second == null) {
            callback.onVideoTrack(null);
            return;
        }

        deviceId = result.first;
        final VideoCapturer videoCapturer = result.second;

        // The same camera is still opening for another getUserMedia (its capturer is registered only once the
        // first frame arrives, so the loop above cannot see it): wait for that open and share its track, or fail
        // with it. Never a second Camera2 session on one device (see the comment above).
        final String cameraName = deviceId;
        if (cameraOpens.joinIfOpening(cameraName, () -> shareOpenedCamera(cameraName, mediaStream),
                videoReply(callback))) {
            Log.w(TAG, "getUserMedia(video): camera " + cameraName + " is opening for another request, sharing it");
            // Never initialised nor started: nothing to stop.
            cameraExecutor.execute(() -> disposeQuietly("unused capturer", videoCapturer::dispose));
            return;
        }

        if (facingMode == null && cameraEnumerator.isFrontFacing(deviceId)) {
            facingMode = "user";
        } else if (facingMode == null && cameraEnumerator.isBackFacing(deviceId)) {
            facingMode = "environment";
        }
        // else, leave facingMode as it was

        PeerConnectionFactory pcFactory = stateProvider.getPeerConnectionFactory();
        VideoSource videoSource = pcFactory.createVideoSource(false);
        String threadName = Thread.currentThread().getName() + "_texture_camera_thread";
        SurfaceTextureHelper surfaceTextureHelper =
                SurfaceTextureHelper.create(threadName, EglUtils.getRootEglBaseContext());

        if (surfaceTextureHelper == null) {
            Log.e(TAG, "surfaceTextureHelper is null");
            callback.onVideoTrack(null);
            return;
        }

        videoCapturer.initialize(
                surfaceTextureHelper, applicationContext, videoSource.getCapturerObserver());

        VideoCapturerInfoEx info = new VideoCapturerInfoEx();

        Integer videoWidth = getConstrainInt(videoConstraintsMap, "width");
        int targetWidth = videoWidth != null
                ? videoWidth
                : videoConstraintsMandatory != null && videoConstraintsMandatory.hasKey("minWidth")
                ? videoConstraintsMandatory.getInt("minWidth")
                : DEFAULT_WIDTH;

        Integer videoHeight = getConstrainInt(videoConstraintsMap, "height");
        int targetHeight = videoHeight != null
                ? videoHeight
                : videoConstraintsMandatory != null && videoConstraintsMandatory.hasKey("minHeight")
                ? videoConstraintsMandatory.getInt("minHeight")
                : DEFAULT_HEIGHT;

        Integer videoFrameRate = getConstrainInt(videoConstraintsMap, "frameRate");
        int targetFps = videoFrameRate != null
                ? videoFrameRate
                : videoConstraintsMandatory != null && videoConstraintsMandatory.hasKey("minFrameRate")
                ? videoConstraintsMandatory.getInt("minFrameRate")
                : DEFAULT_FPS;

        info.width = targetWidth;
        info.height = targetHeight;
        info.fps = targetFps;
        info.capturer = videoCapturer;
        info.cameraName = deviceId;

        // Find actual capture format.
        Size actualSize = null;
        if (videoCapturer instanceof Camera1Capturer) {
            int cameraId = Camera1Helper.getCameraId(deviceId);
            actualSize = Camera1Helper.findClosestCaptureFormat(cameraId, targetWidth, targetHeight);
        } else if (videoCapturer instanceof Camera2Capturer) {
            CameraManager cameraManager = (CameraManager) applicationContext.getSystemService(Context.CAMERA_SERVICE);
            actualSize = Camera2Helper.findClosestCaptureFormat(cameraManager, deviceId, targetWidth, targetHeight);
        }

        if (actualSize != null) {
            info.width = actualSize.width;
            info.height = actualSize.height;
        }

        info.cameraEventsHandler = cameraEventsHandler;
        info.videoSource = videoSource;
        info.facingMode = facingMode;
        final String openedFacingMode = facingMode;
        // The open runs on the camera thread and the outcome comes back on the main thread (CameraOpenCoordinator).
        // A refused open (ERROR), a disconnect, no first frame within the bound or the reply watchdog fails
        // getUserMedia through the same path as a missing camera ("Failed to create new track."), never a hang;
        // the capturer is then released with its session stop confirmed before the dispose.
        CameraOpenCoordinator.Camera camera = new CameraOpenCoordinator.Camera() {
            @Override
            public void start() {
                videoCapturer.startCapture(targetWidth, targetHeight, targetFps);
            }

            @Override
            public void stop() throws InterruptedException {
                videoCapturer.stopCapture();
            }

            @Override
            public boolean drainCameraThread(long timeoutMs) throws InterruptedException {
                return drainCameraThreadOf(surfaceTextureHelper, timeoutMs);
            }

            @Override
            public void dispose() {
                // The capturer stops feeding the source before the helper and the source are disposed.
                disposeQuietly("capturer", videoCapturer::dispose);
                disposeQuietly("texture helper", () -> {
                    surfaceTextureHelper.stopListening();
                    surfaceTextureHelper.dispose();
                });
                disposeQuietly("video source", videoSource::dispose);
                Log.d(TAG, "getUserMedia(video): released camera " + cameraName);
            }
        };
        cameraOpens.open(cameraName, cameraEventsHandler, camera,
                () -> registerOpenedCamera(info, surfaceTextureHelper, pcFactory, videoSource, mediaStream,
                        cameraName, openedFacingMode, targetWidth, targetHeight, targetFps),
                videoReply(callback));
    }

    /** Adapts a coordinator reply to the getUserVideo callback (null = failure). */
    private static CameraOpenCoordinator.Reply<ConstraintsMap> videoReply(final VideoTrackCallback callback) {
        return new CameraOpenCoordinator.Reply<ConstraintsMap>() {
            @Override
            public void success(ConstraintsMap value) {
                callback.onVideoTrack(value);
            }

            @Override
            public void failure(String message) {
                Log.e(TAG, "getUserMedia(video): " + message);
                callback.onVideoTrack(null);
            }
        };
    }

    /** Main thread: a track for a request that waited on another request's open of {@code cameraName}. */
    private ConstraintsMap shareOpenedCamera(String cameraName, MediaStream mediaStream) {
        for (Map.Entry<String, VideoCapturerInfoEx> entry : mVideoCapturers.entrySet()) {
            VideoCapturerInfoEx existing = entry.getValue();
            if (!existing.isScreenCapture && existing.primaryTrackId == null && existing.videoSource != null
                    && cameraName.equals(existing.cameraName)) {
                return buildSharedVideoTrack(existing, entry.getKey(), mediaStream);
            }
        }
        throw new IllegalStateException("camera " + cameraName + " is not registered");
    }

    /**
     * Worker thread (review N1): waits, at most {@code timeoutMs}, for a marker posted to the camera thread (the
     * SurfaceTextureHelper's handler, which is CameraCapturer's cameraThreadHandler). stopCapture() posted the
     * session stop there before it returned, and the session stop closes the device synchronously, so once the
     * marker has run the device is closed and the helper can be disposed without dropping the stop.
     */
    static boolean drainCameraThreadOf(@Nullable SurfaceTextureHelper helper, long timeoutMs)
            throws InterruptedException {
        if (helper == null) {
            return true;
        }
        final CountDownLatch drained = new CountDownLatch(1);
        if (!helper.getHandler().post(drained::countDown)) {
            return true; // the looper is gone: nothing queued on it can run anymore
        }
        return drained.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    private static void disposeQuietly(String what, Runnable dispose) {
        try {
            dispose.run();
        } catch (RuntimeException e) {
            Log.w(TAG, "getUserMedia(video): disposing the " + what + " failed: " + e);
        }
    }

    /** Main thread, engine detach: in-flight camera opens fail now and are released when they finish. */
    void dispose() {
        cameraOpens.dispose();
    }

    /**
     * Main thread, after a successful open: creates the track and registers the capturer. Registers LAST, so a
     * throw leaves no map entry behind (a later removeVideoCapturer would double-dispose the released capturer).
     */
    private ConstraintsMap registerOpenedCamera(VideoCapturerInfoEx info, SurfaceTextureHelper surfaceTextureHelper,
            PeerConnectionFactory pcFactory, VideoSource videoSource, MediaStream mediaStream, String deviceId,
            String facingMode, int targetWidth, int targetHeight, int targetFps) {
        String trackId = stateProvider.getNextTrackUUID();
        VideoTrack track = pcFactory.createVideoTrack(trackId, videoSource);

        final LocalVideoTrack localVideoTrack;
        final ConstraintsMap trackParams = new ConstraintsMap();
        try {
            trackParams.putBoolean("enabled", track.enabled());
            trackParams.putString("id", trackId);
            trackParams.putString("kind", "video");
            trackParams.putString("label", trackId);
            trackParams.putString("readyState", track.state().toString());
            trackParams.putBoolean("remote", false);

            ConstraintsMap settings = new ConstraintsMap();
            settings.putString("deviceId", deviceId);
            settings.putString("kind", "videoinput");
            settings.putInt("width", info.width);
            settings.putInt("height", info.height);
            settings.putInt("frameRate", info.fps);
            if (facingMode != null) settings.putString("facingMode", facingMode);
            trackParams.putMap("settings", settings.toMap());

            mediaStream.addTrack(track);
            localVideoTrack = new LocalVideoTrack(track);
            videoSource.setVideoProcessor(localVideoTrack);
        } catch (RuntimeException e) {
            disposeQuietly("unregistered track", () -> {
                mediaStream.removeTrack(track);
                videoSource.setVideoProcessor(null);
                track.dispose();
            });
            throw e;
        }

        // Nothing below throws.
        stateProvider.putLocalTrack(trackId, localVideoTrack);
        mVideoCapturers.put(trackId, info);
        mSurfaceTextureHelpers.put(trackId, surfaceTextureHelper);

        Log.d(TAG, "Target: " + targetWidth + "x" + targetHeight + "@" + targetFps + ", Actual: " + info.width + "x" + info.height + "@" + info.fps);
        return trackParams;
    }

    /**
     * Creates a secondary VideoTrack that shares the already-open camera session of {@code primary}.
     * No new camera is opened; a new VideoTrack is simply derived from the existing VideoSource.
     * The returned entry in mVideoCapturers has primaryTrackId set so that removeVideoCapturer
     * knows not to stop the underlying capturer when only this secondary track is removed.
     */
    private ConstraintsMap buildSharedVideoTrack(VideoCapturerInfoEx primary, String primaryTrackId, MediaStream mediaStream) {
        PeerConnectionFactory pcFactory = stateProvider.getPeerConnectionFactory();
        String trackId = stateProvider.getNextTrackUUID();

        VideoCapturerInfoEx sharedInfo = new VideoCapturerInfoEx();
        sharedInfo.width = primary.width;
        sharedInfo.height = primary.height;
        sharedInfo.fps = primary.fps;
        sharedInfo.cameraName = primary.cameraName;
        sharedInfo.facingMode = primary.facingMode;
        sharedInfo.isScreenCapture = false;
        sharedInfo.capturer = null;
        sharedInfo.videoSource = primary.videoSource;
        sharedInfo.primaryTrackId = primaryTrackId;

        VideoTrack track = pcFactory.createVideoTrack(trackId, primary.videoSource);

        // TODO: extract into a helper method - same block (enabled, id, kind, label, readyState, remote) repeated in getUserAudio() and getUserVideo()
        ConstraintsMap trackParams = new ConstraintsMap();
        trackParams.putBoolean("enabled", track.enabled());
        trackParams.putString("id", track.id());
        trackParams.putString("kind", "video");
        trackParams.putString("label", track.id());
        trackParams.putString("readyState", track.state().toString());
        trackParams.putBoolean("remote", false);

        // TODO: extract into a helper method - same block (deviceId, kind, width, height, frameRate) repeated in getUserVideo()
        ConstraintsMap settings = new ConstraintsMap();
        settings.putString("deviceId", primary.cameraName != null ? primary.cameraName : "");
        settings.putString("kind", "videoinput");
        settings.putInt("width", primary.width);
        settings.putInt("height", primary.height);
        settings.putInt("frameRate", primary.fps);
        if (primary.facingMode != null) settings.putString("facingMode", primary.facingMode);
        trackParams.putMap("settings", settings.toMap());

        // Registered last, so a throw above leaves no entry behind.
        mediaStream.addTrack(track);
        stateProvider.putLocalTrack(trackId, new LocalVideoTrack(track));
        mVideoCapturers.put(trackId, sharedInfo);

        Log.d(TAG, "buildSharedVideoTrack: created shared track " + trackId
                + " from primary " + primaryTrackId);
        return trackParams;
    }

    void removeVideoCapturer(String id) {
        VideoCapturerInfoEx info = mVideoCapturers.get(id);
        if (info == null) return;

        if (info.primaryTrackId != null) {
            // Shared (secondary) track - the underlying capturer belongs to the primary.
            // Just unregister this entry; the capturer keeps running.
            Log.d(TAG, "removeVideoCapturer: removing shared track " + id
                    + " (primary=" + info.primaryTrackId + ")");
            mVideoCapturers.remove(id);
            return;
        }

        // Primary capturer being removed. Check whether any shared track still references it.
        String newPrimaryId = null;
        for (Map.Entry<String, VideoCapturerInfoEx> entry : mVideoCapturers.entrySet()) {
            if (id.equals(entry.getValue().primaryTrackId)) {
                newPrimaryId = entry.getKey();
                break;
            }
        }

        if (newPrimaryId != null) {
            // At least one shared track is still alive. Promote it to primary so the
            // capturer keeps running and remaining shared tracks stay valid.
            VideoCapturerInfoEx promoted = mVideoCapturers.get(newPrimaryId);
            promoted.primaryTrackId = null;
            promoted.capturer = info.capturer;
            promoted.cameraEventsHandler = info.cameraEventsHandler;

            SurfaceTextureHelper helper = mSurfaceTextureHelpers.remove(id);
            if (helper != null) mSurfaceTextureHelpers.put(newPrimaryId, helper);

            // Re-point every remaining shared track to the new primary.
            for (Map.Entry<String, VideoCapturerInfoEx> entry : mVideoCapturers.entrySet()) {
                if (id.equals(entry.getValue().primaryTrackId)) {
                    entry.getValue().primaryTrackId = newPrimaryId;
                }
            }

            mVideoCapturers.remove(id);
            Log.d(TAG, "removeVideoCapturer: promoted " + newPrimaryId
                    + " to primary capturer (was " + id + ")");
        } else {
            // No shared tracks - stop and dispose the capturer normally.
            mVideoCapturers.remove(id);
            final SurfaceTextureHelper helper = mSurfaceTextureHelpers.remove(id);
            final VideoCapturer capturer = info.capturer;
            final Runnable dispose = () -> {
                capturer.dispose();
                if (helper != null) {
                    helper.stopListening();
                    helper.dispose();
                }
            };
            if (info.cameraEventsHandler != null) {
                // Camera: stopCapture + the bounded wait for onCameraClosed + dispose run on the camera executor
                // (serial, so a getUserMedia issued right after this waits for the close), never on main.
                info.cameraEventsHandler.closeAsync(cameraExecutor, capturer::stopCapture,
                        timeoutMs -> drainCameraThreadOf(helper, timeoutMs), dispose);
            } else {
                // Screen capture: no camera events to wait for; stopped inline as before.
                try {
                    capturer.stopCapture();
                } catch (InterruptedException e) {
                    Log.e(TAG, "removeVideoCapturer() Failed to stop video capturer");
                } finally {
                    dispose.run();
                }
            }
        }
    }

    @RequiresApi(api = VERSION_CODES.M)
    private void requestPermissions(
            final ArrayList<String> permissions,
            final Callback successCallback,
            final Callback errorCallback) {
        PermissionUtils.Callback callback =
                (permissions_, grantResults) -> {
                    List<String> grantedPermissions = new ArrayList<>();
                    List<String> deniedPermissions = new ArrayList<>();

                    for (int i = 0; i < permissions_.length; ++i) {
                        String permission = permissions_[i];
                        int grantResult = grantResults[i];

                        if (grantResult == PackageManager.PERMISSION_GRANTED) {
                            grantedPermissions.add(permission);
                        } else {
                            deniedPermissions.add(permission);
                        }
                    }

                    // Success means that all requested permissions were granted.
                    for (String p : permissions) {
                        if (!grantedPermissions.contains(p)) {
                            // According to step 6 of the getUserMedia() algorithm
                            // "if the result is denied, jump to the step Permission
                            // Failure."
                            errorCallback.invoke(deniedPermissions);
                            return;
                        }
                    }
                    successCallback.invoke(grantedPermissions);
                };

        final Activity activity = stateProvider.getActivity();
        final Context context = stateProvider.getApplicationContext();
        PermissionUtils.requestPermissions(
                context,
                activity,
                permissions.toArray(new String[permissions.size()]), callback);
    }

    void switchCamera(String id, Result result) {
        VideoCapturerInfoEx info = mVideoCapturers.get(id);
        if (info == null) {
            resultError("switchCamera", "Video capturer not found for id: " + id, result);
            return;
        }
        // Shared tracks have capturer=null - resolve to the primary entry that owns the capturer.
        if (info.primaryTrackId != null) {
            VideoCapturerInfoEx primary = mVideoCapturers.get(info.primaryTrackId);
            if (primary != null) info = primary;
        }
        VideoCapturer videoCapturer = info.capturer;
        if (videoCapturer == null) {
            resultError("switchCamera", "Video capturer not found for id: " + id, result);
            return;
        }

        CameraEnumerator cameraEnumerator;

        if (Camera2Enumerator.isSupported(applicationContext)) {
            Log.d(TAG, "Creating video capturer using Camera2 API.");
            cameraEnumerator = new Camera2Enumerator(applicationContext);
        } else {
            Log.d(TAG, "Creating video capturer using Camera1 API.");
            cameraEnumerator = new Camera1Enumerator(false);
        }
        // if sourceId given, use specified sourceId first
        final String[] deviceNames = cameraEnumerator.getDeviceNames();
        for (String name : deviceNames) {
            if (cameraEnumerator.isFrontFacing(name) == !isFacing) {
                CameraVideoCapturer cameraVideoCapturer = (CameraVideoCapturer) videoCapturer;
                cameraVideoCapturer.switchCamera(
                        new CameraVideoCapturer.CameraSwitchHandler() {
                            @Override
                            public void onCameraSwitchDone(boolean b) {
                                isFacing = !isFacing;
                                result.success(b);
                            }

                            @Override
                            public void onCameraSwitchError(String s) {
                                resultError("switchCamera", "Switching camera failed: " + id, result);
                            }
                        }, name);
                return;
            }
        }
        resultError("switchCamera", "Switching camera failed: " + id, result);
    }

    /**
     * Creates and starts recording of local stream to file
     *
     * @param path         to the file for record
     * @param videoTrack   to record or null if only audio needed
     * @param audioChannel channel for recording or null
     * @throws Exception lot of different exceptions, pass back to dart layer to print them at least
     */
    void startRecordingToFile(
            String path, Integer id, @Nullable VideoTrack videoTrack, @Nullable AudioChannel audioChannel)
            throws Exception {
        AudioSamplesInterceptor interceptor = null;
        if (audioChannel == AudioChannel.INPUT) {
            interceptor = inputSamplesInterceptor;
        } else if (audioChannel == AudioChannel.OUTPUT) {
            if (outputSamplesInterceptor == null) {
                outputSamplesInterceptor = new OutputAudioSamplesInterceptor(audioDeviceModule);
            }
            interceptor = outputSamplesInterceptor;
        }
        MediaRecorderImpl mediaRecorder = new MediaRecorderImpl(id, videoTrack, interceptor);
        mediaRecorder.startRecording(new File(path));
        mediaRecorders.append(id, mediaRecorder);
    }

    void stopRecording(Integer id, String albumName,  Runnable onFinished) {
       MediaRecorderImpl mediaRecorder = mediaRecorders.get(id);
       if (mediaRecorder != null) {
            mediaRecorder.stopRecording(() -> {
                mediaRecorders.remove(id);
                onFinished.run();
            });
        }
    }



    public void reStartCamera(IsCameraEnabled getCameraId) {
        for (Map.Entry<String, VideoCapturerInfoEx> item : mVideoCapturers.entrySet()) {
            VideoCapturerInfoEx info = item.getValue();
            // Skip screen captures and shared (secondary) tracks - they have no capturer.
            if (!info.isScreenCapture && info.primaryTrackId == null && getCameraId.isEnabled(item.getKey())) {
                info.capturer.startCapture(info.width, info.height, info.fps);
            }
        }
    }

    public interface IsCameraEnabled {
        boolean isEnabled(String id);
    }

    public static class VideoCapturerInfoEx extends VideoCapturerInfo  {
        public CameraEventsHandler cameraEventsHandler;
        /** The VideoSource used to create the VideoTrack for this capturer. */
        public VideoSource videoSource;
        /**
         * Non-null when this is a shared (secondary) track that reuses an existing camera session.
         * Points to the trackId of the primary capturer entry. Null for primary entries.
         */
        public String primaryTrackId;
        /** Facing mode resolved at camera open time: "user", "environment", or null if unknown. */
        public String facingMode;
    }

    public VideoCapturerInfoEx getCapturerInfo(String trackId) {
        return mVideoCapturers.get(trackId);
    }

    @RequiresApi(api = VERSION_CODES.M)
    void setPreferredInputDevice(String deviceId) {
        android.media.AudioManager audioManager = ((android.media.AudioManager) applicationContext.getSystemService(Context.AUDIO_SERVICE));
        final AudioDeviceInfo[] devices = audioManager.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS);
        if (devices.length > 0) {
            for (int i = 0; i < devices.length; i++) {
                AudioDeviceInfo device = devices[i];
                if(deviceId.equals(AudioUtils.getAudioDeviceId(device))) {
                    preferredInput = device;
                    audioDeviceModule.setPreferredInputDevice(preferredInput);
                    return;
                }
            }
        }
    }

    @RequiresApi(api = VERSION_CODES.M)
    int getPreferredInputDevice(AudioDeviceInfo deviceInfo) {
        if (deviceInfo == null) {
            return -1;
        }
        android.media.AudioManager audioManager = ((android.media.AudioManager) applicationContext.getSystemService(Context.AUDIO_SERVICE));
        final AudioDeviceInfo[] devices = audioManager.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS);
        for (int i = 0; i < devices.length; i++) {
            if (devices[i].getId() == deviceInfo.getId()) {
                return i;
            }
        }
        return -1;
    }
}
