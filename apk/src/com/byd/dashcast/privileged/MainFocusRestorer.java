package com.byd.dashcast.privileged;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * 主屏输入焦点归位器（运行在 uid 2000 特权进程内）。
 *
 * <p>比亚迪仪表盘投屏把共享屏（display 3/4）镜像到主投影屏（display 2），
 * 导致触摸/点按预览窗口时 InputDispatcher 把 {@code FocusedDisplayId} 切到只有
 * {@code NO_WINDOW} 的 display 3。一旦焦点留在此处，方向盘音量滚轮等全局按键会
 * 在 {@code PhoneWindowManager.interceptKeyBeforeDispatching} 前等待 5 秒分发超时并
 * 触发 Key-ANR，连续 ANR 后系统强杀网易云、仪表盘退回默认地图。
 *
 * <p>通过 uid 2000 调用 {@code IActivityTaskManager.setFocusedTask(topVisibleTaskOnDisplay0)}
 * 将焦点切回主屏最顶层可见任务，无多余模拟点击副作用。
 */
final class MainFocusRestorer {

    private final Object atmService;
    private final Method getFocusedRootTaskInfo;
    private final Method getAllRootTaskInfosOnDisplay;
    private final Method setFocusedTask;
    private final Field displayIdField;
    private final Field taskIdField;
    private final Field visibleField;
    private final Field childTaskIdsField;

    private MainFocusRestorer(Object atmService,
                              Method getFocusedRootTaskInfo,
                              Method getAllRootTaskInfosOnDisplay,
                              Method setFocusedTask,
                              Field displayIdField,
                              Field taskIdField,
                              Field visibleField,
                              Field childTaskIdsField) {
        this.atmService = atmService;
        this.getFocusedRootTaskInfo = getFocusedRootTaskInfo;
        this.getAllRootTaskInfosOnDisplay = getAllRootTaskInfosOnDisplay;
        this.setFocusedTask = setFocusedTask;
        this.displayIdField = displayIdField;
        this.taskIdField = taskIdField;
        this.visibleField = visibleField;
        this.childTaskIdsField = childTaskIdsField;
    }

    static MainFocusRestorer create() throws Exception {
        Class<?> atm = Class.forName("android.app.ActivityTaskManager");
        Method getService = atm.getDeclaredMethod("getService");
        getService.setAccessible(true);
        Object svc = getService.invoke(null);
        if (svc == null) {
            throw new IllegalStateException("ActivityTaskManager.getService() 返回 null");
        }
        Class<?> svcClass = svc.getClass();
        Method focused = svcClass.getMethod("getFocusedRootTaskInfo");
        Method allOnDisplay = svcClass.getMethod("getAllRootTaskInfosOnDisplay", int.class);
        Method setFocused = svcClass.getMethod("setFocusedTask", int.class);

        Class<?> taskInfo = Class.forName("android.app.TaskInfo");
        Field displayId = taskInfo.getField("displayId");
        Field taskId = taskInfo.getField("taskId");

        Class<?> rootTaskInfo = Class.forName("android.app.ActivityTaskManager$RootTaskInfo");
        Field visible = rootTaskInfo.getField("visible");
        Field childTaskIds = rootTaskInfo.getField("childTaskIds");

        return new MainFocusRestorer(svc, focused, allOnDisplay, setFocused,
                displayId, taskId, visible, childTaskIds);
    }

    /**
     * 若当前系统焦点不在 display 0，则将其还给 display 0 最顶层可见任务。
     *
     * @return true 表示焦点已在 display 0 或归位成功
     */
    synchronized boolean restoreIfNeeded() {
        try {
            Object focused = getFocusedRootTaskInfo.invoke(atmService);
            if (focused != null && displayIdField.getInt(focused) == 0) {
                return true;
            }
            @SuppressWarnings("unchecked")
            List<?> rootTasks = (List<?>) getAllRootTaskInfosOnDisplay.invoke(atmService, 0);
            if (rootTasks == null || rootTasks.isEmpty()) {
                return false;
            }
            for (Object info : rootTasks) {
                if (info == null || !visibleField.getBoolean(info)) {
                    continue;
                }
                int[] children = (int[]) childTaskIdsField.get(info);
                int tid = (children != null && children.length > 0)
                        ? children[children.length - 1]
                        : taskIdField.getInt(info);
                if (tid > 0) {
                    setFocusedTask.invoke(atmService, tid);
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }
}
