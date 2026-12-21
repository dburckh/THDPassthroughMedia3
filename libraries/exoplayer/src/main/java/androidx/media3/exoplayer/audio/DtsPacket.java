/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package androidx.media3.exoplayer.audio;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Arrays;

public class DtsPacket {
    public static final int MIN_SAMPLE_BLOCKS = 512;
    private static final int BURST_INDEX_NA = -1;
    private static final int MAX_PACKET_SIZE = 65_536; // It's technically IEC 61937 header size + 65,535

    private static final int IEC_60958_FRAME_BYTES = 4;
    private static final int BURST_SPACING = IEC_60958_FRAME_BYTES * 3;
    private static final int[] SAMPLE_BLOCK_CODES = {MIN_SAMPLE_BLOCKS, 1024, 2048, 4096, 8192, 16384};

    // HC this at the same as the single burst value for now.
    private static final int DELAY_FACTOR_CODE = 1;
    private static final int MULTI_BURST_FLAG = 0x800;
    private static final int MULTI_BURST_MASK = 0xF7FF;

    // 0x411 = SingleBurst mode, 8192 blockSize;
    private static final short PC_DEFAULT = (short)0x411;
    private static final int SAMPLE_BLOCK_CODE_DEFAULT = 4; //8192
    // TODO: See if 4 works
    private static final int BYTE_ALIGN = 16;

    private static final ShortBuffer NULL_PAYLOAD = ShortBuffer.allocate(0);

    private final ShortBuffer dtsHdStartCode = ByteBuffer.wrap(new byte[]{0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, (byte)0xFE, (byte) 0xFE}).asReadOnlyBuffer().asShortBuffer();
    private final ByteBuffer zeroBuffer = ByteBuffer.allocateDirect(BURST_SPACING + BYTE_ALIGN - 1);
    private final int headerSize;
    private final ShortBuffer headerBuffer;
    private final ByteBuffer packet;
    private final ByteBuffer roPacket;
    private final ShortBuffer singlePayload;
    private final ShortBuffer multiPayload;
    private final ByteBuffer mbControlBuffer;

    private ShortBuffer activePayload = NULL_PAYLOAD;
    /**
     * Indicates an odd number of bytes was {@link #append(ByteBuffer)}ed.
     * This locks the buffer until getByteBuffer() is called.
     */
    private int framesCode = SAMPLE_BLOCK_CODE_DEFAULT;

    private int burstIndex = BURST_INDEX_NA;

    public DtsPacket() {
        packet = ByteBuffer.allocateDirect(MAX_PACKET_SIZE);
        roPacket = packet.duplicate().asReadOnlyBuffer();
        roPacket.order(ByteOrder.nativeOrder());

        packet.order(ByteOrder.LITTLE_ENDIAN);
        ShortBuffer shortPacket = packet.asShortBuffer();
        byte[] header = Iec61937Util.getIec61937Header(PC_DEFAULT,(short)0);
        headerSize = header.length;
        shortPacket.limit(headerSize / Short.BYTES);
        headerBuffer = shortPacket.slice();
        shortPacket.clear();
        shortPacket.put(ByteBuffer.wrap(header).asShortBuffer());
        singlePayload = shortPacket.slice();

        packet.position(headerSize);
        packet.limit(headerSize + 1);
        mbControlBuffer = packet.slice();
        packet.position(packet.limit());
        packet.limit((packet.capacity() - BURST_SPACING) & -BYTE_ALIGN);
        ByteBuffer multiPacket = packet.slice();
        packet.clear();
        multiPacket.order(ByteOrder.LITTLE_ENDIAN);
        multiPayload = multiPacket.asShortBuffer(); // Last byte is masked
        resetByteBuffer();
    }

    private void resetByteBuffer() {
        roPacket.position(roPacket.limit());
    }

    public void reset() {
        singlePayload.clear();
        multiPayload.clear();
        resetByteBuffer();
        activePayload = NULL_PAYLOAD;
        burstIndex = BURST_INDEX_NA;
        framesCode = SAMPLE_BLOCK_CODE_DEFAULT;
        headerBuffer.put(2, PC_DEFAULT);
    }

