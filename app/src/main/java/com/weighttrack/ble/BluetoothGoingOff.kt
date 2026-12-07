package com.weighttrack.ble

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

/**
 * Whether a broadcast says Bluetooth is on its way off.
 *
 * Switching Bluetooth off in the middle of a weigh-in tells neither the scan nor the connection
 * anything. A connection gets no callback of any kind (seen on Android 16) and a scan simply
 * stops hearing, so the screen sat on "Step on the scale" for good. This broadcast is the only
 * word that arrives. Turning off counts as well as off: the radio is already going by then.
 */
internal fun isBluetoothGoingOff(action: String?, state: Int): Boolean =
    action == BluetoothAdapter.ACTION_STATE_CHANGED &&
        (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF)

/**
 * Calls [then] when Bluetooth starts going off, on the main thread. It can be called twice, once
 * for turning off and once for off, so [then] has to be safe to repeat.
 *
 * The caller unregisters the receiver it gets back when it is finished listening.
 */
internal fun whenBluetoothGoesOff(context: Context, then: () -> Unit): BroadcastReceiver =
    object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (isBluetoothGoingOff(intent.action, state)) then()
        }
    }.also {
        // Exported because the sender is the system's Bluetooth process, not this app.
        ContextCompat.registerReceiver(
            context,
            it,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
    }
