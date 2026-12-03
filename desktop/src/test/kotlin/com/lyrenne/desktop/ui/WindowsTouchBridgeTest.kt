@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
)

package com.lyrenne.desktop.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowsTouchBridgeTest {

    @Test
    fun `unpacks positive and negative multi-monitor coordinates from lParam`() {
        assertEquals(320 to 540, unpackPointerScreenXY((540L shl 16) or 320L))
        // Negative X on a monitor left of primary (-150, 200)
        val lParam = ((200L and 0xFFFFL) shl 16) or (-150L and 0xFFFFL)
        assertEquals(-150 to 200, unpackPointerScreenXY(lParam))
    }

    @Test
    fun `converts win32 client pixels with canvas offset and scene origin`() {
        val pos = win32ClientToSceneOffset(
            clientX = 300,
            clientY = 450,
            canvasOffsetInContainer = 10 to 20,
            density = 1.5f,
            sceneOriginPx = Offset(5f, 10f),
        )
        assertEquals(Offset(310f, 470f), pos)
    }

    @Test
    fun `single finger press, move, release produces PointerType Touch events`() {
        val tracker = TouchPointerTracker()

        val down = tracker.onDown(7, Offset(100f, 200f))
        assertEquals(PointerEventType.Press, down.eventType)
        assertTrue(down.anyPressed)
        assertEquals(PointerButton.Primary, down.button)
        assertEquals(1, down.pointers.size)
        assertEquals(PointerType.Touch, down.pointers[0].type)
        assertEquals(PointerId(7L), down.pointers[0].id)
        assertTrue(down.pointers[0].pressed)

        val move = tracker.onMove(7, Offset(100f, 140f))!!
        assertEquals(PointerEventType.Move, move.eventType)
        assertTrue(move.anyPressed)
        assertNull(move.button)
        assertEquals(Offset(100f, 140f), move.pointers[0].position)

        val up = tracker.onUp(7, Offset(100f, 120f))!!
        assertEquals(PointerEventType.Release, up.eventType)
        assertFalse(up.anyPressed)
        assertEquals(PointerButton.Primary, up.button)
        assertFalse(up.pointers[0].pressed)
        assertTrue(tracker.isEmpty)
    }

    @Test
    fun `hover moves without an active down are ignored`() {
        val tracker = TouchPointerTracker()
        assertNull(tracker.onMove(12, Offset(10f, 10f)))
        assertNull(tracker.onUp(12, Offset(10f, 10f)))
    }

    @Test
    fun `multi-touch keeps remaining finger pressed until last finger lifts`() {
        val tracker = TouchPointerTracker()
        tracker.onDown(1, Offset(10f, 20f))
        val down2 = tracker.onDown(2, Offset(30f, 40f))
        assertEquals(2, down2.pointers.size)
        assertTrue(down2.pointers.all { it.pressed })

        val up1 = tracker.onUp(1, Offset(12f, 22f))!!
        assertTrue(up1.anyPressed)
        assertFalse(up1.pointers.first { it.id == PointerId(1L) }.pressed)
        assertTrue(up1.pointers.first { it.id == PointerId(2L) }.pressed)
        assertFalse(tracker.isEmpty)

        val up2 = tracker.onUp(2, Offset(32f, 42f))!!
        assertFalse(up2.anyPressed)
        assertTrue(tracker.isEmpty)
    }

    @Test
    fun `cancel reports when the last active pointer is dropped`() {
        val tracker = TouchPointerTracker()
        tracker.onDown(1, Offset(10f, 20f))
        tracker.onDown(2, Offset(30f, 40f))

        assertFalse(tracker.onCancel(1))
        assertTrue(tracker.onCancel(2))
        assertTrue(tracker.isEmpty)
        assertFalse(tracker.onCancel(99))
    }
}
