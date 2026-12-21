package com.rumi.hermesvoice.phone

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import com.google.android.gms.tasks.OnCompleteListener
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.NodeClient
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.headset.MicChoice
import io.mockk.*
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

    @Test
    fun legacyAndroidUsesAnExactWearNodeNameWithoutAccessingTheBluetoothAdapter() {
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