    public void init(int bytes, int burstSize) {
        int frames = burstSize / IEC_60958_FRAME_BYTES;
        int shorts = (bytes + 1) / Short.BYTES;
        int headerShorts = dtsHdStartCode.capacity() + 1;
        if (shorts + headerShorts <= singlePayload.capacity()) {
            if (activePayload != singlePayload) {
                burstIndex = BURST_INDEX_NA;
                activePayload = singlePayload;
                dtsHdStartCode.clear();
                singlePayload.clear();
                singlePayload.put(dtsHdStartCode);
                int pc = headerBuffer.get(2);
                headerBuffer.put(2, (short)(pc & MULTI_BURST_MASK));
            }
        } else {
            // This code needs real-world testing
            if (activePayload != multiPayload) {
                multiPayload.clear();
                dtsHdStartCode.clear();
                multiPayload.put(dtsHdStartCode);
            }
            activePayload = multiPayload;
            int payloadShorts = multiPayload.capacity() - dtsHdStartCode.capacity() - 1;
            int packets = (shorts + payloadShorts - 1) / payloadShorts;
            final int maxBurstCode;
            switch (packets) {
                case 2:
                    maxBurstCode = 1;
                    break;
                case 3:
                case 4:
                    maxBurstCode = 2;
                    break;
                case 5:
                case 6:
                case 7:
                case 8:
                    maxBurstCode = 3;
                    break;
                default:
                    throw new IllegalArgumentException("Illegal bursts value: " + packets + ", bytes=" + bytes +
                        ", burstSize=" + burstSize);
            }
            int bursts = 1 << maxBurstCode; //2,4,8
            frames = frames / bursts;
            burstIndex = 0;
            // De facto sets the burstIndex to 0;
            mbControlBuffer.put(0, (byte)((maxBurstCode << 5) | DELAY_FACTOR_CODE));
            int pc = headerBuffer.get(2);
            headerBuffer.put(2, (short)(pc | MULTI_BURST_FLAG));
        }
        int newFramesCode = Arrays.binarySearch(SAMPLE_BLOCK_CODES, frames);
        if (newFramesCode < 0) {
            throw new IllegalArgumentException("Unsupported frames=" + frames);
        }
        if (framesCode != newFramesCode) {
            int pc = (headerBuffer.get(2) & 0xF8FF) | (newFramesCode << 8);
            headerBuffer.put(2, (short)pc);
            framesCode = newFramesCode;
        }
    }

    /**
     * Append the buffer to the payload
     *
     * @return a read only {@link ByteBuffer} with the bytes to be written
     */
    public ByteBuffer append(ByteBuffer buffer) {
        if (roPacket.hasRemaining() || !buffer.hasRemaining()) {
            return roPacket;
        }
        ShortBuffer shortBuffer = buffer.order() == ByteOrder.BIG_ENDIAN ? buffer.asShortBuffer() :
                buffer.duplicate().order(ByteOrder.BIG_ENDIAN).asShortBuffer();
        // Skip the start code and the len (written in init())
        activePayload.position(dtsHdStartCode.capacity() + 1);
        int bytes = Iec61937Util.append(shortBuffer, activePayload);
        buffer.position(buffer.position() + bytes);
        // Update the writable packet position()
        // Handle special case with one byte remaining
        if (buffer.remaining() == 1 && activePayload.hasRemaining()) {
            // I think this is right, but I haven't encountered a packet with odd bytes
            activePayload.put((short)((buffer.get() & 0xff) << 8));
            bytes++;
        }
        int pos = (headerBuffer.capacity() + activePayload.position()) * Short.BYTES;
        if (activePayload == multiPayload) {
            // MBControl
            pos++;
            int mbControl = (mbControlBuffer.get(0) & 0xe3) | (burstIndex << 2);
            mbControlBuffer.put(0, (byte) mbControl);
            burstIndex++;
        }
        packet.position(pos);
        activePayload.put(dtsHdStartCode.capacity(), (short)bytes);

        // Handle packet alignment and burst spacing
        int remainder = packet.position() & (BYTE_ALIGN - 1);
        int padding = remainder == 0 ? 0 : (BYTE_ALIGN - remainder);
        headerBuffer.put(3, (short)(packet.position() + padding - headerSize));
        if (activePayload == multiPayload) {
            padding += BURST_SPACING;
            multiPayload.clear();
        }
        zeroBuffer.position(zeroBuffer.capacity() - padding);
        packet.put(zeroBuffer);
        roPacket.clear();
        roPacket.limit(packet.position());
        return roPacket;
    }

    public ByteBuffer getByteBuffer() {
        return roPacket;
    }
}
