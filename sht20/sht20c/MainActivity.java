package com.example.a1221b;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import java.util.HashMap;

public class MainActivity extends AppCompatActivity {

    private static final int CP2112_VENDOR_ID = 0x10C4;
    private static final int CP2112_PRODUCT_ID = 0xEA90;

    /*
     * 自動讀取間隔:
     * 讀完一次 (溫度 + 濕度) 後，等待 AUTO_READ_DELAY_MS 再讀下一次。
     *
     * SHT20 一次溫度 + 濕度量測約 130 ms。
     * datasheet 建議感測器工作時間 < 10%，避免自我加熱影響溫度，
     * 所以間隔用 1000 ms。
     */
    private static final long AUTO_READ_DELAY_MS = 1000;

    private UsbManager usbManager;

    private TextView tvValue;

    private UsbDevice cp2112UsbDevice;
    private Cp2112Device cp2112Device;
    private SHT20 sht20;

    private boolean isInitialized = false;

    /*
     * 自動讀取控制
     *
     * volatile:
     * 因為 isAutoReading 會被 UI thread 和背景 thread 同時讀寫。
     */
    private volatile boolean isAutoReading = false;

    /*
     * 避免同一時間啟動兩個讀取
     */
    private volatile boolean isReadInProgress = false;

    /*
     * 讀取次數統計，顯示在畫面上方便確認有在更新
     */
    private int readCount = 0;
    private int failCount = 0;

    /*
     * 用 Main Handler 做排程。
     * 實際 USB I/O 在 new Thread 裡執行，不會卡 UI thread。
     */
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final Runnable autoReadRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isAutoReading) {
                return;
            }

            if (!checkInitialized()) {
                stopAutoRead();
                return;
            }

            /*
             * 若前一次讀取還沒結束，不再開新的讀取，
             * 避免 CP2112 USB I/O 重疊。
             */
            if (isReadInProgress) {
                mainHandler.postDelayed(this, AUTO_READ_DELAY_MS);
                return;
            }

            isReadInProgress = true;

            new Thread(() -> {
                try {
                    readOnce();

                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();

                    if (isAutoReading) {
                        showValue("讀取被中斷: " + e.getMessage());
                    }

                } catch (Exception e) {
                    if (isAutoReading) {
                        showValue("讀取異常: " + e.getMessage());
                    }

                    e.printStackTrace();

                } finally {
                    isReadInProgress = false;

                    /*
                     * 讀完後等待 AUTO_READ_DELAY_MS 再讀下一次。
                     */
                    if (isAutoReading) {
                        mainHandler.postDelayed(autoReadRunnable, AUTO_READ_DELAY_MS);
                    }
                }
            }).start();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);

        tvValue = findViewById(R.id.tvValue);

        showValue("請按 Init 初始化 CP2112");
    }

    // ============================================================
    // Init Button onClick
    // XML:
    // android:onClick="btn_init"
    // ============================================================

    public void btn_init(View v) {
        /*
         * Init 前先停止自動讀取，
         * 避免正在讀 CP2112 時，又重新 close/open USB。
         */
        stopAutoRead();

        showValue("初始化中...");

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
    // 按 Read 開始連續讀取。
    // 每次按 Read 都是重新開始：先停掉舊 loop，再啟動新的 loop。
    // ============================================================

    public void btn_read(View v) {
        stopAutoRead();

        if (!checkInitialized()) {
            return;
        }

        startAutoRead();
    }

    // ============================================================
    // 讀取一次溫度與濕度 (在背景 thread 執行)
    // ============================================================

    private void readOnce() throws InterruptedException {
        Double tempC = sht20.readTemperature();

        if (!isAutoReading) {
            return;
        }

        if (tempC == null) {
            failCount++;
            showValue(String.format(
                    "溫度讀取失敗\n%s\n自動讀取仍繼續... (失敗 %d 次)",
                    sht20.getLastError(),
                    failCount
            ));
            return;
        }

        Double rh = sht20.readHumidity();

        if (!isAutoReading) {
            return;
        }

        if (rh == null) {
            failCount++;
            showValue(String.format(
                    "濕度讀取失敗\n%s\n自動讀取仍繼續... (失敗 %d 次)",
                    sht20.getLastError(),
                    failCount
            ));
            return;
        }

        readCount++;

        showValue(String.format(
                "溫度: %.2f °C\n濕度: %.2f %%RH\n\n第 %d 次 (失敗 %d 次)",
                tempC,
                rh,
                readCount,
                failCount
        ));
    }

    // ============================================================
    // 啟動自動讀取
    // ============================================================

    private void startAutoRead() {
        if (!checkInitialized()) {
            return;
        }

        isAutoReading = true;
        isReadInProgress = false;
        readCount = 0;
        failCount = 0;

        showValue(String.format(
                "連續讀取中...\n每次讀完後等待 %d ms",
                AUTO_READ_DELAY_MS
        ));

        /*
         * 立即讀第一次，不先等待。
         */
        mainHandler.post(autoReadRunnable);
    }

    // ============================================================
    // 停止自動讀取
    // ============================================================

    private void stopAutoRead() {
        isAutoReading = false;

        /*
         * 移除尚未執行的下一次排程。
         *
         * 如果目前剛好有背景讀取 thread 正在執行，
         * 它讀完後會看到 isAutoReading=false，不會再排下一次。
         */
        mainHandler.removeCallbacks(autoReadRunnable);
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
        /*
         * 關閉 USB 前先停止自動讀取。
         */
        stopAutoRead();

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
    // Activity 進入背景
    //
    // 按 Home、切換 App 時停止更新。
    // 回到程式不自動恢復，要再按 Read。
    // ============================================================

    @Override
    protected void onPause() {
        stopAutoRead();
        super.onPause();
    }

    // ============================================================
    // Activity 結束時釋放 USB
    // ============================================================

    @Override
    protected void onDestroy() {
        stopAutoRead();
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
    // 連續讀取模式畫面只顯示數值，log 輸出到 Logcat。
    // Logcat 篩選 Tag: CP2112_SHT20
    // ============================================================

    private void log(String message) {
        android.util.Log.d("CP2112_SHT20", message);
    }
}
