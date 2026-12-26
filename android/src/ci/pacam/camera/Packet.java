package ci.pacam.camera;

import java.nio.ByteBuffer;

/** Paquet du protocole PACAM (voir docs/PROTOCOLE.md). */
final class Packet {
    static final int HELLO = 1, FORMAT = 2, VIDEO = 3, AUDIO = 4, PONG = 6;
    static final int C_HELLO = 16, C_COMMAND = 17, C_KEYFRAME = 18, C_PING = 19;

    final int type;
    final boolean key;
    final byte[] bytes;

    Packet(int type, boolean key, long ptsUs, byte[] body) {
        this(type, key, ptsUs, body, 0, body.length);
    }

    Packet(int type, boolean key, long ptsUs, byte[] body, int off, int len) {
        this.type = type;
        this.key = key;
        ByteBuffer b = ByteBuffer.allocate(16 + len);
        b.put((byte) 'P').put((byte) 'C').put((byte) type).put((byte) (key ? 1 : 0));
        b.putInt(len).putLong(ptsUs);
        b.put(body, off, len);
        bytes = b.array();
    }
}
