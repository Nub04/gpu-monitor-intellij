package com.nubaid.gpumonitor

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.CustomStatusBarWidget
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import java.awt.Cursor
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JComponent

class GpuStatusBarWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = "GpuMonitorWidget"
    override fun getDisplayName(): String = "GPU Monitor"
    override fun isAvailable(project: Project): Boolean = true
    override fun createWidget(project: Project): StatusBarWidget = GpuStatusBarWidget(project)
    override fun canBeEnabledOn(statusBar: StatusBar): Boolean = true
}

class GpuStatusBarWidget(private val project: Project) : CustomStatusBarWidget {

    private val label = JBLabel("GPU: …").apply {
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                ToolWindowManager.getInstance(project).getToolWindow("GPU Monitor")?.show()
            }
        })
    }

    @Volatile
    private var disposed = false

    /**
     * The snapshot waiting to be painted. Snapshots arrive on a background
     * thread ~every 2 s; only the newest matters, so writes overwrite and a
     * single EDT runnable is in flight at a time. Without this, a long-lived
     * modal dialog queued one runnable per snapshot (the default modality
     * defers them all) and flushed thousands at once when it closed.
     */
    private val pending = AtomicReference<GpuSnapshot?>(null)

    override fun ID(): String = "GpuMonitorWidget"

    override fun install(statusBar: StatusBar) {
        GpuMonitorService.getInstance().addListener(this) { snap ->
            // Coalesce: only schedule when there was no runnable in flight.
            if (pending.getAndSet(snap) == null) {
                // ModalityState.any() is appropriate: this only repaints a label
                // from data it carries, touching no model state. The expiry
                // condition drops the runnable outright once the widget is gone.
                ApplicationManager.getApplication().invokeLater(
                    {
                        val latest = pending.getAndSet(null) ?: return@invokeLater
                        label.text = GpuStatusText.label(latest)
                        label.toolTipText = GpuStatusText.tooltip(latest)
                    },
                    ModalityState.any()
                ) { disposed }
            }
        }
    }

    override fun getComponent(): JComponent = label

    override fun dispose() {
        disposed = true
        pending.set(null)
    }
}
