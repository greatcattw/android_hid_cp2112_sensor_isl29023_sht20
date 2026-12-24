package com.example.pcf8591b;

/**
 * PCF8591 8-bit ADC driver (只讀 AIN3)
 *
 * 只處理感測器邏輯 (控制字、換算)，
 * 所有 I2C 讀寫都透過 hal_i2c。
 *
 * 讀取流程 (與 Arduino pcf8591_adc3.ino 相同，寫與讀分開，中間有 STOP)：
 *   Step 1: i2c_write_one_byte(addr, 0x03)   選 AIN3 (單端輸入，不開 AOUT)
 *   Step 2: i2c_read_two_byte(addr)          讀 2 bytes
 *           第 1 個 byte 是上一次轉換的舊值，丟棄
 *           第 2 個 byte 才是 AIN3 的新轉換結果
 */
public class PCF8591 {

    // ============================================================
    // PCF8591 I2C Address (7-bit，hal_i2c 內部會左移)
    // 0x48 + (A2A1A0)，全接 GND 為 0x48
    // 實際位址由建構子傳入 (UI 輸入欄)
    // ============================================================

    private final int address;

    // ============================================================
    // Control Byte
    // bit6   : AOUT enable (0 = 關閉)
    // bit5-4 : 輸入模式 (00 = 4 路單端輸入)
    // bit2   : Auto-increment (0 = 關閉)
    // bit1-0 : 通道 (11 = AIN3)
    // ============================================================

    private static final byte CTRL_AIN3 = 0x03;

    // ============================================================
    // 電壓換算：VREF = 3.3 V，raw 0xFF 對應滿刻度
    // ============================================================

    public static final double VREF = 3.3;
    private static final double FULL_SCALE = 255.0;

    private final hal_i2c i2c;
    private final Cp2112Device.LogCallback logger;

    private String lastError = "";

    public PCF8591(hal_i2c i2c, int address, Cp2112Device.LogCallback logger) {
        this.i2c = i2c;
        this.address = address;
        this.logger = logger;
    }

    public String getLastError() {
        return lastError;
    }

    // ============================================================
    // Init: 寫入控制字 0x03，有 ACK 即表示 PCF8591 有回應
    // (PCF8591 沒有 ID 暫存器可讀)
    // ============================================================

    public boolean init() {
        log("【PCF8591】Init，寫入控制字 0x03 (AIN3)...");

        if (!i2c.i2c_write_one_byte(address, CTRL_AIN3)) {
            setError("錯誤: PCF8591 沒有回應 (Address NACK)，請檢查接線與位址。\n"
                    + i2c.getLastError());
            return false;
        }

        log("PCF8591 Init 完成。");
        return true;
    }

    // ============================================================
    // 讀取 AIN3 原始值 (0 ~ 255)，失敗回傳 null
    // ============================================================

    public Integer readAin3Raw() {
        log("【PCF8591】讀取 AIN3...");

        /* Step 1: 選 AIN3 */
        if (!i2c.i2c_write_one_byte(address, CTRL_AIN3)) {
            setError("錯誤: PCF8591 控制字 0x03 送出失敗。\n" + i2c.getLastError());
            return null;
        }

        /* Step 2: 讀 2 bytes，第 1 byte 是舊值，丟棄 */
        byte[] data = i2c.i2c_read_two_byte(address);

        if (data == null) {
            setError("錯誤: PCF8591 AIN3 讀取失敗。\n" + i2c.getLastError());
            return null;
        }

        int old = data[0] & 0xFF;
        int raw = data[1] & 0xFF;

        log(String.format("PCF8591 Raw Data: old=0x%02X (丟棄), AIN3=0x%02X (%d)", old, raw, raw));
        return raw;
    }

    // ============================================================
    // 原始值換算電壓 (V)
    // ============================================================

    public static double rawToVoltage(int raw) {
        return raw * VREF / FULL_SCALE;
    }

    private void setError(String message) {
        lastError = message;
        log(message);
    }

    private void log(String message) {
        if (logger != null) {
            logger.log(message);
        }
    }
}
