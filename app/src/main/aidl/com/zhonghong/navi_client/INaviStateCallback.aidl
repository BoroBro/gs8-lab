package com.zhonghong.navi_client;

// Реконструировано из MeterController.apk (ГУ V3.1-20230925).
// ПОРЯДОК МЕТОДОВ МЕНЯТЬ НЕЛЬЗЯ: AIDL присваивает коды транзакций по порядку
// объявления, и они должны совпадать с прошивкой:
//   1 onDestinationInfoCallback   5 onNextSpeedCameraCallback
//   2 onCurrentManeuverCallback   6 onNextSpeedSignCallback
//   3 onNextManeuverCallback      7 onNextLaneInfoCallback
//   4 onNearbySchoolCallback      8 onMapScreenVisibilityChanged
interface INaviStateCallback {
    void onDestinationInfoCallback(String json);
    void onCurrentManeuverCallback(String json);
    void onNextManeuverCallback(String json);
    void onNearbySchoolCallback(String json);
    void onNextSpeedCameraCallback(String json);
    void onNextSpeedSignCallback(int value);
    void onNextLaneInfoCallback(String json);
    void onMapScreenVisibilityChanged(boolean visible);
}
