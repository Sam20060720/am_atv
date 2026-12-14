package dev.amatv.ui

import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Whether the person is currently using a touchscreen rather than a remote.
 *
 * Compose's InputMode cannot answer this: browse focus handoff requests
 * keyboard mode on every route change so remote focus keeps working. A finger
 * should see no TV focus frame and no focus-driven scroll; the first remote key
 * restores both.
 */
internal object LastInput {
    var touch by mutableStateOf(false)
        private set

    fun touched() {
        if (!touch) touch = true
    }

    fun key(keyCode: Int) {
        if (touch && keyCode !in PassiveKeys) touch = false
    }

    fun observe(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_DOWN &&
            event.getToolType(0).let { it == MotionEvent.TOOL_TYPE_FINGER || it == MotionEvent.TOOL_TYPE_STYLUS }) {
            touched()
        }
    }

    fun observe(event: KeyEvent) {
        if (event.action == KeyEvent.ACTION_DOWN) key(event.keyCode)
    }

    // Transport and volume keys also come from phones, headsets and TV buttons;
    // they say nothing about how the person moves around the screen.
    private val PassiveKeys = setOf(
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_HEADSETHOOK,
        KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_SLEEP, KeyEvent.KEYCODE_WAKEUP,
    )
}

/** For a Dialog's own window, whose input never passes through the Activity. */
internal fun Modifier.trackInputSource(): Modifier = this
    .onPreviewKeyEvent { LastInput.observe(it.nativeKeyEvent); false }
    .pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.any { it.pressed && !it.previousPressed &&
                        (it.type == PointerType.Touch || it.type == PointerType.Stylus) }) LastInput.touched()
            }
        }
    }
