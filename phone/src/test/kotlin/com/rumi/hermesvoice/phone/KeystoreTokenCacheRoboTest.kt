package com.rumi.hermesvoice.phone

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.rumi.hermesvoice.core.auth.HermesBearerSession
import java.security.KeyStore
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KeystoreTokenCacheRoboTest {
    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var store: KeystoreTokenStore
    private var authorityChanges = 0
    private val original = HermesBearerSession("fake-access-one", "fake-refresh-one", 123L, "basic", "tester")
    private val refreshed = original.copy(accessToken = "fake-access-two", refreshToken = "fake-refresh-two")
    private val blobKey = "bearer_session_v1"

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        context = RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences(KeystoreTokenStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        assertTrue(prefs.edit().clear().commit())
        store = KeystoreTokenStore(context) { authorityChanges++ }
    }

    private fun keyReads() = FakeAndroidKeyStore.keyReadsOnThisThread()

    @Test fun unchangedBlobIsDecryptedOnceAcrossBothLoadPaths() {
        store.saveLogin(original)
        val cold = KeystoreTokenStore(context)
        val before = keyReads()
        assertEquals(original, cold.loadReadOnly())
        assertEquals(before + 1, keyReads())
        repeat(5) {
            assertEquals(original, cold.load())
            assertEquals(original, cold.loadReadOnly())
        }
        assertEquals(before + 1, keyReads())
        val blob = requireNotNull(prefs.getString(blobKey, null))
        assertFalse(blob.contains(original.accessToken))
        assertFalse(blob.contains(original.refreshToken))
    }

    @Test fun refreshAndExplicitLoginReplaceCacheWithExactNewBlobAndPreserveGenerationRules() {
        store.saveLogin(original)
        val epoch = store.displayGeneration()
        assertEquals(original, store.load())
        val changes = authorityChanges
        store.save(refreshed)
        assertEquals(epoch, store.displayGeneration())
        assertEquals(changes, authorityChanges)
        val before = keyReads()
        assertEquals(refreshed, store.load())
        assertEquals(before + 1, keyReads())
        assertEquals(refreshed, store.loadReadOnly())
        assertEquals(before + 1, keyReads())
        store.saveLogin(original)
        assertNotEquals(epoch, store.displayGeneration())
        assertEquals(changes + 1, authorityChanges)
        assertEquals(original, store.loadReadOnly())
        // A second store updates the same preferences without touching this instance's cache.
        KeystoreTokenStore(context).save(refreshed)
        assertEquals(refreshed, store.load())
    }

    @Test fun clearDropsCacheAndRotatesDisplayAuthority() {
        store.saveLogin(original)
        assertEquals(original, store.load())
        val epoch = store.displayGeneration()
        val changes = authorityChanges
        store.clear()
        assertEquals(changes + 1, authorityChanges)
        assertNotEquals(epoch, store.displayGeneration())
        assertNull(prefs.getString(blobKey, null))
        val before = keyReads()
        assertNull(store.load())
        assertNull(store.loadReadOnly())
        assertEquals(before, keyReads())
    }

    @Test fun changedCorruptBlobFailsClosedAndReadOnlyDoesNotRepair() {
        store.saveLogin(original)
        assertEquals(original, store.load())
        val changes = authorityChanges
        val epoch = store.displayGeneration()
        assertTrue(prefs.edit().putString(blobKey, "AAAA").commit())
        assertNull(store.loadReadOnly())
        assertEquals("AAAA", prefs.getString(blobKey, null))
        assertEquals(changes, authorityChanges)
        assertEquals(epoch, store.displayGeneration())
        assertNull(store.load())
        assertNull(prefs.getString(blobKey, null))
        assertEquals(changes + 1, authorityChanges)
        assertNull(store.loadReadOnly())
    }

    @Test fun firstReadWithoutKeyDoesNotCreateKeyInReadOnlyPath() {
        store.saveLogin(original)
        assertEquals(original, store.load())
        val alias = "hermes_voice_bearer_v1"
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyStore.deleteEntry(alias)
        // A key deletion alone is invisible to the warm exact-blob cache.
        assertEquals(original, store.loadReadOnly())
        val cold = KeystoreTokenStore(context) { authorityChanges++ }
        val changes = authorityChanges
        assertNull(cold.loadReadOnly())
        assertFalse(keyStore.containsAlias(alias))
        assertNotNull(prefs.getString(blobKey, null))
        assertEquals(changes, authorityChanges)
        assertNull(cold.load())
        assertNull(prefs.getString(blobKey, null))
        assertEquals(changes + 1, authorityChanges)
        assertNull(store.load()) // removal by the cold store also invalidates the warm cache
    }
}
