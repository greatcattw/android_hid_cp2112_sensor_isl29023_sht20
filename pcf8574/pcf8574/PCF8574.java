package com.example.a1229a;

/**
 * PCF8574 / PCF8574T 8-bit I/O expander driver (只做輸出，控制 8 個 LED)
 *
 * PCF8574 沒有暫存器也沒有控制字，寫入的 1 byte 直接對應 P7 ~ P0：
 *   START, addr+W, data, STOP
 *
 * LED 接法: VCC -> 電阻 -> LED -> Px，所以 bit = 0 亮，bit = 1 滅。
 * write() 的參數就是實際送出的 byte，不做反相。
 */
public class PCF8574 {

    /** 全部 LED 熄滅 (P7 ~ P0 都是 High) */
    public static final int ALL_OFF = 0xFF;

    // 7-bit address，hal_i2c 內部會左移。PCF8574T: 0x20 + (A2A1A0)
    private final int address;

    private final hal_i2c i2c;
    private final Cp2112Device.LogCallback logger;

    private String lastError = "";

    public PCF8574(hal_i2c i2c, int address, Cp2112Device.LogCallback logger) {
        this.i2c = i2c;
        this.address = address;
        this.logger = logger;
    }

    public int getAddress() {
        return address;
    }

    public String getLastError() {
        return lastError;
    }

    /** 寫入全滅；有 ACK 即表示該位址有裝置回應 (PCF8574 沒有 ID 可讀) */
    public boolean init() {
        return write(ALL_OFF);
    }

    /** 寫入 1 byte (0x00 ~ 0xFF) 到 P7 ~ P0，slave 有 ACK 才回傳 true */
    public boolean write(int value) {
        log(String.format("【PCF8574】addr=0x%02X, write 0x%02X", address, value & 0xFF));

        if (!i2c.i2c_write_one_byte(address, (byte) value)) {
            lastError = i2c.getLastError();
            return false;
        }

        return true;
    }

    private void log(String message) {
        if (logger != null) {
            logger.log(message);
        }
    }
}
