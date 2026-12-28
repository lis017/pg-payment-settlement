package com.toss.cashback.infrastructure.redis;

import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RedissonLockServiceTest {

    private static final List<String> LOCK_KEYS = List.of("lock:account:2", "lock:account:1");

    @Mock private RedissonClient redis;
    @Mock private RLock first;
    @Mock private RLock second;
    @Mock private RLock multiLock;
    @Mock private Callable<String> task;

    private RedissonLockService service;

    @BeforeEach
    void setUp() {
        when(redis.getLock("lock:account:1")).thenReturn(first);
        when(redis.getLock("lock:account:2")).thenReturn(second);
        when(redis.getMultiLock(first, second)).thenReturn(multiLock);
        service = new RedissonLockService(redis);
    }

    @Test
    void releasesAcquiredMultiLockWithoutCheckingUnsupportedOwnership() throws Exception {
        when(multiLock.tryLock(5, 2, TimeUnit.SECONDS)).thenReturn(true);
        when(task.call()).thenReturn("committed");

        assertThat(service.executeWithMultiLock(LOCK_KEYS, 5, 2, task)).isEqualTo("committed");

        verify(multiLock).unlock();
        verify(multiLock, never()).isHeldByCurrentThread();
    }

    @Test
    void doesNotReleaseOrRunTaskWhenAcquisitionFails() throws Exception {
        when(multiLock.tryLock(5, 2, TimeUnit.SECONDS)).thenReturn(false);

        assertThatThrownBy(() -> service.executeWithMultiLock(LOCK_KEYS, 5, 2, task))
                .isInstanceOfSatisfying(CustomException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.LOCK_ACQUISITION_FAILED));

        verifyNoInteractions(task);
        verify(multiLock, never()).unlock();
    }

    @Test
    void expiredLeaseDoesNotMaskTaskFailure() throws Exception {
        when(multiLock.tryLock(5, 2, TimeUnit.SECONDS)).thenReturn(true);
        var taskFailure = new CustomException(ErrorCode.ACCOUNT_NOT_FOUND);
        when(task.call()).thenThrow(taskFailure);
        doThrow(new CompletionException(new IllegalMonitorStateException())).when(multiLock).unlock();

        assertThatThrownBy(() -> service.executeWithMultiLock(LOCK_KEYS, 5, 2, task)).isSameAs(taskFailure);
    }
}
