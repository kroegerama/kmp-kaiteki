package com.kroegerama.kmp.kaiteki.camera.delegate

import com.kroegerama.kmp.kaiteki.camera.ExperimentalKaitekiCameraApi
import com.kroegerama.kmp.kaiteki.camera.analyzer.OCRProcessor
import com.kroegerama.kmp.kaiteki.camera.controller.AnalysisGeometry
import com.kroegerama.kmp.kaiteki.camera.model.OCRResult
import com.kroegerama.kmp.kaiteki.camera.model.containsRect
import com.kroegerama.kmp.kaiteki.camera.model.relativeRect
import com.kroegerama.kmp.kaiteki.camera.model.rotateNormalized
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.launch
import platform.AVFoundation.AVCaptureConnection
import platform.AVFoundation.AVCaptureOutput
import platform.AVFoundation.AVCaptureVideoDataOutputSampleBufferDelegateProtocol
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFNumberCreate
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFNumberSInt32Type
import platform.CoreMedia.CMGetAttachment
import platform.CoreMedia.CMSampleBufferGetImageBuffer
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreMedia.kCMSampleBufferAttachmentKey_DroppedFrameReason
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferPoolCreate
import platform.CoreVideo.CVPixelBufferPoolCreatePixelBuffer
import platform.CoreVideo.CVPixelBufferPoolRef
import platform.CoreVideo.CVPixelBufferPoolRefVar
import platform.CoreVideo.CVPixelBufferPoolRelease
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.kCVPixelBufferHeightKey
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelBufferWidthKey
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVReturnSuccess
import platform.Foundation.NSLog
import platform.ImageIO.CGImagePropertyOrientation
import platform.ImageIO.kCGImagePropertyOrientationDown
import platform.ImageIO.kCGImagePropertyOrientationLeft
import platform.ImageIO.kCGImagePropertyOrientationRight
import platform.ImageIO.kCGImagePropertyOrientationUp
import platform.Vision.VNImageRequestHandler
import platform.VideoToolbox.VTPixelTransferSessionCreate
import platform.VideoToolbox.VTPixelTransferSessionInvalidate
import platform.VideoToolbox.VTPixelTransferSessionRef
import platform.VideoToolbox.VTPixelTransferSessionRefVar
import platform.VideoToolbox.VTPixelTransferSessionTransferImage
import platform.darwin.NSObject
import platform.darwin.noErr
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@ExperimentalKaitekiCameraApi
@Suppress("MISSING_DEPENDENCY_CLASS_IN_EXPRESSION_TYPE", "UPPER_BOUND_VIOLATED_IN_TYPEALIAS_EXPANSION_DEPRECATION_WARNING")
@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class, DelicateCoroutinesApi::class)
internal class TextDelegate(
    private val producer: ProducerScope<OCRResult>,
    minConfidence: Float,
    private val geometryProvider: () -> AnalysisGeometry,
) : NSObject(), AVCaptureVideoDataOutputSampleBufferDelegateProtocol {

    private val isProcessing = AtomicBoolean(false)

    // Accessed only on the sample buffer queue.
    private var released = false
    private var bufferPool: CVPixelBufferPoolRef? = null
    private var poolWidth = 0uL
    private var poolHeight = 0uL
    private var transferSession: VTPixelTransferSessionRef? = null

    private val processor = OCRProcessor(
        minConfidence = minConfidence,
        minimumTextHeight = 0.03f,
    )

    @ObjCSignatureOverride
    override fun captureOutput(
        output: AVCaptureOutput,
        didOutputSampleBuffer: CMSampleBufferRef?,
        fromConnection: AVCaptureConnection
    ) {
        if (didOutputSampleBuffer == null || released) return
        if (!isProcessing.compareAndSet(expectedValue = false, newValue = true)) return
        val pixelBuffer = CMSampleBufferGetImageBuffer(didOutputSampleBuffer) ?: run {
            isProcessing.store(false)
            return
        }

        val copiedBuffer = copyPixelBuffer(pixelBuffer) ?: run {
            isProcessing.store(false)
            return
        }

        // Deriving the Vision orientation from the same rotation as the ROI keeps
        // observation boxes and the region in one upright coordinate space.
        val geometry = geometryProvider()
        val orientation = visionOrientation(geometry.uprightRotationDegrees)
        val roi = geometry.roi?.rotateNormalized(geometry.uprightRotationDegrees)

        // ATOMIC keeps the cleanup in `finally` running even if the flow was
        // just cancelled; the pool buffer must be released either way.
        producer.launch(start = CoroutineStart.ATOMIC) {
            try {
                val handler = VNImageRequestHandler(
                    cVPixelBuffer = copiedBuffer,
                    orientation = orientation,
                    options = emptyMap<Any?, Any?>()
                )
                val result = processor.recognize(handler)
                val filtered = if (roi == null) {
                    result
                } else {
                    result.copy(blocks = result.blocks.filter { roi.containsRect(it.relativeRect) })
                }
                producer.trySend(filtered)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // recognition failed; drop the frame
            } finally {
                CVPixelBufferRelease(copiedBuffer)
                isProcessing.store(false)
            }
        }
    }

    // Maps the clockwise upright rotation to the orientation Vision applies before recognizing.
    private fun visionOrientation(uprightRotationDegrees: Int): CGImagePropertyOrientation =
        when (uprightRotationDegrees) {
            0 -> kCGImagePropertyOrientationUp
            180 -> kCGImagePropertyOrientationDown
            270 -> kCGImagePropertyOrientationLeft
            else -> kCGImagePropertyOrientationRight
        }

    @ObjCSignatureOverride
    override fun captureOutput(
        output: AVCaptureOutput,
        didDropSampleBuffer: CMSampleBufferRef?,
        fromConnection: AVCaptureConnection
    ) {
        val reason = CMGetAttachment(
            didDropSampleBuffer,
            kCMSampleBufferAttachmentKey_DroppedFrameReason,
            null
        )
        NSLog("captureOutput didDrop: %@", reason)
    }

    /** Frees the buffer pool and transfer session; call on the sample buffer queue after the delegate was detached. */
    fun dispose() {
        released = true
        bufferPool?.let(::CVPixelBufferPoolRelease)
        bufferPool = null
        transferSession?.let { session ->
            VTPixelTransferSessionInvalidate(session)
            CFRelease(session)
        }
        transferSession = null
    }

    private fun getOrCreateTransferSession(): VTPixelTransferSessionRef? {
        transferSession?.let { return it }
        memScoped {
            val sessionRef = alloc<VTPixelTransferSessionRefVar>()
            if (VTPixelTransferSessionCreate(null, sessionRef.ptr) == noErr.toInt()) {
                transferSession = sessionRef.value
            }
        }
        return transferSession
    }

    private fun getOrCreatePool(width: ULong, height: ULong): CVPixelBufferPoolRef? {
        bufferPool?.let { pool ->
            if (width == poolWidth && height == poolHeight) return pool
            CVPixelBufferPoolRelease(pool)
            bufferPool = null
        }
        memScoped {
            val fmt = alloc<IntVar> { value = kCVPixelFormatType_32BGRA.toInt() }
            val w = alloc<IntVar> { value = width.toInt() }
            val h = alloc<IntVar> { value = height.toInt() }

            val fmtNum = CFNumberCreate(null, kCFNumberSInt32Type, fmt.ptr)
            val wNum = CFNumberCreate(null, kCFNumberSInt32Type, w.ptr)
            val hNum = CFNumberCreate(null, kCFNumberSInt32Type, h.ptr)

            val attrs = CFDictionaryCreateMutable(null, 3, null, null)
            CFDictionarySetValue(attrs, kCVPixelBufferPixelFormatTypeKey, fmtNum)
            CFDictionarySetValue(attrs, kCVPixelBufferWidthKey, wNum)
            CFDictionarySetValue(attrs, kCVPixelBufferHeightKey, hNum)

            val poolRef = alloc<CVPixelBufferPoolRefVar>()
            val status = CVPixelBufferPoolCreate(null, null, attrs, poolRef.ptr)
            if (status == kCVReturnSuccess) {
                bufferPool = poolRef.value
                poolWidth = width
                poolHeight = height
            }

            CFRelease(fmtNum)
            CFRelease(wNum)
            CFRelease(hNum)
            CFRelease(attrs)
        }
        return bufferPool
    }

    private fun copyPixelBuffer(source: CVPixelBufferRef): CVPixelBufferRef? {
        val pool = getOrCreatePool(CVPixelBufferGetWidth(source), CVPixelBufferGetHeight(source)) ?: return null
        val transferSession = getOrCreateTransferSession() ?: return null

        memScoped {
            val destRef = alloc<CVPixelBufferRefVar>()
            val status = CVPixelBufferPoolCreatePixelBuffer(null, pool, destRef.ptr)
            if (status != kCVReturnSuccess) return null
            val dest = destRef.value ?: return null

            if (VTPixelTransferSessionTransferImage(transferSession, source, dest) != noErr.toInt()) {
                CVPixelBufferRelease(dest)
                return null
            }
            return dest
        }
    }
}
