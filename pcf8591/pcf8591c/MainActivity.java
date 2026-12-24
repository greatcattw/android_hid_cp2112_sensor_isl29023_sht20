package com.example.pcf8591c;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.util.HashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public class MainActivity extends AppCompatActivity {

    private static final int CP2112_VENDOR_ID = 0x10C4;
    private static final int CP2112_PRODUCT_ID = 0xEA90;

    // 一般 7-bit I2C 可用位址範圍
    private static final int I2C_ADDRESS_MIN = 0x08;
    private static final int I2C_ADDRESS_MAX = 0x77;

    /* 讀完一次後，等待 AUTO_READ_DELAY_MS 再讀下一次 */
    private static final long AUTO_READ_DELAY_MS = 500;

    private UsbManager usbManager;

    private EditText etAddress;

    private TextView tvValue;

    private UsbDevice cp2112UsbDevice;
    private Cp2112Device cp2112Device;
    private PCF8591 pcf8591;

    private volatile boolean isInitialized = false;

    /*
     * 所有 USB I/O (Init / 讀取 / 關閉) 都在這一條背景 thread 依序執行，
     * 不會同時存取 CP2112。
     */
    private final ScheduledExecutorService usbExecutor =
            Executors.newSingleThreadScheduledExecutor();

    /* 目前的連續讀取排程 (只在 UI thread 存取) */
    private ScheduledFuture<?> autoReadTask;

    /* 每次停止就加 1，讓舊排程中尚未結束的讀取不再更新畫面 */
    private volatile int readSession = 0;

    /* 讀取次數統計 (只在 usbExecutor 存取) */
    private int readCount = 0;
    private int failCount = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.enableEdgeToEdge(getWindow());
        setContentView(R.layout.activity_main);
        /* 畫面固定白底，系統列圖示固定用深色 */
        WindowInsetsControllerCompat bars =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        bars.setAppearanceLightStatusBars(true);
        bars.setAppearanceLightNavigationBars(true);
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);

        etAddress = findViewById(R.id.etAddress);
        tvValue = findViewById(R.id.tvValue);

        showValue("請按 Init 初始化 CP2112");
    }

    // ============================================================
    // Init Button onClick
    // XML:
    // android:onClick="btn_init"
    // ============================================================

    public void btn_init(View v) {
        Integer address = parseI2cAddress();

        if (address == null) {
            stopAutoRead();
            isInitialized = false;
            showValue(String.format(
                    "錯誤: I2C 位址無效\n請輸入 16 進位 %02X ~ %02X",
                    I2C_ADDRESS_MIN,
                    I2C_ADDRESS_MAX
            ));
            return;
        }

        stopAutoRead();
        isInitialized = false;

        showValue("初始化中...");

        usbExecutor.execute(() -> {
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

            pcf8591 = new PCF8591(
                    i2c,
                    address,
                    this::log
            );

            boolean initOk;

            try {
                /*
                 * 寫入控制字 0x03 (AIN3)，有 ACK 即表示該位址的裝置有回應
                 */
                initOk = pcf8591.init();
            } catch (Exception e) {
                showValue("PCF8591 初始化異常: " + e.getMessage());
                closeCurrentDevice();
                return;
            }

            if (!initOk) {
                showValue("錯誤: PCF8591 沒有回應\n" + pcf8591.getLastError());
                closeCurrentDevice();
                return;
            }

            isInitialized = true;

            showValue(String.format(
                    "CP2112 / PCF8591 初始化完成\n位址: 0x%02X\n請按 Read 開始連續讀取 AIN3",
                    address
            ));
        });
    }

    // ============================================================
    // 解析 I2C 位址欄 (16 進位 7-bit)，無效回傳 null
    // ============================================================

    private Integer parseI2cAddress() {
        try {
            int address = Integer.parseInt(etAddress.getText().toString().trim(), 16);

            if (address < I2C_ADDRESS_MIN || address > I2C_ADDRESS_MAX) {
                return null;
            }

            return address;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ============================================================
    // Read Button onClick
    // XML:
    // android:onClick="btn_read"
    //
    // 按 Read 開始連續讀取 AIN3。
    // 每次按 Read 都重新開始 (次數歸零)。
    // ============================================================

    public void btn_read(View v) {
        stopAutoRead();

        if (!checkInitialized()) {
            return;
        }

        int session = readSession;

        showValue("連續讀取中...");

        usbExecutor.execute(() -> {
            readCount = 0;
            failCount = 0;
        });

        autoReadTask = usbExecutor.scheduleWithFixedDelay(
                () -> readOnce(session),
                0,
                AUTO_READ_DELAY_MS,
                TimeUnit.MILLISECONDS
        );
    }

    // ============================================================
    // 讀取一次 AIN3 (在 usbExecutor 執行)
    // 失敗時顯示原因，下一次仍繼續讀。
    // ============================================================

    private void readOnce(int session) {
        if (session != readSession) {
            return;
        }

        String message;

        try {
            Integer raw = pcf8591.readAin3Raw();

            if (raw == null) {
                failCount++;
                message = String.format(
                        "AIN3 讀取失敗\n%s\n自動讀取仍繼續... (失敗 %d 次)",
                        pcf8591.getLastError(),
                        failCount
                );
            } else {
                readCount++;
                double volt = PCF8591.rawToVoltage(raw);

                log(String.format("AIN3 raw=%d  V=%.3f", raw, volt));

                message = String.format(
                        "AIN3 Raw: %d (0x%02X)\n電壓: %.3f V\n\n第 %d 次 (失敗 %d 次)",
                        raw,
                        raw,
                        volt,
                        readCount,
                        failCount
                );
            }
        } catch (Exception e) {
            /* 例外若丟出去，排程會直接停止，所以在這裡接住 */
            failCount++;
            message = "讀取異常: " + e.getMessage();
            e.printStackTrace();
        }

        if (session == readSession) {
            showValue(message);
        }
    }

    // ============================================================
    // 停止連續讀取
    // ============================================================

    private void stopAutoRead() {
        readSession++;

        if (autoReadTask != null) {
            autoReadTask.cancel(false);
            autoReadTask = null;
        }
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
        if (!isInitialized || cp2112Device == null || pcf8591 == null) {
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
        pcf8591 = null;
        cp2112UsbDevice = null;
        isInitialized = false;
    }

    // ============================================================
    // Activity 進入背景時停止讀取，回到程式後要再按 Read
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
        usbExecutor.execute(this::closeCurrentDevice);
        usbExecutor.shutdown();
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
    // 畫面只保留數值 TextView，log 輸出到 Logcat。
    // Logcat 篩選 Tag: CP2112_PCF8591
    // ============================================================

    private void log(String message) {
        android.util.Log.d("CP2112_PCF8591", message);
    }
}
