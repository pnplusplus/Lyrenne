@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
)

package com.lyrenne.desktop.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.ComposeScenePointer
import com.lyrenne.desktop.Platform
import com.sun.jna.CallbackReference
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import org.jetbrains.skiko.SkiaLayer
import timber.log.Timber
import java.awt.AWTEvent
import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.AWTEventListener
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import java.awt.event.WindowEvent
import java.lang.reflect.Method
import javax.swing.SwingUtilities

private const val GWLP_WNDPROC = -4
private const val WM_NCDESTROY = 0x0082
private const val WM_POINTERUPDATE = 0x0245
private const val WM_POINTERDOWN = 0x0246
private const val WM_POINTERUP = 0x0247
private const val WM_POINTERENTER = 0x0249
private const val WM_POINTERLEAVE = 0x024A
private const val WM_POINTERCAPTURECHANGED = 0x024C
private const val PT_TOUCH = 2

/** Unpacks signed 16-bit screen X and Y coordinates from a Win32 `WM_POINTER*` lParam. */
internal fun unpackPointerScreenXY(lParam: Long): Pair<Int, Int> {
    val x = (lParam and 0xFFFFL).toShort().toInt()
    val y = ((lParam ushr 16) and 0xFFFFL).toShort().toInt()
    return x to y
}

/** Converts physical client-area pixels on the Skia canvas to Compose scene pixel coordinates. */
internal fun win32ClientToSceneOffset(
    clientX: Int,
    clientY: Int,
    canvasOffsetInContainer: Pair<Int, Int>,
    density: Float,
    sceneOriginPx: Offset,
): Offset = Offset(
    x = clientX + canvasOffsetInContainer.first * density - sceneOriginPx.x,
    y = clientY + canvasOffsetInContainer.second * density - sceneOriginPx.y,
)

internal data class TouchDispatch(
    val eventType: PointerEventType,
    val pointers: List<ComposeScenePointer>,
    val anyPressed: Boolean,
    val button: PointerButton?,
)

/**
 * Pure state machine that turns touch down/move/up/cancel transitions into `ComposeScenePointer`
 * snapshots with `PointerType.Touch`, keeping multi-finger state consistent.
 */
internal class TouchPointerTracker {
    private val active = LinkedHashMap<Int, Offset>()

    val isEmpty: Boolean get() = active.isEmpty()

    fun onDown(pointerId: Int, position: Offset): TouchDispatch {
        active[pointerId] = position
        return TouchDispatch(
            eventType = PointerEventType.Press,
            pointers = active.entries.map { (id, pos) -> pointer(id, pos, pressed = true) },
            anyPressed = true,
            button = PointerButton.Primary,
        )
    }

    fun onMove(pointerId: Int, position: Offset): TouchDispatch? {
        if (pointerId !in active) return null
        active[pointerId] = position
        return TouchDispatch(
            eventType = PointerEventType.Move,
            pointers = active.entries.map { (id, pos) -> pointer(id, pos, pressed = true) },
            anyPressed = true,
            button = null,
        )
    }

    fun onUp(pointerId: Int, position: Offset): TouchDispatch? {
        if (pointerId !in active) return null
        active[pointerId] = position
        val snapshot = active.entries.map { (id, pos) -> pointer(id, pos, pressed = id != pointerId) }
        active.remove(pointerId)
        return TouchDispatch(
            eventType = PointerEventType.Release,
            pointers = snapshot,
            anyPressed = active.isNotEmpty(),
            button = PointerButton.Primary,
        )
    }

    /** Returns true if removing [pointerId] leaves no pressed pointers and input should be cancelled. */
    fun onCancel(pointerId: Int): Boolean {
        val removed = active.remove(pointerId) != null
        return removed && active.isEmpty()
    }

    fun clear() {
        active.clear()
    }

