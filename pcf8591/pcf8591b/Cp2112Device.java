package com.example.pcf8591b;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

public class Cp2112Device {

    public interface LogCallback {
        void log(String message);
    }

    public static final int PACKET_SIZE = 64;
    private static final int USB_TIMEOUT_MS = 1000;

    // ============================================================
    // CP2112 Report ID
    // ============================================================

    /*
     * SMBus Configuration (Feature Report 0x06, 14 bytes)，依 AN495：
     *
     * Byte 0      : Report ID = 0x06
     * Byte 1-4    : Clock Speed (Hz, big-endian)
     * Byte 5      : CP2112 自己的 Slave Address (預設 0x02)
     * Byte 6      : Auto Send Read (0 = 關閉, 1 = 開啟)
     * Byte 7-8    : Write Timeout (ms, 0 = 不逾時)
     * Byte 9-10   : Read Timeout  (ms, 0 = 不逾時)
     * Byte 11     : SCL Low Timeout (0 = 關閉, 1 = 開啟)
     * Byte 12-13  : Retry Time (address NACK 重試次數, 0 = 無限重試)
     *
     * I2C 讀寫用的 Report ID (0x10 ~ 0x17) 統一放在 hal_i2c。
     */
    private static final byte REPORT_ID_SMBUS_CONFIG = 0x06;
    private static final int SMBUS_CONFIG_LENGTH = 14;

    // HID Class Request
    private static final int HID_REQUEST_TYPE_SET = 0x21; // Host->Device | Class | Interface
    private static final int HID_REQUEST_TYPE_GET = 0xA1; // Device->Host | Class | Interface
    private static final int HID_SET_REPORT = 0x09;
    private static final int HID_GET_REPORT = 0x01;
    private static final int HID_REPORT_TYPE_FEATURE = 0x03;

    // 要寫入的 SMBus 設定
    private static final int I2C_CLOCK_HZ = 100000;
    private static final int I2C_WRITE_TIMEOUT_MS = 100;
    private static final int I2C_READ_TIMEOUT_MS = 100;
    /*
     * Retry Time = 1：slave NACK address 時只試 1 次就回報 Error。
     * 若為 0 (無限重試)，SHT20 No-hold 量測中 NACK 時，CP2112 會一直重試，
     * transfer 卡在 Busy。
     */
    private static final int I2C_RETRY_TIME = 1;

    private final UsbManager usbManager;
    private final UsbDevice usbDevice;
    private final LogCallback logger;

    private UsbDeviceConnection connection;
    private UsbInterface usbInterface;
    private UsbEndpoint endpointIn;
    private UsbEndpoint endpointOut;

    public Cp2112Device(
            UsbManager usbManager,
            UsbDevice usbDevice,
            LogCallback logger
    ) {
        this.usbManager = usbManager;
        this.usbDevice = usbDevice;
        this.logger = logger;
    }

    public boolean open() {
        connection = usbManager.openDevice(usbDevice);

        if (connection == null) {
            log("錯誤: 無法開啟 USB 連線。");
            return false;
        }

        usbInterface = usbDevice.getInterface(0);

        if (!connection.claimInterface(usbInterface, true)) {
            log("錯誤: 無法獨佔 USB 介面。");
            close();
            return false;
        }

        if (!findEndpoints()) {
            log("錯誤: 找不到 CP2112 的 IN / OUT Endpoint。");
            close();
            return false;
        }

        log("CP2112 Endpoint 初始化完成。");
        log("IN Endpoint: " + endpointIn);
        log("OUT Endpoint: " + endpointOut);

        // ========================================================
        // 設定 CP2112 I2C / SMBus Clock = 100 kHz
        // ========================================================
        if (!configureI2cClock100kHz()) {
            log("警告: CP2112 I2C Clock 設定失敗。");
        } else {
            log("CP2112 I2C Clock 已設定為 100 kHz。");
        }

        return true;
    }

