@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package app.kleer.desktop.input

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeyRepeatTest {
    private fun key(code: Key, time: Long, type: KeyEventType = KeyEventType.KeyDown) =
        KeyEvent(code, type, nativeEvent = Any()).also { KeyRepeat.record(it, time) }

    @AfterTest fun clear() = KeyRepeat.reset()

    @Test fun longPressIsEmittedOnceAndLosingFocusClearsHeldKeys() {
        assertEquals(0, KeyRepeat.repeatCount(key(Key.Enter, 100).nativeKeyEvent))
        assertFalse(KeyRepeat.isLongPress(key(Key.Enter, 599).nativeKeyEvent))
        val long = key(Key.Enter, 600)
        assertEquals(2, KeyRepeat.repeatCount(long.nativeKeyEvent))
        assertTrue(KeyRepeat.isLongPress(long.nativeKeyEvent))
        assertFalse(KeyRepeat.isLongPress(key(Key.Enter, 650).nativeKeyEvent))
        KeyRepeat.reset()
        assertEquals(0, KeyRepeat.repeatCount(key(Key.Enter, 700).nativeKeyEvent))
    }

    @Test fun directionalRepeatsArePacedButSeparatePressesAreImmediate() {
        fun step(code: Key, time: Long) = KeyRepeat.allowFocusStep(key(code, time), time)
        assertTrue(step(Key.DirectionDown, 0))
        assertFalse(step(Key.DirectionDown, 40))
        assertTrue(step(Key.DirectionRight, 40))
        assertTrue(step(Key.DirectionRight, 150))
        assertFalse(step(Key.DirectionDown, 150))
        assertTrue(step(Key.DirectionDown, 190))
        key(Key.DirectionDown, 200, KeyEventType.KeyUp)
        assertTrue(step(Key.DirectionDown, 210))
    }
}
