package jp.co.translacat.novel.application;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** 사전 생성기에 사용하는 단일 스트림, 모노 Opus Ogg 파일의 형식과 재생 시간을 검증한다. */
final class NovelPreparedOpus {
    static final String CONTENT_TYPE = "audio/ogg";
    static final String FORMAT = "ogg";
    private static final byte[] OGG = marker("OggS");
    private static final byte[] HEAD = marker("OpusHead");
    private static final byte[] TAGS = marker("OpusTags");
    private static final int HEADER_SIZE = 27;
    private static final int PACKET_BYTES = 60;
    private static final int PACKET_SAMPLES = 960;
    private static final int SAMPLE_RATE = 48000;

    private NovelPreparedOpus() {
    }

    /** 20ms, 24 kbps CBR로 인코딩한 완결 파일의 실제 샘플 길이를 초 단위로 반환한다. */
    static double duration(byte[] data) {
        ByteBuffer bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int offset = 0;
        int page = 0;
        int serial = 0;
        int preSkip = 0;
        long previousSamples = 0;
        long packetCount = 0;
        boolean ended = false;

        // 페이지 경계와 CRC를 확인한 후에만 패킷과 재생 위치를 읽는다.
        while (offset < data.length && !ended) {
            require(data.length - offset >= HEADER_SIZE && matches(data, offset, OGG) && data[offset + 4] == 0);
            int flags = Byte.toUnsignedInt(data[offset + 5]);
            int segments = Byte.toUnsignedInt(data[offset + 26]);
            int body = offset + HEADER_SIZE + segments;
            require(segments > 0 && body <= data.length && bytes.getInt(offset + 18) == page);
            int end = body;
            for (int index = offset + HEADER_SIZE; index < body; index++) {
                end += Byte.toUnsignedInt(data[index]);
            }
            require(end <= data.length && bytes.getInt(offset + 22) == checksum(data, offset, end));
            long samples = bytes.getLong(offset + 6);

            // 인코더 계약에서는 식별 헤더, 태그, 오디오 패킷이 각각 별도 페이지에 있다.
            if (page == 0) {
                require(flags == 2 && samples == 0 && segments == 1 && end - body == 19 && matches(data, body, HEAD));
                require(data[body + 8] == 1 && data[body + 9] == 1 && data[body + 18] == 0);
                serial = bytes.getInt(offset + 14);
                preSkip = Short.toUnsignedInt(bytes.getShort(body + 10));
            } else {
                require(bytes.getInt(offset + 14) == serial);
                if (page == 1) {
                    require(flags == 0 && samples == 0 && end - body >= 16 && matches(data, body, TAGS)
                            && Byte.toUnsignedInt(data[body - 1]) < 255);
                } else {
                    require(flags == 0 || flags == 4);
                    for (int index = 0; index < segments; index++) {
                        require(Byte.toUnsignedInt(data[offset + HEADER_SIZE + index]) == PACKET_BYTES);
                        require(isMonoFramePacket(data, body + PACKET_BYTES * index));
                    }
                    packetCount += segments;
                    ended = flags == 4;
                    long decodedSamples = packetCount * PACKET_SAMPLES;
                    require(samples > previousSamples && samples <= decodedSamples
                            && (ended ? samples > decodedSamples - PACKET_SAMPLES : samples == decodedSamples));
                    previousSamples = samples;
                }
            }
            offset = end;
            page++;
        }

        require(ended && offset == data.length && previousSamples > preSkip);
        return (previousSamples - preSkip) / (double) SAMPLE_RATE;
    }

    // 60바이트 Opus 패킷의 모노 단일 프레임과 정상 패딩 범위를 검사한다.
    private static boolean isMonoFramePacket(byte[] data, int offset) {
        int toc = Byte.toUnsignedInt(data[offset]);
        if ((toc & 4) != 0 || samplesPerFrame(toc >>> 3) != PACKET_SAMPLES) {
            return false;
        }

        // RFC 6716의 코드 3도 프레임 수가 1이면 같은 20ms 프레임을 담을 수 있다.
        int framing = toc & 3;
        if (framing == 0) {
            return true;
        }
        if (framing != 3) {
            return false;
        }

        int frameControl = Byte.toUnsignedInt(data[offset + 1]);
        return (frameControl & 63) == 1
                && ((frameControl & 64) == 0 || Byte.toUnsignedInt(data[offset + 2]) <= PACKET_BYTES - 3);
    }

    // Opus 구성값의 모드별 프레임 길이를 48kHz 샘플 수로 반환한다.
    private static int samplesPerFrame(int configuration) {
        if (configuration < 12) {
            return switch (configuration & 3) {
                case 0 -> 480;
                case 1 -> 960;
                case 2 -> 1920;
                default -> 2880;
            };
        }

        // 모드 경계가 다르면 구성값의 하위 비트가 뜻하는 시간이 달라진다.
        if (configuration < 16) {
            return (configuration & 1) == 0 ? 480 : 960;
        }
        return 120 << (configuration & 3);
    }

    // Ogg 페이지 범위의 CRC를 계산한다. 기존 체크섬 바이트는 계산할 때 0으로 처리한다.
    private static int checksum(byte[] data, int offset, int end) {
        int crc = 0;
        for (int index = offset; index < end; index++) {
            int position = index - offset;
            int value = position >= 22 && position < 26 ? 0 : Byte.toUnsignedInt(data[index]);
            crc ^= value << 24;

            // 페이지 순서대로 한 바이트를 먼저 결합한 뒤 다항식의 비트 갱신을 수행한다.
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc << 1) ^ (crc < 0 ? 0x04c11db7 : 0);
            }
        }
        return crc;
    }

    private static byte[] marker(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static boolean matches(byte[] data, int offset, byte[] marker) {
        return Arrays.equals(data, offset, offset + marker.length, marker, 0, marker.length);
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid prepared Ogg Opus");
        }
    }
}
