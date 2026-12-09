package com.yugahashimoto.andcode.agentdisplay;

import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;

/**
 * Owns the virtual display and the {@link ImageReader} that backs it.
 *
 * <p>The display is public, so apps can be started on it by ID, and own-content-only, so it never
 * mirrors the phone's screen. A virtual display needs a surface to draw on, or it is not usable;
 * the reader's surface is that, at 2 buffers to keep the memory small. A later change that adds
 * screenshots reads the latest frame from the same reader. Until then frames are acquired and
 * dropped at once, since a producer that finds no free buffer stalls.
 */
final class DisplayHost {
    private static final String DISPLAY_NAME = "andcode-agent-display";
    private static final int MAX_IMAGES = 2;

    private final HandlerThread frameThread;
    private final ImageReader reader;
    private final VirtualDisplay display;

    private DisplayHost(HandlerThread frameThread, ImageReader reader, VirtualDisplay display) {
        this.frameThread = frameThread;
        this.reader = reader;
        this.display = display;
    }

    static DisplayHost create(int width, int height, int densityDpi) throws ReflectiveOperationException {
        DisplayManager manager = ShellContext.createDisplayManager();
        HandlerThread thread = new HandlerThread("agent-display-frames");
        thread.start();
        ImageReader reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_IMAGES);
        reader.setOnImageAvailableListener(DisplayHost::dropFrame, new Handler(thread.getLooper()));
        try {
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
            VirtualDisplay display =
                    manager.createVirtualDisplay(DISPLAY_NAME, width, height, densityDpi, reader.getSurface(), flags);
            if (display == null) {
                throw new IllegalStateException("createVirtualDisplay returned null");
            }
            return new DisplayHost(thread, reader, display);
        } catch (RuntimeException e) {
            reader.close();
            thread.quitSafely();
            throw e;
        }
    }

    int displayId() {
        return display.getDisplay().getDisplayId();
    }

    void release() {
        display.release();
        reader.close();
        frameThread.quitSafely();
    }

    private static void dropFrame(ImageReader source) {
        try (Image image = source.acquireLatestImage()) {
            // Nothing to do with it yet; closing the image returns the buffer to the display.
        } catch (RuntimeException e) {
            // The reader was closed while a frame was in flight.
        }
    }
}
