package com.stepos.taskrobot.common;

import android.graphics.Bitmap;

/**
 * 离线装置用：与 ability 里 ITaskProgressCallback#onTaskAction 的实参形状逐位一致
 * （String, String, String, String, Bitmap, String）。原接口还声明了另外 8 个方法，
 * AbilityGate 用不到，为了不给装置引入 TaskInfo/ActionInfo 等模型，这里只保留它。
 */
public interface ITaskProgressCallback {

    void onTaskAction(String taskId, String label, String action, String extra, Bitmap bitmap, String message) throws Exception;
}
