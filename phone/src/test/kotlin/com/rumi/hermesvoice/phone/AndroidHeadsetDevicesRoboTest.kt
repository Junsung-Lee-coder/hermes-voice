package com.rumi.hermesvoice.phone

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import com.google.android.gms.tasks.OnCompleteListener
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.NodeClient
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.InMemoryKeyValueStore
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.headset.MicChoice
import com.rumi.hermesvoice.core.headset.OutputKey
import com.rumi.hermesvoice.core.headset.OutputKind
import com.rumi.hermesvoice.core.settings.AppSettings
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidHeadsetDevicesRoboTest {
    private val audio = mockk<AudioManager>()
    private val bluetooth = mockk<BluetoothManager>()
    private val adapter = mockk<BluetoothAdapter>()
    private val nodes = mockk<Task<List<Node>>>()
    private val nodeListeners = LinkedBlockingQueue<OnCompleteListener<List<Node>>>()
    private var bluetoothServiceRequests = 0
    private lateinit var context: Context

    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = when (name) {
                Context.AUDIO_SERVICE -> audio
                Context.BLUETOOTH_SERVICE -> {
                    bluetoothServiceRequests++
                    bluetooth
                }
                else -> super.getSystemService(name)
            }
        }
        every { bluetooth.adapter } returns adapter
        every { adapter.getRemoteDevice(any<String>()) } throws SecurityException()
        val nodeClient = mockk<NodeClient>()
        every { nodeClient.connectedNodes } returns nodes
        every { nodes.addOnCompleteListener(any<java.util.concurrent.Executor>(), any()) } answers {
            nodeListeners.add(secondArg())
            nodes
        }
        mockkStatic(Wearable::class)
        every { Wearable.getNodeClient(any<Context>()) } returns nodeClient
    }

    @After fun cleanup() {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 34)
        unmockkAll()
    }

    private fun endpoint(id: Int, type: Int, address: String, name: String): AudioDeviceInfo = mockk {
        every { this@mockk.id } returns id
        every { this@mockk.type } returns type
        every { this@mockk.address } returns address
        every { productName } returns name
    }

    private fun finishNodes(vararg names: String) {
        val listener = checkNotNull(nodeListeners.poll(5, TimeUnit.SECONDS)) {
            "background Wear node request registered"
        }
        every { nodes.isSuccessful } returns true
        every { nodes.result } returns names.map { name -> mockk<Node> { every { displayName } returns name } }
        listener.onComplete(nodes)
    }

    private fun bluetoothClass(address: String, code: Int) {
        val remote = mockk<BluetoothDevice>()
        val reported = mockk<BluetoothClass>()
        every { reported.deviceClass } returns code
        every { remote.bluetoothClass } returns reported
        every { adapter.getRemoteDevice(address) } returns remote
    }

    @Test fun theReportedClassTellsASpeakerFromEarphones() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val devices = AndroidHeadsetDevices(context)
        val expected = mapOf(BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER to true, BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO to true,
            BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO to true, BluetoothClass.Device.AUDIO_VIDEO_VIDEO_DISPLAY_AND_LOUDSPEAKER to true,
            BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES to false, BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET to false,
            BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO to false, BluetoothClass.Device.AUDIO_VIDEO_UNCATEGORIZED to false)
        expected.entries.forEachIndexed { index, (code, speaker) ->
            val address = "11:22:33:44:55:0$index"
            bluetoothClass(address, code)
            assertEquals("class $code", speaker, devices.isSpeaker(OutputKey(OutputKind.BLUETOOTH, address, "A")))
        }
        assertFalse("a masked address has no class", devices.isSpeaker(OutputKey(OutputKind.BLUETOOTH, "XX:XX:XX:XX:55:00", "A")))
    }

    @Test fun noBluetoothConnectPermissionNeverOpensAProfileProxy() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val platform = AndroidOutputPicker(context)
        val handle = platform.watchA2dp { fail("no binding") }
        assertTrue(platform.connectedA2dp().isEmpty())
        handle.close()
        assertEquals(0, bluetoothServiceRequests)
        verify(exactly = 0) { adapter.getProfileProxy(any(), any(), any()) }
    }

    @Test fun theSettingsProfileReleasesOnDisposeAndAlsoOnLateServiceConnection() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val listener = slot<BluetoothProfile.ServiceListener>()
        every { adapter.getProfileProxy(any(), capture(listener), BluetoothProfile.A2DP) } returns true
        every { adapter.closeProfileProxy(BluetoothProfile.A2DP, any()) } returns Unit
        val remote = mockk<BluetoothDevice>()
        every { remote.address } returns "11:22:33:44:55:66"
        every { remote.name } returns "Buds"
        val profile = mockk<BluetoothProfile>()
        every { profile.connectedDevices } returns mutableListOf(remote)
        val platform = AndroidOutputPicker(context)
        var updates = 0
        val handle = platform.watchA2dp { updates++ }
        listener.captured.onServiceConnected(BluetoothProfile.A2DP, profile)
        assertEquals("Buds", platform.connectedA2dp().single().name)
        assertEquals("11:22:33:44:55:66", platform.connectedA2dp().single().address)
        fun broadcast() {
            context.sendBroadcast(Intent(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED))
            shadowOf(android.os.Looper.getMainLooper()).idle()
        }
        broadcast()
        assertEquals(2, updates)
        handle.close()
        broadcast()
        assertEquals(2, updates)
        assertTrue(platform.connectedA2dp().isEmpty())
        verify(exactly = 1) { adapter.closeProfileProxy(BluetoothProfile.A2DP, profile) }

        platform.watchA2dp { updates++ }.close()
        listener.captured.onServiceConnected(BluetoothProfile.A2DP, profile)
        verify(exactly = 2) { adapter.closeProfileProxy(BluetoothProfile.A2DP, profile) }
        assertEquals(2, updates)
        assertTrue(platform.connectedA2dp().isEmpty())
    }

    @Test fun knownCarProfilesDoNotPublishPrivateAudio() = runBlocking {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val address = "12:34:56:78:9A:BC"
        val a2dp = endpoint(3, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, address, "sensitive")
        val sco = endpoint(4, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, address, "sensitive")
        val mic = endpoint(5, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, address, "sensitive")
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(a2dp, sco)
        every { audio.getDevices(AudioManager.GET_DEVICES_INPUTS) } returns arrayOf(mic)
        every { audio.registerAudioDeviceCallback(any(), any()) } just Runs
        every { audio.unregisterAudioDeviceCallback(any()) } just Runs
        for ((code, kind) in listOf(BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO to "car_audio",
                BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE to "handsfree")) {
            bluetoothClass(address, code)
            val devices = AndroidHeadsetDevices(context)
            val settings = AppSettings(InMemoryKeyValueStore()).apply { useHeadset = true }
            val policy = HeadsetPolicy({ settings.useHeadset }, devices)
            val published = mutableListOf<Boolean>()
            val states = mutableListOf<Boolean>()
            val hub = PrivateAudioHub(settings, policy, this, { published += it.privateAudio }, { states += it })
            val rows = capturePhoneTrace {
                hub.use {
                    hub.refresh()
                    finishNodes()
                    assertNull(policy.output())
                    assertEquals(MicChoice.Normal, policy.micChoice())
                    assertEquals(2, devices.outputs().size)
                }
            }
            kotlinx.coroutines.yield()
            assertEquals(listOf(false), states)
            assertFalse(settings.watchSettings().privateAudio)
            assertTrue(published.isEmpty())
            val decision = rows.single { it.getString("ev") == "headset_classified" }
            assertEquals(kind, decision.getString("class"))
            assertEquals(3, decision.getInt("count"))
            assertFalse(decision.getBoolean("headset"))
            assertFalse(rows.toString().contains(address) || rows.toString().contains("sensitive"))
        }
    }

    @Test fun wearableHeadsetsAndHeadphonesRemainEligibleAlongsideACar() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val car = "12:34:56:78:9A:BC"
        val buds = "AB:CD:EF:12:34:56"
        bluetoothClass(car, BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO)
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(
            endpoint(3, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, car, "Audio"),
            endpoint(4, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, buds, "Audio"))
        every { audio.getDevices(AudioManager.GET_DEVICES_INPUTS) } returns arrayOf(
            endpoint(5, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, car, "Audio"),
            endpoint(6, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, buds, "Audio"))
        for (code in listOf(BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET, BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES)) {
            bluetoothClass(buds, code)
            val devices = AndroidHeadsetDevices(context)
            finishNodes()
            val unit = checkNotNull(HeadsetPolicy({ true }, devices).unit())
            assertEquals(4, unit.output.id)
            assertEquals(6, unit.input?.id)
        }
    }

    @Test fun failedLookupAndRevokedPermissionKeepTheTypeFallbackAndTraceUnknown() {
        val app = shadowOf(RuntimeEnvironment.getApplication())
        app.grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val address = "12:34:56:78:9A:BC"
        val output = endpoint(3, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, address, "Car")
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(output)
        every { audio.getDevices(AudioManager.GET_DEVICES_INPUTS) } returns emptyArray()
        val devices = AndroidHeadsetDevices(context)
        finishNodes()
        val policy = HeadsetPolicy({ true }, devices)
        val rows = capturePhoneTrace {
            assertEquals(3, policy.output()?.id) // setup's SecurityException
            bluetoothClass(address, BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE)
            assertNull(policy.output())
            app.denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            assertEquals(3, policy.output()?.id) // a cached class cannot survive permission loss
        }.filter { it.getString("ev") == "headset_classified" }
        assertEquals(listOf("unknown", "handsfree", "unknown"), rows.map { it.getString("class") })
        assertEquals(listOf(true, false, true), rows.map { it.getBoolean("headset") })
    }

    @Test fun wristWatchClassKeepsRawDevicesButExcludesThemFromHeadsetSelection() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val watchAddress = "12:34:56:78:9A:BC"
        val wearable = mockk<BluetoothDevice>()
        val watchClass = mockk<BluetoothClass>()
        every { watchClass.deviceClass } returns BluetoothClass.Device.WEARABLE_WRIST_WATCH
        every { wearable.bluetoothClass } returns watchClass
        every { adapter.getRemoteDevice(watchAddress) } returns wearable
        val watchOutput = endpoint(3, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, watchAddress, "Watch")
        val watchMic = endpoint(4, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, watchAddress, "Watch")
        val earbuds = endpoint(11, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "", "Buds")
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(watchOutput, earbuds)
        every { audio.getDevices(AudioManager.GET_DEVICES_INPUTS) } returns arrayOf(watchMic)
        val devices = AndroidHeadsetDevices(context)
        finishNodes()
        val policy = HeadsetPolicy({ true }, devices)
        assertEquals(listOf(3, 11), devices.outputs().map { it.id })
        assertEquals(listOf(4), devices.inputs().map { it.id })
        assertEquals(11, policy.output()?.id)
        assertTrue(policy.micChoice() is MicChoice.NoHeadsetMic)
    }

    @Test fun cachedNodeNameExcludesAWatchWithAnAnonymousAddressAndDeniedBluetoothPermission() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val watchOutput = endpoint(3, AudioDeviceInfo.TYPE_BLE_HEADSET, "02:00:00:00:00:00", " Galaxy Watch ")
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(watchOutput)
        every { audio.getDevices(AudioManager.GET_DEVICES_INPUTS) } returns emptyArray()
        val devices = AndroidHeadsetDevices(context)
        val policy = HeadsetPolicy({ true }, devices)
        assertEquals(3, policy.output()?.id)
        finishNodes("Galaxy Watch ")
        assertNull(policy.output())
        assertEquals(3, devices.outputs().single().id)
        verify(exactly = 0) { adapter.getRemoteDevice(any<String>()) }
    }

    @Test fun unchangedCarRepublishesAfterPermissionOrClassEvidenceChanges() = runBlocking {
        val app = shadowOf(RuntimeEnvironment.getApplication())
        val address = "12:34:56:78:9A:BC"
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(
            endpoint(3, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, address, "Audio"))
        every { audio.getDevices(AudioManager.GET_DEVICES_INPUTS) } returns emptyArray()
        every { audio.registerAudioDeviceCallback(any(), any()) } just Runs
        every { audio.unregisterAudioDeviceCallback(any()) } just Runs
        for (grant in listOf(false, true)) {
            if (grant) app.denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            else app.grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            val settings = AppSettings(InMemoryKeyValueStore()).apply { useHeadset = true }
            val devices = AndroidHeadsetDevices(context)
            val policy = HeadsetPolicy({ settings.useHeadset }, devices)
            val published = mutableListOf<Boolean>()
            PrivateAudioHub(settings, policy, this, { published += it.privateAudio }, {}).use { hub ->
                hub.refresh()
                finishNodes()
                assertTrue(settings.watchSettings().privateAudio)
                bluetoothClass(address, BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO)
                if (grant) {
                    app.grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
                    hub.refresh() // permission callback
                } else assertNull(policy.output()) // later successful lookup, same endpoint
                shadowOf(android.os.Looper.getMainLooper()).idle()
                kotlinx.coroutines.yield()
                assertFalse(settings.watchSettings().privateAudio)
                assertEquals(listOf(true, false), published)
            }
        }
    }

    @Test fun legacyBluetoothPermissionAllowsCarExclusion() {
        val address = "12:34:56:78:9A:BC"
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.BLUETOOTH)
        bluetoothClass(address, BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE)
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(
            endpoint(3, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, address, "Audio"))
        every { audio.getDevices(AudioManager.GET_DEVICES_INPUTS) } returns emptyArray()
        for (sdk in listOf(29, 30)) {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
            val devices = AndroidHeadsetDevices(context)
            finishNodes()
            assertNull("API $sdk", HeadsetPolicy({ true }, devices).output())
        }
    }

    @Test
    fun legacyAndroidUsesAnExactWearNodeNameWithoutAccessingTheBluetoothAdapter() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.BLUETOOTH)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val watchOutput = endpoint(3, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "12:34:56:78:9A:BC", " Galaxy Watch ")
        val otherOutput = endpoint(4, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "AB:CD:EF:12:34:56", "Galaxy Watch Buds")
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(watchOutput, otherOutput)
        every { audio.getDevices(AudioManager.GET_DEVICES_INPUTS) } returns emptyArray()
        try {
            for (sdk in listOf(29, 30)) {
                ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
                val devices = AndroidHeadsetDevices(context)
                val policy = HeadsetPolicy({ true }, devices)
                assertEquals("API $sdk before Wear node lookup", 3, policy.output()?.id)
                finishNodes("Galaxy Watch")
                assertEquals("API $sdk after Wear node lookup", 4, policy.output()?.id)
                assertEquals("API $sdk Bluetooth service lookups", 0, bluetoothServiceRequests)
                verify { listOf(bluetooth, adapter) wasNot Called }
            }
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 34)
        }
    }
}
