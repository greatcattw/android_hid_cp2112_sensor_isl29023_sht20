package com.example.pcf8591c;

import java.io.ByteArrayOutputStream;

/**
 * hal_i2c: CP2112 I2C 讀寫抽象層
 *
 * 所有 I2C read / write 都集中在這裡，感測器 driver (SHT20 ...) 只呼叫這裡的函式。
 * 每一個送出 / 收到的 HID 封包都會印出 hex，方便在 Logcat 檢查讀取流程。
 *
 * 位址參數一律使用 7-bit address (例如 SHT20 = 0x40)，內部自動左移 1 bit。
 *
 * CP2112 HID Report ID (依 Silicon Labs AN495)：
 *   0x10 Data Read Request          [0x10, addr<<1, lenH, lenL]
 *   0x11 Data Write Read Request    [0x11, addr<<1, lenH, lenL, wrLen, wrData...]
 *   0x12 Data Read Force Send       [0x12, lenH, lenL]            (注意: 沒有 slave address)
 *   0x13 Data Read Response         [0x13, status, len, data...]  (device -> host)
 *   0x14 Data Write                 [0x14, addr<<1, len, data...]
 *   0x15 Transfer Status Request    [0x15, 0x01]
 *   0x16 Transfer Status Response   [0x16, status0, status1, retryH, retryL, rdH, rdL]
 *   0x17 Cancel Transfer            [0x17, 0x01]
 *
 * 讀取流程：
 *   1. 送出 0x10 (或 0x11)
 *   2. 反覆送 0x15，等 0x16 status0 = Complete (或 Error)
 *   3. 送 0x12 Force Send，收 0x13 取得資料
 */
public class hal_i2c {

    // ============================================================
    // CP2112 Report ID
    // ============================================================

    private static final byte RID_DATA_READ_REQUEST         = 0x10;
    private static final byte RID_DATA_WRITE_READ_REQUEST   = 0x11;
    private static final byte RID_DATA_READ_FORCE_SEND      = 0x12;
    private static final byte RID_DATA_READ_RESPONSE        = 0x13;
    private static final byte RID_DATA_WRITE                = 0x14;
    private static final byte RID_TRANSFER_STATUS_REQUEST   = 0x15;
    private static final byte RID_TRANSFER_STATUS_RESPONSE  = 0x16;
    private static final byte RID_CANCEL_TRANSFER           = 0x17;

    // ============================================================
    // Transfer Status (0x16 status0 / 0x13 status)
    // ============================================================

    private static final int STATUS0_IDLE     = 0x00;
    private static final int STATUS0_BUSY     = 0x01;
    private static final int STATUS0_COMPLETE = 0x02;
    private static final int STATUS0_ERROR    = 0x03;

    // CP2112 單筆 transfer 上限
    private static final int MAX_WRITE_LENGTH = 61;
    private static final int MAX_READ_LENGTH  = 512;
    private static final int MAX_WRITE_READ_TARGET_LENGTH = 16;

    // ============================================================
    // Timeout 設定
    // ============================================================

    /** 等待 transfer 完成的總時間 */
    private static final int TRANSFER_TIMEOUT_MS = 500;
    /** 每次等待 USB IN 封包的時間 */
    private static final int PACKET_TIMEOUT_MS = 100;

    private final Cp2112Device cp2112;
    private final Cp2112Device.LogCallback logger;

    /** true: 印出每個 TX / RX 封包 */
    private boolean verbose = true;

    private String lastError = "";

    /** 等待 0x16 期間，如果先收到 0x13 (Auto Send Read)，資料先暫存這裡 */
    private final ByteArrayOutputStream pendingRead = new ByteArrayOutputStream();

    public hal_i2c(Cp2112Device cp2112, Cp2112Device.LogCallback logger) {
        this.cp2112 = cp2112;
        this.logger = logger;
    }

    public void setVerbose(boolean verbose) {
        this.verbose = verbose;
    }

    public String getLastError() {
        return lastError;
    }

