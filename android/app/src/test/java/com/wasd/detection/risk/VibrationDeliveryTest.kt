package com.wasd.detection.risk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VibrationDeliveryTest {
    @Test fun repeatedFramesNeverPublishBeforeTheAckDeadline() {
        val delivery = VibrationDelivery()
        assertNull(delivery.next(0, 0))
        val first = requireNotNull(delivery.next(2, 100))
        assertNull(delivery.next(2, 101))
        assertNull(delivery.next(2, 1099))
        assertEquals(first, delivery.next(2, 1100))
        assertNull(delivery.acknowledge("unrelated"))
        assertEquals(first, delivery.acknowledge(first.id))
        assertNull(delivery.next(2, 2200))
    }

    @Test fun newerRiskTakesPrecedenceOverThePreviousAck() {
        val delivery = VibrationDelivery()
        val warning = requireNotNull(delivery.next(1, 0))
        val critical = requireNotNull(delivery.next(2, 100))
        assertNotEquals(warning.id, critical.id)
        assertNull(delivery.acknowledge(warning.id))
        val stop = requireNotNull(delivery.next(0, 200))
        assertEquals(0, stop.level)
        assertNull(delivery.acknowledge(critical.id))
        assertEquals(stop, delivery.acknowledge(stop.id))
        assertNull(delivery.next(0, 500))
    }
}
