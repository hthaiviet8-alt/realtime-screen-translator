package com.translator.frame

import android.media.Image
import android.media.ImageReader
import java.nio.ByteBuffer

/**
 * Android [FrameSource] backed by a single [ImageReader].
 * Only [FrameCoordinator] should hold and invoke this source.
 */
class ImageReaderFrameSource(
    private val imageReader: ImageReader,
    private val onImageAcquired: ((Image) -> Unit)? = null
) : FrameSource {

    override fun acquireLatest(): CapturedFrame? {
        val image = imageReader.acquireLatestImage() ?: return null
        return try {
            onImageAcquired?.invoke(image)
            val plane = image.planes[0]
            AndroidImageFrame(
                image = image,
                width = image.width,
                height = image.height,
                timestampNanos = image.timestamp,
                pixelStride = plane.pixelStride,
                rowStride = plane.rowStride,
                buffer = plane.buffer
            )
        } catch (t: Throwable) {
            try { image.close() } catch (_: Throwable) {}
            throw t
        }
    }

    private class AndroidImageFrame(
        private val image: Image,
        override val width: Int,
        override val height: Int,
        override val timestampNanos: Long,
        override val pixelStride: Int,
        override val rowStride: Int,
        override val buffer: ByteBuffer
    ) : CapturedFrame {
        override fun close() {
            image.close()
        }
    }
}