    // ============================================================
    // I2C Write
    // ============================================================

    public boolean i2c_write_one_byte(int addr7, byte b0) {
        return i2c_write(addr7, new byte[]{ b0 });
    }

    public boolean i2c_write_two_byte(int addr7, byte b0, byte b1) {
        return i2c_write(addr7, new byte[]{ b0, b1 });
    }

    /**
     * 0x14 Data Write: START, addr+W, data..., STOP
     * 送出後會查詢 transfer status，確認 slave 有 ACK。
     */
    public boolean i2c_write(int addr7, byte[] data) {
        if (data == null || data.length < 1 || data.length > MAX_WRITE_LENGTH) {
            return fail("i2c_write: 長度必須是 1 ~ " + MAX_WRITE_LENGTH);
        }

        log(String.format("[I2C W] addr=0x%02X, len=%d, data=%s",
                addr7, data.length, toHex(data, data.length)));

        cp2112.drainInput();
        pendingRead.reset();

        byte[] packet = new byte[Cp2112Device.PACKET_SIZE];
        packet[0] = RID_DATA_WRITE;
        packet[1] = shiftAddress(addr7);
        packet[2] = (byte) data.length;
        System.arraycopy(data, 0, packet, 3, data.length);

        if (!send(packet)) {
            return fail("i2c_write: 0x14 送出失敗");
        }

        return waitTransferComplete("i2c_write");
    }

    // ============================================================
    // I2C Read
    // ============================================================

    /** 讀 1 byte，失敗回傳 null */
    public Integer i2c_read_one_byte(int addr7) {
        byte[] data = i2c_read(addr7, 1);
        return data == null ? null : (data[0] & 0xFF);
    }

    /** 讀 2 bytes，失敗回傳 null */
    public byte[] i2c_read_two_byte(int addr7) {
        return i2c_read(addr7, 2);
    }

    /** 讀 3 bytes (例如 SHT20: MSB, LSB, CRC)，失敗回傳 null */
    public byte[] i2c_read_three_byte(int addr7) {
        return i2c_read(addr7, 3);
    }

    /**
     * 0x10 Data Read Request: START, addr+R, data..., STOP
     * slave NACK (例如 SHT20 No-hold 量測中) 時回傳 null。
     */
    public byte[] i2c_read(int addr7, int length) {
        if (length < 1 || length > MAX_READ_LENGTH) {
            fail("i2c_read: 長度必須是 1 ~ " + MAX_READ_LENGTH);
            return null;
        }

        log(String.format("[I2C R] addr=0x%02X, len=%d", addr7, length));

        cp2112.drainInput();
        pendingRead.reset();

        byte[] packet = new byte[Cp2112Device.PACKET_SIZE];
        packet[0] = RID_DATA_READ_REQUEST;
        packet[1] = shiftAddress(addr7);
        packet[2] = (byte) ((length >> 8) & 0xFF);
        packet[3] = (byte) (length & 0xFF);

        if (!send(packet)) {
            fail("i2c_read: 0x10 送出失敗");
            return null;
        }

        return finishRead("i2c_read", length);
    }

    // ============================================================
    // I2C Write + Read (Repeated START)
    // ============================================================

    /** 寫 1 byte register / command，再讀 1 byte */
    public Integer i2c_write_read_one_byte(int addr7, byte reg) {
        byte[] data = i2c_write_read(addr7, new byte[]{ reg }, 1);
        return data == null ? null : (data[0] & 0xFF);
    }

    /** 寫 1 byte register / command，再讀 3 bytes */
    public byte[] i2c_write_read_three_byte(int addr7, byte reg) {
        return i2c_write_read(addr7, new byte[]{ reg }, 3);
    }

