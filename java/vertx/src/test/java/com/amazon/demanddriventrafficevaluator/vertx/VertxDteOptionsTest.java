// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0

package com.amazon.demanddriventrafficevaluator.vertx;

import com.amazon.demanddriventrafficevaluator.repository.dao.S3ObjectListener;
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

    @Test
    void theS3ObjectListenerDefaultsToNoOpAndCanBeSet() {
        VertxDteOptions options = new VertxDteOptions();
        assertSame(S3ObjectListener.NO_OP, options.getS3ObjectListener());

        S3ObjectListener listener = new S3ObjectListener() {
        };
        assertSame(options, options.setS3ObjectListener(listener));
        assertSame(listener, options.getS3ObjectListener());
    }

    @Test
    void aNullS3ObjectListenerIsRejected() {
        VertxDteOptions options = new VertxDteOptions();

        assertThrows(NullPointerException.class, () -> options.setS3ObjectListener(null));
        assertSame(S3ObjectListener.NO_OP, options.getS3ObjectListener());
    }
}
