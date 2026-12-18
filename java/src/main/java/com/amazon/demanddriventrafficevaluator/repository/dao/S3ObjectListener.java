// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0

package com.amazon.demanddriventrafficevaluator.repository.dao;

/**
 * Told when {@link S3ObjectDao} cannot return an S3 object, so a caller can count it, for example as a metric.
 * <p>
 * Each case also logs, but a log line repeats on every refresh on every host and is easy to miss, and the load
 * carries on without the file. Every method has an empty default, so an implementation overrides only what it needs.
 * </p>
 * <p>
 * Called inline on the thread that loads the file, once per attempt (so once per refresh while the cause lasts).
 * Loads run on more than one thread, so calls can overlap: an implementation must be thread-safe. Keep it cheap and
 * non-blocking, and do not read S3 through the library from it. An exception it throws is logged and does not
 * change the result of the load.
 * </p>
 */
public interface S3ObjectListener {

    /** The listener that does nothing, the default. */
    S3ObjectListener NO_OP = new S3ObjectListener() {
    };

    /**
     * The object is larger than the configured maximum, so it was not downloaded.
     *
     * @param bucketName   the bucket
     * @param key          the object key
     * @param sizeBytes    the object's size, from its HeadObject response
     * @param maxSizeBytes the configured maximum
     */
    default void onObjectTooLarge(String bucketName, String key, long sizeBytes, long maxSizeBytes) {
    }

    /**
     * The object does not exist (HTTP 404).
     *
     * @param bucketName the bucket
     * @param key        the object key
     */
    default void onObjectNotFound(String bucketName, String key) {
    }

    /**
     * Getting the object failed for any other reason, for example access denied, throttling or a network error.
     *
     * @param bucketName the bucket
     * @param key        the object key
     * @param error      the exception the S3 client threw
     */
    default void onObjectError(String bucketName, String key, Exception error) {
    }
}
