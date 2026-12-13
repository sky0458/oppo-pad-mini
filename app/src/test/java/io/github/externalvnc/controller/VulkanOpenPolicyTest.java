package io.github.externalvnc.controller;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class VulkanOpenPolicyTest {
    private static final long MIB = 1024L * 1024;

    @Test public void budgetRollbackTriesSmallerStagingAndReportsActualCapacity() {
        var attempts = new ArrayList<Long>();
        var result = VulkanOpenPolicy.open(3840, 8 * MIB, capacity -> {
            attempts.add(capacity);
            return capacity == 2 * MIB ? 7 : -210;
        });
        assertEquals(List.of(8 * MIB, 4 * MIB, 2 * MIB), attempts);
        assertEquals(7, result.result());
        assertEquals(2 * MIB, result.capacity());
        assertFalse(result.rolledBack());
    }

    @Test public void onlyExactUhdRequestsOneBatchAndBudgetCanDowngrade() {
        assertEquals(32 * MIB, VulkanOpenPolicy.requestedCapacity(3840, 2160));
        assertEquals(32 * MIB, VulkanOpenPolicy.requestedCapacity(2160, 3840));
        assertEquals(16 * MIB, VulkanOpenPolicy.requestedCapacity(3839, 2160));
        assertEquals(16 * MIB, VulkanOpenPolicy.requestedCapacity(3840, 2161));
        assertEquals(8 * MIB, VulkanOpenPolicy.requestedCapacity(4740, 2160));
        assertEquals(8 * MIB, VulkanOpenPolicy.requestedCapacity(1920, 1080));
        var attempts = new ArrayList<Long>();
        var result = VulkanOpenPolicy.open(3840, VulkanOpenPolicy.requestedCapacity(3840, 2160), capacity -> {
            attempts.add(capacity);
            return capacity == 8 * MIB ? 7 : -210;
        });
        assertEquals(List.of(32 * MIB, 16 * MIB, 8 * MIB), attempts);
        assertEquals(8 * MIB, result.capacity());
        assertEquals(7, result.result());
    }

    @Test public void ambiguousOrUnsupportedStatusNeverRetries() {
        for (long status : new long[]{-110, -109, -205, -214, -999}) {
            var attempts = new ArrayList<Long>();
            var result = VulkanOpenPolicy.open(3840, 8 * MIB, capacity -> {
                attempts.add(capacity);
                return status;
            });
            assertEquals(List.of(8 * MIB), attempts);
            assertEquals(status, result.result());
            assertEquals(status == -205 || status == -214, result.rolledBack());
        }
    }

    @Test public void allProvenBudgetRejectionsStopAtTwoMiB() {
        var attempts = new ArrayList<Long>();
        var result = VulkanOpenPolicy.open(3840, 32 * MIB, capacity -> {
            attempts.add(capacity);
            return -209;
        });
        assertEquals(List.of(32 * MIB, 16 * MIB, 8 * MIB, 4 * MIB, 2 * MIB), attempts);
        assertTrue(result.rolledBack());
        assertEquals(-209, result.result());
    }

    @Test public void neverRetriesBelowOneCompleteRow() {
        var attempts = new ArrayList<Long>();
        var result = VulkanOpenPolicy.open(1_500_000, 8 * MIB, capacity -> {
            attempts.add(capacity);
            return -210;
        });
        assertEquals(List.of(8 * MIB), attempts);
        assertTrue(result.rolledBack());
    }
}
