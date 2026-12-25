package com.rumi.hermesvoice.phone

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rumi.hermesvoice.lab.J96Lab
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** While Hermes restarts or updates, the Phone says so, sends nothing and does not send it later. Loopback only. */
@RunWith(AndroidJUnit4::class)
class J97RestartNoticeLabTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun refusalIsNamedAndNothingIsSent() {
        val name = "${J96Lab.prefix}-notice"
        val app = J96Lab.context
        try {
            val text = exerciseRestartNotice(SharedPreferencesKeyValueStore(app.getSharedPreferences(name, Context.MODE_PRIVATE)))
            assertEquals("Not sent: Hermes is restarting or updating. Say it again in a few minutes", text)
            compose.setContent { MaterialTheme { ActionFailure(text) } }
            val node = compose.onNodeWithTag("action_failure").assertIsDisplayed().fetchSemanticsNode()
            val layouts = mutableListOf<TextLayoutResult>()
            compose.runOnUiThread { node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts) }
            assertFalse(layouts.single().hasVisualOverflow)
            J96Lab.record("notice", JSONObject().put("text", text).put("lines", layouts.single().lineCount))
        } finally {
            app.deleteSharedPreferences(name)
        }
    }
}
