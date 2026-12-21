package com.ingot.cloud.iam.infrastructure.storage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class IamOssPathsTest {

    @Test
    void storeOnlyBoundReferences() {
        var ref="ab1cd123-1234-4567-8690-123456789012";
        assertEquals(ref,IamOssPaths.store(ref));
        assertNull(IamOssPaths.store(null));
        for (var input:java.util.List.of("","https://minio.local/bucket/key","bucket/key","ep:menu"))
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->IamOssPaths.store(input));
    }
}
