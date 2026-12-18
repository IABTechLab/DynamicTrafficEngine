// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0

package com.amazon.demanddriventrafficevaluator.vertx;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class VertxDteOptionsTest {

    @Test
    void theS3ObjectSizeCapDefaultsTo30MiB() {
        assertEquals(30L * 1024 * 1024, VertxDteOptions.DEFAULT_MAX_S3_OBJECT_SIZE_BYTES);
        assertEquals(VertxDteOptions.DEFAULT_MAX_S3_OBJECT_SIZE_BYTES, new VertxDteOptions().getMaxS3ObjectSizeBytes());
    }

    @Test
    void theS3ObjectSizeCapCanBeRaised() {
        VertxDteOptions options = new VertxDteOptions();

        assertSame(options, options.setMaxS3ObjectSizeBytes(256L * 1024 * 1024));
        assertEquals(256L * 1024 * 1024, options.getMaxS3ObjectSizeBytes());
    }

    @Test
    void aNonPositiveS3ObjectSizeCapIsRejected() {
        VertxDteOptions options = new VertxDteOptions();

        assertThrows(IllegalArgumentException.class, () -> options.setMaxS3ObjectSizeBytes(0L));
        assertThrows(IllegalArgumentException.class, () -> options.setMaxS3ObjectSizeBytes(-1L));
        assertEquals(VertxDteOptions.DEFAULT_MAX_S3_OBJECT_SIZE_BYTES, options.getMaxS3ObjectSizeBytes());
    }
}
