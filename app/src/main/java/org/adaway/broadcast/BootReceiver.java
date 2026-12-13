/*
 * Copyright (C) 2011-2012 Dominik Schürmann <dominik@dominikschuermann.de>
 *
 * This file is part of AdAway.
 *
 * AdAway is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * AdAway is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AdAway.  If not, see <http://www.gnu.org/licenses/>.
 *
 */

package org.adaway.broadcast;

import static android.content.Intent.ACTION_BOOT_COMPLETED;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import androidx.work.BackoffPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;

import org.adaway.helper.PreferenceHelper;

import java.util.concurrent.TimeUnit;

import timber.log.Timber;

/**
 * Receives BOOT_COMPLETED (and vendor-specific quick-boot equivalents) and
 * schedules the web server start via {@link ServerStartWorker}.
 *
 * <p>The previous implementation did all the work here with
 * {@code goAsync()} plus a background thread that slept and retried for up
 * to ~55&nbsp;s. Async broadcast receivers only get about 10&nbsp;s before
 * the system flags them as ANR, so on devices where Magisk's root daemon
 * initialises slowly the work was aborted and the web server never started
 * at boot. WorkManager (see {@link ServerStartWorker}) runs outside that
 * deadline with its own retry/backoff, so this receiver only enqueues the
 * job and returns immediately.
 */
public class BootReceiver extends BroadcastReceiver {

    /** Initial delay before the first start attempt (root boot-up time). */
    private static final long INITIAL_DELAY_SECONDS = 10L;

    private static final String MECHANISM = "开机广播";

    private static final java.util.Set<String> BOOT_ACTIONS = new java.util.HashSet<>(java.util.Arrays.asList(
            ACTION_BOOT_COMPLETED,
            /* Delivered right after the first unlock and on every wake: on
               devices where BOOT_COMPLETED waits for the unlock (or is dropped
               by an OEM cleaner) these still arrive and repair the watchdog. */
            "android.intent.action.USER_UNLOCKED",
            "android.intent.action.USER_PRESENT",
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            // The app update replaces the staged executable's library path and
            // force-stops the app: make sure the server is up again afterwards.
            "android.intent.action.MY_PACKAGE_REPLACED"
    ));

    @Override
    public void onReceive(Context context, Intent intent) {
        final String action = intent.getAction();
        if (action == null || !BOOT_ACTIONS.contains(action)) {
            return;
        }
        Timber.d("BootReceiver: %s received.", action);

        if (!PreferenceHelper.getWebServerEnabled(context)) {
            Timber.d("BootReceiver: web server not enabled, skipping.");
            PreferenceHelper.recordBootEvent(context, action,
                    "自动启动已关闭（设置 → 网络服务器）", false);
            return;
        }

        // Return immediately: even the lifecycle lock alone can consume
        // the entire broadcast window. The foreground service starts now;
        // WorkManager remains independent if foreground promotion is refused.
        Context appContext = context.getApplicationContext();
        PreferenceHelper.recordBootEvent(appContext, action, MECHANISM,
                "已收到启动请求，等待服务确认", false);
        ServerBootService.start(appContext);
        // Wakes must not keep postponing a delayed or running fallback.
        enqueueStart(appContext, action, Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                ? ExistingWorkPolicy.REPLACE : ExistingWorkPolicy.KEEP);
        if (PreferenceHelper.getKeepAliveEnabled(appContext)) {
            ServerKeepAliveService.start(appContext);
        }
        ServerWatchdogWorker.ensureScheduled(appContext);
        LightMode.armIfEnabled(appContext, action);
    }

    /**
     * Queue the WorkManager safety net that keeps retrying until root is ready
     * and the server is up. Also used by the settings screen ("重新尝试启动"),
     * which is why it is public and does not need a broadcast.
     *
     * @param context The application context.
     * @param reason The action that triggered the scheduling (diagnostics only).
     */
    public static void scheduleStart(Context context, String reason) {
        enqueueStart(context, reason, ExistingWorkPolicy.REPLACE);
    }

    private static void enqueueStart(Context context, String reason, ExistingWorkPolicy policy) {
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(ServerStartWorker.class)
                .setInitialDelay(INITIAL_DELAY_SECONDS, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.SECONDS)
                .build();
        WorkManager.getInstance(context).enqueueUniqueWork(
                ServerStartWorker.UNIQUE_WORK,
                policy,
                request);
        Timber.d("BootReceiver: web server start scheduled via WorkManager (%s).", reason);
    }

    /**
     * Make sure this receiver is not disabled.
     *
     * <p>Some ROMs and "cleaner" tools disable the component outright; from then
     * on no boot broadcast is delivered again and nothing in the app would ever
     * re-enable it, so "start at boot" stays broken forever. Called whenever the
     * server is enabled and whenever the user asks for a retry.</p>
     *
     * @param context The application context.
     * @return {@code true} when the component is enabled afterwards.
     */
    public static boolean ensureEnabled(Context context) {
        try {
            android.content.ComponentName component = new android.content.ComponentName(
                    context, BootReceiver.class);
            int state = context.getPackageManager().getComponentEnabledSetting(component);
            if (state == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                context.getPackageManager().setComponentEnabledSetting(
                        component,
                        android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        android.content.pm.PackageManager.DONT_KILL_APP);
                Timber.i("BootReceiver: component was disabled - re-enabled");
                return true;
            }
            return state != android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        } catch (Throwable throwable) {
            Timber.w(throwable, "BootReceiver: could not check/enable the component");
            return false;
        }
    }
}
