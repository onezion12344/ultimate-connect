package ai.onezion.trackpad;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A single-screen Bluetooth HID mouse. The phone advertises the standard HID
 * device profile; macOS pairs with it from System Settings and reads ordinary
 * relative mouse reports. No daemon, LAN socket, Accessibility service, root
 * or adb is involved.
 */
public final class MainActivity extends Activity implements MouseEngine.Sink {

    private static final int REQ_PERMISSIONS = 10;
    private static final int REQ_DISCOVERABLE = 11;
    private static final String PREFS = "trackpad";
    private static final String KEY_SELECTED = "selected_address";

    /**
     * Boot-compatible relative mouse: 3 buttons, X, Y, wheel. No report ID, so
     * report id 0 is used on the wire. Logical range -127..127 matches the
     * signed byte fields.
     */
    private static final byte[] REPORT_DESCRIPTOR = {
            0x05, 0x01,             // Usage Page (Generic Desktop)
            0x09, 0x02,             // Usage (Mouse)
            (byte) 0xA1, 0x01,      // Collection (Application)
            0x09, 0x01,             //   Usage (Pointer)
            (byte) 0xA1, 0x00,      //   Collection (Physical)
            0x05, 0x09,             //     Usage Page (Button)
            0x19, 0x01,             //     Usage Minimum (1)
            0x29, 0x03,             //     Usage Maximum (3)
            0x15, 0x00,             //     Logical Minimum (0)
            0x25, 0x01,             //     Logical Maximum (1)
            (byte) 0x95, 0x03,      //     Report Count (3)
            0x75, 0x01,             //     Report Size (1)
            (byte) 0x81, 0x02,      //     Input (Data,Var,Abs)
            (byte) 0x95, 0x01,      //     Report Count (1)
            0x75, 0x05,             //     Report Size (5)
            (byte) 0x81, 0x03,      //     Input (Const,Var,Abs) padding
            0x05, 0x01,             //     Usage Page (Generic Desktop)
            0x09, 0x30,             //     Usage (X)
            0x09, 0x31,             //     Usage (Y)
            0x09, 0x38,             //     Usage (Wheel)
            0x15, (byte) 0x81,      //     Logical Minimum (-127)
            0x25, 0x7F,             //     Logical Maximum (127)
            0x75, 0x08,             //     Report Size (8)
            (byte) 0x95, 0x03,      //     Report Count (3)
            (byte) 0x81, 0x06,      //     Input (Data,Var,Rel)
            (byte) 0xC0,            //   End Collection
            (byte) 0xC0             // End Collection
    };

    private final MouseEngine engine = new MouseEngine(this);

    private BluetoothAdapter adapter;
    private BluetoothHidDevice hid;
    private BluetoothDevice connected;
    private boolean registered;
    private boolean registering;
    private int registerAttempts;
    private int generation;
    private boolean active;

    private SharedPreferences prefs;
    private String selectedAddress;

    private TextView statusView;
    private TextView hostView;
    private TrackpadView pad;
    private final byte[] reportBuf = new byte[4];

