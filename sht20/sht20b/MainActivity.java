package com.example.a1221b;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import java.util.HashMap;

public class MainActivity extends AppCompatActivity {

    private static final int CP2112_VENDOR_ID = 0x10C4;
    private static final int CP2112_PRODUCT_ID = 0xEA90;

    private UsbManager usbManager;

    private TextView tvValue;
    private TextView tvLog;
    private ScrollView scrollLog;

    private UsbDevice cp2112UsbDevice;
    private Cp2112Device cp2112Device;
    private SHT20 sht20;

    private boolean isInitialized = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);

        tvValue = findViewById(R.id.tvValue);
        tvLog = findViewById(R.id.tvLog);
        scrollLog = findViewById(R.id.scrollLog);

        showValue("請按 Init 初始化 CP2112");
        clearLog();
        appendLog("請按 Init 初始化 CP2112");
    }

    // ============================================================
    // Init Button onClick
    // XML:
    // android:onClick="btn_init"
    // ============================================================

    public void btn_init(View v) {
        clearLog();
        showValue("初始化中...");
        appendLog("========== Init ==========");

        new Thread(() -> {
            closeCurrentDevice();

            cp2112UsbDevice = findCp2112Device();

            if (cp2112UsbDevice == null) {
                showValue("錯誤: 未找到 CP2112 裝置");
                return;
            }

            log(String.format(
                    "找到 CP2112: VID=0x%04X, PID=0x%04X",
                    cp2112UsbDevice.getVendorId(),
                    cp2112UsbDevice.getProductId()
            ));

            if (!usbManager.hasPermission(cp2112UsbDevice)) {
                requestUsbPermission(cp2112UsbDevice);
                showValue("請允許 USB 權限後，再按一次 Init");
                return;
            }

            cp2112Device = new Cp2112Device(
                    usbManager,
                    cp2112UsbDevice,
                    this::log
            );

            boolean openOk = cp2112Device.open();

            if (!openOk) {
                isInitialized = false;
                showValue("錯誤: CP2112 初始化失敗");
                closeCurrentDevice();
                return;
            }

            hal_i2c i2c = new hal_i2c(
                    cp2112Device,
                    this::log
            );

            sht20 = new SHT20(
                    i2c,
                    this::log
            );

            Integer userRegister;

            try {

                /*
                 * Step 1: Soft Reset (0xFE)
                 */
                boolean resetOk = sht20.softReset();

                if (!resetOk) {
                    showValue("錯誤: SHT20 Soft Reset 失敗\n" + sht20.getLastError());
                    closeCurrentDevice();
                    return;
                }

                /*
                 * Step 2: 讀取 User Register (0xE7)，確認感測器有回應
                 * 預設值通常是 0x02 (14-bit 溫度 / 12-bit 濕度)
                 */
                userRegister = sht20.readUserRegister();

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                showValue("SHT20 初始化被中斷");
                closeCurrentDevice();
                return;
            } catch (Exception e) {
                showValue("SHT20 初始化異常: " + e.getMessage());
                closeCurrentDevice();
                return;
            }

            if (userRegister == null) {
                showValue("錯誤: SHT20 沒有回應\n" + sht20.getLastError());
                closeCurrentDevice();
                return;
            }

            isInitialized = true;

            showValue(String.format(
                    "CP2112 / SHT20 初始化完成\nUser Register: 0x%02X",
                    userRegister
            ));

        }).start();
    }


    // ============================================================
    // Read Button onClick
    // XML:
    // android:onClick="btn_read"
    //
    // 按一次讀取一次溫度與濕度
    // ============================================================

    public void btn_read(View v) {
        clearLog();
        appendLog("========== Read ==========");

        if (!checkInitialized()) {
            return;
        }

        showValue("讀取中...");

        new Thread(() -> {
            try {
                Double tempC = sht20.readTemperature();

                if (tempC == null) {
                    showValue("溫度讀取失敗\n" + sht20.getLastError());
                    return;
                }

                Double rh = sht20.readHumidity();

                if (rh == null) {
                    showValue("濕度讀取失敗\n" + sht20.getLastError());
                    return;
                }

                showValue(String.format(
                        "溫度: %.2f °C\n濕度: %.2f %%RH",
                        tempC,
                        rh
                ));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                showValue("讀取被中斷: " + e.getMessage());
            } catch (Exception e) {
                showValue("讀取異常: " + e.getMessage());
                e.printStackTrace();
            }
        }).start();
    }

    // ============================================================
    // 尋找 CP2112 USB Device
    // ============================================================

    private UsbDevice findCp2112Device() {
        HashMap<String, UsbDevice> deviceList = usbManager.getDeviceList();

        for (UsbDevice device : deviceList.values()) {
            if (device.getVendorId() == CP2112_VENDOR_ID &&
                    device.getProductId() == CP2112_PRODUCT_ID) {
                return device;
            }
        }

        return null;
    }

    // ============================================================
    // 要求 USB 權限
    // ============================================================

    private void requestUsbPermission(UsbDevice device) {
        PendingIntent permissionIntent = PendingIntent.getActivity(
                this,
                0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE
        );

        usbManager.requestPermission(device, permissionIntent);
    }

    // ============================================================
    // 檢查是否已初始化
    // ============================================================

    private boolean checkInitialized() {
        if (!isInitialized || cp2112Device == null || sht20 == null) {
            showValue("錯誤: 尚未初始化，請先按 Init");
            return false;
        }

        if (!cp2112Device.isOpened()) {
            showValue("錯誤: CP2112 尚未開啟，請重新按 Init");
            isInitialized = false;
            return false;
        }

        return true;
    }

    // ============================================================
    // 關閉目前 CP2112
    // ============================================================

    private void closeCurrentDevice() {
        try {
            if (cp2112Device != null) {
                cp2112Device.close();
            }
        } catch (Exception e) {
            log("關閉 CP2112 發生異常: " + e.getMessage());
        }

        cp2112Device = null;
        sht20 = null;
        cp2112UsbDevice = null;
        isInitialized = false;
    }

    // ============================================================
    // Activity 結束時釋放 USB
    // ============================================================

    @Override
    protected void onDestroy() {
        closeCurrentDevice();
        super.onDestroy();
    }

    // ============================================================
    // UI 顯示
    // ============================================================

    private void showValue(String message) {
        runOnUiThread(() -> tvValue.setText(message));
    }

    // ============================================================
    // Log
    //
    // 同時輸出到 Logcat (Tag: CP2112_SHT20) 與畫面下方的 Log 區。
    // 每次按 Init / Read 會先清空畫面 Log，只保留單次操作的紀錄。
    // ============================================================

    private void clearLog() {
        runOnUiThread(() -> {
            if (tvLog != null) {
                tvLog.setText("");
            }
        });
    }

    private void appendLog(String message) {
        runOnUiThread(() -> {
            if (tvLog != null) {
                tvLog.append(message + "\n");
            }

            if (scrollLog != null) {
                scrollLog.post(() -> scrollLog.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    private void log(String message) {
        android.util.Log.d("CP2112_SHT20", message);
        appendLog(message);
    }
}
