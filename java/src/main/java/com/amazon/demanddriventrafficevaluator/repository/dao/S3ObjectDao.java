// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0

package com.amazon.demanddriventrafficevaluator.repository.dao;

import lombok.extern.log4j.Log4j2;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.InputStream;
import java.util.Objects;
import java.util.Optional;

/**
 * A Data Access Object (DAO) implementation for interacting with Amazon S3 objects.
 * <p>
 * This class provides methods to retrieve objects from Amazon S3 as input streams.
 * It implements the Dao interface, specifying String as the key type (for S3 object keys)
 * and InputStream as the value type (for S3 object content).
 * </p>
 * <p>
 * Note: This implementation only supports retrieving objects from S3. The put operation
 * is not supported and will throw an UnsupportedOperationException if called.
 * </p>
 */
@Log4j2
public class S3ObjectDao implements Dao<String, InputStream> {

    /** Default largest object {@link #getIfChanged} downloads: 30 MiB. */
    public static final long DEFAULT_MAX_S3_OBJECT_SIZE_BYTES = 30L * 1024 * 1024;

    private final S3Client s3Client;
    private final long maxObjectSizeBytes;
    private final S3ObjectListener listener;

    public S3ObjectDao(S3Client s3Client) {
        this(s3Client, DEFAULT_MAX_S3_OBJECT_SIZE_BYTES);
    }

    /**
     * @param maxObjectSizeBytes the largest object to download; a larger one is skipped as not found. Must be
     *                           positive.
     */
    public S3ObjectDao(S3Client s3Client, long maxObjectSizeBytes) {
        this(s3Client, maxObjectSizeBytes, S3ObjectListener.NO_OP);
    }

    /**
     * @param maxObjectSizeBytes the largest object to download; a larger one is skipped as not found. Must be
     *                           positive.
     * @param listener           told when an object is skipped as too large, is missing, or cannot be read
     */
    public S3ObjectDao(S3Client s3Client, long maxObjectSizeBytes, S3ObjectListener listener) {
        this.s3Client = s3Client;
        this.maxObjectSizeBytes = checkMaxObjectSizeBytes(maxObjectSizeBytes);
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    /**
     * Returns {@code maxObjectSizeBytes} if it is a valid cap.
     *
     * @throws IllegalArgumentException if it is not positive
     */
    public static long checkMaxObjectSizeBytes(long maxObjectSizeBytes) {
        if (maxObjectSizeBytes <= 0) {
            throw new IllegalArgumentException("maxObjectSizeBytes must be positive: " + maxObjectSizeBytes);
        }
        return maxObjectSizeBytes;
    }

    public long getMaxObjectSizeBytes() {
        return maxObjectSizeBytes;
    }

    public S3ObjectListener getListener() {
        return listener;
    }

    /**
     * Retrieves an object from Amazon S3 as an InputStream.
     * <p>
     * This method attempts to fetch the object specified by the bucket name and key from S3.
     * If the object exceeds the configured maximum size (30 MiB by default), it logs a warning
     * and returns an empty Optional without reading the content.
     * If successful, it returns the object's content as an InputStream wrapped in an Optional.
     * If an error occurs during the retrieval process, it logs the error and returns an empty Optional.
     * An object over the size limit, a missing object and any other error are also reported to this DAO's
     * {@link S3ObjectListener}.
     * </p>
     *
     * @param bucketName The name of the S3 bucket containing the object.
     * @param key        The key of the object in the S3 bucket.
     * @return An Optional containing the InputStream of the S3 object if found and within size limits,
     *         or an empty Optional if not found, too large, or if an error occurs.
     */
    @Override
    public Optional<InputStream> get(String bucketName, String key) {
        return getIfChanged(bucketName, key, null).getValue();
    }

    /**
     * Retrieves an object from Amazon S3 unless its ETag matches {@code knownVersion}.
     * <p>
     * The ETag comes from the HeadObject request that already checks the size limit, so an
     * unchanged object costs that one request and no download.
     * </p>
     *
     * @param bucketName   The name of the S3 bucket containing the object.
     * @param key          The key of the object in the S3 bucket.
     * @param knownVersion The ETag of the copy the caller already has, or null if none.
     * @return The object's content, not modified if its ETag equals {@code knownVersion}, or not found
     *         if it is missing, too large, or an error occurs.
     */
    @Override
    public ConditionalGetResult<InputStream> getIfChanged(String bucketName, String key, String knownVersion) {
        try {
            HeadObjectRequest headRequest = HeadObjectRequest.builder()
                    .bucket(bucketName)
                    .key(key)
                    .build();
            HeadObjectResponse headResponse = s3Client.headObject(headRequest);
            Long contentLength = headResponse.contentLength();
            if (contentLength != null && contentLength > maxObjectSizeBytes) {
                log.warn("S3 object {}/{} exceeds max size: {} bytes (limit: {} bytes). Skipping download.",
                        bucketName, key, contentLength, maxObjectSizeBytes);
                tell(() -> listener.onObjectTooLarge(bucketName, key, contentLength, maxObjectSizeBytes));
                return ConditionalGetResult.notFound();
            }
            if (knownVersion != null && knownVersion.equals(headResponse.eTag())) {
                log.debug("S3 object {}/{} is unchanged (ETag {}). Skipping download.", bucketName, key, knownVersion);
                return ConditionalGetResult.notModified();
            }

            GetObjectRequest getObjectRequest = GetObjectRequest.builder()
                    .bucket(bucketName)
                    .key(key)
                    .build();
            return ConditionalGetResult.found(s3Client.getObject(getObjectRequest));
        } catch (Exception e) {
            log.error("Error getting object with key {} from S3", key, e);
            if (isNotFound(e)) {
                tell(() -> listener.onObjectNotFound(bucketName, key));
            } else {
                tell(() -> listener.onObjectError(bucketName, key, e));
            }
            return ConditionalGetResult.notFound();
        }
    }

    // A missing key: HeadObject has no body, so the SDK reports it as a 404 rather than always as NoSuchKeyException.
    private static boolean isNotFound(Exception e) {
        return e instanceof NoSuchKeyException
                || (e instanceof S3Exception && ((S3Exception) e).statusCode() == 404);
    }

    // A listener must never change the result of a load. Exception, not only RuntimeException: a listener written in
    // another JVM language can throw a checked exception the interface does not declare. Errors still propagate.
    private static void tell(Runnable notification) {
        try {
            notification.run();
        } catch (Exception e) {
            log.warn("S3ObjectListener threw; ignoring it", e);
        }
    }

    /**
     * This operation is not supported for S3 objects in this implementation.
     *
     * @param bucketName The name of the S3 bucket.
     * @param key        The key of the object in the S3 bucket.
     * @param value      The InputStream to be stored.
     * @throws UnsupportedOperationException always, as this operation is not supported.
     */
    @Override
    public void put(String bucketName, String key, InputStream value) {
        throw new UnsupportedOperationException();
    }

    /**
     * This operation is not supported for S3 objects in this implementation.
     *
     * @param bucketName The name of the S3 bucket.
     * @throws UnsupportedOperationException always, as this operation is not supported.
     */
    @Override
    public void clear(String bucketName) {
        throw new UnsupportedOperationException();
    }
}