    public void close() {
        try {
            if (connection != null && usbInterface != null) {
                connection.releaseInterface(usbInterface);
            }
        } catch (Exception e) {
            log("釋放 USB Interface 發生異常: " + e.getMessage());
        }

        try {
            if (connection != null) {
                connection.close();
            }
        } catch (Exception e) {
            log("關閉 USB Connection 發生異常: " + e.getMessage());
        }

        connection = null;
        usbInterface = null;
        endpointIn = null;
        endpointOut = null;
    }

    // ============================================================
    // 設定 CP2112 I2C Clock 為 100 kHz
    // ============================================================

    public boolean configureI2cClock100kHz() {
        if (!isOpened()) {
            log("錯誤: CP2112 尚未開啟，無法設定 I2C Clock。");
            return false;
        }

        log("設定 CP2112 SMBus Config (0x06)...");

        /*
         * Step 1: 先讀出目前設定，保留 Device Address / Auto Send Read / SCL Low Timeout
         */
        byte[] config = getSmbusConfig();

        if (config == null) {
            log("警告: 讀取目前 SMBus Config 失敗，改用預設值。");
            config = new byte[SMBUS_CONFIG_LENGTH];
            config[5] = 0x02; // CP2112 預設 Slave Address
        } else {
            log("目前 SMBus Config: " + describeSmbusConfig(config));
        }

        /*
         * Step 2: 修改 Clock / Timeout / Retry
         */
        config[0] = REPORT_ID_SMBUS_CONFIG;
        putBigEndian32(config, 1, I2C_CLOCK_HZ);
        putBigEndian16(config, 7, I2C_WRITE_TIMEOUT_MS);
        putBigEndian16(config, 9, I2C_READ_TIMEOUT_MS);
        putBigEndian16(config, 12, I2C_RETRY_TIME);

        /*
         * Step 3: HID SET_REPORT (Feature) 寫入
         */
        int result = connection.controlTransfer(
                HID_REQUEST_TYPE_SET,
                HID_SET_REPORT,
                (HID_REPORT_TYPE_FEATURE << 8) | (REPORT_ID_SMBUS_CONFIG & 0xFF),
                usbInterface.getId(),
                config,
                config.length,
                USB_TIMEOUT_MS
        );

        if (result < 0) {
            log("錯誤: SMBus Config SET_REPORT 失敗，result=" + result);
            return false;
        }

        /*
         * Step 4: 讀回確認
         */
        byte[] verify = getSmbusConfig();

        if (verify == null) {
            log("警告: SMBus Config 已寫入，但讀回失敗，無法確認。");
            return true;
        }

        log("寫入後 SMBus Config: " + describeSmbusConfig(verify));

        int clock = getBigEndian32(verify, 1);

        if (clock != I2C_CLOCK_HZ) {
            log(String.format("錯誤: 讀回 Clock=%d Hz，與設定值 %d Hz 不符。",
                    clock, I2C_CLOCK_HZ));
            return false;
        }

        return true;
    }

    // ============================================================
    // HID GET_REPORT (Feature 0x06) 讀取 SMBus Config
    // ============================================================

    public byte[] getSmbusConfig() {
        if (!isOpened()) {
            return null;
        }

        byte[] buffer = new byte[SMBUS_CONFIG_LENGTH];

        int result = connection.controlTransfer(
                HID_REQUEST_TYPE_GET,
                HID_GET_REPORT,
                (HID_REPORT_TYPE_FEATURE << 8) | (REPORT_ID_SMBUS_CONFIG & 0xFF),
                usbInterface.getId(),
                buffer,
                buffer.length,
                USB_TIMEOUT_MS
        );

        if (result < SMBUS_CONFIG_LENGTH || buffer[0] != REPORT_ID_SMBUS_CONFIG) {
            log(String.format("SMBus Config GET_REPORT 失敗，result=%d, ReportID=0x%02X",
                    result, buffer[0]));
            return null;
        }

        return buffer;
    }

    private static String describeSmbusConfig(byte[] c) {
        return String.format(
                "Clock=%d Hz, DevAddr=0x%02X, AutoSendRead=%d, WriteTimeout=%d ms, " +
                        "ReadTimeout=%d ms, SclLowTimeout=%d, RetryTime=%d",
                getBigEndian32(c, 1),
                c[5] & 0xFF,
                c[6] & 0xFF,
                getBigEndian16(c, 7),
                getBigEndian16(c, 9),
                c[11] & 0xFF,
                getBigEndian16(c, 12)
        );
    }

