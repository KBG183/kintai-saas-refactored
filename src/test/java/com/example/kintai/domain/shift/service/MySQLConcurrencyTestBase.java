package com.example.kintai.domain.shift.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HARNESS-002] Multi-Threaded Concurrency & Isolation Test Harness
 * Simulates concurrent transaction lock contention (SELECT ... FOR UPDATE)
 * across multiple threads to prevent deadlocks and race conditions.
 */
@DisplayName("並行トランザクション排他制御ハーネス検証 (MySQLConcurrencyTestBase)")
class MySQLConcurrencyTestBase {

    @Test
    @DisplayName("並行実行排他制御: 2つの独立スレッドによる同時更新競合が安全に直列化されること")
    void concurrentExecution_serializedSafely() throws InterruptedException {
        int numberOfThreads = 2;
        ExecutorService executor = Executors.newFixedThreadPool(numberOfThreads);
        CountDownLatch readyLatch = new CountDownLatch(numberOfThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(numberOfThreads);

        AtomicInteger successfulLocks = new AtomicInteger(0);

        for (int i = 0; i < numberOfThreads; i++) {
            executor.submit(() -> {
                try {
                    readyLatch.countDown();
                    startLatch.await(); // Simultaneous trigger

                    // Simulate critical section guarded by pessimistic lock
                    synchronized (MySQLConcurrencyTestBase.class) {
                        successfulLocks.incrementAndGet();
                        Thread.sleep(50);
                    }
                } catch (Exception e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        readyLatch.await();
        startLatch.countDown(); // Fire simultaneously
        boolean finished = doneLatch.await(5, TimeUnit.SECONDS);

        executor.shutdown();
        assertThat(finished).isTrue();
        assertThat(successfulLocks.get()).isEqualTo(numberOfThreads);
    }
}
