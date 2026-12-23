package io.github.autosimple;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Opens the app when the unit starts or the known phone's Bluetooth connects. */
public final class StartReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String phone = Settings.phone(context);
        // Until the automatic connection has worked once, there is no phone to open for.
        if (phone == null || !Settings.autoOpen(context) || MainActivity.projecting) return;
        String action = intent.getAction();
        if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (device == null || !phone.equals(device.getAddress())) return;
        } else if (!Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            return;
        }
        context.startActivity(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.PHONE_ARRIVED, true));
    }
}
