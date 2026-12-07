package com.darusc.mousedroid.viewmodels

import android.view.View
import com.darusc.mousedroid.R
import com.darusc.mousedroid.layouts.KeyboardLayout
import com.darusc.mousedroid.layouts.Keycode
import com.darusc.mousedroid.mkinput.InputEvent
import com.darusc.mousedroid.networking.ConnectionManager

class TouchpadViewModel: BaseViewModel<TouchpadViewModel.State, TouchpadViewModel.Event>(State()) {

    class State: BaseViewModel.State()
    sealed class Event: BaseViewModel.Event()

    private val connectionManager = ConnectionManager.getInstance()

    fun sendMouseEvent(event: InputEvent) {
        connectionManager.send(event)
    }

    fun onMediaButtonClick(view: View) {
        when(view.id) {
            R.id.btnPrev -> connectionManager.send(InputEvent.MediaEvent(InputEvent.MediaAction.PREVIOUS))
            R.id.btnPlayPause -> connectionManager.send(InputEvent.MediaEvent(InputEvent.MediaAction.PLAY_PAUSE))
            R.id.btnNext -> connectionManager.send(InputEvent.MediaEvent(InputEvent.MediaAction.NEXT))
            R.id.btnForward10 -> connectionManager.send(InputEvent.MediaEvent(InputEvent.MediaAction.FORWARD))
            R.id.btnVolDown -> connectionManager.send(InputEvent.MediaEvent(InputEvent.MediaAction.VOLUME_DOWN))
            R.id.btnVolUp -> connectionManager.send(InputEvent.MediaEvent(InputEvent.MediaAction.VOLUME_UP))
            R.id.btnVolOff -> connectionManager.send(InputEvent.MediaEvent(InputEvent.MediaAction.VOLUME_MUTE))
            R.id.btnReplay10 -> connectionManager.send(InputEvent.MediaEvent(InputEvent.MediaAction.REPLAY))
            // Back / forward like the thumb buttons on a mouse. Sent as Alt+Left / Alt+Right,
            // which the original PC server already supports (browsers, File Explorer, most apps)
            R.id.btnBack -> connectionManager.send(InputEvent.KeyPress(listOf(KeyboardLayout.Key(Keycode.MOD_LEFT_ALT, Keycode.KEY_LEFT))))
            R.id.btnForward -> connectionManager.send(InputEvent.KeyPress(listOf(KeyboardLayout.Key(Keycode.MOD_LEFT_ALT, Keycode.KEY_RIGHT))))
        }
    }

    /**
     * Press or release the left mouse button (uses the existing DOWN/UP commands,
     * so it works with the unmodified PC server).
     */
    fun setLeftButtonHeld(held: Boolean) {
        connectionManager.sendOrdered(InputEvent.MouseDragState(InputEvent.MouseButton.LEFT, held))
        if (!held) {
            // Send the release a second time a moment later. Wi-Fi events go over UDP,
            // and a lost release would leave the button stuck on the computer.
            connectionManager.sendOrdered(
                InputEvent.MouseDragState(InputEvent.MouseButton.LEFT, false),
                delayMillis = 60
            )
        }
    }

    fun onMouseButtonClick(view: View) {
        when(view.id) {
            R.id.btnLeftClick -> connectionManager.send(InputEvent.MouseClick(InputEvent.MouseButton.LEFT))
            R.id.btnRightClick -> connectionManager.send(InputEvent.MouseClick(InputEvent.MouseButton.RIGHT))
            R.id.btnMiddleClick -> connectionManager.send(InputEvent.MouseClick(InputEvent.MouseButton.MIDDLE))
        }
    }
}