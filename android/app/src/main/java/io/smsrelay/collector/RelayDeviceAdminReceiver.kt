package io.smsrelay.collector

import android.app.admin.DeviceAdminReceiver

/**
 * Optional device administrator (lock screen only policy).
 * Activated only after explicit user confirmation in Settings.
 */
class RelayDeviceAdminReceiver : DeviceAdminReceiver()
