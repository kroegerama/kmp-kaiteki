package com.kroegerama.kmp.kaiteki.camera.controller

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.lifecycle.LifecycleOwner
import com.kroegerama.kmp.kaiteki.camera.ExperimentalKaitekiCameraApi
import com.kroegerama.kmp.kaiteki.camera.delegate.BarcodeDelegate
import com.kroegerama.kmp.kaiteki.camera.delegate.TextDelegate
import com.kroegerama.kmp.kaiteki.camera.model.BarcodeFormat
import com.kroegerama.kmp.kaiteki.camera.model.BarcodeResult
import com.kroegerama.kmp.kaiteki.camera.model.OCRResult
import com.kroegerama.kmp.kaiteki.camera.withConfiguration
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureExposureModeAutoExpose
import platform.AVFoundation.AVCaptureExposureModeContinuousAutoExposure
import platform.AVFoundation.AVCaptureFocusModeAutoFocus
import platform.AVFoundation.AVCaptureFocusModeContinuousAutoFocus
import platform.AVFoundation.AVCaptureMetadataOutput
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureSessionPreset1920x1080
import platform.AVFoundation.AVCaptureSessionPresetHigh
import platform.AVFoundation.AVCaptureTorchModeOff
import platform.AVFoundation.AVCaptureTorchModeOn
import platform.AVFoundation.AVCaptureVideoDataOutput
import platform.AVFoundation.AVCaptureVideoStabilizationModeStandard
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.exposureMode
import platform.AVFoundation.exposurePointOfInterest
import platform.AVFoundation.focusMode
import platform.AVFoundation.focusPointOfInterest
import platform.AVFoundation.hasTorch
import platform.AVFoundation.isExposureModeSupported
import platform.AVFoundation.isExposurePointOfInterestSupported
import platform.AVFoundation.isFocusModeSupported
import platform.AVFoundation.isFocusPointOfInterestSupported
import platform.AVFoundation.maxAvailableVideoZoomFactor
import platform.AVFoundation.minAvailableVideoZoomFactor
import platform.AVFoundation.torchMode
import platform.AVFoundation.videoZoomFactor
import platform.CoreGraphics.CGPointMake
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_attr_make_with_qos_class
import platform.darwin.dispatch_queue_create
import platform.posix.QOS_CLASS_USER_INITIATED
import kotlin.concurrent.Volatile

/**
 * Analysis geometry consumed as one unit per frame: [roi] is normalized (0..1, top-left origin)
 * in the unrotated output space of `AVMetadataObject.bounds` (`null` scans the full frame),
 * [uprightRotationDegrees] is the clockwise rotation that makes the output buffers upright.
 */
internal class AnalysisGeometry(
    val roi: Rect?,
    val uprightRotationDegrees: Int,
)

