package com.tcoaal.rusfi

import android.content.Context
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.util.AttributeSet
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import kotlin.math.max

class LoopingVideoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : TextureView(context, attrs, defStyleAttr), TextureView.SurfaceTextureListener {

    private var rawResId: Int = 0
    private var mediaPlayer: MediaPlayer? = null
    private var surface: Surface? = null
    private var videoWidth: Int = 0
    private var videoHeight: Int = 0

    init {
        surfaceTextureListener = this
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val radiusPx = 28f * view.resources.displayMetrics.density
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
    }

    fun setVideoRawRes(resId: Int) {
        if (rawResId == resId) return
        rawResId = resId
        val st = surfaceTexture
        if (st != null && isAvailable) {
            startPlayback(st)
        }
    }

    fun resumePlayback() {
        val mp = mediaPlayer
        if (mp != null) {
            if (!mp.isPlaying) {
                try {
                    mp.start()
                } catch (_: IllegalStateException) {
                }
            }
        } else {
            val st = surfaceTexture
            if (st != null && isAvailable && rawResId != 0) {
                startPlayback(st)
            }
        }
    }

    fun pausePlayback() {
        try {
            if (mediaPlayer?.isPlaying == true) {
                mediaPlayer?.pause()
            }
        } catch (_: IllegalStateException) {
        }
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        if (rawResId != 0) {
            startPlayback(st)
        }
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
        applyCenterCropTransform(width, height)
    }

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        releasePlayer()
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit

    private fun startPlayback(st: SurfaceTexture) {
        releasePlayer()
        val s = Surface(st).also { surface = it }
        val mp = MediaPlayer()
        mediaPlayer = mp
        try {
            context.resources.openRawResourceFd(rawResId).use { afd ->
                mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
            mp.setSurface(s)
            mp.isLooping = true
            mp.setVolume(0f, 0f)
            mp.setOnVideoSizeChangedListener { _, w, h ->
                videoWidth = w
                videoHeight = h
                applyCenterCropTransform(width, height)
            }
            mp.setOnPreparedListener { player ->
                player.start()
            }
            mp.prepareAsync()
        } catch (_: Exception) {
            releasePlayer()
        }
    }

    private fun applyCenterCropTransform(viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val sx = viewW.toFloat() / videoWidth
        val sy = viewH.toFloat() / videoHeight
        val scale = max(sx, sy)
        val scaledW = videoWidth * scale
        val scaledH = videoHeight * scale
        val matrix = Matrix()
        matrix.setScale(scaledW / viewW, scaledH / viewH, viewW / 2f, viewH / 2f)
        setTransform(matrix)
    }

    private fun releasePlayer() {
        try {
            mediaPlayer?.reset()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        surface?.release()
        surface = null
    }
}
