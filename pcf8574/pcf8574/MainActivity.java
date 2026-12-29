package com.example.a1229a;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    // Logcat 篩選 Tag
    private static final String TAG = "CP2112_PCF8574";

    private static final int CP2112_VENDOR_ID = 0x10C4;
    private static final int CP2112_PRODUCT_ID = 0xEA90;

    // 一般 7-bit I2C 可用位址範圍
    private static final int I2C_ADDRESS_MIN = 0x08;
    private static final int I2C_ADDRESS_MAX = 0x77;

    private UsbManager usbManager;

    private EditText etAddress;
    private EditText etData;
    private TextView tvStatus;

    /*
     * 所有 USB / I2C 動作都在這個單一執行緒依序執行，
     * 避免快速連按時 CP2112 封包互相干擾。
     * cp2112Device / pcf8574 只能在此執行緒存取。
     */
    private final ExecutorService i2cExecutor = Executors.newSingleThreadExecutor();

    private Cp2112Device cp2112Device;
    private PCF8574 pcf8574;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.enableEdgeToEdge(getWindow());
        setContentView(R.layout.activity_main);
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);

        etAddress = findViewById(R.id.editTextText);
        etData = findViewById(R.id.editTextText2);
        tvStatus = findViewById(R.id.tvStatus);
    }

    // ============================================================
    // Init Button (XML: android:onClick="btn_init")
    // ============================================================

    public void btn_init(View v) {
        Integer address = parseHex(etAddress, I2C_ADDRESS_MIN, I2C_ADDRESS_MAX);

        if (address == null) {
            showStatus(String.format("錯誤: I2C 位址無效\n請輸入 16 進位 %02X ~ %02X",
                    I2C_ADDRESS_MIN, I2C_ADDRESS_MAX));
            return;
        }

        showStatus("初始化中...");
        i2cExecutor.execute(() -> initDevice(address));
    }

    private void initDevice(int address) {
        closeDevice();

        UsbDevice usbDevice = findCp2112Device();

        if (usbDevice == null) {
            showStatus("錯誤: 未找到 CP2112 裝置");
            return;
        }

        if (!usbManager.hasPermission(usbDevice)) {
            requestUsbPermission(usbDevice);
            showStatus("請允許 USB 權限後，再按一次 Init");
            return;
        }

        try {
            cp2112Device = new Cp2112Device(usbManager, usbDevice, this::log);

            if (!cp2112Device.open()) {
                showStatus("錯誤: CP2112 初始化失敗");
                closeDevice();
                return;
            }

            PCF8574 device = new PCF8574(
                    new hal_i2c(cp2112Device, this::log), address, this::log);

            if (!device.init()) {
                showStatus(String.format("錯誤: PCF8574 (0x%02X) 沒有回應\n請檢查接線與位址\n%s",
                        address, device.getLastError()));
                closeDevice();
                return;
            }

            pcf8574 = device;
            showStatus(String.format("初始化完成\n位址: 0x%02X\n已寫入 0x%02X (LED 全滅)",
                    address, PCF8574.ALL_OFF));
        } catch (Exception e) {
            Log.e(TAG, "init", e);
            showStatus("初始化異常: " + e.getMessage());
            closeDevice();
        }
    }

    // ============================================================
    // Write Button (XML: android:onClick="btn_write")
    // 輸入值就是實際送出的 byte (0 = 亮, 1 = 滅)
    // ============================================================

    public void btn_write(View v) {
        Integer value = parseHex(etData, 0x00, 0xFF);

        if (value == null) {
            showStatus("錯誤: 資料無效\n請輸入 16 進位 00 ~ FF");
            return;
        }

        i2cExecutor.execute(() -> writeDevice(value));
    }

    private void writeDevice(int value) {
        if (pcf8574 == null) {
            showStatus("錯誤: 尚未初始化，請先按 Init");
            return;
        }

        try {
            if (pcf8574.write(value)) {
                showStatus(String.format("寫入成功\n位址: 0x%02X\n資料: 0x%02X\n亮: %s",
                        pcf8574.getAddress(), value, describeLitLeds(value)));
            } else {
                showStatus("寫入失敗\n" + pcf8574.getLastError());
            }
        } catch (Exception e) {
            Log.e(TAG, "write", e);
            showStatus("寫入異常: " + e.getMessage());
        }
    }

    /** 列出會亮的 LED (低態點亮: bit = 0 亮) */
    private static String describeLitLeds(int value) {
        StringBuilder sb = new StringBuilder();
        for (int bit = 0; bit < 8; bit++) {
            if ((value & (1 << bit)) == 0) {
                sb.append('P').append(bit).append(' ');
            }
        }
        return sb.length() == 0 ? "無 (全滅)" : sb.toString().trim();
    }

    /** 解析 16 進位輸入欄，格式錯誤或超出範圍回傳 null */
    private static Integer parseHex(EditText editText, int min, int max) {
        try {
            int value = Integer.parseInt(editText.getText().toString().trim(), 16);
            return (value < min || value > max) ? null : value;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ============================================================
    // USB
    // ============================================================

    private UsbDevice findCp2112Device() {
        for (UsbDevice device : usbManager.getDeviceList().values()) {
            if (device.getVendorId() == CP2112_VENDOR_ID &&
                    device.getProductId() == CP2112_PRODUCT_ID) {
                return device;
            }
        }
        return null;
    }

    private void requestUsbPermission(UsbDevice device) {
        // SINGLE_TOP: 允許權限後回到同一個畫面，不另開新的 Activity
        Intent intent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);

        usbManager.requestPermission(device, PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_IMMUTABLE));
    }

    private void closeDevice() {
        if (cp2112Device != null) {
            cp2112Device.close();
        }
        cp2112Device = null;
        pcf8574 = null;
    }

    @Override
    protected void onDestroy() {
        // 等前面的 I2C 動作做完再釋放 USB
        i2cExecutor.execute(this::closeDevice);
        i2cExecutor.shutdown();
        super.onDestroy();
    }

    // ============================================================
    // UI / Log
    // ============================================================

    private void showStatus(String message) {
        log(message);
        runOnUiThread(() -> tvStatus.setText(message));
    }

    private void log(String message) {
        Log.d(TAG, message);
    }
}