    /**
     * 0x11 Data Write Read Request:
     * START, addr+W, wr..., Repeated START, addr+R, data..., STOP
     */
    public byte[] i2c_write_read(int addr7, byte[] wr, int length) {
        if (wr == null || wr.length < 1 || wr.length > MAX_WRITE_READ_TARGET_LENGTH) {
            fail("i2c_write_read: 寫入長度必須是 1 ~ " + MAX_WRITE_READ_TARGET_LENGTH);
            return null;
        }
        if (length < 1 || length > MAX_READ_LENGTH) {
            fail("i2c_write_read: 讀取長度必須是 1 ~ " + MAX_READ_LENGTH);
            return null;
        }

        log(String.format("[I2C WR] addr=0x%02X, wr=%s, readLen=%d",
                addr7, toHex(wr, wr.length), length));

        cp2112.drainInput();
        pendingRead.reset();

        byte[] packet = new byte[Cp2112Device.PACKET_SIZE];
        packet[0] = RID_DATA_WRITE_READ_REQUEST;
        packet[1] = shiftAddress(addr7);
        packet[2] = (byte) ((length >> 8) & 0xFF);
        packet[3] = (byte) (length & 0xFF);
        packet[4] = (byte) wr.length;
        System.arraycopy(wr, 0, packet, 5, wr.length);

        if (!send(packet)) {
            fail("i2c_write_read: 0x11 送出失敗");
            return null;
        }

        return finishRead("i2c_write_read", length);
    }

    // ============================================================
    // 取消目前 transfer (0x17)
    // ============================================================

    public void i2c_cancel() {
        byte[] packet = new byte[Cp2112Device.PACKET_SIZE];
        packet[0] = RID_CANCEL_TRANSFER;
        packet[1] = 0x01;
        send(packet);
        cp2112.drainInput();
    }

    // ============================================================
    // 內部: 讀取的後半段 (等待完成 -> Force Send -> 收 0x13)
    // ============================================================

    private byte[] finishRead(String tag, int length) {
        if (!waitTransferComplete(tag)) {
            return null;
        }

        // 若等待 0x16 期間已經收到全部資料 (Auto Send Read 開啟時)，直接回傳
        if (pendingRead.size() < length) {
            byte[] force = new byte[Cp2112Device.PACKET_SIZE];
            force[0] = RID_DATA_READ_FORCE_SEND;
            force[1] = (byte) ((length >> 8) & 0xFF);
            force[2] = (byte) (length & 0xFF);

            if (!send(force)) {
                fail(tag + ": 0x12 Force Send 送出失敗");
                return null;
            }

            long deadline = System.currentTimeMillis() + TRANSFER_TIMEOUT_MS;

            while (pendingRead.size() < length && System.currentTimeMillis() < deadline) {
                byte[] rx = receive();
                if (rx == null) {
                    continue;
                }
                if (rx[0] == RID_DATA_READ_RESPONSE) {
                    collectReadResponse(rx);
                } else {
                    log(String.format("  (略過非 0x13 封包: ReportID=0x%02X)", rx[0]));
                }
            }
        }

        byte[] all = pendingRead.toByteArray();

        if (all.length < length) {
            fail(String.format("%s: 資料不足，期望 %d bytes，只收到 %d bytes",
                    tag, length, all.length));
            i2c_cancel();
            return null;
        }

        byte[] data = new byte[length];
        System.arraycopy(all, 0, data, 0, length);

        log(String.format("[%s] OK, data=%s", tag, toHex(data, length)));
        return data;
    }

    // ============================================================
    // 內部: 反覆送 0x15，直到 0x16 回報 Complete / Error
    // ============================================================

