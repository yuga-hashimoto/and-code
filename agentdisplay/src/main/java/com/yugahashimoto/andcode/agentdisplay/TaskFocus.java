package com.yugahashimoto.andcode.agentdisplay;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Calls into the hidden {@code IActivityTaskManager}, which the {@code shell} user may use
 * ({@code MANAGE_ACTIVITY_TASKS}). All reflection on it is in this one class. Names changed in
 * Android 12 (stack became root task), so each call tries the newer name first. A missing class,
 * method or field surfaces as a {@link ReflectiveOperationException}; the caller treats that as
 * "not supported here" and carries on without.
 */
final class TaskFocus {
    private static final String ACTIVITY_TASK_MANAGER = "android.app.ActivityTaskManager";
    private static final String SERVICE_INTERFACE = "android.app.IActivityTaskManager";

    private TaskFocus() {}

    /** IDs of the root tasks (stacks, before Android 12) on display [displayId]. */
    static List<Integer> rootTaskIdsOnDisplay(int displayId) throws ReflectiveOperationException {
        Method method = find(new String[] {"getAllRootTaskInfosOnDisplay", "getAllStackInfosOnDisplay"}, int.class);
        Object result = call(method, displayId);
        List<Integer> ids = new ArrayList<>();
        if (result instanceof List) {
            for (Object info : (List<?>) result) {
                ids.add(intField(info, "taskId", "stackId"));
            }
        }
        return ids;
    }

    /** Removes a root task and the activities in it. */
    static void removeRootTask(int taskId) throws ReflectiveOperationException {
        call(find(new String[] {"removeRootTask", "removeStack", "removeTask"}, int.class), taskId);
    }

    static Method find(String[] names, Class<?>... parameters) throws ReflectiveOperationException {
        Class<?> service = Class.forName(SERVICE_INTERFACE);
        NoSuchMethodException last = null;
        for (String name : names) {
            try {
                return service.getMethod(name, parameters);
            } catch (NoSuchMethodException e) {
                last = e;
            }
        }
        throw last;
    }

    static Object call(Method method, Object... arguments) throws ReflectiveOperationException {
        Object manager = Class.forName(ACTIVITY_TASK_MANAGER).getMethod("getService").invoke(null);
        try {
            return method.invoke(manager, arguments);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw e;
        }
    }

    static int intField(Object target, String name, String olderName) throws ReflectiveOperationException {
        Field field;
        try {
            field = target.getClass().getField(name);
        } catch (NoSuchFieldException e) {
            field = target.getClass().getField(olderName);
        }
        return field.getInt(target);
    }
}
