package com.example.a1221b;

/**
 * SHT20 / HTU21D driver
 *
 * 只處理感測器邏輯 (指令、換算、CRC)，
 * 所有 I2C 讀寫都透過 hal_i2c。
 */
public class SHT20 {

    // ============================================================
    // SHT20 / HTU21D I2C Address (7-bit，hal_i2c 內部會左移)
    // ============================================================

    private static final int SHT20_I2C_ADDRESS = 0x40;

    // ============================================================
    // SHT20 / HTU21D Command
    // ============================================================

    /*
     * No-hold master 模式：
     * 送出量測指令後，感測器量測期間會 NACK 讀取，
     * 量測完成後才能讀到 3 bytes (MSB, LSB, CRC)。
     */
    private static final byte CMD_TRIGGER_TEMP_NO_HOLD = (byte) 0xF3;
    private static final byte CMD_TRIGGER_HUMI_NO_HOLD = (byte) 0xF5;
    private static final byte CMD_READ_USER_REGISTER   = (byte) 0xE7;
    private static final byte CMD_SOFT_RESET           = (byte) 0xFE;

    /*
     * 量測時間 (datasheet 最大值)：
     * SHT20 溫度 14-bit: 85 ms，濕度 12-bit: 29 ms
     */
    private static final int TEMP_MEASURE_WAIT_MS = 90;
    private static final int HUMI_MEASURE_WAIT_MS = 35;

    /* 量測完成前 SHT20 會 NACK，讀取重試次數與間隔 */
    private static final int READ_MAX_RETRY = 10;
    private static final int READ_RETRY_INTERVAL_MS = 10;

    private final hal_i2c i2c;
    private final Cp2112Device.LogCallback logger;

    private String lastError = "";

    public SHT20(hal_i2c i2c, Cp2112Device.LogCallback logger) {
        this.i2c = i2c;
        this.logger = logger;
    }

    public String getLastError() {
        return lastError;
    }

    // ============================================================
    // Soft Reset: 送出 0xFE
    // ============================================================

    public boolean softReset() throws InterruptedException {
        log("【SHT20】Soft Reset，送出指令 0xFE...");

        if (!i2c.i2c_write_one_byte(SHT20_I2C_ADDRESS, CMD_SOFT_RESET)) {
            setError("錯誤: SHT20 Soft Reset 指令送出失敗。\n" + i2c.getLastError());
            return false;
        }

        /* datasheet: soft reset 需要 < 15 ms */
        Thread.sleep(20);

        log("SHT20 Soft Reset 完成。");
        return true;
    }

    // ============================================================
    // 讀取 User Register: 寫 0xE7，Repeated START 讀 1 byte
    // ============================================================

    public Integer readUserRegister() {
        log("【SHT20】讀取 User Register 0xE7...");

        Integer value = i2c.i2c_write_read_one_byte(SHT20_I2C_ADDRESS, CMD_READ_USER_REGISTER);

        if (value == null) {
            setError("錯誤: SHT20 User Register 讀取失敗，請檢查接線。\n" + i2c.getLastError());
            return null;
        }

        log(String.format("SHT20 User Register = 0x%02X", value));
        return value;
    }

    // ============================================================
    // 讀取溫度 (°C)
    // ============================================================

    public Double readTemperature() throws InterruptedException {
        log("【SHT20】開始量測溫度...");

        Integer raw = readMeasurement(CMD_TRIGGER_TEMP_NO_HOLD, TEMP_MEASURE_WAIT_MS);

        if (raw == null) {
            return null;
        }

        double tempC = -46.85 + 175.72 * (raw / 65536.0);

        log(String.format("SHT20 溫度 Raw=0x%04X, Temp=%.2f °C", raw, tempC));
        return tempC;
    }

    // ============================================================
    // 讀取相對濕度 (%RH)
    // ============================================================

    public Double readHumidity() throws InterruptedException {
        log("【SHT20】開始量測濕度...");

        Integer raw = readMeasurement(CMD_TRIGGER_HUMI_NO_HOLD, HUMI_MEASURE_WAIT_MS);

        if (raw == null) {
            return null;
        }

        double rh = -6.0 + 125.0 * (raw / 65536.0);

        if (rh < 0.0) {
            rh = 0.0;
        }

        if (rh > 100.0) {
            rh = 100.0;
        }

        log(String.format("SHT20 濕度 Raw=0x%04X, RH=%.2f %%", raw, rh));
        return rh;
    }

    // ============================================================
    // No-hold 量測流程：
    // Step 1: i2c_write_one_byte(0xF3 / 0xF5)   觸發量測
    // Step 2: 等待量測時間
    // Step 3: i2c_read_three_byte()             讀 MSB, LSB, CRC
    //         量測未完成時 SHT20 會 NACK，hal 回傳 null，重試
    // Step 4: CRC 檢查
    // ============================================================

    private Integer readMeasurement(byte command, int waitMs) throws InterruptedException {

        if (!i2c.i2c_write_one_byte(SHT20_I2C_ADDRESS, command)) {
            setError(String.format("錯誤: SHT20 量測指令 0x%02X 送出失敗。\n%s",
                    command, i2c.getLastError()));
            return null;
        }

        Thread.sleep(waitMs);

        byte[] data = null;

        for (int retry = 1; retry <= READ_MAX_RETRY; retry++) {
            data = i2c.i2c_read_three_byte(SHT20_I2C_ADDRESS);

            if (data != null) {
                break;
            }

            log(String.format("SHT20 讀取 Retry=%d 失敗 (可能仍在量測)", retry));
            Thread.sleep(READ_RETRY_INTERVAL_MS);
        }

        if (data == null) {
            setError(String.format("錯誤: SHT20 量測指令 0x%02X 讀取逾時。\n%s",
                    command, i2c.getLastError()));
            return null;
        }

        int msb = data[0] & 0xFF;
        int lsb = data[1] & 0xFF;
        int crc = data[2] & 0xFF;

        log(String.format("SHT20 Raw Data: MSB=0x%02X, LSB=0x%02X, CRC=0x%02X", msb, lsb, crc));

        if (!checkCrc(msb, lsb, crc)) {
            setError(String.format(
                    "CRC 錯誤 (MSB=0x%02X, LSB=0x%02X, CRC=0x%02X)\n請再按一次 Read",
                    msb, lsb, crc));
            return null;
        }

        /* 最低 2 bits 是 status bits，換算前要清掉 */
        return ((msb << 8) | lsb) & 0xFFFC;
    }

    // ============================================================
    // CRC-8 檢查
    // 多項式 x^8 + x^5 + x^4 + 1 (0x131)，初始值 0x00
    // ============================================================

    private boolean checkCrc(int msb, int lsb, int crcFromSensor) {
        int crc = 0;
        int[] bytes = { msb, lsb };

        for (int b : bytes) {
            crc ^= b;

            for (int i = 0; i < 8; i++) {
                if ((crc & 0x80) != 0) {
                    crc = ((crc << 1) ^ 0x31) & 0xFF;
                } else {
                    crc = (crc << 1) & 0xFF;
                }
            }
        }

        return crc == crcFromSensor;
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
