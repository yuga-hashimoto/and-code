package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.os.Looper
import androidx.annotation.RequiresApi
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
 * The buffer Android hands over is copied into software memory and closed at once.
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
    val result = AtomicReference<CaptureOutcome>(CaptureOutcome.Failure(CaptureOutcome.TIMEOUT))
    takeScreenshot(
        displayId,
        captureExecutor,
        object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                result.set(copyOut(screenshot))
                latch.countDown()
            }

            override fun onFailure(errorCode: Int) {
                result.set(CaptureOutcome.Failure(errorCode))
                latch.countDown()
            }
        },
    )
    return if (latch.await(timeoutMillis, TimeUnit.MILLISECONDS)) result.get() else CaptureOutcome.Failure(CaptureOutcome.TIMEOUT)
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
        val pixels = IntArray(software.width * software.height)
        software.getPixels(pixels, 0, software.width, 0, 0, software.width, software.height)
        val frame = CapturedFrame(software.width, software.height, pixels)
        software.recycle()
        return CaptureOutcome.Frame(frame)
    } finally {
        buffer.close()
    }
}