    private fun pointer(id: Int, pos: Offset, pressed: Boolean) = ComposeScenePointer(
        id = PointerId(id.toLong()),
        position = pos,
        pressed = pressed,
        type = PointerType.Touch,
        pressure = if (pressed) 1f else 0f,
    )
}

/**
 * Bridges native Windows touchscreen input (`WM_POINTER*` with `PT_TOUCH`) directly into
 * Compose Desktop's `ComposeScene` as `PointerType.Touch`.
 *
 * Java AWT on Windows ignores `WM_POINTER*`, causing Windows to fall back to mouse/wheel
 * emulation. Compose scrollables only swipe-scroll for `PointerType.Touch`, so touch swipes
 * either get ignored as mouse drags or turn into laggy wheel ticks. Intercepting `PT_TOUCH` at the
 * Skia canvas HWND and returning 0 keeps physical mouse behavior completely untouched while giving
 * touchscreens native 1:1 swipe scrolling, fling inertia, and tap handling.
 */
object WindowsTouchBridge {

    private interface TouchExtras : StdCallLibrary {
        fun ScreenToClient(hWnd: WinDef.HWND, lpPoint: WinDef.POINT): Boolean
        fun GetPointerType(pointerId: Int, pointerType: IntByReference): Boolean
    }

    private val extras: TouchExtras? by lazy {
        if (!Platform.isWindows) return@lazy null
        try {
            Native.load("user32", TouchExtras::class.java, W32APIOptions.DEFAULT_OPTIONS)
        } catch (e: Throwable) {
            Timber.w("WindowsTouchBridge disabled: ${e.message}")
            null
        }
    }

    private val mediatorClass: Class<*>? by lazy {
        try {
            Class.forName("androidx.compose.ui.scene.ComposeSceneMediator")
        } catch (e: Throwable) {
            Timber.w("Could not load ComposeSceneMediator: ${e.message}")
            null
        }
    }

    private val getSceneMethod: Method? by lazy {
        try {
            mediatorClass?.getDeclaredMethod("getScene")?.apply { isAccessible = true }
        } catch (e: Throwable) {
            Timber.w("Could not access ComposeSceneMediator.getScene: ${e.message}")
            null
        }
    }