    /** One callback per registration; a stale callback can never touch new state. */
    private BluetoothHidDevice.Callback newCallback(final int gen) {
        return new BluetoothHidDevice.Callback() {
        @Override
        public void onAppStatusChanged(BluetoothDevice pluggedDevice, boolean isRegistered) {
            runOnUiThread(() -> {
                if (!active || gen != generation) return;
                registering = false;
                registered = isRegistered;
                if (isRegistered) {
                    status("已注册 · 等待 Mac 连接", Color.parseColor("#8FB9FF"));
                    connectSelected();
                } else {
                    status("HID 注册已断开", Color.parseColor("#FF9A8A"));
                }
            });
        }

        @Override
        public void onConnectionStateChanged(BluetoothDevice device, int state) {
            runOnUiThread(() -> {
                if (!active || gen != generation || device == null) return;
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    connected = device;
                    // A host initiated this connection; show and remember it.
                    selectedAddress = device.getAddress();
                    prefs.edit().putString(KEY_SELECTED, selectedAddress).apply();
                    status("已连接", Color.parseColor("#7FE0A6"));
                    updateHost();
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    if (connected != null
                            && device.getAddress().equals(connected.getAddress())) {
                        connected = null;
                    }
                    status(registered ? "已注册 · 未连接" : "未连接",
                            Color.parseColor("#C9CED8"));
                    updateHost();
                }
            });
        }
        };
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        selectedAddress = prefs.getString(KEY_SELECTED, null);

        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null) {
            Toast.makeText(this, "此设备没有蓝牙适配器", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        setContentView(buildUi());
        updateHost();
        status("准备中", Color.parseColor("#C9CED8"));
    }

    private View buildUi() {
        int gap = (int) dp(18);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0F1115"));
        root.setPadding(gap, gap, gap, gap);

        TextView title = new TextView(this);
        title.setText("Zion Trackpad");
        title.setTextColor(Color.parseColor("#F3F4F6"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        statusView.setPadding(0, (int) dp(10), 0, 0);
        root.addView(statusView);

        hostView = new TextView(this);
        hostView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hostView.setTextColor(Color.parseColor("#8A919E"));
        hostView.setPadding(0, (int) dp(4), 0, (int) dp(12));
        root.addView(hostView);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(actionButton("选择已配对设备", this::showDevices),
                new LinearLayout.LayoutParams(0, (int) dp(44), 1f));
        row1.addView(spacer(8));
        row1.addView(actionButton("让 Mac 搜索", this::makeDiscoverable),
                new LinearLayout.LayoutParams(0, (int) dp(44), 1f));
        root.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setPadding(0, (int) dp(8), 0, (int) dp(12));
        row2.addView(actionButton("断开连接", this::disconnectNow),
                new LinearLayout.LayoutParams(0, (int) dp(44), 1f));
        root.addView(row2);

        pad = new TrackpadView(this, engine);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        lp.topMargin = (int) dp(4);
        root.addView(pad, lp);

        TextView note = new TextView(this);
        note.setText("保持本页在前台才会发送手势；离开页面会自动断开。");
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        note.setTextColor(Color.parseColor("#6C7380"));
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, (int) dp(10), 0, 0);
        root.addView(note);

        return root;
    }

    private View spacer(int dp) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams((int) dp(dp), 1));
        return v;
    }

    private TextView actionButton(String label, Runnable action) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextColor(Color.parseColor("#E8EBF0"));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#232833"));
        bg.setCornerRadius(dp(12));
        b.setBackground(bg);
        b.setClickable(true);
        b.setFocusable(true);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    @Override
    protected void onStart() {
        super.onStart();
        active = true;
        if (!hasPermissions()) {
            status("需要附近设备（蓝牙）权限", Color.parseColor("#FFC46B"));
            requestPermissions(new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_ADVERTISE
            }, REQ_PERMISSIONS);
            return;
        }
        startHid();
    }

    @Override
    protected void onStop() {
        active = false;
        generation++;
        engine.cancel();
        report(0, 0, 0, 0);
        BluetoothHidDevice h = hid;
        BluetoothDevice d = connected;
        hid = null;
        connected = null;
        registered = false;
        registering = false;
        if (h != null) {
            try {
                if (d != null) h.disconnect(d);
            } catch (RuntimeException ignored) {
            }
            try {
                h.unregisterApp();
            } catch (RuntimeException ignored) {
            }
            try {
                if (adapter != null) {
                    adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, h);
                }
            } catch (RuntimeException ignored) {
            }
        }
        super.onStop();
    }

    private boolean hasPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSIONS) return;
        if (hasPermissions()) {
            startHid();
        } else {
            status("未授予蓝牙权限，无法使用", Color.parseColor("#FF9A8A"));
        }
    }

    private void startHid() {
        if (!active || hid != null || registering) return;
        final BluetoothAdapter a = adapter;
        if (a == null || !a.isEnabled()) {
            status("请先打开蓝牙", Color.parseColor("#FFC46B"));
            return;
        }
        final int gen = ++generation;
        registering = true;
        registerAttempts = 0;
        status("正在注册 HID 设备…", Color.parseColor("#C9CED8"));
        boolean requested = a.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
            @Override
            public void onServiceConnected(int profile, BluetoothProfile proxy) {
                if (gen != generation || !active) {
                    try {
                        a.closeProfileProxy(profile, proxy);
                    } catch (RuntimeException ignored) {
                    }
                    return;
                }
                if (profile != BluetoothProfile.HID_DEVICE
                        || !(proxy instanceof BluetoothHidDevice)) {
                    registering = false;
                    status("此设备不支持 HID Device", Color.parseColor("#FF9A8A"));
                    return;
                }
                hid = (BluetoothHidDevice) proxy;
                register(gen);
            }

            @Override
            public void onServiceDisconnected(int profile) {
                if (gen != generation) return;
                hid = null;
                registered = false;
                registering = false;
                connected = null;
                status("蓝牙服务已断开", Color.parseColor("#FF9A8A"));
            }
        }, BluetoothProfile.HID_DEVICE);
        if (!requested) {
            registering = false;
            status("无法连接蓝牙 HID 服务", Color.parseColor("#FF9A8A"));
        }
    }

    private void register(int gen) {
        BluetoothHidDevice h = hid;
        if (h == null) {
            registering = false;
            return;
        }
        registering = true;
        BluetoothHidDeviceAppSdpSettings sdp = new BluetoothHidDeviceAppSdpSettings(
                "Zion Trackpad",
                "Relative mouse trackpad",
                "OneZion",
                BluetoothHidDevice.SUBCLASS1_MOUSE,
                REPORT_DESCRIPTOR);
        boolean ok;
        try {
            ok = h.registerApp(sdp, null, null, getMainExecutor(), newCallback(gen));
        } catch (RuntimeException e) {
            ok = false;
        }
        if (!ok) {
            registering = false;
            // A previous unregister can still be settling; retry a few times.
            if (++registerAttempts < 3) {
                status("注册未完成，正在重试…", Color.parseColor("#FFC46B"));
                getWindow().getDecorView().postDelayed(() -> {
                    if (gen == generation && active) startHidRetry(gen);
                }, 400);
            } else {
                status("无法注册 HID 设备，请重开本页", Color.parseColor("#FF9A8A"));
            }
        }
    }

    private void startHidRetry(int gen) {
        if (gen != generation || !active || registered || hid == null) return;
        register(gen);
    }

    /** Connect only the host the user chose (or the host that connected to us). */
    private void connectSelected() {
        BluetoothHidDevice h = hid;
        String addr = selectedAddress;
        if (h == null || !registered || addr == null) return;
        try {
            BluetoothDevice d = adapter.getRemoteDevice(addr);
            if (d.getBondState() != BluetoothDevice.BOND_BONDED) return;
            if (h.connect(d)) {
                status("正在连接 " + nameOf(d) + "…", Color.parseColor("#C9CED8"));
            } else {
                status("已注册 · 未连接（可点“选择已配对设备”重试）", Color.parseColor("#C9CED8"));
            }
        } catch (IllegalArgumentException ignored) {
        } catch (RuntimeException ignored) {
        }
    }

    private String nameOf(BluetoothDevice d) {
        String n;
        try {
            n = d.getName();
        } catch (SecurityException e) {
            n = null;
        }
        if (n == null || n.isEmpty()) n = "未命名设备";
        return n;
    }

    private void showDevices() {
        if (!hasPermissions()) {
            status("需要蓝牙权限", Color.parseColor("#FFC46B"));
            requestPermissions(new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_ADVERTISE
            }, REQ_PERMISSIONS);
            return;
        }
        Set<BluetoothDevice> bonded;
        try {
            bonded = adapter.getBondedDevices();
        } catch (SecurityException e) {
            status("缺少蓝牙权限", Color.parseColor("#FF9A8A"));
            return;
        }
        if (bonded == null || bonded.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("没有已配对的设备")
                    .setMessage("请在 Mac 上打开“系统设置 → 蓝牙”，先与本机配对。\n"
                            + "可点“让 Mac 搜索”让本机进入可发现状态。")
                    .setPositiveButton("好", null)
                    .show();
            return;
        }
        List<BluetoothDevice> list = new ArrayList<>(bonded);
        String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            BluetoothDevice d = list.get(i);
            labels[i] = nameOf(d) + "\n" + d.getAddress();
        }
        new AlertDialog.Builder(this)
                .setTitle("选择要控制的 Mac")
                .setItems(labels, (dialog, which) -> select(list.get(which)))
                .setNegativeButton("取消", null)
                .show();
    }

    /** Explicit user selection is the only way a host becomes the target. */
    private void select(BluetoothDevice device) {
        selectedAddress = device.getAddress();
        prefs.edit().putString(KEY_SELECTED, selectedAddress).apply();
        updateHost();
        BluetoothHidDevice h = hid;
        if (h == null) {
            status("HID 尚未就绪", Color.parseColor("#FFC46B"));
            return;
        }
        if (connected != null && !connected.getAddress().equals(selectedAddress)) {
            try {
                h.disconnect(connected);
            } catch (RuntimeException ignored) {
            }
        }
        if (!registered) {
            status("正在注册，随后连接 " + nameOf(device), Color.parseColor("#C9CED8"));
            return;
        }
        try {
            if (h.connect(device)) {
                status("正在连接 " + nameOf(device) + "…", Color.parseColor("#C9CED8"));
            } else {
                status("连接请求被拒绝", Color.parseColor("#FF9A8A"));
            }
        } catch (RuntimeException e) {
            status("连接失败：" + e.getClass().getSimpleName(), Color.parseColor("#FF9A8A"));
        }
    }

    private void makeDiscoverable() {
        if (!hasPermissions()) {
            status("需要蓝牙权限", Color.parseColor("#FFC46B"));
            requestPermissions(new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_ADVERTISE
            }, REQ_PERMISSIONS);
            return;
        }
        // The stock system dialog is the only public discoverable API left;
        // HID re-registers on return (onStart) before the Mac connects.
        try {
            Intent i = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
            i.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300);
            startActivityForResult(i, REQ_DISCOVERABLE);
        } catch (RuntimeException e) {
            status("无法打开可发现模式", Color.parseColor("#FF9A8A"));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_DISCOVERABLE) {
            if (resultCode > 0) {
                status("可被发现 " + resultCode + " 秒 · 请在 Mac 上配对", Color.parseColor("#8FB9FF"));
            } else {
                status("已取消可发现模式", Color.parseColor("#C9CED8"));
            }
        }
    }

    private void disconnectNow() {
        BluetoothHidDevice h = hid;
        BluetoothDevice d = connected;
        if (h != null && d != null) {
            try {
                h.disconnect(d);
            } catch (RuntimeException ignored) {
            }
        }
        connected = null;
        status(registered ? "已注册 · 未连接" : "未连接", Color.parseColor("#C9CED8"));
        updateHost();
    }

    private void status(String text, int color) {
        if (statusView == null) return;
        statusView.setText(text);
        statusView.setTextColor(color);
    }

    private void updateHost() {
        if (hostView == null) return;
        if (selectedAddress == null) {
            hostView.setText("目标：未选择（点上方按钮选择）");
            return;
        }
        String name = selectedAddress;
        try {
            BluetoothDevice d = adapter.getRemoteDevice(selectedAddress);
            name = nameOf(d) + " · " + selectedAddress;
        } catch (RuntimeException ignored) {
        }
        hostView.setText("目标：" + name);
    }

    @Override
    public void report(int buttons, int dx, int dy, int wheel) {
        BluetoothHidDevice h = hid;
        BluetoothDevice d = connected;
        if (h == null || d == null) return;
        reportBuf[0] = (byte) (buttons & 0x07);
        reportBuf[1] = (byte) clamp(dx);
        reportBuf[2] = (byte) clamp(dy);
        reportBuf[3] = (byte) clamp(wheel);
        try {
            h.sendReport(d, 0, reportBuf);
        } catch (RuntimeException ignored) {
        }
    }

    private static int clamp(int v) {
        if (v > 127) return 127;
        if (v < -127) return -127;
        return v;
    }

    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }
}
