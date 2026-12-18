// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0

package com.amazon.demanddriventrafficevaluator.repository.dao;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.InputStream;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class S3ObjectDaoTest {

    @Mock
    private S3Client mockS3Client;

    @Mock
    private InputStream mockInputStream;

    @Mock
    private ResponseInputStream<GetObjectResponse> mockResponseResponseInputStream;

    private S3ObjectDao s3ObjectDao;

    @BeforeEach
    void setUp() {
        s3ObjectDao = new S3ObjectDao(mockS3Client);
    }

    @Test
    void testGet_Successful() {
        // Arrange
        String bucketName = "testBucket";
        String key = "testKey";
        GetObjectRequest expectedRequest = GetObjectRequest.builder()
                .bucket(bucketName)
                .key(key)
                .build();
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(1024L).build());
        when(mockS3Client.getObject(any(GetObjectRequest.class))).thenReturn(mockResponseResponseInputStream);

        // Act
        Optional<InputStream> result = s3ObjectDao.get(bucketName, key);

        // Assert
        assertTrue(result.isPresent());
        assertEquals(mockResponseResponseInputStream, result.get());
        verify(mockS3Client).getObject(eq(expectedRequest));
    }

    @Test
    void testGet_WhenS3ExceptionThrown() {
        // Arrange
        String bucketName = "testBucket";
        String key = "testKey";
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(S3Exception.builder().message("S3 Error").build());

        // Act
        Optional<InputStream> result = s3ObjectDao.get(bucketName, key);

        // Assert
        assertFalse(result.isPresent());
        verify(mockS3Client).headObject(any(HeadObjectRequest.class));
    }

    @Test
    void testGet_WhenGenericExceptionThrown() {
        // Arrange
        String bucketName = "testBucket";
        String key = "testKey";
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(new RuntimeException("Unexpected error"));

        // Act
        Optional<InputStream> result = s3ObjectDao.get(bucketName, key);

        // Assert
        assertFalse(result.isPresent());
        verify(mockS3Client).headObject(any(HeadObjectRequest.class));
    }

    @Test
    void testGet_ExceedsMaxSize_ReturnsEmpty() {
        // Arrange
        String bucketName = "testBucket";
        String key = "testKey";
        long oversizedLength = 31L * 1024 * 1024; // 31 MB
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(oversizedLength).build());

        // Act
        Optional<InputStream> result = s3ObjectDao.get(bucketName, key);

        // Assert
        assertFalse(result.isPresent());
        verify(mockS3Client).headObject(any(HeadObjectRequest.class));
        verify(mockS3Client, org.mockito.Mockito.never()).getObject(any(GetObjectRequest.class));
    }

    @Test
    void testGetIfChanged_SameETag_ReturnsNotModifiedWithoutGet() {
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(1024L).eTag("\"etag-1\"").build());

        ConditionalGetResult<InputStream> result = s3ObjectDao.getIfChanged("testBucket", "testKey", "\"etag-1\"");

        assertTrue(result.isNotModified());
        assertFalse(result.getValue().isPresent());
        verify(mockS3Client, org.mockito.Mockito.never()).getObject(any(GetObjectRequest.class));
    }

    @Test
    void testGetIfChanged_DifferentETag_ReturnsObject() {
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(1024L).eTag("\"etag-2\"").build());
        when(mockS3Client.getObject(any(GetObjectRequest.class))).thenReturn(mockResponseResponseInputStream);

        ConditionalGetResult<InputStream> result = s3ObjectDao.getIfChanged("testBucket", "testKey", "\"etag-1\"");

        assertFalse(result.isNotModified());
        assertEquals(mockResponseResponseInputStream, result.getValue().orElseThrow());
        verify(mockS3Client).getObject(any(GetObjectRequest.class));
    }

    @Test
    void testGetIfChanged_NoKnownETag_ReturnsObject() {
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(1024L).eTag("\"etag-1\"").build());
        when(mockS3Client.getObject(any(GetObjectRequest.class))).thenReturn(mockResponseResponseInputStream);

        ConditionalGetResult<InputStream> result = s3ObjectDao.getIfChanged("testBucket", "testKey", null);

        assertFalse(result.isNotModified());
        assertEquals(mockResponseResponseInputStream, result.getValue().orElseThrow());
    }

    @Test
    void testGetIfChanged_ExceedsMaxSize_ReturnsNotFoundEvenIfETagMatches() {
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(31L * 1024 * 1024).eTag("\"etag-1\"").build());

        ConditionalGetResult<InputStream> result = s3ObjectDao.getIfChanged("testBucket", "testKey", "\"etag-1\"");

        assertFalse(result.isNotModified());
        assertFalse(result.getValue().isPresent());
        verify(mockS3Client, org.mockito.Mockito.never()).getObject(any(GetObjectRequest.class));
    }

    @Test
    void testGetIfChanged_WhenS3ExceptionThrown_ReturnsNotFound() {
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(S3Exception.builder().message("S3 Error").build());

        ConditionalGetResult<InputStream> result = s3ObjectDao.getIfChanged("testBucket", "testKey", "\"etag-1\"");

        assertFalse(result.isNotModified());
        assertFalse(result.getValue().isPresent());
    }

    @Test
    void testPut_ThrowsUnsupportedOperationException() {
        // Arrange
        String bucketName = "testBucket";
        String key = "testKey";
        InputStream inputStream = mock(InputStream.class);

        // Act & Assert
        assertThrows(UnsupportedOperationException.class,
                () -> s3ObjectDao.put(bucketName, key, inputStream));
    }

    @Test
    void theDefaultCapIs30MiB() {
        assertEquals(30L * 1024 * 1024, S3ObjectDao.DEFAULT_MAX_S3_OBJECT_SIZE_BYTES);
        assertEquals(S3ObjectDao.DEFAULT_MAX_S3_OBJECT_SIZE_BYTES, s3ObjectDao.getMaxObjectSizeBytes());
    }

    @Test
    void anObjectOverTheDefaultCapIsSkipped() {
        when(mockS3Client.headObject(any(HeadObjectRequest.class))).thenReturn(
                HeadObjectResponse.builder().contentLength(S3ObjectDao.DEFAULT_MAX_S3_OBJECT_SIZE_BYTES + 1).build());

        Optional<InputStream> result = s3ObjectDao.get("testBucket", "testKey");

        assertFalse(result.isPresent());
        verify(mockS3Client, never()).getObject(any(GetObjectRequest.class));
    }

    @Test
    void anObjectOverAConfiguredCapIsSkipped() {
        S3ObjectDao capped = new S3ObjectDao(mockS3Client, 1000L);
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(1001L).build());

        Optional<InputStream> result = capped.get("testBucket", "testKey");

        assertFalse(result.isPresent());
        verify(mockS3Client, never()).getObject(any(GetObjectRequest.class));
    }

    @Test
    void anObjectUnderARaisedCapIsFetched() {
        // 71.1 MiB, the size of the 3PX bloom filter that the default cap skips
        S3ObjectDao raised = new S3ObjectDao(mockS3Client, 256L * 1024 * 1024);
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(74_554_163L).build());
        when(mockS3Client.getObject(any(GetObjectRequest.class))).thenReturn(mockResponseResponseInputStream);

        Optional<InputStream> result = raised.get("testBucket", "testKey");

        assertTrue(result.isPresent());
        assertEquals(256L * 1024 * 1024, raised.getMaxObjectSizeBytes());
    }

    @Test
    void aNonPositiveCapIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new S3ObjectDao(mockS3Client, 0L));
        assertThrows(IllegalArgumentException.class, () -> new S3ObjectDao(mockS3Client, -1L));
    }
}
