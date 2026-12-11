package com.yugahashimoto.andcode.agentdisplay;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Looper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * A context that says it belongs to the {@code com.android.shell} package.
 *
 * <p>The helper runs as uid 2000 under {@code app_process}, which has no application and no
 * package. {@code DisplayManager.createVirtualDisplay} checks that the package name it is given
 * matches the calling uid and throws {@code SecurityException: packageName must match the calling
 * uid} otherwise. Handing the {@code DisplayManager} a context that answers {@code com.android.shell}
 * is what makes the call legitimate, because that is the package uid 2000 owns.
 *
 * <p>All the reflection the helper needs is kept in this one class: the system context from
 * {@code ActivityThread}, and a {@code DisplayManager} built directly around the wrapper.
 * {@code Context.getSystemService} cannot be used for the latter, because the system context would
 * build the manager around itself and ignore this wrapper's package name.
 */
final class ShellContext extends ContextWrapper {
    static final String SHELL_PACKAGE = "com.android.shell";
    private static final int SHELL_UID = 2000;

    private ShellContext(Context base) {
        super(base);
    }

    /** A {@code DisplayManager} that acts as the shell package. Throws when the platform refuses reflection. */
    static DisplayManager createDisplayManager() throws ReflectiveOperationException {
        Context shell = new ShellContext(systemContext());
        Constructor<DisplayManager> constructor = DisplayManager.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        return constructor.newInstance(shell);
    }

    private static Context systemContext() throws ReflectiveOperationException {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        Method getSystemContext = activityThread.getMethod("getSystemContext");
        return (Context) getSystemContext.invoke(thread);
    }

    @Override
    public String getPackageName() {
        return SHELL_PACKAGE;
    }

    @Override
    public String getOpPackageName() {
        return SHELL_PACKAGE;
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }

    /** From Android 12 the permission check reads this rather than the package name. */
    @Override
    public AttributionSource getAttributionSource() {
        AttributionSource base = super.getAttributionSource();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return base;
        }
        try {
            Constructor<AttributionSource> constructor =
                    AttributionSource.class.getDeclaredConstructor(int.class, String.class, String.class);
            constructor.setAccessible(true);
            return constructor.newInstance(SHELL_UID, SHELL_PACKAGE, null);
        } catch (ReflectiveOperationException e) {
            return base;
        }
    }
}
