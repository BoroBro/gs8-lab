package com.gs8.lab;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** После загрузки ГУ запускает лог камеры, если он был включён в лабе (только чтение). */
public class CamLogBoot extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        if (CamLogService.isEnabled(c)) CamLogService.startIt(c);
    }
}
