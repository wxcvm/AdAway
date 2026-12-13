package org.adaway.broadcast;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.adaway.helper.PreferenceHelper;

import timber.log.Timber;

/**
 * Starts the web server after boot.
 *
 * <p>Replaces the previous {@link BootReceiver} approach which used
 * {@code goAsync()} and then slept/retried for up to ~55&nbsp;s on a
 * background thread: an async broadcast receiver only gets about
 * 10&nbsp;s before the system considers it an ANR and may kill the
 * process, so on devices with a slow root (magiskd) initialisation the
 * boot start was silently aborted &mdash; the "web server did not start
 * after reboot" reports. WorkManager runs this outside the broadcast
 * deadline with its own retry/backoff, so the start attempt keeps
 * running for as long as root needs to become ready. The native
 * web server is a detached (setsid) process, so once it is running it
 * survives independently of this process and of WorkManager.
 */
public class ServerStartWorker extends Worker {

    /** Unique name used by {@link BootReceiver} when enqueueing. */
    public static final String UNIQUE_WORK = "adblock-server-boot-start";

    public ServerStartWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @Override
    @NonNull
    public Result doWork() {
        Context context = getApplicationContext();
        // One attempt per job. WorkManager provides cancellable backoff;
        // never hold a worker thread in a sleep loop waiting for root.
        BootAttempt.Result result = BootRecovery.attempt(context, this::isStopped);
        if (result == BootAttempt.Result.STOPPED || isStopped()) return Result.retry();
        if (result == BootAttempt.Result.BUSY) return Result.retry();
        if (result == BootAttempt.Result.DISABLED) {
            PreferenceHelper.recordBootEvent(context, PreferenceHelper.getLastBootAction(context),
                    "后台任务", "自动启动已关闭（设置 → 网络服务器）", false);
            return Result.success();
        }
        if (result == BootAttempt.Result.READY) {
            PreferenceHelper.recordBootEvent(context, PreferenceHelper.getLastBootAction(context),
                    "后台任务", "后台任务已确认服务器运行", true);
            LightMode.armIfEnabled(context, "后台任务");
            return Result.success();
        }
        Timber.w("ServerStartWorker: retry after %s", result);
        PreferenceHelper.recordBootEvent(context, PreferenceHelper.getLastBootAction(context),
                "后台任务", result == BootAttempt.Result.WAIT_ROOT
                        ? "root 未就绪，将自动重试" : "服务器尚未就绪，将自动重试", false);
        return Result.retry();
    }
}
