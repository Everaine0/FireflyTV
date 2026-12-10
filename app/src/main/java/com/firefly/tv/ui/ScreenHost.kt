package com.firefly.tv.ui

import android.content.Context
import android.graphics.Color
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * 界面层：拥有视频 Surface 和全部覆盖页，只负责「显示/隐藏」，不碰播放状态。
 *
 * 层叠顺序固定：
 * `SurfaceView < ConfigScreen < SwitchFlash < Overlay < Hud < ShowEnd < Fault < Boot < Diag`。
 * 故障页必须在提示条/剧终页之上；开机页在故障页之上（让位时它自己淡出）；诊断页最上。
 */
class ScreenHost(context: Context, surfaceCallback: SurfaceHolder.Callback) {

    val root: FrameLayout = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
    val surfaceView: SurfaceView = SurfaceView(context)

    private val configScreen = ConfigScreen(context)
    private val switchFlash = SwitchFlash(context)
    private val overlay = OverlayScreen(context)
    private val hudView = HudView(context)
    private val showEndScreen = ShowEndScreen(context)
    private val faultScreen = FaultScreen(context)
    private val bootScreen = BootScreen(context)
    private val diagScreen = DiagScreen(context)

    init {
        // 故意不设 format / 固定尺寸：这是老人电视上实测最稳的 SurfaceView 默认值。
        surfaceView.holder.addCallback(surfaceCallback)
        root.addView(surfaceView, matchParent())

        configScreen.visibility = View.GONE
        switchFlash.visibility = View.GONE
        overlay.visibility = View.GONE
        hudView.visibility = View.GONE
        showEndScreen.visibility = View.GONE
        faultScreen.visibility = View.GONE
        bootScreen.visibility = View.GONE
        diagScreen.visibility = View.GONE

        root.addView(configScreen, matchParent())
        root.addView(switchFlash, matchParent())
        root.addView(overlay, matchParent())
        root.addView(hudView, matchParent())
        root.addView(showEndScreen, matchParent())
        root.addView(faultScreen, matchParent())
        root.addView(bootScreen, matchParent())
        root.addView(diagScreen, matchParent())
    }

    fun surfaceUsable(): Boolean = surfaceView.holder.surface?.isValid == true

    fun showConfig(url: String?) {
        configScreen.show(url)
        configScreen.visibility = View.VISIBLE
    }

    fun hideConfig() {
        configScreen.visibility = View.GONE
    }

    fun isConfigShowing(): Boolean = configScreen.visibility == View.VISIBLE

    fun enterBoot(fromConfig: Boolean, onDismiss: (BootGate.Exit) -> Unit) {
        if (bootScreen.isShowing()) return
        bootScreen.show(
            statusText = if (fromConfig) "配置已保存，正在连接 NAS…" else "正在连接 NAS…",
            wakeHintAfter = true,
            onDismiss = onDismiss,
        )
        configScreen.recycleAndHide()
    }

    fun stopBoot() = bootScreen.stop()
    fun isBootShowing(): Boolean = bootScreen.isShowing()
    fun setBootStatus(text: String, wakeHintAfter: Boolean = false) = bootScreen.setStatus(text, wakeHintAfter)
    fun notifyBootFirstFrame(): Boolean = bootScreen.notifyFirstFrame()
    fun notifyBootFault() = bootScreen.notifyFault()
    fun bootLastExit(): BootGate.Exit? = bootScreen.lastExit()
    fun bootLastVisibleMs(): Long = bootScreen.lastVisibleMs()

    fun showLibraryFlash(dir: Int, name: String) = switchFlash.showLibrary(dir, name)
    fun retargetLibraryFlash(dir: Int, name: String) = switchFlash.retarget(dir, name)
    fun updateLibraryFlashText(name: String) = switchFlash.updateText(name)
    fun setLibraryFlashSubtitle(text: String) = switchFlash.setSubtitle(text)
    fun showPageFlash(dir: Int) = switchFlash.showPage(dir)
    fun notifyFlashFirstFrame() = switchFlash.notifyFirstFrame()
    fun stopFlash() = switchFlash.stop()
    fun isLibraryFlashShowing(): Boolean = switchFlash.isLibraryShowing()

    fun presentFault(message: String, keepHud: Boolean) {
        hideOverlay()
        showEndScreen.stop()
        hideDiag()
        switchFlash.stop()
        if (!keepHud) renderHud(null)
        faultScreen.show(message)
        faultScreen.visibility = View.VISIBLE
    }

    fun hideFault() {
        faultScreen.visibility = View.GONE
    }

    fun isFaultShowing(): Boolean = faultScreen.visibility == View.VISIBLE

    fun showShowEnd(name: String, episodeCount: Int, secondsLeft: Int, remaining: Float) {
        hideOverlay()
        renderHud(null)
        showEndScreen.show(name, episodeCount, secondsLeft, remaining)
    }

    fun renderShowEnd(secondsLeft: Int, remaining: Float) = showEndScreen.render(secondsLeft, remaining)
    fun stopShowEnd() = showEndScreen.stop()
    fun isShowEndShowing(): Boolean = showEndScreen.isShowing()

    fun showOverlay(content: OverlayScreen.Content) {
        overlay.animate().cancel()
        overlay.show(content)
        overlay.visibility = View.VISIBLE
        overlay.alpha = 0f
        overlay.animate().alpha(1f).setDuration(220L).start()
    }

    fun updateOverlay(content: OverlayScreen.Content) {
        if (overlay.visibility == View.VISIBLE) overlay.show(content)
    }

    fun hideOverlay() {
        if (overlay.visibility != View.VISIBLE) return
        overlay.animate().cancel()
        overlay.animate().alpha(0f).setDuration(320L).withEndAction {
            overlay.visibility = View.GONE
        }.start()
    }

    fun isOverlayShowing(): Boolean = overlay.visibility == View.VISIBLE

    fun showDiag(title: String, lines: List<DiagScreen.Line>, hint: String) {
        diagScreen.show(title, lines, hint)
        diagScreen.visibility = View.VISIBLE
    }

    fun hideDiag() {
        diagScreen.visibility = View.GONE
    }

    fun isDiagShowing(): Boolean = diagScreen.visibility == View.VISIBLE

    fun renderHud(state: SwitchHud.State?) {
        if (state == null || switchFlash.isLibraryShowing()) {
            hudView.visibility = View.GONE
            return
        }
        hudView.render(state)
        hudView.visibility = View.VISIBLE
    }

    fun destroy() {
        runCatching { switchFlash.stop() }
        runCatching { bootScreen.stop() }
        runCatching { showEndScreen.stop() }
        runCatching { overlay.animate().cancel() }
        overlay.visibility = View.GONE
        hudView.visibility = View.GONE
        diagScreen.visibility = View.GONE
        faultScreen.visibility = View.GONE
        runCatching { configScreen.recycleAndHide() }
    }

    private fun matchParent() = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    )
}