@ExperimentalKaitekiCameraApi
@OptIn(ExperimentalForeignApi::class)
internal actual class PlatformCameraController : CameraController {

    internal val session = AVCaptureSession()
    private var captureDevice: AVCaptureDevice? = null

    internal val sessionQueue = dispatch_queue_create(
        "CameraSessionQueue",
        dispatch_queue_attr_make_with_qos_class(null, QOS_CLASS_USER_INITIATED, 0)
    )

    // All zoom/torch mutations go through the controller and mirror the device state
    // into snapshot state. Device-initiated changes (e.g. thermal torch shutdown)
    // would require KVO to observe and are not reflected.
    private val zoomRatioState = mutableFloatStateOf(1f)
    private val torchEnabledState = mutableStateOf(false)
    private val torchAvailableState = mutableStateOf(false)
    private val analysisRegionRectState = mutableStateOf<Rect?>(null)

    // Single holder so a frame never pairs the ROI of one layout pass with the
    // rotation of another; read once per frame on the delegate queues.
    @Volatile
    private var analysisGeometry = AnalysisGeometry(roi = null, uprightRotationDegrees = 90)

    // Invoked on the main queue with the bound device once the session runs, when the analysis region becomes computable.
    // Written on the main thread, read on the session queue.
    @Volatile
    internal var onSessionStarted: ((AVCaptureDevice) -> Unit)? = null

    // Maps a point normalized to the CameraView bounds to a device point of interest; set on the main thread while the view exists.
    internal var viewToDevicePointMapper: ((Offset) -> Offset?)? = null

    actual override val analysisRegionRect: Rect?
        get() = analysisRegionRectState.value

    internal fun updateAnalysisGeometry(outputRect: Rect?, viewfinderRect: Rect?, uprightRotationDegrees: Int) {
        analysisGeometry = AnalysisGeometry(outputRect, uprightRotationDegrees)
        analysisRegionRectState.value = viewfinderRect
    }

    actual override val zoomRatio: Float
        get() = zoomRatioState.floatValue

    actual override fun setZoomRatio(value: Float): Boolean {
        val device = captureDevice ?: return true
        val range = device.minAvailableVideoZoomFactor..device.maxAvailableVideoZoomFactor
        if (value.toDouble() !in range) return false
        device.withConfiguration {
            videoZoomFactor = value.toDouble()
            zoomRatioState.floatValue = value
        }
        return true
    }

    actual override var torchEnabled: Boolean
        get() = torchEnabledState.value
        set(value) {
            captureDevice?.withConfiguration {
                if (hasTorch) {
                    torchMode = if (value) {
                        AVCaptureTorchModeOn
                    } else {
                        AVCaptureTorchModeOff
                    }
                    torchEnabledState.value = value
                }
            }
        }

    actual override val torchAvailable: Boolean
        get() = torchAvailableState.value

    actual override suspend fun bindCamera(
        lifecycleOwner: LifecycleOwner
    ) {
        dispatch_async(sessionQueue) {
            val captureDevice = AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeVideo)?.also {
                captureDevice = it
            } ?: return@dispatch_async
            captureDevice.withConfiguration {
                if (isFocusModeSupported(AVCaptureFocusModeContinuousAutoFocus)) {
                    focusMode = AVCaptureFocusModeContinuousAutoFocus
                }
                if (isExposureModeSupported(AVCaptureExposureModeContinuousAutoExposure)) {
                    exposureMode = AVCaptureExposureModeContinuousAutoExposure
                }
            }
            zoomRatioState.floatValue = captureDevice.videoZoomFactor.toFloat()
            torchEnabledState.value = captureDevice.torchMode == AVCaptureTorchModeOn
            torchAvailableState.value = captureDevice.hasTorch

            val input = AVCaptureDeviceInput.deviceInputWithDevice(captureDevice, null) ?: return@dispatch_async
            session.withConfiguration {
                if (captureDevice.supportsAVCaptureSessionPreset(AVCaptureSessionPreset1920x1080)) {
                    session.sessionPreset = AVCaptureSessionPreset1920x1080
                } else {
                    session.sessionPreset = AVCaptureSessionPresetHigh
                }
                if (session.canAddInput(input)) {
                    session.addInput(input)
                }
            }
            session.startRunning()
            onSessionStarted?.let { callback ->
                dispatch_async(dispatch_get_main_queue()) { callback(captureDevice) }
            }
        }
    }

    actual override fun toggleTorch() {
        torchEnabled = !torchEnabled
    }

    actual override fun focus(coords: Offset) {
        val device = captureDevice ?: return
        val devicePoint = viewToDevicePointMapper?.invoke(coords) ?: return
        device.withConfiguration {
            val point = CGPointMake(devicePoint.x.toDouble(), devicePoint.y.toDouble())
            if (isFocusPointOfInterestSupported()) {
                focusPointOfInterest = point
                if (isFocusModeSupported(AVCaptureFocusModeAutoFocus)) {
                    focusMode = AVCaptureFocusModeAutoFocus
                }
            }
            if (isExposurePointOfInterestSupported()) {
                exposurePointOfInterest = point
                if (isExposureModeSupported(AVCaptureExposureModeAutoExpose)) {
                    exposureMode = AVCaptureExposureModeAutoExpose
                }
            }
        }
    }

    actual override fun clear() {
        // Runs on the session queue so it serializes after a still-pending bindCamera:
        // otherwise that block could re-populate the state after it was reset here.
        dispatch_async(sessionQueue) {
            session.stopRunning()
            captureDevice = null
            zoomRatioState.floatValue = 1f
            torchEnabledState.value = false
            torchAvailableState.value = false
            updateAnalysisGeometry(null, null, analysisGeometry.uprightRotationDegrees)
        }
    }

    actual override fun bindBarcodeAnalyzerFlow(vararg formats: BarcodeFormat): Flow<BarcodeResult> = callbackFlow {
        val metadataOutput = AVCaptureMetadataOutput()
        val delegate = BarcodeDelegate(
            producer = this,
            geometryProvider = { analysisGeometry }
        )
        val stableRef = StableRef.create(delegate)

        dispatch_async(sessionQueue) {
            session.withConfiguration {
                if (canAddOutput(metadataOutput)) {
                    addOutput(metadataOutput)
                    metadataOutput.metadataObjectTypes = formats.flatMap { it.metadataObjectTypes }.distinct()
                }
                val queue = dispatch_queue_create(
                    label = "MetadataOutputQueue",
                    attr = dispatch_queue_attr_make_with_qos_class(
                        attr = null,
                        qos_class = QOS_CLASS_USER_INITIATED,
                        relative_priority = 0
                    )
                )
                metadataOutput.setMetadataObjectsDelegate(delegate, queue)
            }
        }

        awaitClose {
            dispatch_async(sessionQueue) {
                session.withConfiguration {
                    metadataOutput.setMetadataObjectsDelegate(null, null)
                    removeOutput(metadataOutput)
                }
                stableRef.dispose()
            }
        }
    }.distinctUntilChanged()

    actual override fun bindTextAnalyzerFlow(minConfidence: Float): Flow<OCRResult> = callbackFlow {
        val delegate = TextDelegate(
            producer = this,
            minConfidence = minConfidence,
            geometryProvider = { analysisGeometry }
        )
        val stableRef = StableRef.create(delegate)

        val videoOutputQueue = dispatch_queue_create(
            label = "VideoDataOutputQueue",
            attr = dispatch_queue_attr_make_with_qos_class(
                attr = null,
                qos_class = QOS_CLASS_USER_INITIATED,
                relative_priority = 0
            )
        )
        val videoDataOutput = AVCaptureVideoDataOutput()

        videoDataOutput.apply {
            alwaysDiscardsLateVideoFrames = true
            videoSettings = mapOf(
                kCVPixelBufferPixelFormatTypeKey to kCVPixelFormatType_32BGRA
            )
            setSampleBufferDelegate(delegate, videoOutputQueue)
        }

        dispatch_async(sessionQueue) {
            session.withConfiguration {
                if (canAddOutput(videoDataOutput)) {
                    addOutput(videoDataOutput)

                    videoDataOutput.connectionWithMediaType(AVMediaTypeVideo)?.let { connection ->
                        connection.preferredVideoStabilizationMode = AVCaptureVideoStabilizationModeStandard
                        connection.enabled = true
                    }
                }
            }
        }

        awaitClose {
            dispatch_async(sessionQueue) {
                session.withConfiguration {
                    videoDataOutput.setSampleBufferDelegate(null, null)
                    removeOutput(videoDataOutput)
                }
                // The serial output queue runs this after any frame callback still in progress.
                dispatch_async(videoOutputQueue) {
                    delegate.dispose()
                    stableRef.dispose()
                }
            }
        }
    }.distinctUntilChanged()
}

@ExperimentalKaitekiCameraApi
@Composable
internal actual fun rememberPlatformCameraController(): PlatformCameraController {
    return remember {
        PlatformCameraController()
    }
}
