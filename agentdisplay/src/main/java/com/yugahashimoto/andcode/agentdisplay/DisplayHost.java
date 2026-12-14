package com.yugahashimoto.andcode.agentdisplay;

import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Display;

import java.util.List;

/**
 * Owns the virtual display and the {@link ImageReader} that backs it.
 *
 * <p>The display is public, so apps can be started on it by ID, and own-content-only, so it never
 * mirrors the phone's screen. A virtual display needs a surface to draw on, or it is not usable;
 * the reader's surface is that, at 2 buffers to keep the memory small. A later change that adds
 * screenshots reads the latest frame from the same reader. Until then frames are acquired and
 * dropped at once, since a producer that finds no free buffer stalls.
 *
 * <p>On removal the display's apps must not land on the user's screen; see {@link RemovalPolicy}.
 */
final class DisplayHost {
    private static final String DISPLAY_NAME = "andcode-agent-display";
    private static final int MAX_IMAGES = 2;

    private final HandlerThread frameThread;
    private final ImageReader reader;
    private final VirtualDisplay display;
    private final boolean destroyContentOnRemoval;

    private DisplayHost(HandlerThread frameThread, ImageReader reader, VirtualDisplay display, boolean destroyContentOnRemoval) {
        this.frameThread = frameThread;
        this.reader = reader;
        this.display = display;
        this.destroyContentOnRemoval = destroyContentOnRemoval;
    }

    static DisplayHost create(int width, int height, int densityDpi) throws ReflectiveOperationException {
        DisplayManager manager = ShellContext.createDisplayManager();
        HandlerThread thread = new HandlerThread("agent-display-frames");
        thread.start();
        ImageReader reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_IMAGES);
        reader.setOnImageAvailableListener(DisplayHost::dropFrame, new Handler(thread.getLooper()));
        try {
            VirtualDisplay independent = DisplayFocus.tryCreate(
                    Build.VERSION.SDK_INT,
                    DisplayManager.class,
                    Display.class,
                    flags -> manager.createVirtualDisplay(
                            DISPLAY_NAME, width, height, densityDpi, reader.getSurface(), flags),
                    candidate -> candidate.getDisplay().getFlags(),
                    VirtualDisplay::release);
            if (independent != null) {
                log("display created with independent focus and DESTROY_CONTENT_ON_REMOVAL");
                return new DisplayHost(thread, reader, independent, true);
            }
            // First with the hidden flag that makes Android destroy the display's apps on removal
            // instead of moving them onto the user's screen; if that is refused, without it.
            for (boolean destroy : new boolean[] {true, false}) {
                try {
                    VirtualDisplay display = manager.createVirtualDisplay(
                            DISPLAY_NAME, width, height, densityDpi, reader.getSurface(), RemovalPolicy.flags(destroy));
                    if (display != null) {
                        log("display created " + (destroy
                                ? "with DESTROY_CONTENT_ON_REMOVAL"
                                : "without DESTROY_CONTENT_ON_REMOVAL, tasks are removed on release"));
                        return new DisplayHost(thread, reader, display, destroy);
                    }
                    log("createVirtualDisplay returned null (destroy-on-removal " + destroy + ")");
                } catch (RuntimeException e) {
                    if (!destroy) {
                        throw e;
                    }
                    log("createVirtualDisplay refused DESTROY_CONTENT_ON_REMOVAL, retrying without it: " + e);
                }
            }
            throw new IllegalStateException("createVirtualDisplay returned null");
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
        if (RemovalPolicy.needsTaskCleanup(destroyContentOnRemoval)) {
            removeTasks();
        }
        display.release();
        reader.close();
        frameThread.quitSafely();
    }

    /**
     * Best effort: remove the root tasks still on the display, so releasing it does not move them to
     * the user's screen. Whatever goes wrong is logged and the release goes on.
     */
    private void removeTasks() {
        try {
            int id = displayId();
            List<Integer> tasks = TaskFocus.rootTaskIdsOnDisplay(id);
            log("removing " + tasks.size() + " root task(s) from display " + id + " before release");
            for (int task : tasks) {
                try {
                    TaskFocus.removeRootTask(task);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    log("could not remove root task " + task + ": " + e);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            log("could not list the display's tasks, they may move to the main screen: " + e);
        }
    }

    private static void log(String message) {
        System.out.println(message);
        System.out.flush();
    }

    private static void dropFrame(ImageReader source) {
        try (Image image = source.acquireLatestImage()) {
            // Nothing to do with it yet; closing the image returns the buffer to the display.
        } catch (RuntimeException e) {
            // The reader was closed while a frame was in flight.
        }
    }
}
