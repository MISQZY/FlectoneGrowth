package org.misqzy.flectonegrowth.common.network;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SyncMessageCodecTest {

    private static void assertSyncEquals(SyncMessage expected, SyncMessage actual) {
        assertEquals(expected.type(), actual.type());
        assertEquals(expected.playerUuid(), actual.playerUuid());
        assertEquals(expected.stringValue(), actual.stringValue());
        assertEquals(expected.doubleValue(), actual.doubleValue());
        assertEquals(expected.sourceServerId(), actual.sourceServerId());
    }

    @Test
    void roundTripsAllMessageTypes() {
        UUID id = UUID.randomUUID();
        SyncMessage scaleSet = SyncMessage.scaleSet(id, 0.85, "survival-1");
        assertSyncEquals(scaleSet, SyncMessageCodec.decode(SyncMessageCodec.encode(scaleSet)));

        SyncMessage scaleRemoved = SyncMessage.scaleRemoved(id, "survival-1");
        assertSyncEquals(scaleRemoved, SyncMessageCodec.decode(SyncMessageCodec.encode(scaleRemoved)));

        SyncMessage genderSet = SyncMessage.genderSet(id, "female", "survival-1");
        assertSyncEquals(genderSet, SyncMessageCodec.decode(SyncMessageCodec.encode(genderSet)));
    }

    @Test
    void rejectsInvalidPayloadsWithFixedSafeMessages() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> SyncMessageCodec.encode(null));
        assertThrows(IllegalArgumentException.class, () -> SyncMessageCodec.encode(SyncMessage.scaleSet(UUID.randomUUID(), Double.NaN, "srv")));
        assertThrows(IllegalArgumentException.class, () -> SyncMessageCodec.decode(null));
        assertThrows(IllegalArgumentException.class, () -> SyncMessageCodec.decode(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> SyncMessageCodec.decode(new byte[SyncMessageCodec.MAX_PAYLOAD_BYTES + 1]));

        // Unknown type must NOT echo untrusted payload bytes into the exception message (PluginLog DoS prevention)
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bos)) {
            out.writeByte(SyncMessageCodec.PROTOCOL_VERSION);
            String payload = "EVIL_UNIQUE_TOKEN_12345";
            out.writeShort(payload.length());
            out.writeBytes(payload);
        }
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> SyncMessageCodec.decode(bos.toByteArray()));
        assertFalse(ex.getMessage().contains("EVIL_UNIQUE_TOKEN_12345"));

        // Semantic invariant checks: GENDER_SET requires non-blank key, SCALE_SET requires positive scale, sourceServerId non-blank
        assertThrows(IllegalArgumentException.class, () -> SyncMessageCodec.decode(
                SyncMessageCodec.encode(SyncMessage.genderSet(UUID.randomUUID(), "", "srv"))));
        assertThrows(IllegalArgumentException.class, () -> SyncMessageCodec.decode(
                SyncMessageCodec.encode(SyncMessage.scaleSet(UUID.randomUUID(), -1.0, "srv"))));
        assertThrows(IllegalArgumentException.class, () -> SyncMessageCodec.decode(
                SyncMessageCodec.encode(SyncMessage.scaleRemoved(UUID.randomUUID(), ""))));

        // Trailing bytes rejected
        byte[] valid = SyncMessageCodec.encode(SyncMessage.scaleRemoved(UUID.randomUUID(), "srv"));
        byte[] withTrailing = new byte[valid.length + 1];
        System.arraycopy(valid, 0, withTrailing, 0, valid.length);
        assertThrows(IllegalArgumentException.class, () -> SyncMessageCodec.decode(withTrailing));
    }
}
