package me.rerere.rikkahub.e2e

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.test.runner.AndroidJUnitRunner

/** Select the seven-phase script, never a substitute application or repository. */
class OriginalHistoryRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application {
        check(Build.HARDWARE.startsWith("ranchu") && context.packageName == "me.rerere.rikkahub.debug")
        return super.newApplication(cl, className, context)
    }
}
