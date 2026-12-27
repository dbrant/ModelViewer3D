package com.dmitrybrant.modelviewer.util;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import static org.junit.Assert.*;

public class ZstdInputStreamTest {
    /** The lines of text() as compressed by "zstd -19". */
    private static final String COMPRESSED_TEXT = """
            KLUv/WRJO30tAKqIRA8bYEtSyAEA+4zfqKACIFSgKJfIlhXypbwOJ4ET+QDnAOgAlFpxXr/yMfs4wiwNT8iQ+Wd3B8ZaITcGN2nUNrOr9kZvF+TgLKEm8kbV
            ZYWqipqoSZKmTfPKczV4tFAXx/R11OWGkzb6+Ldhbgl+WEixKPQzUQbOMqmale/Icz44BAstDu0Z0RlXyaQrzOGl59NgCQspvtr70Q7HMMnypq9jXgbHLFSI
            914TVeDkSSKZ+irmYvBmoSiO952oAzeeZHWUt507gk8LKZb1oyg1zpOuWOedOUNwsNDi0FOiw3VSxfllzCdYLKT4vaPlOEnbvJ43OCwUr48SgAGCDQQooIAB
            AhxYoIFBAAkeKEgwKDggwcAABQYbFCSAwAAB3R0Sa19ulG7Sqm0cV80YvcMgR2kJRZHnVRcXqkbUVE2SVImT/4qfXxPu1Rdq5A73L0O8Hn7TXZr1MXzakJn7
            YXzxCFkZy3Q+jSkXnDlspGpW8aHjCWcsBIc7CC3BgYqG84/QkTOs/IL0UZhl7pIz/kwItkiwhQxif1zf4nBL0+NllizyhnKp35HXDeKIWoSqiBeicjVCqgVl
            Gk4koWQi3+qbXl6oF3OFmtQR1L5VtJ7Ibuar5Ktj/NHqE3eYEH7HIeRIWB4aH4eIsoExLyykW7HaZyc8POdAhxFTaBE6hJTnJNiZkqu70UbgGDxp1jaV19N5
            2eBwWKgQr+w1i4rjZE2SLsXUv5q5OMGzhQriqPtO1BRuPGnVR4lP+5k7GMYPHiEnY3HnI02Ucs6f1NGs8w7DnCE4zBZaHCQNpzRC5wxrY0G6why8yxl/uGBL
            sIVUEN/vvUfr4biZ5CBvFF6L55WDQ8QilIgnrVxqSCVBmRQTSSiZxLeSTS8t1BO5QslSh7x99Wgtw240q+SgjguP1p645xC+xSGkSFhCGx82opxgzBEL6VSs
            5dn5hqcs0EEzhZbQYZLyDA92eHKdGaWOOD98pYTZRyHMYntCWuYHCQMEkmSpEy+vOjKXg4RvLBbKIg6K9G0laofwM5RdGkUfY/JWJHOHN8w/tZBTsTS0H7tR
            XsrxpBuprWZ19J1h5xwbQojVQqviMI+ee0QnJhjqEAvSHQrzHC8rMR83guURFjJC/DJ6h0W0WtAMxSz5lDczfL3hvA0MEsG0UKZ4IezlMqoHKWJwIgkpmWZ8
            tXGuiqELn4X6xBGzvg6L+h479FbJMnV895bd3BIL8eEsJCcW2foZLUpqDMu1kD5SrBy9I0Fz3goMtCy0SBxe9YwqOg6RVWiMUhMdpn3ctNlUWrDMLeTFl+n9
            EIMeqBLAc4pk738G0m+kAxJIEIjAkoLfQz+hMfbJZj8EDC3m8362GrsRLh4Ws5gKXe9a0Mhc75Ga/FTouteCRuZ6j9Tkp0LXvRY0Mtd7pCY/FbrutqCRud4j
            Nfmp0HW3BY3M9R6pyU+FrruWaGSu90hNfiKWkximMZ49Ps4Z9ZbFWdB/qMVRo73EoRDhPndO83nggMpAIATdWzvTUtQjSgtNRiForkNkaiwnR2KbUWG5BBqh
            3rsLzjvTSyaw5MJhLW1qfMhdumY/6fPQdWiYK9d0OEhys+YM5/PCdSHXu9UqnKjHb5J70mAoblwM9K7bo8PL/fJlofF98wIAzI3W/tKbBaLjsHYOum5RTTRO
            +0vfLJCmOKTi0JiOpWxPcafynnJ903tdjw4v98uXhab3zc/LyqvderDUqGK+XkNhrF78nqG5xqrTw7NxQ4bzeeG6MOfdahVO1OMXnxRNu8Guzobbc8j124On
            AJGcDbfmXkCb5Oy/FvFVcuXntdNlomW33wS74tNQnfq3Pldnw+058vrtwVOuld8kERak/ebi7nb7TbArvvsBRhbaBphmsBm2bdi2YduSIVNGFEk40lb4PIh3
            aIJKs9MZ9pSdZCcZVpkxT1jzKyMVAqC1AsD9wd0=
            """;

