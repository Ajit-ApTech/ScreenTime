package com.screentime.remote

import android.annotation.SuppressLint
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.screentime.remote.databinding.ActivityViewerBinding
import com.screentime.remote.webrtc.RemoteCommand
import com.screentime.remote.webrtc.SignalingClient
import com.screentime.remote.webrtc.WebRtcConfig
import org.webrtc.*
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import kotlin.math.hypot

class ViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityViewerBinding
    private val signalingClient = SignalingClient()

    private var sessionCode: String = ""
    private var sessionEpoch: Long = 0L
    private var controlEnabled: Boolean = true
    private var hostAccessibilityOk: Boolean = true
    private var qualityIndex: Int = 0 // 0=smooth(480p), 1=eco(360p), 2=hd(720p)

    private var eglBase: EglBase? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var controlDataChannel: DataChannel? = null

    private var hostVideoWidth = 1080
    private var hostVideoHeight = 2400

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        sessionCode = intent.getStringExtra(EXTRA_SESSION_CODE) ?: ""
        if (sessionCode.isBlank()) {
            finish()
            return
        }

        setupDraggableHandle()
        setupMenuControls()
        setupTouchMapping()
        initWebRtcViewer()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDraggableHandle() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        var startRawX = 0f
        var startRawY = 0f
        var startViewX = 0f
        var startViewY = 0f
        var isDragging = false

        binding.btnFloatingHandle.setOnTouchListener { view, event ->
            val parent = binding.viewerRoot
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startViewX = view.x
                    startViewY = view.y
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startRawX
                    val dy = event.rawY - startRawY
                    if (hypot(dx, dy) > touchSlop) {
                        isDragging = true
                        val maxX = (parent.width - view.width).toFloat().coerceAtLeast(0f)
                        val maxY = (parent.height - view.height).toFloat().coerceAtLeast(0f)
                        view.x = (startViewX + dx).coerceIn(0f, maxX)
                        view.y = (startViewY + dy).coerceIn(0f, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        toggleMenu(show = binding.layoutFloatingMenu.visibility != View.VISIBLE)
                    }
                    true
                }
                else -> true
            }
        }
    }

    private fun toggleMenu(show: Boolean) {
        binding.layoutFloatingMenu.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun setupMenuControls() {
        binding.tvViewerStatus.text = "$sessionCode • Connecting..."

        binding.btnCloseMenu.setOnClickListener { toggleMenu(false) }

        binding.btnQuality.setOnClickListener {
            qualityIndex = (qualityIndex + 1) % 3
            val (preset, label) = when (qualityIndex) {
                1 -> "eco" to "Quality: 360p"
                2 -> "hd" to "Quality: 720p"
                else -> "smooth" to "Quality: 480p"
            }
            binding.btnQuality.text = label
            sendCommand(RemoteCommand.QualityChange(preset))
        }

        binding.btnToggleControl.setOnClickListener {
            controlEnabled = !controlEnabled
            updateControlBadge()
        }

        binding.btnEndSession.setOnClickListener { finish() }

        binding.btnRemoteBack.setOnClickListener {
            sendCommand(RemoteCommand.GlobalAction("BACK"))
            toggleMenu(false)
        }
        binding.btnRemoteHome.setOnClickListener {
            sendCommand(RemoteCommand.GlobalAction("HOME"))
            toggleMenu(false)
        }
        binding.btnRemoteRecents.setOnClickListener {
            sendCommand(RemoteCommand.GlobalAction("RECENTS"))
            toggleMenu(false)
        }
        binding.btnRemoteNotifs.setOnClickListener {
            sendCommand(RemoteCommand.GlobalAction("NOTIFICATIONS"))
            toggleMenu(false)
        }
        binding.btnRemoteText.setOnClickListener {
            toggleMenu(false)
            showSendTextDialog()
        }
    }

    private fun updateControlBadge() {
        if (!hostAccessibilityOk) {
            binding.btnToggleControl.text = "Touch OFF"
            binding.btnToggleControl.setTextColor(ContextCompat.getColor(this, R.color.status_red))
        } else if (controlEnabled) {
            binding.btnToggleControl.text = "Control: ON"
            binding.btnToggleControl.setTextColor(ContextCompat.getColor(this, R.color.status_green))
        } else {
            binding.btnToggleControl.text = "View Only"
            binding.btnToggleControl.setTextColor(ContextCompat.getColor(this, R.color.status_orange))
        }
    }

    private fun showSendTextDialog() {
        val input = EditText(this).apply {
            hint = "Type text to enter on child's screen"
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("Send Text to Child Phone")
            .setMessage("Make sure a text field is tapped/focused on the child's screen first.")
            .setView(input)
            .setPositiveButton("Send") { _, _ ->
                val txt = input.text?.toString() ?: ""
                if (txt.isNotEmpty()) {
                    sendCommand(RemoteCommand.TextInput(txt))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchMapping() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        var downX = 0f
        var downY = 0f
        var downTime = 0L

        binding.remoteVideoView.setOnTouchListener { view, event ->
            // Tap outside floating menu collapses it without accidentally tapping child screen
            if (binding.layoutFloatingMenu.visibility == View.VISIBLE) {
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    toggleMenu(false)
                }
                return@setOnTouchListener true
            }

            if (!controlEnabled) return@setOnTouchListener true

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val upX = event.x
                    val upY = event.y
                    val elapsed = System.currentTimeMillis() - downTime
                    val dist = hypot(upX - downX, upY - downY)

                    val startNorm = mapToVideoNormalized(view.width.toFloat(), view.height.toFloat(), downX, downY)
                    if (startNorm == null) return@setOnTouchListener true

                    showTapRipple(upX, upY)

                    if (dist < touchSlop) {
                        if (elapsed >= 500L) {
                            sendCommand(RemoteCommand.LongPress(startNorm.first, startNorm.second))
                        } else {
                            sendCommand(RemoteCommand.Tap(startNorm.first, startNorm.second))
                        }
                    } else {
                        val endNorm = mapToVideoNormalized(view.width.toFloat(), view.height.toFloat(), upX, upY)
                            ?: startNorm
                        val dur = elapsed.coerceIn(120L, 900L)
                        sendCommand(
                            RemoteCommand.Swipe(
                                startNorm.first, startNorm.second,
                                endNorm.first, endNorm.second,
                                dur
                            )
                        )
                    }
                    true
                }
                else -> true
            }
        }
    }

    private fun showTapRipple(x: Float, y: Float) {
        val ripple = binding.viewTapRipple
        ripple.animate().cancel()
        ripple.x = x - ripple.width / 2f
        ripple.y = y - ripple.height / 2f
        ripple.scaleX = 0.5f
        ripple.scaleY = 0.5f
        ripple.alpha = 0.9f
        ripple.visibility = View.VISIBLE
        ripple.animate()
            .scaleX(1.4f)
            .scaleY(1.4f)
            .alpha(0f)
            .setDuration(250L)
            .withEndAction { ripple.visibility = View.GONE }
            .start()
    }

    private fun mapToVideoNormalized(viewW: Float, viewH: Float, touchX: Float, touchY: Float): Pair<Float, Float>? {
        if (viewW <= 0f || viewH <= 0f || hostVideoWidth <= 0 || hostVideoHeight <= 0) return null
        val scale = minOf(viewW / hostVideoWidth, viewH / hostVideoHeight)
        val renderedW = hostVideoWidth * scale
        val renderedH = hostVideoHeight * scale
        val offsetX = (viewW - renderedW) / 2f
        val offsetY = (viewH - renderedH) / 2f

        val nx = (touchX - offsetX) / renderedW
        val ny = (touchY - offsetY) / renderedH

        if (nx < 0f || nx > 1f || ny < 0f || ny > 1f) return null
        return nx to ny
    }

    private fun initWebRtcViewer() {
        val egl = EglBase.create()
        eglBase = egl

        binding.remoteVideoView.init(egl.eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                runOnUiThread {
                    binding.layoutConnecting.visibility = View.GONE
                    binding.tvViewerStatus.text = "🟢 Live • $sessionCode"
                }
            }

            override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
                if (videoWidth > 0 && videoHeight > 0) {
                    hostVideoWidth = videoWidth
                    hostVideoHeight = videoHeight
                }
            }
        })
        binding.remoteVideoView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        binding.remoteVideoView.setEnableHardwareScaler(true)

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(applicationContext)
                .createInitializationOptions()
        )

        peerConnectionFactory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()

        val factory = peerConnectionFactory ?: return
        val rtcConfig = PeerConnection.RTCConfiguration(WebRtcConfig.getIceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }

        val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate != null && sessionEpoch > 0L) {
                    signalingClient.sendIceCandidate(sessionCode, sessionEpoch, isHost = false, candidate)
                }
            }

            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track()
                if (track is VideoTrack) {
                    runOnUiThread {
                        track.addSink(binding.remoteVideoView)
                    }
                }
            }

            override fun onDataChannel(dc: DataChannel?) {}

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                Log.d(TAG, "Viewer ICE state: $state")
                if (state == PeerConnection.IceConnectionState.DISCONNECTED ||
                    state == PeerConnection.IceConnectionState.FAILED ||
                    state == PeerConnection.IceConnectionState.CLOSED
                ) {
                    runOnUiThread {
                        if (!isFinishing) {
                            Toast.makeText(this@ViewerActivity, "Session disconnected", Toast.LENGTH_SHORT).show()
                            finish()
                        }
                    }
                }
            }

            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return

        peerConnection = pc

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
                Log.d(TAG, "Viewer DataChannel state: ${dc.state()}")
            }
            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val json = String(bytes, StandardCharsets.UTF_8)
                val cmd = RemoteCommand.fromJson(json)
                if (cmd is RemoteCommand.HostStatus) {
                    runOnUiThread {
                        hostAccessibilityOk = cmd.accessibilityEnabled
                        updateControlBadge()
                        if (!cmd.accessibilityEnabled) {
                            Toast.makeText(
                                this@ViewerActivity,
                                "Child's Remote Touch Control is OFF — View only",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        })

        signalingClient.ensureAuth(
            onReady = { joinRemoteSession(pc) },
            onError = { err ->
                runOnUiThread {
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        )
    }

    private fun joinRemoteSession(pc: PeerConnection) {
        signalingClient.joinSession(
            code = sessionCode,
            onOfferReceived = { offer, epoch, w, h ->
                sessionEpoch = epoch
                hostVideoWidth = w
                hostVideoHeight = h
                pc.setRemoteDescription(SimpleSdpObserver(), offer)
                val constraints = MediaConstraints()
                pc.createAnswer(object : SdpObserver {
                    override fun onCreateSuccess(answer: SessionDescription?) {
                        if (answer == null) return
                        pc.setLocalDescription(SimpleSdpObserver(), answer)
                        signalingClient.sendViewerAnswer(sessionCode, epoch, answer)
                    }
                    override fun onCreateFailure(err: String?) {
                        runOnUiThread {
                            Toast.makeText(this@ViewerActivity, "Answer error: $err", Toast.LENGTH_LONG).show()
                            finish()
                        }
                    }
                    override fun onSetSuccess() {}
                    override fun onSetFailure(p0: String?) {}
                }, constraints)
            },
            onIceCandidateReceived = { candidate ->
                pc.addIceCandidate(candidate)
            },
            onSessionEnded = {
                runOnUiThread {
                    if (!isFinishing) {
                        Toast.makeText(this, "Host stopped sharing", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
            },
            onError = { err ->
                runOnUiThread {
                    if (!isFinishing) {
                        Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                        finish()
                    }
                }
            }
        )
    }

    private fun sendCommand(command: RemoteCommand) {
        val dc = controlDataChannel
        if (dc == null || dc.state() != DataChannel.State.OPEN) return
        val bytes = command.toJson().toByteArray(StandardCharsets.UTF_8)
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
    }

    override fun onDestroy() {
        super.onDestroy()
        signalingClient.notifyViewerLeft(sessionCode, sessionEpoch)

        val dc = controlDataChannel
        controlDataChannel = null
        try { dc?.close() } catch (_: Exception) {}

        val pc = peerConnection
        peerConnection = null
        try { pc?.close() } catch (_: Exception) {}

        val factory = peerConnectionFactory
        peerConnectionFactory = null
        try { factory?.dispose() } catch (_: Exception) {}

        try { binding.remoteVideoView.release() } catch (_: Exception) {}

        val egl = eglBase
        eglBase = null
        try { egl?.release() } catch (_: Exception) {}
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }

    companion object {
        private const val TAG = "ViewerActivity"
        const val EXTRA_SESSION_CODE = "session_code"
    }
}
