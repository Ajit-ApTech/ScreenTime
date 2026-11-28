package com.screentime.remote.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.screentime.remote.MainActivity
import com.screentime.remote.webrtc.RemoteCommand
import com.screentime.remote.webrtc.SignalingClient
import com.screentime.remote.webrtc.WebRtcConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.webrtc.*
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

sealed class HostSessionState {
    object Idle : HostSessionState()
    data class Waiting(val code: String) : HostSessionState()
    data class Connected(val code: String) : HostSessionState()
    data class Error(val message: String) : HostSessionState()
}

class ScreenShareService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val signalingClient = SignalingClient()

    private var eglBase: EglBase? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var videoCapturer: VideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null

    private var peerConnection: PeerConnection? = null
    private var videoSender: RtpSender? = null
    private var controlDataChannel: DataChannel? = null

    private var activeCode: String? = null
    private var currentEpoch: Long = 0L
    private var realWidth: Int = 1080
    private var realHeight: Int = 2400

    @Volatile
    private var isStoppingAll = false
    @Volatile
    private var isResettingPeer = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAllSharing()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_DATA)
                }
                val code = intent.getStringExtra(EXTRA_SESSION_CODE) ?: ""

                if (resultCode != Activity.RESULT_OK || data == null || code.isBlank()) {
                    _sessionState.value = HostSessionState.Error("Screen capture permission denied")
                    stopSelf()
                    return START_NOT_STICKY
                }

                isStoppingAll = false
                isResettingPeer = false
                activeCode = code

                val notification = buildNotification(code)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIF_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                } else {
                    startForeground(NOTIF_ID, notification)
                }

                _sessionState.value = HostSessionState.Waiting(code)
                signalingClient.ensureAuth(
                    onReady = { initCaptureOnceAndAwaitViewer(code, data) },
                    onError = { err ->
                        _sessionState.value = HostSessionState.Error(err)
                        stopAllSharing(keepErrorState = true)
                    }
                )
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Initializes MediaProjection + ScreenCapturerAndroid ONCE so the Host can stay
     * in standby and accept multiple Viewer disconnects/reconnects on the same code.
     */
    private fun initCaptureOnceAndAwaitViewer(code: String, mediaProjectionData: Intent) {
        try {
            val egl = EglBase.create()
            eglBase = egl

            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(applicationContext)
                    .createInitializationOptions()
            )

            peerConnectionFactory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                .createPeerConnectionFactory()

            val factory = peerConnectionFactory ?: throw IllegalStateException("Factory init failed")

            val (w, h) = RemoteControlAccessibilityService.getRealScreenSize(this)
            realWidth = w
            realHeight = h

            // Smooth default: 480p max width @ 24 FPS for fast, fluid scrolling
            val (capW, capH) = computeCaptureSize(480)

            videoCapturer = ScreenCapturerAndroid(
                mediaProjectionData,
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        Log.d(TAG, "MediaProjection stopped by system/user")
                        stopAllSharing()
                    }
                }
            )

            surfaceTextureHelper = SurfaceTextureHelper.create("ScreenCaptureThread", egl.eglBaseContext)
            videoSource = factory.createVideoSource(videoCapturer!!.isScreencast)
            videoCapturer!!.initialize(surfaceTextureHelper, applicationContext, videoSource!!.capturerObserver)
            videoCapturer!!.startCapture(capW, capH, 24)

            videoTrack = factory.createVideoTrack("screen_track", videoSource)

            createPeerConnectionAndOffer(code)
        } catch (e: Exception) {
            Log.e(TAG, "Capture init failed", e)
            _sessionState.value = HostSessionState.Error(e.message ?: "Screen capture failed")
            stopAllSharing(keepErrorState = true)
        }
    }

    private fun createPeerConnectionAndOffer(code: String) {
        if (isStoppingAll) return
        val factory = peerConnectionFactory ?: return
        val track = videoTrack ?: return

        closeCurrentPeerOnly()
        isResettingPeer = false

        val epoch = System.currentTimeMillis()
        currentEpoch = epoch
        _sessionState.value = HostSessionState.Waiting(code)

        val rtcConfig = PeerConnection.RTCConfiguration(WebRtcConfig.getIceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }

        val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate != null && !isStoppingAll && currentEpoch == epoch) {
                    signalingClient.sendIceCandidate(code, epoch, isHost = true, candidate)
                }
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                Log.d(TAG, "Host ICE state ($epoch): $state")
                if (currentEpoch != epoch || isStoppingAll) return
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        _sessionState.value = HostSessionState.Connected(code)
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED,
                    PeerConnection.IceConnectionState.FAILED,
                    PeerConnection.IceConnectionState.CLOSED -> {
                        schedulePeerReset(code)
                    }
                    else -> {}
                }
            }

            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(p0: RtpReceiver?, p1: Array<out MediaStream>?) {}
        }) ?: return

        peerConnection = pc

        // 1. Pre-negotiated DataChannel (id = 1) — eliminates reconnect race conditions
        val dcInit = DataChannel.Init().apply {
            ordered = true
            negotiated = true
            id = 1
        }
        val dc = pc.createDataChannel("control", dcInit)
        controlDataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(p0: Long) {}
            override fun onStateChange() {
                Log.d(TAG, "Host DataChannel state: ${dc.state()}")
                if (dc.state() == DataChannel.State.OPEN) {
                    // Inform Viewer whether Accessibility touch service is active
                    val statusJson = RemoteCommand.HostStatus(
                        RemoteControlAccessibilityService.isEnabled()
                    ).toJson()
                    val bytes = statusJson.toByteArray(StandardCharsets.UTF_8)
                    dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val json = String(bytes, StandardCharsets.UTF_8)
                val cmd = RemoteCommand.fromJson(json) ?: return
                if (cmd is RemoteCommand.QualityChange) {
                    applyQualityPreset(cmd.preset)
                } else {
                    RemoteControlAccessibilityService.instance?.executeCommand(cmd)
                }
            }
        })

        // 2. Attach existing VideoTrack & enforce smooth framerate preference
        videoSender = pc.addTrack(track, listOf("screen_stream"))
        applySenderBitrate(maxBitrateBps = 500_000, maxFps = 24)

        // 3. Create SDP Offer & publish to Firestore
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
        }

        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(offer: SessionDescription?) {
                if (offer == null || isStoppingAll || currentEpoch != epoch) return
                pc.setLocalDescription(SimpleSdpObserver(), offer)
                signalingClient.publishHostOffer(
                    code = code,
                    epoch = epoch,
                    offer = offer,
                    screenWidth = realWidth,
                    screenHeight = realHeight,
                    onAnswerReceived = { answer ->
                        if (currentEpoch == epoch) {
                            pc.setRemoteDescription(SimpleSdpObserver(), answer)
                        }
                    },
                    onIceCandidateReceived = { candidate ->
                        if (currentEpoch == epoch) {
                            pc.addIceCandidate(candidate)
                        }
                    },
                    onViewerLeft = {
                        if (currentEpoch == epoch) {
                            schedulePeerReset(code)
                        }
                    },
                    onSessionEnded = {
                        stopAllSharing()
                    },
                    onError = { err ->
                        _sessionState.value = HostSessionState.Error(err)
                        stopAllSharing(keepErrorState = true)
                    }
                )
            }

            override fun onCreateFailure(err: String?) {
                _sessionState.value = HostSessionState.Error(err ?: "Failed to create offer")
                stopAllSharing(keepErrorState = true)
            }

            override fun onSetSuccess() {}
            override fun onSetFailure(p0: String?) {}
        }, constraints)
    }

    private fun schedulePeerReset(code: String) {
        if (isStoppingAll || isResettingPeer) return
        isResettingPeer = true
        mainHandler.postDelayed({
            if (!isStoppingAll && activeCode == code) {
                Log.d(TAG, "Resetting PeerConnection for next Viewer reconnect on code $code")
                createPeerConnectionAndOffer(code)
            }
        }, 300L)
    }

    private fun applyQualityPreset(preset: String) {
        val (targetMaxW, targetFps, targetBitrate) = when (preset) {
            "eco" -> Triple(360, 20, 300_000)
            "hd" -> Triple(720, 20, 1_000_000)
            else -> Triple(480, 24, 500_000) // "smooth"
        }
        val (capW, capH) = computeCaptureSize(targetMaxW)
        try {
            videoCapturer?.changeCaptureFormat(capW, capH, targetFps)
        } catch (e: Exception) {
            Log.w(TAG, "changeCaptureFormat failed: ${e.message}")
        }
        applySenderBitrate(targetBitrate, targetFps)
    }

    private fun applySenderBitrate(maxBitrateBps: Int, maxFps: Int) {
        val sender = videoSender ?: return
        try {
            val params = sender.parameters
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            for (enc in params.encodings) {
                enc.maxBitrateBps = maxBitrateBps
                enc.maxFramerate = maxFps
            }
            sender.parameters = params
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update RtpSender params: ${e.message}")
        }
    }

    private fun computeCaptureSize(maxWidth: Int): Pair<Int, Int> {
        val scale = if (realWidth > maxWidth) maxWidth.toFloat() / realWidth else 1f
        val capW = (((realWidth * scale).toInt() / 2) * 2).coerceAtLeast(2)
        val capH = (((realHeight * scale).toInt() / 2) * 2).coerceAtLeast(2)
        return capW to capH
    }

    private fun closeCurrentPeerOnly() {
        val dc = controlDataChannel
        controlDataChannel = null
        try { dc?.close() } catch (_: Exception) {}

        videoSender = null
        val pc = peerConnection
        peerConnection = null
        try { pc?.close() } catch (_: Exception) {}
    }

    private fun stopAllSharing(keepErrorState: Boolean = false) {
        if (isStoppingAll) return
        isStoppingAll = true

        val codeToEnd = activeCode
        activeCode = null
        signalingClient.endSession(codeToEnd)

        closeCurrentPeerOnly()

        val capturer = videoCapturer
        videoCapturer = null
        try { capturer?.stopCapture() } catch (_: Exception) {}
        try { capturer?.dispose() } catch (_: Exception) {}

        val track = videoTrack
        videoTrack = null
        try { track?.dispose() } catch (_: Exception) {}

        val source = videoSource
        videoSource = null
        try { source?.dispose() } catch (_: Exception) {}

        val textureHelper = surfaceTextureHelper
        surfaceTextureHelper = null
        try { textureHelper?.dispose() } catch (_: Exception) {}

        val factory = peerConnectionFactory
        peerConnectionFactory = null
        try { factory?.dispose() } catch (_: Exception) {}

        val egl = eglBase
        eglBase = null
        try { egl?.release() } catch (_: Exception) {}

        if (!keepErrorState) {
            _sessionState.value = HostSessionState.Idle
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        signalingClient.cleanupListeners()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Background Sync",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(code: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Remote Support Active")
            .setContentText("ID: $code")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }

    companion object {
        private const val TAG = "ScreenShareService"
        private const val CHANNEL_ID = "remote_screen_share"
        private const val NOTIF_ID = 4001

        const val ACTION_START = "com.screentime.remote.ACTION_START"
        const val ACTION_STOP = "com.screentime.remote.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        const val EXTRA_SESSION_CODE = "session_code"

        private val _sessionState = MutableStateFlow<HostSessionState>(HostSessionState.Idle)
        val sessionState: StateFlow<HostSessionState> = _sessionState
    }
}
