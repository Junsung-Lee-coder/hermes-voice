package com.rumi.hermesvoice.phone

import android.content.Context
import com.rumi.hermesvoice.core.settings.AppSettings
import org.json.JSONObject
import org.junit.Assert.assertTrue

/** Wait for the production settings store's pending apply() writes before the lab proceeds. */
internal fun flushPhoneLabSettings(
    context: Context,
    phase: String,
    report: JSONObject? = null,
    preferencesName: String = AppSettings.PREFERENCES_NAME
) {
    val durable = context.applicationContext.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
        .edit().commit()
    val field = "settings_durable_$phase"
    report?.put(field, durable)
    if (!durable) report?.put("failure_code", field)
    assertTrue("Phone settings commit failed ($preferencesName, $phase)", durable)
}