    private val getSceneBoundsMethod: Method? by lazy {
        try {
            mediatorClass?.getDeclaredMethod("getSceneBoundsInPx")?.apply { isAccessible = true }
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * Installs the touch bridge on [mainWindow] and any focusable Compose child windows or dialogs
     * opened while it is active. Safe no-op off Windows.
     */
    fun install(mainWindow: Window): AutoCloseable {
        if (!Platform.isWindows || extras == null || getSceneMethod == null) return AutoCloseable {}
        val session = Session()
        session.watchWindow(mainWindow)
        val listener = AWTEventListener { event ->
            val we = event as? WindowEvent ?: return@AWTEventListener
            when (we.id) {
                WindowEvent.WINDOW_OPENED -> session.watchWindow(we.window)
                WindowEvent.WINDOW_CLOSED -> session.unwatchWindow(we.window)
            }
        }
        Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.WINDOW_EVENT_MASK)
        return AutoCloseable {
            Toolkit.getDefaultToolkit().removeAWTEventListener(listener)
            session.dispose()
        }
    }

    private class Session {
        private val watchedWindows = HashMap<Window, List<SkiaHook>>()

        fun watchWindow(window: Window) {
            if (window in watchedWindows || !window.focusableWindowState) return
            val layers = ArrayList<SkiaLayer>()
            collectSkiaLayers(window, layers)
            if (layers.isEmpty()) return
            val hooks = layers.map { SkiaHook(it) }
            watchedWindows[window] = hooks
            hooks.forEach { it.start() }
        }

        fun unwatchWindow(window: Window) {
            watchedWindows.remove(window)?.forEach { it.dispose() }
        }

        fun dispose() {
            watchedWindows.values.flatten().forEach { it.dispose() }
            watchedWindows.clear()
        }

        private fun collectSkiaLayers(component: Component, out: MutableList<SkiaLayer>) {
            if (component is SkiaLayer) {
                out += component
                return
            }
            if (component is Container) {
                for (child in component.components) collectSkiaLayers(child, out)
            }
        }
    }

    private class SkiaHook(private val skiaLayer: SkiaLayer) {
        private var hwnd: WinDef.HWND? = null
        private var origWndProc: Pointer? = null
        private var wndProc: WinUser.WindowProc? = null
        private val nativeActiveTouchIds = HashSet<Int>()
        private val edtTracker = TouchPointerTracker()
        private var disposed = false

        private val hierarchyListener = HierarchyListener { event ->
            if ((event.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong()) != 0L) {
                if (skiaLayer.canvas.isDisplayable) attach() else detach()
            }
        }

        fun start() {
            skiaLayer.canvas.addHierarchyListener(hierarchyListener)
            if (skiaLayer.canvas.isDisplayable) attach()
        }

        fun dispose() {
            disposed = true
            skiaLayer.canvas.removeHierarchyListener(hierarchyListener)
            detach()
        }

        private fun attach() {
            if (disposed || hwnd != null) return
            val handle = runCatching { skiaLayer.contentHandle }.getOrDefault(0L)
            if (handle == 0L) return
            val targetHwnd = WinDef.HWND(Pointer.createConstant(handle))
            val proc = WinUser.WindowProc { hWnd, msg, wParam, lParam -> handleMessage(hWnd, msg, wParam, lParam) }
            val procPtr = CallbackReference.getFunctionPointer(proc)
            val prev = try {
                User32.INSTANCE.SetWindowLongPtr(targetHwnd, GWLP_WNDPROC, procPtr)
            } catch (e: Throwable) {
                Timber.w("SetWindowLongPtr failed for touch bridge: ${e.message}")
                null
            }
            if (prev == null) return
            hwnd = targetHwnd
            origWndProc = prev
            wndProc = proc
        }

        private fun detach() {
            val targetHwnd = hwnd ?: return
            val prev = origWndProc
            hwnd = null
            origWndProc = null
            wndProc = null
            nativeActiveTouchIds.clear()
            if (prev != null) {
                runCatching { User32.INSTANCE.SetWindowLongPtr(targetHwnd, GWLP_WNDPROC, prev) }
            }
            SwingUtilities.invokeLater {
                if (!edtTracker.isEmpty) {
                    edtTracker.clear()
                    runCatching { scene()?.cancelPointerInput() }
                }
            }
        }

        private fun handleMessage(
            hWnd: WinDef.HWND,
            msg: Int,
            wParam: WinDef.WPARAM,
            lParam: WinDef.LPARAM,
        ): WinDef.LRESULT {
            val prev = origWndProc ?: return WinDef.LRESULT(0)
            if (msg == WM_NCDESTROY) {
                hwnd = null
                origWndProc = null
                wndProc = null
                nativeActiveTouchIds.clear()
                return User32.INSTANCE.CallWindowProc(prev, hWnd, msg, wParam, lParam)
            }
            when (msg) {
                WM_POINTERENTER, WM_POINTERLEAVE -> {
                    val pointerId = wParam.toInt() and 0xFFFF
                    if (pointerId in nativeActiveTouchIds || isTouchPointer(pointerId)) {
                        return WinDef.LRESULT(0)
                    }
                }
                WM_POINTERCAPTURECHANGED -> {
                    val pointerId = wParam.toInt() and 0xFFFF
                    if (nativeActiveTouchIds.remove(pointerId)) {
                        SwingUtilities.invokeLater {
                            if (edtTracker.onCancel(pointerId)) {
                                runCatching { scene()?.cancelPointerInput() }
                            }
                        }
                        return WinDef.LRESULT(0)
                    }
                }
                WM_POINTERDOWN -> {
                    val pointerId = wParam.toInt() and 0xFFFF
                    if (isTouchPointer(pointerId)) {
                        nativeActiveTouchIds.add(pointerId)
                        val pt = toClientPoint(hWnd, lParam)
                        val whenMs = System.currentTimeMillis()
                        SwingUtilities.invokeLater {
                            dispatchToScene(edtTracker.onDown(pointerId, sceneOffset(pt.x, pt.y)), whenMs)
                        }
                        return WinDef.LRESULT(0)
                    }
                }
                WM_POINTERUPDATE -> {
                    val pointerId = wParam.toInt() and 0xFFFF
                    if (pointerId in nativeActiveTouchIds) {
                        val pt = toClientPoint(hWnd, lParam)
                        val whenMs = System.currentTimeMillis()
                        SwingUtilities.invokeLater {
                            edtTracker.onMove(pointerId, sceneOffset(pt.x, pt.y))?.let {
                                dispatchToScene(it, whenMs)
                            }
                        }
                        return WinDef.LRESULT(0)
                    }
                }
                WM_POINTERUP -> {
                    val pointerId = wParam.toInt() and 0xFFFF
                    if (nativeActiveTouchIds.remove(pointerId)) {
                        val pt = toClientPoint(hWnd, lParam)
                        val whenMs = System.currentTimeMillis()
                        SwingUtilities.invokeLater {
                            edtTracker.onUp(pointerId, sceneOffset(pt.x, pt.y))?.let {
                                dispatchToScene(it, whenMs)
                            }
                        }
                        return WinDef.LRESULT(0)
                    }
                }
            }
            return User32.INSTANCE.CallWindowProc(prev, hWnd, msg, wParam, lParam)
        }

        private fun isTouchPointer(pointerId: Int): Boolean {
            val lib = extras ?: return false
            val typeRef = IntByReference()
            return lib.GetPointerType(pointerId, typeRef) && typeRef.value == PT_TOUCH
        }

        private fun toClientPoint(hWnd: WinDef.HWND, lParam: WinDef.LPARAM): WinDef.POINT {
            val (sx, sy) = unpackPointerScreenXY(lParam.toLong())
            val pt = WinDef.POINT(sx, sy)
            extras?.ScreenToClient(hWnd, pt)
            return pt
        }

        private fun mediator(): Any? {
            val delegate = skiaLayer.renderDelegate ?: return null
            val cls = mediatorClass ?: return null
            return if (cls.isInstance(delegate)) delegate else null
        }

        private fun scene(): ComposeScene? {
            val m = mediator() ?: return null
            val method = getSceneMethod ?: return null
            return runCatching { method.invoke(m) as? ComposeScene }.getOrNull()
        }

        private fun sceneOffset(clientX: Int, clientY: Int): Offset {
            val m = mediator()
            val s = scene()
            val density = s?.density?.density ?: 1f
            val container = skiaLayer.parent ?: skiaLayer
            val canvasOffset = SwingUtilities.convertPoint(skiaLayer.canvas, Point(0, 0), container)
            val bounds = if (m != null) runCatching { getSceneBoundsMethod?.invoke(m) as? Rect }.getOrNull() else null
            val origin = bounds?.topLeft ?: Offset.Zero
            return win32ClientToSceneOffset(
                clientX = clientX,
                clientY = clientY,
                canvasOffsetInContainer = canvasOffset.x to canvasOffset.y,
                density = density,
                sceneOriginPx = origin,
            )
        }

        private fun dispatchToScene(dispatch: TouchDispatch, timeMillis: Long) {
            if (disposed) return
            val s = scene() ?: return
            runCatching {
                s.sendPointerEvent(
                    eventType = dispatch.eventType,
                    pointers = dispatch.pointers,
                    buttons = PointerButtons(isPrimaryPressed = dispatch.anyPressed),
                    keyboardModifiers = PointerKeyboardModifiers(),
                    scrollDelta = Offset.Zero,
                    timeMillis = timeMillis,
                    nativeEvent = null,
                    button = dispatch.button,
                )
            }
        }
    }
}
