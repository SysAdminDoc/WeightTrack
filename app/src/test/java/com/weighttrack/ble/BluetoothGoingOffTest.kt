package com.weighttrack.ble

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.weighttrack.diagnostics.RuntimeLog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File

/**
 * Bluetooth switched off in the middle of a weigh-in.
 *
 * On a real phone (an S22 on Android 16) the connection gets no callback of any kind and the scan
 * stops without a word, so the screen sat on "Step on the scale" until somebody left it. These
 * run the real scan and connection, with Robolectric standing in for the radio.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class BluetoothGoingOffTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val log = RuntimeLog(File(context.cacheDir, "log.txt"))
    private val scale = ScaleDevice("AA:BB:CC:DD:EE:FF", "Weigh", ScaleKind.STANDARD_SERVICE)

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
        )
        shadowOf(context.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
    }

    /** What the system's Bluetooth process sends as the radio changes state. */
    private fun bluetoothNow(state: Int) {
        context.sendBroadcast(
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(BluetoothAdapter.EXTRA_STATE, state),
        )
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `turning off and off both count, and nothing else does`() {
        val changed = BluetoothAdapter.ACTION_STATE_CHANGED

        assertThat(isBluetoothGoingOff(changed, BluetoothAdapter.STATE_TURNING_OFF)).isTrue()
        assertThat(isBluetoothGoingOff(changed, BluetoothAdapter.STATE_OFF)).isTrue()
        assertThat(isBluetoothGoingOff(changed, BluetoothAdapter.STATE_TURNING_ON)).isFalse()
        assertThat(isBluetoothGoingOff(changed, BluetoothAdapter.STATE_ON)).isFalse()
        assertThat(isBluetoothGoingOff(changed, BluetoothAdapter.ERROR)).isFalse()
        assertThat(isBluetoothGoingOff(null, BluetoothAdapter.STATE_OFF)).isFalse()
        assertThat(
            isBluetoothGoingOff(
                "android.bluetooth.device.action.ACL_DISCONNECTED",
                BluetoothAdapter.STATE_OFF,
            ),
        ).isFalse()
    }

    @Test
    fun `a connection waiting on the scale ends when Bluetooth goes off`() = runTest {
        val events = mutableListOf<ScaleConnectionEvent>()
        val listening = launch(UnconfinedTestDispatcher(testScheduler)) {
            BluetoothScaleConnection(context, log).connect(scale).toList(events)
        }
        runCurrent()
        // Asked for and not answered, which is where a scale nobody has stepped on yet sits.
        assertThat(listening.isActive).isTrue()

        bluetoothNow(BluetoothAdapter.STATE_TURNING_OFF)
        bluetoothNow(BluetoothAdapter.STATE_OFF)
        runCurrent()

        assertThat(events).containsExactly(ScaleConnectionEvent.Failed(ScaleProblem.BLUETOOTH_OFF))
        assertThat(listening.isCompleted).isTrue()
    }

    @Test
    fun `a search ends when Bluetooth goes off`() = runTest {
        val events = mutableListOf<ScaleScanEvent>()
        val searching = launch(UnconfinedTestDispatcher(testScheduler)) {
            BluetoothScaleScanner(context, log).scan().toList(events)
        }
        runCurrent()
        assertThat(searching.isActive).isTrue()

        bluetoothNow(BluetoothAdapter.STATE_TURNING_OFF)
        runCurrent()

        assertThat(events).containsExactly(ScaleScanEvent.Failed(ScaleProblem.BLUETOOTH_OFF))
        assertThat(searching.isCompleted).isTrue()
    }

    @Test
    fun `Bluetooth coming on leaves a connection alone`() = runTest {
        val events = mutableListOf<ScaleConnectionEvent>()
        val listening = launch(UnconfinedTestDispatcher(testScheduler)) {
            BluetoothScaleConnection(context, log).connect(scale).toList(events)
        }
        runCurrent()

        bluetoothNow(BluetoothAdapter.STATE_TURNING_ON)
        bluetoothNow(BluetoothAdapter.STATE_ON)
        runCurrent()

        assertThat(events).isEmpty()
        assertThat(listening.isActive).isTrue()
        listening.cancel()
    }
}