    private boolean waitTransferComplete(String tag) {
        long deadline = System.currentTimeMillis() + TRANSFER_TIMEOUT_MS;
        int poll = 0;

        while (System.currentTimeMillis() < deadline) {
            poll++;

            byte[] req = new byte[Cp2112Device.PACKET_SIZE];
            req[0] = RID_TRANSFER_STATUS_REQUEST;
            req[1] = 0x01;

            if (!send(req)) {
                return fail(tag + ": 0x15 送出失敗");
            }

            byte[] rx = receive();
            if (rx == null) {
                continue;
            }

            if (rx[0] == RID_DATA_READ_RESPONSE) {
                // Auto Send Read 開啟時，資料可能比 0x16 先到
                collectReadResponse(rx);
                continue;
            }

            if (rx[0] != RID_TRANSFER_STATUS_RESPONSE) {
                log(String.format("  (略過非 0x16 封包: ReportID=0x%02X)", rx[0]));
                continue;
            }

            int status0 = rx[1] & 0xFF;
            int status1 = rx[2] & 0xFF;
            int retries = ((rx[3] & 0xFF) << 8) | (rx[4] & 0xFF);
            int bytesRead = ((rx[5] & 0xFF) << 8) | (rx[6] & 0xFF);

            log(String.format("  [0x16] poll=%d, status0=%s, status1=%s, retries=%d, bytesRead=%d",
                    poll, status0Name(status0), status1Name(status0, status1), retries, bytesRead));

            switch (status0) {
                case STATUS0_COMPLETE:
                    return true;

                case STATUS0_ERROR:
                    return fail(String.format("%s: Transfer Error (%s)",
                            tag, status1Name(status0, status1)));

                case STATUS0_IDLE:
                    // 資料已經被 Auto Send 送完時，狀態會回到 Idle
                    if (pendingRead.size() > 0) {
                        return true;
                    }
                    break;

                case STATUS0_BUSY:
                default:
                    break;
            }

            sleep(2);
        }

        i2c_cancel();
        return fail(tag + ": 等待 Transfer Complete 逾時，已送出 Cancel (0x17)");
    }

    private void collectReadResponse(byte[] rx) {
        int status = rx[1] & 0xFF;
        int len = rx[2] & 0xFF;

        if (status == STATUS0_ERROR) {
            log("  [0x13] status=Error，資料無效");
            return;
        }

        if (len > Cp2112Device.PACKET_SIZE - 3) {
            len = Cp2112Device.PACKET_SIZE - 3;
        }

        if (len > 0) {
            pendingRead.write(rx, 3, len);
        }
    }

    // ============================================================
    // 內部: USB 收送 + log
    // ============================================================

    private boolean send(byte[] packet) {
        if (verbose) {
            log("  TX: " + toHex(packet, 8));
        }
        return cp2112.sendPacket(packet);
    }

    private byte[] receive() {
        byte[] rx = cp2112.receivePacket(PACKET_TIMEOUT_MS);
        if (rx != null && verbose) {
            log("  RX: " + toHex(rx, 8));
        }
        return rx;
    }

    private static byte shiftAddress(int addr7) {
        return (byte) ((addr7 & 0x7F) << 1);
    }

    private static String status0Name(int s0) {
        switch (s0) {
            case STATUS0_IDLE:     return "Idle";
            case STATUS0_BUSY:     return "Busy";
            case STATUS0_COMPLETE: return "Complete";
            case STATUS0_ERROR:    return "Error";
            default:               return String.format("0x%02X", s0);
        }
    }

    private static String status1Name(int s0, int s1) {
        if (s0 == STATUS0_BUSY) {
            switch (s1) {
                case 0: return "Address ACKed";
                case 1: return "Address NACKed";
                case 2: return "Read in progress";
                case 3: return "Write in progress";
            }
        } else if (s0 == STATUS0_ERROR) {
            switch (s1) {
                case 0: return "Timeout / Address NACKed";
                case 1: return "Timeout / Bus not free";
                case 2: return "Arbitration lost";
                case 3: return "Read incomplete";
                case 4: return "Write incomplete";
                case 5: return "Succeeded after retries";
            }
        }
        return String.format("0x%02X", s1);
    }

    private static String toHex(byte[] data, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count && i < data.length; i++) {
            sb.append(String.format("%02X ", data[i]));
        }
        return sb.toString().trim();
    }

    private static void sleep(int ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean fail(String message) {
        lastError = message;
        log(message);
        return false;
    }

    private void log(String message) {
        if (logger != null) {
            logger.log(message);
        }
    }
}
