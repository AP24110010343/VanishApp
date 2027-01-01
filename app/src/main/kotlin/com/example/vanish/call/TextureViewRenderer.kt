package com.example.vanish.call

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.view.TextureView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.RendererCommon
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Hardware-composited [TextureView] WebRTC video sink.
 *
 * Unlike [org.webrtc.SurfaceViewRenderer] (which uses a separate hardware overlay
 * layer that ignores rounded corners and punches through View
 * overlays), [TextureView] obeys normal Android view clipping and Z-ordering so
 * [MorphingPipContainer]'s round corners and the call details card
 * render cleanly on top of the video stream.
 */
class TextureViewRenderer @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : TextureView(context, attrs, defStyleAttr), TextureView.SurfaceTextureListener, VideoSink {

    private val eglRenderer = EglRenderer("VanishLocalTex")
    private val videoLayoutMeasure = RendererCommon.VideoLayoutMeasure()

    /** Called on the main thread with the upright width and height. */
    var onFrameSizeChanged: ((Int, Int) -> Unit)? = null

    @Volatile
    private var initialized = false

    private var frameWidth = 0
    private var frameHeight = 0
    private var frameRotation = 0

    init {
        surfaceTextureListener = this
        isOpaque = false
        videoLayoutMeasure.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
    }

    fun init(sharedContext: EglBase.Context?) {
        if (initialized) return
        eglRenderer.init(sharedContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
        initialized = true
        if (isAvailable && surfaceTexture != null) {
            eglRenderer.createEglSurface(surfaceTexture)
        }
    }

    fun setMirror(mirror: Boolean) {
        if (initialized) {
            eglRenderer.setMirror(mirror)
        }
    }

    fun setScalingType(scalingType: RendererCommon.ScalingType) {
        videoLayoutMeasure.setScalingType(scalingType)
        requestLayout()
    }

    fun release() {
        if (!initialized) return
        initialized = false
        eglRenderer.release()
    }

    override fun onFrame(frame: VideoFrame) {
        if (!initialized) return
        val rotatedW = frame.rotatedWidth
        val rotatedH = frame.rotatedHeight
        val rotation = frame.rotation
        if (rotatedW != frameWidth || rotatedH != frameHeight || rotation != frameRotation) {
            frameWidth = rotatedW
            frameHeight = rotatedH
            frameRotation = rotation
            post {
                requestLayout()
                onFrameSizeChanged?.invoke(rotatedW, rotatedH)
            }
        }
        eglRenderer.onFrame(frame)
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (initialized) {
            eglRenderer.createEglSurface(surface)
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        if (initialized) {
            eglRenderer.setLayoutAspectRatio(if (height > 0) width.toFloat() / height.toFloat() else 0f)
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (initialized) {
            val latch = CountDownLatch(1)
            eglRenderer.releaseEglSurface { latch.countDown() }
            try {
                latch.await(1L, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val w = right - left
        val h = bottom - top
        if (initialized && h > 0) {
            eglRenderer.setLayoutAspectRatio(w.toFloat() / h.toFloat())
        }
    }
}
