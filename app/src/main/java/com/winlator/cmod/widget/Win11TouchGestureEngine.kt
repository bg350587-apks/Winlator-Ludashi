package com.winlator.cmod.widget

import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.MotionEvent
import com.winlator.cmod.math.XForm
import com.winlator.cmod.winhandler.MouseEventFlags
import com.winlator.cmod.xserver.Pointer
import com.winlator.cmod.xserver.XKeycode
import com.winlator.cmod.xserver.XServer
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Touch-First Input Engine for Winlator 11 on Samsung Galaxy S25+.
 *
 * Gestures:
 *  - Tap: exact left click at touch point
 *  - Touch-hold + drag: left-button drag
 *  - Long-press without moving (420 ms): right-click + visual ripple callback
 *  - Two-finger vertical drag: smooth inertial wheel scroll
 *  - Two-finger pinch: Ctrl + mouse wheel zoom
 *  - Three-finger swipe up: Task View; three-finger swipe down: Show Desktop
 *  - Edge swipes: bottom = toggle Start Menu; right = Notification Center; left = Winlator Drawer
 *
 * Preserves Bluetooth mouse/keyboard and Samsung DeX external displays by leaving
 * InputDevice.SOURCE_MOUSE and stylus events untouched.
 */
class Win11TouchGestureEngine(
    private val xServer: XServer,
    private val xform: FloatArray
) {

    interface ShellGestureCallbacks {
        fun onRightClickRipple(viewX: Float, viewY: Float)
        fun onSwipeTaskView()
        fun onSwipeShowDesktop()
        fun onEdgeSwipeStartMenu()
        fun onEdgeSwipeNotifications()
        fun onEdgeSwipeDrawer()
        fun onUserTouchActivity()
    }

    companion object {
        private const val LONG_PRESS_MS = 420L
        private const val MOVE_SLOP_PX = 20f
        private const val SCROLL_STEP_PX = 28f
        private const val PINCH_STEP_PX = 42f
        private const val THREE_FINGER_SWIPE_PX = 95f
        private const val EDGE_ZONE_PX = 44f
        private const val EDGE_SWIPE_TRIGGER_PX = 76f
        private const val INERTIA_FRAME_MS = 16L
        private const val INERTIA_DECAY = 0.86f
    }

    private val handler = Handler(Looper.getMainLooper())
    private val tmpPoint = FloatArray(2) // zero per-frame allocations

    var callbacks: ShellGestureCallbacks? = null

    private enum class GestureMode {
        IDLE,
        SINGLE_PENDING,
        SINGLE_DRAG,
        LONG_PRESS_FIRED,
        EDGE_TRACKING,
        TWO_FINGER,
        THREE_FINGER
    }

    private enum class EdgeOrigin { NONE, LEFT, RIGHT, BOTTOM }

    private var mode = GestureMode.IDLE
    private var edgeOrigin = EdgeOrigin.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var leftButtonDown = false

    // Two-finger scroll & pinch tracking
    private var twoMidY = 0f
    private var twoDist = 0f
    private var scrollAccum = 0f
    private var pinchAccum = 0f
    private var lastScrollVelocity = 0f
    private var inertiaVelocity = 0f

    // Three-finger swipe tracking
    private var threeStartY = 0f
    private var threeTriggered = false

    private val longPressRunnable = Runnable {
        if (mode == GestureMode.SINGLE_PENDING) {
            mode = GestureMode.LONG_PRESS_FIRED
            warpToViewCoords(downX, downY)
            injectRightClick()
            callbacks?.onRightClickRipple(downX, downY)
        }
    }

    private val inertiaRunnable = object : Runnable {
        override fun run() {
            if (abs(inertiaVelocity) < 3.5f) {
                inertiaVelocity = 0f
                return
            }
            scrollAccum += inertiaVelocity
            flushScrollSteps()
            inertiaVelocity *= INERTIA_DECAY
            handler.postDelayed(this, INERTIA_FRAME_MS)
        }
    }

    fun onTouchEvent(event: MotionEvent, viewWidth: Int, viewHeight: Int): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            return false // preserve Bluetooth / DeX mouse
        }
        callbacks?.onUserTouchActivity()

        val action = event.actionMasked
        val count = event.pointerCount

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                stopInertia()
                cancelLongPress()
                downX = event.x
                downY = event.y
                lastX = downX
                lastY = downY
                leftButtonDown = false
                threeTriggered = false

                edgeOrigin = detectEdgeOrigin(downX, downY, viewWidth, viewHeight)
                if (edgeOrigin != EdgeOrigin.NONE) {
                    mode = GestureMode.EDGE_TRACKING
                } else {
                    mode = GestureMode.SINGLE_PENDING
                    warpToViewCoords(downX, downY)
                    handler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelLongPress()
                releaseLeftIfDown()
                if (count == 2) {
                    mode = GestureMode.TWO_FINGER
                    twoMidY = (event.getY(0) + event.getY(1)) * 0.5f
                    twoDist = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
                    scrollAccum = 0f
                    pinchAccum = 0f
                    lastScrollVelocity = 0f
                    warpToViewCoords(
                        (event.getX(0) + event.getX(1)) * 0.5f,
                        twoMidY
                    )
                } else if (count >= 3) {
                    mode = GestureMode.THREE_FINGER
                    threeStartY = (event.getY(0) + event.getY(1) + event.getY(2)) / 3f
                    threeTriggered = false
                }
            }

            MotionEvent.ACTION_MOVE -> {
                when (mode) {
                    GestureMode.EDGE_TRACKING -> {
                        val dx = event.x - downX
                        val dy = event.y - downY
                        val triggered = when (edgeOrigin) {
                            EdgeOrigin.LEFT -> dx > EDGE_SWIPE_TRIGGER_PX && abs(dx) > abs(dy)
                            EdgeOrigin.RIGHT -> -dx > EDGE_SWIPE_TRIGGER_PX && abs(dx) > abs(dy)
                            EdgeOrigin.BOTTOM -> -dy > EDGE_SWIPE_TRIGGER_PX && abs(dy) > abs(dx)
                            EdgeOrigin.NONE -> false
                        }
                        if (triggered) {
                            when (edgeOrigin) {
                                EdgeOrigin.LEFT -> callbacks?.onEdgeSwipeDrawer()
                                EdgeOrigin.RIGHT -> callbacks?.onEdgeSwipeNotifications()
                                EdgeOrigin.BOTTOM -> callbacks?.onEdgeSwipeStartMenu()
                                EdgeOrigin.NONE -> Unit
                            }
                            mode = GestureMode.LONG_PRESS_FIRED // consume rest of swipe
                        } else if (hypot(dx, dy) > MOVE_SLOP_PX * 2.2f) {
                            // Not an edge swipe; treat as normal drag
                            edgeOrigin = EdgeOrigin.NONE
                            mode = GestureMode.SINGLE_DRAG
                            warpToViewCoords(downX, downY)
                            pressLeft()
                            moveToViewCoords(event.x, event.y)
                        }
                    }

                    GestureMode.SINGLE_PENDING -> {
                        val dist = hypot(event.x - downX, event.y - downY)
                        if (dist > MOVE_SLOP_PX) {
                            cancelLongPress()
                            mode = GestureMode.SINGLE_DRAG
                            warpToViewCoords(downX, downY)
                            pressLeft()
                            moveToViewCoords(event.x, event.y)
                        }
                    }

                    GestureMode.SINGLE_DRAG -> {
                        moveToViewCoords(event.x, event.y)
                    }

                    GestureMode.TWO_FINGER -> {
                        if (count >= 2) {
                            val midY = (event.getY(0) + event.getY(1)) * 0.5f
                            val dist = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
                            val dDist = dist - twoDist
                            val dMidY = midY - twoMidY
                            twoDist = dist
                            twoMidY = midY

                            if (abs(dDist) > abs(dMidY) * 1.15f) {
                                // Pinch -> Ctrl + mouse wheel zoom
                                pinchAccum += dDist
                                while (pinchAccum >= PINCH_STEP_PX) {
                                    injectCtrlWheel(up = true)
                                    pinchAccum -= PINCH_STEP_PX
                                }
                                while (pinchAccum <= -PINCH_STEP_PX) {
                                    injectCtrlWheel(up = false)
                                    pinchAccum += PINCH_STEP_PX
                                }
                            } else {
                                // Smooth two-finger scroll
                                scrollAccum += dMidY
                                lastScrollVelocity = dMidY
                                flushScrollSteps()
                            }
                        }
                    }

                    GestureMode.THREE_FINGER -> {
                        if (count >= 3 && !threeTriggered) {
                            val avgY = (event.getY(0) + event.getY(1) + event.getY(2)) / 3f
                            val dy = avgY - threeStartY
                            if (dy < -THREE_FINGER_SWIPE_PX) {
                                threeTriggered = true
                                callbacks?.onSwipeTaskView()
                            } else if (dy > THREE_FINGER_SWIPE_PX) {
                                threeTriggered = true
                                callbacks?.onSwipeShowDesktop()
                            }
                        }
                    }

                    GestureMode.LONG_PRESS_FIRED, GestureMode.IDLE -> Unit
                }
                lastX = event.x
                lastY = event.y
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (mode == GestureMode.TWO_FINGER && count <= 2) {
                    if (abs(lastScrollVelocity) > 6f) {
                        inertiaVelocity = lastScrollVelocity.coerceIn(-48f, 48f)
                        handler.postDelayed(inertiaRunnable, INERTIA_FRAME_MS)
                    }
                    mode = GestureMode.LONG_PRESS_FIRED
                }
            }

            MotionEvent.ACTION_UP -> {
                cancelLongPress()
                when (mode) {
                    GestureMode.SINGLE_PENDING, GestureMode.EDGE_TRACKING -> {
                        // Clean exact tap -> left click at exact touch coordinates
                        warpToViewCoords(event.x, event.y)
                        pressLeft()
                        handler.postDelayed({ releaseLeftIfDown() }, 32L)
                    }
                    GestureMode.SINGLE_DRAG -> {
                        moveToViewCoords(event.x, event.y)
                        releaseLeftIfDown()
                    }
                    else -> releaseLeftIfDown()
                }
                mode = GestureMode.IDLE
                edgeOrigin = EdgeOrigin.NONE
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelLongPress()
                stopInertia()
                releaseLeftIfDown()
                mode = GestureMode.IDLE
                edgeOrigin = EdgeOrigin.NONE
            }
        }
        return true
    }

    fun release() {
        cancelLongPress()
        stopInertia()
        releaseLeftIfDown()
    }

    private fun detectEdgeOrigin(x: Float, y: Float, width: Int, height: Int): EdgeOrigin {
        if (width <= 0 || height <= 0) return EdgeOrigin.NONE
        return when {
            x <= EDGE_ZONE_PX -> EdgeOrigin.LEFT
            x >= width - EDGE_ZONE_PX -> EdgeOrigin.RIGHT
            y >= height - EDGE_ZONE_PX -> EdgeOrigin.BOTTOM
            else -> EdgeOrigin.NONE
        }
    }

    private fun warpToViewCoords(viewX: Float, viewY: Float) {
        XForm.transformPoint(xform, viewX, viewY, tmpPoint)
        val sx = tmpPoint[0].toInt()
        val sy = tmpPoint[1].toInt()
        if (xServer.isRelativeMouseMovement) {
            xServer.winHandler.mouseEvent(MouseEventFlags.MOVE, sx, sy, 0)
        } else {
            xServer.injectPointerWarp(sx, sy)
        }
    }

    private fun moveToViewCoords(viewX: Float, viewY: Float) {
        XForm.transformPoint(xform, viewX, viewY, tmpPoint)
        val sx = tmpPoint[0].toInt()
        val sy = tmpPoint[1].toInt()
        if (xServer.isRelativeMouseMovement) {
            xServer.winHandler.mouseEvent(MouseEventFlags.MOVE, sx, sy, 0)
        } else {
            xServer.injectPointerMove(sx, sy)
        }
    }

    private fun pressLeft() {
        if (leftButtonDown) return
        leftButtonDown = true
        if (xServer.isRelativeMouseMovement) {
            xServer.winHandler.mouseEvent(MouseEventFlags.LEFTDOWN, 0, 0, 0)
        } else {
            xServer.injectPointerButtonPress(Pointer.Button.BUTTON_LEFT)
        }
    }

    private fun releaseLeftIfDown() {
        if (!leftButtonDown) return
        leftButtonDown = false
        if (xServer.isRelativeMouseMovement) {
            xServer.winHandler.mouseEvent(MouseEventFlags.LEFTUP, 0, 0, 0)
        } else {
            xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_LEFT)
        }
    }

    private fun injectRightClick() {
        if (xServer.isRelativeMouseMovement) {
            xServer.winHandler.mouseEvent(MouseEventFlags.RIGHTDOWN, 0, 0, 0)
            handler.postDelayed({ xServer.winHandler.mouseEvent(MouseEventFlags.RIGHTUP, 0, 0, 0) }, 35L)
        } else {
            xServer.injectPointerButtonPress(Pointer.Button.BUTTON_RIGHT)
            handler.postDelayed({ xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_RIGHT) }, 35L)
        }
    }

    private fun flushScrollSteps() {
        while (scrollAccum >= SCROLL_STEP_PX) {
            xServer.injectPointerButtonPress(Pointer.Button.BUTTON_SCROLL_UP)
            xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_SCROLL_UP)
            scrollAccum -= SCROLL_STEP_PX
        }
        while (scrollAccum <= -SCROLL_STEP_PX) {
            xServer.injectPointerButtonPress(Pointer.Button.BUTTON_SCROLL_DOWN)
            xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_SCROLL_DOWN)
            scrollAccum += SCROLL_STEP_PX
        }
    }

    private fun injectCtrlWheel(up: Boolean) {
        xServer.injectKeyPress(XKeycode.KEY_CTRL_L)
        val btn = if (up) Pointer.Button.BUTTON_SCROLL_UP else Pointer.Button.BUTTON_SCROLL_DOWN
        xServer.injectPointerButtonPress(btn)
        xServer.injectPointerButtonRelease(btn)
        xServer.injectKeyRelease(XKeycode.KEY_CTRL_L)
    }

    private fun cancelLongPress() {
        handler.removeCallbacks(longPressRunnable)
    }

    private fun stopInertia() {
        inertiaVelocity = 0f
        handler.removeCallbacks(inertiaRunnable)
    }
}
