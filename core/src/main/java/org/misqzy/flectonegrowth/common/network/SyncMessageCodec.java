package org.misqzy.flectonegrowth.common.network;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Binary (de)serialisation for {@link SyncMessage}, deliberately written
 * with plain {@link DataOutputStream}/{@link DataInputStream} instead of a
 * Bukkit {@code ByteArrayDataOutput} so both the Bukkit module and the
 * proxy module (Velocity) could decode the exact same bytes off their
 * respective plugin-messaging channel without any Bukkit dependency on the
 * proxy side, even though Velocity chooses not to (it relays the raw bytes
 * unmodified instead - see {@code docs/ARCHITECTURE.md}).
 */
public final class SyncMessageCodec {

    /** Plugin messaging channel shared by every module. */
    public static final String CHANNEL = "flectonegrowth:sync";

    /** Wire protocol version header for rolling-upgrade compatibility checks. */
    public static final byte PROTOCOL_VERSION = 1;

    /** Hard cap on total encoded payload size (bytes) to reject oversized/malicious frames early. */
    public static final int MAX_PAYLOAD_BYTES = 1024;

    private static final int MAX_STRING_BYTES = 256;

    private SyncMessageCodec() {}

    public static byte[] encode(SyncMessage message) {
        if (message == null) throw new IllegalArgumentException("SyncMessage must not be null");
        if (!Double.isFinite(message.doubleValue())) {
            throw new IllegalArgumentException("SyncMessage doubleValue must be finite: " + message.doubleValue());
        }
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bos)) {
            out.writeByte(PROTOCOL_VERSION);
            writeBoundedUtf(out, message.type().name());
            out.writeLong(message.playerUuid().getMostSignificantBits());
            out.writeLong(message.playerUuid().getLeastSignificantBits());
            writeBoundedUtf(out, message.stringValue() != null ? message.stringValue() : "");
            out.writeDouble(message.doubleValue());
            writeBoundedUtf(out, message.sourceServerId() != null ? message.sourceServerId() : "");
            out.flush();
            byte[] encoded = bos.toByteArray();
            if (encoded.length > MAX_PAYLOAD_BYTES) {
                throw new IllegalArgumentException("Encoded SyncMessage exceeds " + MAX_PAYLOAD_BYTES + " bytes");
            }
            return encoded;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to encode SyncMessage", e);
        }
    }

    public static SyncMessage decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("SyncMessage payload is empty");
        }
        if (bytes.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("SyncMessage payload exceeds max size (" + bytes.length + " > " + MAX_PAYLOAD_BYTES + ")");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            byte version = in.readByte();
            if (version != PROTOCOL_VERSION) {
                throw new IllegalArgumentException("Unsupported SyncMessage protocol version: " + version);
            }
            SyncMessage.Type type = SyncMessage.Type.valueOf(readBoundedUtf(in));
            long msb = in.readLong();
            long lsb = in.readLong();
            String stringValue = readBoundedUtf(in);
            double doubleValue = in.readDouble();
            if (!Double.isFinite(doubleValue)) {
                throw new IllegalArgumentException("Non-finite doubleValue in SyncMessage: " + doubleValue);
            }
            String sourceServerId = readBoundedUtf(in);
            if (in.available() != 0) {
                throw new IllegalArgumentException("Unexpected trailing bytes in SyncMessage (" + in.available() + ")");
            }
            return SyncMessage.raw(type, new UUID(msb, lsb),
                    stringValue.isEmpty() ? null : stringValue, doubleValue, sourceServerId);
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to decode SyncMessage", e);
        }
    }

    private static void writeBoundedUtf(DataOutputStream out, String value) throws IOException {
        byte[] utf = value.getBytes(StandardCharsets.UTF_8);
        if (utf.length > MAX_STRING_BYTES) {
            throw new IllegalArgumentException("SyncMessage string field exceeds " + MAX_STRING_BYTES + " UTF-8 bytes");
        }
        out.writeShort(utf.length);
        out.write(utf);
    }

    /**
     * Reads a length-prefixed UTF-8 string after verifying {@code len <= MAX_STRING_BYTES}
     * and {@code len <= in.available()} <i>before</i> allocating the buffer, avoiding
     * {@link DataInputStream#readUTF()}'s 192 KB heap-amplification DoS on malformed frames.
     */
    private static String readBoundedUtf(DataInputStream in) throws IOException {
        int len = in.readUnsignedShort();
        if (len > MAX_STRING_BYTES) {
            throw new IllegalArgumentException("SyncMessage string length exceeds limit: " + len);
        }
        if (len > in.available()) {
            throw new EOFException("Truncated SyncMessage string: expected " + len + " bytes, available " + in.available());
        }
        byte[] buf = new byte[len];
        in.readFully(buf);
        return new String(buf, StandardCharsets.UTF_8);
    }
}
