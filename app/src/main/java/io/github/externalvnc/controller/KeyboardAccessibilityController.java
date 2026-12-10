package io.github.externalvnc.controller;

import io.github.externalvnc.app.VncApplication;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import io.github.externalvnc.common.InputSource;
import io.github.externalvnc.service.SessionService;

/** Optional hardware-key filter for VNC shortcuts (including Command/Meta combinations).
 *  No text, keys or passwords are logged; the app must be foreground and the touchpad focused.
 */
public abstract class KeyboardAccessibilityController extends AccessibilityService {
    private SessionService sessions() { return ((VncApplication) getApplication()).sessions(); }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            setServiceInfo(info);
        }
        sessions().setKeyboardFilterEnabled(true);
    }

    @Override protected boolean onKeyEvent(KeyEvent event) {
        return KeySyms.forward(event, sessions(), InputSource.ACCESSIBILITY_KEYBOARD);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { sessions().input().release(); }
    @Override public void onDestroy() {
        sessions().setKeyboardFilterEnabled(false);
        super.onDestroy();
    }
}
