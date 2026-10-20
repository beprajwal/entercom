package com.beprajwal.entercom.app.qr

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.MainThread
import androidx.camera.core.CameraInfoUnavailableException
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** A frame remains owned by the analyzer until close, including missing luminance and decoder errors. */
internal interface QrImage : AutoCloseable {
    fun luminance(): LumaImage?
}

/** Owned camera use cases only; never unbinds any other camera consumer. Calls occur on Main. */
internal interface QrCamera {
    fun bind(executor: Executor, analyze: (QrImage) -> Unit, onFailure: () -> Unit)
    fun unbind()
}

/**
 * Screen-owned scanner. It starts disabled, never prompts for permission, and binds only while STARTED.
 * Call setEnabled(true) after an explicit TURN ON CAMERA action and permission grant. Pause while the
 * invite is awaiting confirmation/working; setPaused(false) resumes after dismissal. Close on disposal.
 */
class QrScanner internal constructor(
    private val lifecycle: Lifecycle,
    private val camera: QrCamera,
    private val hasPermission: () -> Boolean,
    private val main: Executor,
    private val analyzerExecutor: ExecutorService,
    private val decode: (LumaImage) -> String?,
    private val onDecoded: (String) -> Unit,
    private val onCameraOff: () -> Unit,
) : DefaultLifecycleObserver, AutoCloseable {
    constructor(context: Context, owner: LifecycleOwner, previewView: PreviewView,
        onDecoded: (String) -> Unit, onCameraOff: () -> Unit) : this(
        owner.lifecycle, CameraXQrCamera(context.applicationContext, owner, previewView),
        { context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED },
        context.mainExecutor, Executors.newSingleThreadExecutor { task -> Thread(task, "entercom.qr") },
        QrDecoder()::decode, onDecoded, onCameraOff,
    )

    private var enabled = false
    private var paused = false
    private var closed = false
    private var bound = false
    private val gate = Any()
    private var generation = 0L
    private var active = false
    private var offered = false

    init { lifecycle.addObserver(this) }

    @MainThread
    fun setEnabled(enabled: Boolean) { this.enabled = enabled; reconcile() }
    @MainThread
    fun setPaused(paused: Boolean) { this.paused = paused; reconcile() }
    @MainThread
    fun refreshPermission() = reconcile()

    override fun onStart(owner: LifecycleOwner) = reconcile()
    override fun onStop(owner: LifecycleOwner) = release()
    override fun onDestroy(owner: LifecycleOwner) = close()

    private fun reconcile() {
        val permitted = hasPermission()
        val shouldBind = !closed && enabled && !paused && permitted && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (!shouldBind) {
            release()
            if (!closed && enabled && !paused && !permitted) onCameraOff()
            return
        }
        if (bound) return
        val ticket = synchronized(gate) { generation++; active = true; offered = false; generation }
        bound = true
        camera.bind(analyzerExecutor, { analyze(it, ticket) }) {
            if (!closed && synchronized(gate) { generation == ticket }) {
                release()
                onCameraOff()
            }
        }
    }

    private fun analyze(image: QrImage, ticket: Long) {
        try {
            if (!synchronized(gate) { active && generation == ticket && !offered }) return
            val luminance = image.luminance() ?: return
            val text = decode(luminance) ?: return
            val accepted = synchronized(gate) {
                if (active && generation == ticket && !offered) { offered = true; true } else false
            }
            if (accepted) main.execute {
                if (!closed && synchronized(gate) { active && generation == ticket }) {
                    if (!hasPermission()) {
                        release()
                        onCameraOff()
                    } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        setPaused(true)
                        onDecoded(text)
                    }
                }
            }
        } finally {
            image.close()
        }
    }

    private fun release() {
        synchronized(gate) { active = false; generation++; offered = false }
        if (bound) { bound = false; camera.unbind() }
    }

    @MainThread
    override fun close() {
        if (closed) return
        closed = true
        lifecycle.removeObserver(this)
        release()
        analyzerExecutor.shutdown()
    }
}

private class CameraXQrCamera(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val view: PreviewView,
) : QrCamera {
    private var generation = 0L
    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null

    override fun bind(executor: Executor, analyze: (QrImage) -> Unit, onFailure: () -> Unit) {
        val ticket = ++generation
        val future = try { ProcessCameraProvider.getInstance(context) } catch (_: IllegalStateException) {
            onFailure()
            return
        }
        future.addListener({
            if (generation != ticket) return@addListener
            if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                onFailure()
                return@addListener
            }
            try {
                val camera = future.get()
                provider = camera
                val selector = when {
                    camera.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                    camera.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                    else -> { onFailure(); return@addListener }
                }
                val ownedPreview = Preview.Builder().build().also { preview = it; it.setSurfaceProvider(view.surfaceProvider) }
                val ownedAnalysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888).build()
                    .also { analysis = it; it.setAnalyzer(executor) { proxy -> analyze(CameraImage(proxy)) } }
                camera.bindToLifecycle(owner, selector, ownedPreview, ownedAnalysis)
            } catch (_: CameraInfoUnavailableException) {
                onFailure()
            } catch (_: ExecutionException) {
                onFailure()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                onFailure()
            } catch (_: SecurityException) {
                onFailure()
            } catch (_: IllegalStateException) {
                onFailure()
            } catch (_: IllegalArgumentException) {
                onFailure()
            }
        }, context.mainExecutor)
    }

    override fun unbind() {
        generation++ // also invalidates an unresolved provider future
        val ownedAnalysis = analysis
        val ownedPreview = preview
        analysis = null
        preview = null
        ownedAnalysis?.clearAnalyzer()
        val owned = listOfNotNull(ownedPreview, ownedAnalysis)
        if (owned.isNotEmpty()) provider?.unbind(*owned.toTypedArray())
        provider = null
    }
}

private class CameraImage(private val proxy: ImageProxy) : QrImage {
    override fun luminance(): LumaImage? {
        val y = proxy.planes.firstOrNull() ?: return null
        val crop = proxy.cropRect
        val bytes = LumaPlane.copy(y.buffer, proxy.width, proxy.height, y.rowStride, y.pixelStride,
            LumaCrop(crop.left, crop.top, crop.right, crop.bottom))
        return LumaPlane.rotate(LumaImage(bytes, crop.width(), crop.height()), proxy.imageInfo.rotationDegrees)
    }
    override fun close() = proxy.close()
}
