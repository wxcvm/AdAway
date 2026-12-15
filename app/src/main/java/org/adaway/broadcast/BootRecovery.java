package org.adaway.broadcast;

import android.content.Context;

import org.adaway.helper.PreferenceHelper;
import org.adaway.model.root.ShellUtils;
import org.adaway.util.WebServerUtils;

import java.util.function.BooleanSupplier;

import timber.log.Timber;

/** Background threads only. Never perform shell or socket I/O in a receiver. */
final class BootRecovery {
    private static final BootAttempt ATTEMPT = new BootAttempt();

    private BootRecovery() { }

    static BootAttempt.Result attempt(Context context, BooleanSupplier stopped) {
        try {
            return ATTEMPT.run(() -> stopped.getAsBoolean() || Thread.currentThread().isInterrupted(),
                    () -> PreferenceHelper.getWebServerEnabled(context),
                    ShellUtils::isRootAvailable,
                    () -> WebServerUtils.ensureCurrentWebServer(context));
        } catch (RuntimeException failure) {
            Timber.w(failure, "Boot reconciliation failed; will retry");
            return BootAttempt.Result.RETRY;
        }
    }
}
