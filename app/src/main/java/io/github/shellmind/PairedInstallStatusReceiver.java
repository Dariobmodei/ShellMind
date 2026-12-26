package io.github.shellmind;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 接收本应用内 PackageInstaller.Session 覆盖安装回执的非导出显式广播接收器。
 */
public final class PairedInstallStatusReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        if (!PairedSilentInstaller.ACTION_INSTALL_STATUS.equals(intent.getAction())) return;
        PairedSilentInstaller.dispatchSessionBroadcast(context, intent);
    }
}