    /** A frame with a raw block ("abc"), and a block of a repeated byte ("xxxxx"). */
    private static final byte[] SIMPLE_FRAME = {0x28, (byte) 0xb5, 0x2f, (byte) 0xfd, 0x20, 8, 0x18, 0, 0, 'a', 'b', 'c', 0x2b, 0, 0, 'x'};
    private static final byte[] SKIPPABLE_FRAME = {0x51, 0x2a, 0x4d, 0x18, 3, 0, 0, 0, 1, 2, 3};

    @Test
    public void testCompressedText() throws Exception {
        assertEquals(text(), decompress(compressedText()));
    }

    @Test
    public void testSimpleBlocks() throws Exception {
        assertEquals("abcxxxxx", decompress(SIMPLE_FRAME));
    }

    @Test
    public void testMultipleFrames() throws Exception {
        assertEquals("abcxxxxx" + text() + "abcxxxxx", decompress(concatenate(SIMPLE_FRAME, compressedText(), SKIPPABLE_FRAME, SIMPLE_FRAME, SKIPPABLE_FRAME)));
    }

    @Test
    public void testSingleBytes() throws Exception {
        InputStream stream = new ZstdInputStream(new ByteArrayInputStream(SIMPLE_FRAME));
        for (char c : "abcxxxxx".toCharArray()) {
            assertEquals(c, stream.read());
        }
        assertEquals(-1, stream.read());
    }

    @Test
    public void testDamagedFiles() {
        byte[] compressed = compressedText();
        for (int length = 1; length < compressed.length; length += 7) {
            byte[] truncated = Arrays.copyOf(compressed, length);
            assertThrows(IOException.class, () -> decompress(truncated));
        }
        // Damaged data may still be decompressed into something, but if not, then that's reported properly.
        for (int i = 4; i < compressed.length; i++) {
            byte[] damaged = compressed.clone();
            damaged[i] ^= 0x55;
            try {
                decompress(damaged);
            } catch (IOException e) {
                assertNotNull(e.getMessage());
            }
        }
    }

    private static String text() {
        StringBuilder text = new StringBuilder();
        for (int i = 1; i <= 400; i++) {
            text.append(i > 1 ? "\n" : "").append("Line ").append(i).append(" of the text, squared: ").append(i * i).append(". ");
        }
        return text.toString();
    }

    private static byte[] compressedText() {
        return Base64.getMimeDecoder().decode(COMPRESSED_TEXT);
    }

    private static String decompress(byte[] data) throws IOException {
        InputStream stream = new ZstdInputStream(new ByteArrayInputStream(data));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[1000];
        int count;
        while ((count = stream.read(buffer)) >= 0) {
            out.write(buffer, 0, count);
        }
        return new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] concatenate(byte[]... arrays) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] array : arrays) {
            out.write(array, 0, array.length);
        }
        return out.toByteArray();
    }
}
