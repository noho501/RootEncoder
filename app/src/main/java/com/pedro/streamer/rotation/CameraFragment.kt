package com.pedro.streamer.rotation

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.pedro.common.ConnectChecker
import com.pedro.common.onMainThreadHandler
import com.pedro.encoder.input.sources.video.Camera1Source
import com.pedro.encoder.input.sources.video.Camera2Source
import com.pedro.extrasources.CameraXSource
import com.pedro.extrasources.MultiCameraUvcSource
import com.pedro.extrasources.MultiCameraUvcSource.RecordEvent
import com.pedro.library.base.recording.RecordController
import com.pedro.library.generic.GenericStream
import com.pedro.library.util.BitrateAdapter
import com.pedro.library.view.preview.MultiPreviewConfig
import com.pedro.streamer.R
import com.pedro.streamer.utils.PathUtils
import com.pedro.streamer.utils.toast
import com.pedro.streamer.webrtc.session.WebRtcSessionManager
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CameraFragment : Fragment(), ConnectChecker {
    val TAG = "CameraFragment"

    companion object {
        fun getInstance(): CameraFragment = CameraFragment()
    }

    val genericStream: GenericStream by lazy {
        GenericStream(requireContext(), this).apply {
            getGlInterface().autoHandleOrientation = true
        }
    }
    private lateinit var surfaceView: SurfaceView
    private lateinit var bStartStop: ImageView
    private lateinit var bRecord: ImageView
    private lateinit var txtBitrate: TextView
    private var multiUvcPanel: MultiUvcPanel? = null
    private var multiUvcSource: MultiCameraUvcSource? = null
    val width = 1280
    val height = 720
    val vBitrate = 3000 * 1000
    private var rotation = 0
    private val sampleRate = 32000
    private val isStereo = true
    private val aBitrate = 128 * 1000
    private var recordPath = ""

    private val webRtcSessionManager: WebRtcSessionManager by inject()
    private var currentWebRtcSurface: Surface? = null

    //Bitrate adapter used to change the bitrate on fly depend of the bandwidth.
    private val bitrateAdapter = BitrateAdapter {
        genericStream.setVideoBitrateOnFly(it)
    }.apply {
        setMaxBitrate(vBitrate + aBitrate)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.fragment_camera, container, false)
        bStartStop = view.findViewById(R.id.b_start_stop)
        bRecord = view.findViewById(R.id.b_record)
        val bSwitchCamera = view.findViewById<ImageView>(R.id.switch_camera)
        val etUrl = view.findViewById<EditText>(R.id.et_rtp_url)

        txtBitrate = view.findViewById(R.id.txt_bitrate)
        surfaceView = view.findViewById(R.id.surfaceView)
        initMultiUvcPanel(view)
        (activity as? RotationActivity)?.let {
            surfaceView.setOnTouchListener(it)
        }

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (!genericStream.isOnPreview) genericStream.startPreview(surfaceView)

                // --- WEBRTC: Re-attach Surface when RootEncoder preview starts ---
                currentWebRtcSurface?.let {
                    surfaceView.postDelayed({
                        genericStream.addPreviewSurface(
                            it,
                            MultiPreviewConfig(width = width, height = height)
                        )
                    }, 500)
                }
            }

            override fun surfaceChanged(
                holder: SurfaceHolder,
                format: Int,
                width: Int,
                height: Int
            ) {
                genericStream.getGlInterface().setPreviewResolution(width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                // --- WEBRTC: Remove Surface before stopPreview to prevent EGL crash ---
                genericStream.getGlInterface().removeMediaCodecRecordSurface()

                if (genericStream.isOnPreview) genericStream.stopPreview()
            }

        })

        bStartStop.setOnClickListener {
            val message = "Link can't be empty," +
                    " The link must include the IPv4 address and port number in the format, for example: 1.1.1.1:9991"
            val link = etUrl.text.trim().toString()

            if (link.isEmpty() || !link.contains(".") || !link.contains(":")) {
                toast(message)
                return@setOnClickListener
            }

            if (genericStream.isStreaming) {
                genericStream.stopStream()
                bStartStop.setImageResource(R.drawable.stream_icon)
            } else {
                genericStream.startStream(link.plus("?mode=listener"))
//                genericStream.startStream("srt://192.168.1.7:9991?mode=listener")
                bStartStop.setImageResource(R.drawable.stream_stop_icon)
            }
        }
        bRecord.setOnClickListener {
            val uvcSource = genericStream.videoSource as? MultiCameraUvcSource
            if (uvcSource != null && !genericStream.isRecording) {
                toggleMultiUvcRecording(uvcSource)
            } else if (!genericStream.isRecording) {
                val folder = PathUtils.getRecordPath()
                if (!folder.exists()) folder.mkdir()
                val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
                recordPath = "${folder.absolutePath}/${sdf.format(Date())}.mp4"
                bRecord.setImageResource(R.drawable.pause_icon)
                genericStream.startRecord(recordPath) { status ->
                    if (status == RecordController.Status.RECORDING) {
                        bRecord.setImageResource(R.drawable.stop_icon)
                    }
                }
            } else {
                genericStream.stopRecord()
                bRecord.setImageResource(R.drawable.record_icon)
                PathUtils.updateGallery(requireContext(), recordPath)
            }
        }
        bSwitchCamera.setOnClickListener {
            when (val source = genericStream.videoSource) {
                is Camera1Source -> source.switchCamera()
                is Camera2Source -> source.switchCamera()
                is CameraXSource -> source.switchCamera()
            }
        }
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        observeWebRtc()
    }

    private fun observeWebRtc() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {

                launch {
                    webRtcSessionManager.isDataChannelReady.collect { isReady ->
                        Log.d(TAG, "Data Channel Ready: $isReady")
                        if (isReady) {
                            webRtcSessionManager.startLocalVideoCapture(width, height, 30)
                        } else {
                            webRtcSessionManager.stopLocalVideoCapture()
                        }
                    }
                }

                launch {
                    webRtcSessionManager.webrtcSurfaceFlow.collect { surface ->
                        currentWebRtcSurface = surface
                        if (surface != null) {
                            Log.d(TAG, "Received Surface from WebRTC, attaching to RootEncoder...")
                            if (genericStream.isOnPreview) {
                                genericStream.addPreviewSurface(
                                    surface,
                                    MultiPreviewConfig(width = width, height = height)
                                )
                            }
                        } else {
                            Log.d(TAG, "WebRTC disconnected, removing Surface...")
                            genericStream.getGlInterface().removeMediaCodecRecordSurface()
                        }
                    }
                }
            }
        }
    }

    private fun initMultiUvcPanel(view: View) {
        multiUvcPanel = MultiUvcPanel(view.findViewById(R.id.multi_uvc_panel)).also {
            it.attach(multiUvcSource)
        }
    }

    /** Shows the Multi UVC panel for [source], or hides it when the UVC source is not used (null). */
    fun attachMultiUvcSource(source: MultiCameraUvcSource?) {
        multiUvcSource = source
        source?.recordListener = MultiUvcRecordListener(source, requireContext().applicationContext)
        multiUvcPanel?.attach(source)
        // a replaced source stops its recording, which no longer shows on the button
        if (::bRecord.isInitialized && !genericStream.isRecording) {
            bRecord.setImageResource(R.drawable.record_icon)
        }
    }

    /** With the UVC source, the record button records every UVC camera into its own file. */
    private fun toggleMultiUvcRecording(source: MultiCameraUvcSource) {
        if (source.isRecording()) {
            source.stopRecording()
        } else {
            source.startRecording(PathUtils.getRecordPath())
        }
    }

    private inner class MultiUvcRecordListener(
        private val source: MultiCameraUvcSource,
        private val appContext: Context
    ) : MultiCameraUvcSource.RecordListener {

        override fun onRecordEvent(event: RecordEvent) {
            when (event) {
                RecordEvent.NO_CAMERA -> showMessage(R.string.multi_uvc_record_no_camera)
                RecordEvent.NO_PICTURE -> showMessage(R.string.multi_uvc_record_no_picture)
                RecordEvent.STARTED -> showRecordButton(R.drawable.stop_icon)
                RecordEvent.STOPPED -> showRecordButton(R.drawable.record_icon)
                RecordEvent.NO_CAMERA_LEFT -> {
                    showRecordButton(R.drawable.record_icon)
                    showMessage(R.string.multi_uvc_record_no_camera_left)
                }
            }
        }

        private fun showMessage(stringRes: Int) {
            appContext.toast(appContext.getString(stringRes))
        }

        private fun showRecordButton(iconRes: Int) {
            // a replaced source still reports its files, but the button is no longer its own
            if (source !== multiUvcSource || genericStream.isRecording || !::bRecord.isInitialized) return
            bRecord.setImageResource(iconRes)
        }

        override fun onVideoSaved(index: Int, path: String) {
            PathUtils.updateGallery(appContext, path)
        }

        override fun onRecordError(index: Int, message: String) {
            appContext.toast(appContext.getString(R.string.multi_uvc_record_failed, index + 1, message))
        }
    }

    fun setOrientationMode(isVertical: Boolean) {
        val wasOnPreview = genericStream.isOnPreview
        genericStream.release()
        rotation = if (isVertical) 90 else 0
        prepare()
        if (wasOnPreview) genericStream.startPreview(surfaceView)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prepare()
        genericStream.getStreamClient().setReTries(10)
    }

    private fun prepare() {
        val prepared = try {
            genericStream.prepareVideo(width, height, vBitrate, rotation = rotation)
                    && genericStream.prepareAudio(sampleRate, isStereo, aBitrate)
        } catch (_: IllegalArgumentException) {
            false
        }
        if (!prepared) {
            toast("Audio or Video configuration failed")
            activity?.finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // --- WEBRTC: Disconnect when Fragment is destroyed ---
        webRtcSessionManager.disconnect()
        genericStream.release()
    }

    override fun onConnectionStarted(url: String) {}

    override fun onConnectionSuccess() {
        Log.d(TAG, "onConnection: Success")
        toast("Connected")
    }

    override fun onConnectionFailed(reason: String) {
        if (genericStream.getStreamClient().reTry(5000, reason, null)) {
            toast("Retry")
        } else {
            genericStream.stopStream()
            onMainThreadHandler {
                bStartStop.setImageResource(R.drawable.stream_icon)
            }
            toast("Failed: $reason")
        }
    }

    override fun onNewBitrate(bitrate: Long) {
        onMainThreadHandler {
            bitrateAdapter.adaptBitrate(bitrate, genericStream.getStreamClient().hasCongestion())
            txtBitrate.text = String.format(Locale.getDefault(), "%.1f mb/s", bitrate / 1000_000f)
        }
    }

    override fun onDisconnect() {
        onMainThreadHandler {
            txtBitrate.text = String()
            toast("Disconnected")
        }
    }

    override fun onAuthError() {
        genericStream.stopStream()
        onMainThreadHandler {
            bStartStop.setImageResource(R.drawable.stream_icon)
        }
        toast("Auth error")
    }

    override fun onAuthSuccess() {
        toast("Auth success")
    }
}