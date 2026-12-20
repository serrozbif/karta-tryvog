package ua.webtv.alerts

import android.accessibilityservice.AccessibilityService
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * On TV builds the system consumes VOLUME keys before any app sees them. This service only filters key
 * events: while the map screen is in the foreground (and the user did not switch it off) VOL+/VOL- are
 * handed to the map as zoom; in every other situation the key is passed through untouched.
 * It requests no window content and listens to no accessibility events.
 */
class KeyService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        if (k != KeyEvent.KEYCODE_VOLUME_UP && k != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        val map = MainActivity.foreground?.mapForVolume() ?: return false      // app not in foreground: system handles it
        if (!MainActivity.volumeZoom) return false
        return map.handleKey(event)
    }
}
