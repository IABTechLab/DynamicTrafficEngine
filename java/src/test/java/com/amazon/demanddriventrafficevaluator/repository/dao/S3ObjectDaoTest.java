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
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.InputStream;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyLong;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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

    @Test
    void theListenerDefaultsToNoOp() {
        assertEquals(S3ObjectListener.NO_OP, new S3ObjectDao(mockS3Client).getListener());
        assertEquals(S3ObjectListener.NO_OP, new S3ObjectDao(mockS3Client, 1L).getListener());
    }

    @Test
    void aNullListenerIsRejected() {
        assertThrows(NullPointerException.class, () -> new S3ObjectDao(mockS3Client, 1L, null));
    }

    @Test
    void theListenerIsToldAboutAnObjectOverTheCap() {
        S3ObjectListener listener = mock(S3ObjectListener.class);
        S3ObjectDao dao = new S3ObjectDao(mockS3Client, 100L, listener);
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(101L).eTag("e1").build());

        assertNotFound(dao.getIfChanged("bucket", "key", null));

        verify(listener).onObjectTooLarge("bucket", "key", 101L, 100L);
        verify(mockS3Client, never()).getObject(any(GetObjectRequest.class));
    }

    @Test
    void theListenerIsToldAboutAMissingObject() {
        S3ObjectListener listener = mock(S3ObjectListener.class);
        S3ObjectDao dao = new S3ObjectDao(mockS3Client, 100L, listener);
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(NoSuchKeyException.builder().statusCode(404).message("Not Found").build());

        assertNotFound(dao.getIfChanged("bucket", "key", null));

        verify(listener).onObjectNotFound("bucket", "key");
        verify(listener, never()).onObjectError(anyString(), anyString(), any());
    }

    @Test
    void theListenerIsToldAboutAnyOtherError() {
        S3ObjectListener listener = mock(S3ObjectListener.class);
        S3ObjectDao dao = new S3ObjectDao(mockS3Client, 100L, listener);
        S3Exception denied = (S3Exception) S3Exception.builder().statusCode(403).message("Access Denied").build();
        when(mockS3Client.headObject(any(HeadObjectRequest.class))).thenThrow(denied);

        assertNotFound(dao.getIfChanged("bucket", "key", null));

        verify(listener).onObjectError("bucket", "key", denied);
        verify(listener, never()).onObjectNotFound(anyString(), anyString());
    }

    @Test
    void theListenerIsNotToldAboutAFetchedOrUnchangedObject() {
        S3ObjectListener listener = mock(S3ObjectListener.class);
        S3ObjectDao dao = new S3ObjectDao(mockS3Client, 100L, listener);
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(100L).eTag("e1").build());
        when(mockS3Client.getObject(any(GetObjectRequest.class))).thenReturn(mockResponseResponseInputStream);

        assertTrue(dao.getIfChanged("bucket", "key", null).getValue().isPresent());
        assertTrue(dao.getIfChanged("bucket", "key", "e1").isNotModified());

        verifyNoInteractions(listener);
    }

    @Test
    void aThrowingListenerDoesNotChangeTheResult() {
        S3ObjectListener listener = mock(S3ObjectListener.class);
        doThrow(new IllegalStateException("listener bug")).when(listener)
                .onObjectTooLarge(anyString(), anyString(), anyLong(), anyLong());
        S3ObjectDao dao = new S3ObjectDao(mockS3Client, 100L, listener);
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(101L).build());

        assertNotFound(dao.getIfChanged("bucket", "key", null));
        verify(listener).onObjectTooLarge("bucket", "key", 101L, 100L);
        verify(listener, never()).onObjectError(anyString(), anyString(), any());
    }

    @Test
    void aPlain404IsAMissingObject() {
        S3ObjectListener listener = mock(S3ObjectListener.class);
        S3ObjectDao dao = new S3ObjectDao(mockS3Client, 100L, listener);
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(404).message("Not Found").build());

        assertNotFound(dao.getIfChanged("bucket", "key", null));

        verify(listener).onObjectNotFound("bucket", "key");
        verify(listener, never()).onObjectError(anyString(), anyString(), any());
    }

    @Test
    void aListenerThrowingACheckedExceptionDoesNotChangeTheResult() {
        // A listener written in another JVM language can throw a checked exception the interface does not declare.
        S3ObjectListener listener = new S3ObjectListener() {
            @Override
            public void onObjectNotFound(String bucketName, String key) {
                S3ObjectDaoTest.<RuntimeException>sneakyThrow(new java.io.IOException("listener bug"));
            }
        };
        S3ObjectDao dao = new S3ObjectDao(mockS3Client, 100L, listener);
        when(mockS3Client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(NoSuchKeyException.builder().statusCode(404).message("Not Found").build());

        assertNotFound(dao.getIfChanged("bucket", "key", null));
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrow(Throwable e) throws E {
        throw (E) e;
    }

    private static void assertNotFound(ConditionalGetResult<InputStream> result) {
        assertFalse(result.isNotModified());
        assertTrue(result.getValue().isEmpty());
    }
}
