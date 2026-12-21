package com.ingot.cloud.file;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>缓存先腾空间再准入，组装超限不得提交部分图片。</p>
 * @author jy
 * @since 1.0.0
 */
class ThumbnailBudgetTest {
    @Test
    void settlesConcurrentInsertionsBeforeAcceptingMoreBytes() throws Exception {
        var images = new Thumbnails(null, null, null, new FileConfiguration.Limits(2, 2, 2, 1, 500, 2000), null);
        int limit = 1024 * 1024;
        try (var pool = Executors.newFixedThreadPool(8)) {
            var futures = IntStream.range(0, 256).mapToObj(index -> pool.submit(() -> {
                images.remember("id" + index, new byte[14532 + index]);
                assertTrue(images.cacheBytes() <= limit);
            })).toList();
            for (var future : futures) {
                future.get();
            }
            images.remember("large", new byte[limit + 1]);
            assertNull(images.cached("large"));
            byte[] full = new byte[limit];
            images.remember("full", full);
            assertSame(full, images.cached("full"));
            assertEquals(limit, images.cacheBytes());
        } finally {
            images.close();
        }
    }

    @Test
    void sumsManifestAndImagesBeforeCommitting() throws Exception {
        assertTrue((long) FileReads.BATCH_SLOTS * Thumbnails.BUDGET <= 64L * 1024 * 1024);
        var response = new MockHttpServletResponse();
        var part = new byte[Thumbnails.BUDGET];
        var failure = assertThrows(FileFailure.class,
                () -> FileReads.writeBatch(response, "test", List.of(part, new byte[1]), 50));
        assertEquals(413, failure.status);
        assertEquals(25, failure.suggested);
        assertFalse(response.isCommitted());
        assertEquals(0, response.getContentAsByteArray().length);
        FileReads.writeBatch(response, "test", List.of(part), 50);
        assertEquals(part.length, response.getContentLengthLong());
        assertArrayEquals(part, response.getContentAsByteArray());
    }
}
