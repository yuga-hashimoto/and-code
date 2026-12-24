package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.os.Looper
import androidx.annotation.RequiresApi
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private val captureExecutor by lazy { Executors.newSingleThreadExecutor { Thread(it, "agent-display-capture") } }

/**
 * Takes a picture of display [displayId] with `AccessibilityService.takeScreenshot` (Android 11),
 * which needs no adb. Blocks the calling thread, which must not be the main one, for at most
 * [timeoutMillis]. It reads only the display it was asked for; there is no other display to fall
 * back to.
 *
 * The buffer Android hands over is copied into software memory, once, and closed at once.
 */
fun AccessibilityService.captureDisplay(
    displayId: Int,
    timeoutMillis: Long,
): CaptureOutcome {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return CaptureOutcome.Failure(CaptureOutcome.UNSUPPORTED)
    check(Looper.myLooper() != Looper.getMainLooper()) { "captureDisplay cannot block on the main thread" }
    return takeScreenshotBlocking(displayId, timeoutMillis)
}

@RequiresApi(Build.VERSION_CODES.R)
private fun AccessibilityService.takeScreenshotBlocking(
    displayId: Int,
    timeoutMillis: Long,
): CaptureOutcome {
    val latch = CountDownLatch(1)
    val result = AtomicReference<CaptureOutcome?>()

    // Whoever is first decides. A picture that comes after the timeout has no one left to close it.
    fun answer(outcome: CaptureOutcome) {
        if (!result.compareAndSet(null, outcome) && outcome is CaptureOutcome.Frame) outcome.frame.close()
        latch.countDown()
    }
    takeScreenshot(
        displayId,
        captureExecutor,
        object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                answer(copyOut(screenshot))
            }

            override fun onFailure(errorCode: Int) {
                answer(CaptureOutcome.Failure(errorCode))
            }
        },
    )
    latch.await(timeoutMillis, TimeUnit.MILLISECONDS)
    val timeout = CaptureOutcome.Failure(CaptureOutcome.TIMEOUT)
    return if (result.compareAndSet(null, timeout)) timeout else checkNotNull(result.get())
}

@RequiresApi(Build.VERSION_CODES.R)
private fun copyOut(screenshot: AccessibilityService.ScreenshotResult): CaptureOutcome {
    val buffer = screenshot.hardwareBuffer
    try {
        val hardware =
            Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                ?: return CaptureOutcome.Failure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
        val software = hardware.copy(Bitmap.Config.ARGB_8888, false)
        hardware.recycle()
        software ?: return CaptureOutcome.Failure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
        return CaptureOutcome.Frame(BitmapFrame(software))
    } finally {
        buffer.close()
    }
}

private class BitmapFrame(
    private val bitmap: Bitmap,
) : CapturedFrame {
    override val width = bitmap.width
    override val height = bitmap.height

    override fun argb(
        x: Int,
        y: Int,
    ): Int = bitmap.getPixel(x, y)

    override fun writeJpeg(output: OutputStream): Boolean = bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)

    override fun close() = bitmap.recycle()
}

/** High enough that small text stays readable. */
private const val JPEG_QUALITY = 90
