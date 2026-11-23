package com.automate.engine

import android.app.Activity
import android.os.Bundle
import android.view.Window
import android.view.WindowManager

/**
 * Invisible activity whose only job is to wake the screen and clear a non-secure
 * keyguard, then get out of the way.
 *
 * When the screen is off and keyguard is present, this activity carries the platform
 * flags to wake and clear non-secure keyguards and finishes immediately without drawing anything.
 *
 * A PIN or pattern lockscreen cannot be dismissed programmatically; that is intentional
 * on Android and no workaround is attempted.
 */
class WakeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        window.addFlags(
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        )
        requestWindowFeature(Window.FEATURE_NO_TITLE)

        // No content view: this Activity must never be seen.
        finish()
        overridePendingTransition(0, 0)
    }
}
