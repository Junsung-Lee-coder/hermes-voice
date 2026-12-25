package com.rumi.hermesvoice.lab

import android.app.Application
import android.os.Bundle
import androidx.test.runner.AndroidJUnitRunner

/** The offline lab needs the attached PhoneApp or WatchApp without its polling, sync or audio jobs. */
class HvTestRunner : AndroidJUnitRunner() {
    private var offlineLab = false

    override fun onCreate(arguments: Bundle?) {
        // Android calls this before callApplicationOnCreate. Capture the string from am instrument -e
        // before AndroidJUnitRunner starts its instrumentation thread.
        offlineLab = arguments?.getString("hv_offline_lab") == "true"
        super.onCreate(arguments)
    }

    override fun callApplicationOnCreate(app: Application) {
        if (!offlineLab) super.callApplicationOnCreate(app)
    }
}
