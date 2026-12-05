package com.zhonghong.navi_client;

import com.zhonghong.navi_client.INaviStateCallback;

// Реконструировано из MeterController.apk (ГУ V3.1-20230925).
// Хост: com.zhonghong.launcher / com.zhonghong.cardbar.service.NaviStateService
// (exported=true, permission отсутствует), action com.zhonghong.navi_client_action.
// ПОРЯДОК МЕТОДОВ МЕНЯТЬ НЕЛЬЗЯ:
//   1 registerNaviStateCallback  2 unregisterNaviStateCallback  3 isNavigationRunning
interface INaviStateInterface {
    void registerNaviStateCallback(INaviStateCallback cb);
    void unregisterNaviStateCallback(INaviStateCallback cb);
    boolean isNavigationRunning();
}
