package com.local.tvlauncher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

import org.json.JSONObject;

/**
 * Результат установки через PackageInstaller (Android 5+): система просит
 * подтверждение — открываем её окно; при ошибке показываем причину.
 */
public class InstallReceiver extends BroadcastReceiver {
    @Override
    @SuppressWarnings("deprecation")
    public void onReceive(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    context.startActivity(confirm);
                } catch (RuntimeException e) {
                    toast("Не удалось открыть окно установки", e.getMessage());
                }
            }
            return;
        }
        if (status != PackageInstaller.STATUS_SUCCESS && status != PackageInstaller.STATUS_FAILURE_ABORTED) {
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            toast("Приложение не установлено", msg == null ? "" : msg);
        }
    }

    private static void toast(String text, String detail) {
        try {
            Bridge.post("toast", new JSONObject().put("text", text).put("detail", detail == null ? "" : detail));
        } catch (Exception ignored) {
            // уведомление не обязательно
        }
    }
}