    private static void putBigEndian32(byte[] b, int offset, int value) {
        b[offset]     = (byte) ((value >> 24) & 0xFF);
        b[offset + 1] = (byte) ((value >> 16) & 0xFF);
        b[offset + 2] = (byte) ((value >> 8) & 0xFF);
        b[offset + 3] = (byte) (value & 0xFF);
    }

    private static void putBigEndian16(byte[] b, int offset, int value) {
        b[offset]     = (byte) ((value >> 8) & 0xFF);
        b[offset + 1] = (byte) (value & 0xFF);
    }

    private static int getBigEndian32(byte[] b, int offset) {
        return ((b[offset] & 0xFF) << 24) |
                ((b[offset + 1] & 0xFF) << 16) |
                ((b[offset + 2] & 0xFF) << 8) |
                (b[offset + 3] & 0xFF);
    }

    private static int getBigEndian16(byte[] b, int offset) {
        return ((b[offset] & 0xFF) << 8) | (b[offset + 1] & 0xFF);
    }

    // ============================================================
    // 傳送 CP2112 封包
    // ============================================================

    public boolean sendPacket(byte[] packet) {
        if (!isOpened()) {
            log("錯誤: CP2112 尚未開啟，無法送出封包。");
            return false;
        }

        if (packet == null || packet.length != PACKET_SIZE) {
            log("錯誤: CP2112 封包長度必須是 64 bytes。");
            return false;
        }

        int result = connection.bulkTransfer(
                endpointOut,
                packet,
                packet.length,
                USB_TIMEOUT_MS
        );

        if (result < 0) {
            log("錯誤: USB OUT 傳輸失敗。");
            return false;
        }

        return true;
    }

    // ============================================================
    // 接收 CP2112 封包
    // ============================================================

    public byte[] receivePacket() {
        return receivePacket(USB_TIMEOUT_MS);
    }

    /*
     * 新增: 可指定 timeout 的接收函式。
     * SHT20 No-hold 模式量測中會 NACK，用較短 timeout 才能快速重試。
     */
    public byte[] receivePacket(int timeoutMs) {
        if (!isOpened()) {
            log("錯誤: CP2112 尚未開啟，無法接收封包。");
            return null;
        }

        byte[] buffer = new byte[PACKET_SIZE];

        int result = connection.bulkTransfer(
                endpointIn,
                buffer,
                buffer.length,
                timeoutMs
        );

        if (result <= 0) {
            log("錯誤: USB IN 沒有收到資料。");
            return null;
        }

        return buffer;
    }

    // ============================================================
    // 新增: 清除 USB IN 殘留的舊封包
    // 避免下一次讀取時拿到上一次的 0x13 回應。
    // ============================================================

    public void drainInput() {
        if (!isOpened()) {
            return;
        }

        byte[] buffer = new byte[PACKET_SIZE];
        int count = 0;

        while (count < 10) {
            int result = connection.bulkTransfer(
                    endpointIn,
                    buffer,
                    buffer.length,
                    20
            );

            if (result <= 0) {
                break;
            }

            count++;
        }

        if (count > 0) {
            log(String.format("已清除 %d 個殘留 USB IN 封包。", count));
        }
    }

    public boolean isOpened() {
        return connection != null &&
                usbInterface != null &&
                endpointIn != null &&
                endpointOut != null;
    }

    private boolean findEndpoints() {
        endpointIn = null;
        endpointOut = null;

        for (int i = 0; i < usbInterface.getEndpointCount(); i++) {
            UsbEndpoint endpoint = usbInterface.getEndpoint(i);

            if (endpoint.getDirection() == UsbConstants.USB_DIR_IN) {
                endpointIn = endpoint;
            } else if (endpoint.getDirection() == UsbConstants.USB_DIR_OUT) {
                endpointOut = endpoint;
            }
        }

        return endpointIn != null && endpointOut != null;
    }

    private void log(String message) {
        if (logger != null) {
            logger.log(message);
        }
    }
}
