package com.nubaid.gpumonitor

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.event.HierarchyEvent
import java.awt.RenderingHints
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.table.DefaultTableModel

class GpuToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = GpuDashboardPanel()
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        toolWindow.contentManager.addContent(content)
        Disposer.register(content, panel)
    }
}

/**
 * Adapter/process names come from hardware descriptors and the OS process list, not
 * from this plugin. Swing's JLabel/JTable cell renderers treat any string starting with
 * "<html>" as markup, so a maliciously-named local process could otherwise inject layout
 * into the tool window. Strip angle brackets defensively before display.
 *
 * `internal` rather than file-private: the status-bar tooltip builds `<html>` too and
 * must run its adapter names through the same sanitizer.
 */
internal fun safeText(s: String?): String = (s ?: "").replace('<', '‹').replace('>', '›')

class Sparkline : JComponent() {
    private val data = ArrayDeque<Double>()
    private val cap = 120

    init {
        preferredSize = Dimension(220, JBUI.scale(40))
        minimumSize = Dimension(80, JBUI.scale(28))
    }

    /** Drop the line: what comes next is not joined to what was shown before. */
    fun clear() {
        if (data.isEmpty()) return
        data.clear()
        repaint()
    }

    fun push(v: Double) {
        data.addLast(v.coerceIn(0.0, 100.0))
        while (data.size > cap) data.removeFirst()
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        if (data.isEmpty()) return
        val g2 = g as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val w = width.toDouble()
        val h = height.toDouble()
        val line = JBColor(Color(0x2E7BD6), Color(0x4FA8E0))
        g2.color = line
        g2.stroke = BasicStroke(1.6f)
        val n = data.size
        var prevX = 0.0
        var prevY = h
        data.forEachIndexed { i, v ->
            val x = i / (cap - 1.0) * w
            val y = h - (v / 100.0) * (h - 4) - 2
            if (i > 0) g2.drawLine(prevX.toInt(), prevY.toInt(), x.toInt(), y.toInt())
            prevX = x; prevY = y
        }
        g2.color = Color(line.red, line.green, line.blue, 40)
        val xs = IntArray(n + 2)
        val ys = IntArray(n + 2)
        data.forEachIndexed { i, v ->
            xs[i] = (i / (cap - 1.0) * w).toInt()
            ys[i] = (h - (v / 100.0) * (h - 4) - 2).toInt()
        }
        xs[n] = ((n - 1) / (cap - 1.0) * w).toInt(); ys[n] = h.toInt()
        xs[n + 1] = 0; ys[n + 1] = h.toInt()
        g2.fillPolygon(xs, ys, n + 2)
    }
}

class GpuCard : JPanel() {
    private val nameLabel = JBLabel().apply { font = font.deriveFont(Font.BOLD) }
    private val bigUtil = JBLabel("0%").apply { font = font.deriveFont(Font.BOLD, JBUI.scaleFontSize(22f).toFloat()) }
    private val spark = Sparkline()
    private val utilBar = JProgressBar(0, 100)
    private val memLabel = JBLabel()
    private val memBar = JProgressBar(0, 100)
    private val chips = JBLabel()
    private val engines = JBLabel()

    var adapterKey: String = ""

    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(JBColor.border()),
            JBUI.Borders.empty(8, 10)
        )
        val row = JPanel(BorderLayout(JBUI.scale(10), 0)).apply {
            isOpaque = false
            add(bigUtil, BorderLayout.WEST)
            add(spark, BorderLayout.CENTER)
        }
        listOf(nameLabel, row, utilBar, memLabel, memBar, chips, engines).forEach {
            (it as JComponent).alignmentX = LEFT_ALIGNMENT
            add(it)
            add(Box.createVerticalStrut(JBUI.scale(4)))
        }
    }

    fun update(a: GpuAdapter) {
        nameLabel.text = "${safeText(a.name)}  [${if (a.integrated) "integrated" else "discrete"} · ${safeText(a.vendor)}]"
        // No figure when nothing measured the load. The bar is hidden, and the
        // sparkline is cleared, so separate nvidia-smi reads are not joined.
        bigUtil.text = if (a.noLoad) "n/a" else "${a.util.toInt()}%"
        if (a.noLoad) spark.clear() else spark.push(a.util)
        utilBar.isVisible = !a.noLoad
        utilBar.value = if (a.noLoad) 0 else a.util.toInt()

        val used = a.memUsedMB
        val total = a.memTotalMB
        memLabel.text = buildString {
            append("VRAM: ")
            append(if (used != null) "${used.toInt()} MB" else "—")
            if (total != null && total > 0) append(" / ${total.toInt()} MB")
            a.memSharedMB?.let { append("   Shared: ${it.toInt()} MB") }
        }
        memBar.value = if (used != null && total != null && total > 0)
            ((used / total) * 100).toInt().coerceIn(0, 100) else 0

        // Build the inner markup first: visibility is decided by whether any
        // chip was emitted, not by comparing against the wrapper's length.
        val chipBody = buildString {
            a.tempC?.let { append("Temp <b>${it.toInt()}°C</b> &nbsp; ") }
            a.powerW?.let {
                append("Power <b>${it.toInt()}")
                a.powerLimitW?.let { l -> append("/${l.toInt()}") }
                append(" W</b> &nbsp; ")
            }
            a.coreClockMHz?.let { append("Core <b>${it.toInt()} MHz</b> &nbsp; ") }
            a.memClockMHz?.let { append("Mem <b>${it.toInt()} MHz</b> &nbsp; ") }
            a.fanPct?.let { append("Fan <b>${it.toInt()}%</b> &nbsp; ") }
            a.memUtil?.let { append("Mem bus <b>${it.toInt()}%</b>") }
            GpuStatusText.cardNotes(a).takeIf { it.isNotEmpty() }?.let {
                if (isNotEmpty()) append("<br>")
                append(it)
            }
        }
        chips.text = "<html>$chipBody</html>"
        chips.isVisible = chipBody.isNotEmpty()

        engines.text = GpuStatusText.engines(a)
        engines.isVisible = engines.text.isNotEmpty()
    }
}

class GpuDashboardPanel : JPanel(BorderLayout()), Disposable {

    private val cardsBox = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(8)
    }
    private val cards = mutableListOf<GpuCard>()

    /** Shown instead of an empty card list when the source found no GPU. */
    private val noGpuLabel = JBLabel(GpuStatusText.NO_GPU_DETAIL).apply {
        border = JBUI.Borders.empty(8)
        isVisible = false
    }
    /** Why the process table is empty, when that is known. */
    private val procNote = JBLabel().apply { isVisible = false }

    private val procModel = object : DefaultTableModel(arrayOf("PID", "Name", "GPU %", "VRAM (MB)"), 0) {
        override fun isCellEditable(row: Int, column: Int) = false
    }

    @Volatile
    private var disposed = false

    /** Whether the dashboard is on screen; read by the sampling thread. */
    @Volatile
    private var showing = false

    /** Newest unpainted snapshot; see the same field in [GpuStatusBarWidget]. */
    private val pending = java.util.concurrent.atomic.AtomicReference<GpuSnapshot?>(null)

    init {
        val table = JBTable(procModel)
        val procPanel = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(0, 8, 8, 8)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(JBLabel("Processes using GPU").apply { font = font.deriveFont(Font.BOLD) }, BorderLayout.NORTH)
                add(procNote, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(JBScrollPane(table).apply { preferredSize = Dimension(400, JBUI.scale(140)) }, BorderLayout.CENTER)
        }
        val column = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(noGpuLabel, BorderLayout.NORTH)
                add(cardsBox, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(procPanel, BorderLayout.CENTER)
        }
        add(JBScrollPane(column), BorderLayout.CENTER)

        // Ask for the per-process table only while the dashboard is on screen.
        // Hiding a tool window does not dispose its content, so "registered"
        // would mean "opened once in this project".
        addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) showing = isShowing
        }
        GpuMonitorService.getInstance().addListener(this, wantsProcesses = { showing }) { snap ->
            // One runnable in flight, newest snapshot wins; expired once the
            // panel's Content is disposed, so a closed tool window is not kept
            // reachable by queued lambdas.
            if (pending.getAndSet(snap) == null) {
                ApplicationManager.getApplication().invokeLater(
                    { pending.getAndSet(null)?.let(::render) },
                    com.intellij.openapi.application.ModalityState.any()
                ) { disposed }
            }
        }
    }

    private fun render(snap: GpuSnapshot) {
        val readError = snap.adapters.isEmpty() && snap.error != null
        noGpuLabel.text = if (readError) GpuStatusText.READ_ERROR_DETAIL else GpuStatusText.NO_GPU_DETAIL
        noGpuLabel.isVisible = GpuStatusText.noGpuFound(snap) || readError
        val keys = snap.adapters.map { "${it.id}:${it.name}" }
        if (keys != cards.map { it.adapterKey }) {
            cardsBox.removeAll()
            cards.clear()
            for (k in keys) {
                val c = GpuCard().apply { adapterKey = k; alignmentX = LEFT_ALIGNMENT }
                cards.add(c)
                cardsBox.add(c)
                cardsBox.add(Box.createVerticalStrut(JBUI.scale(8)))
            }
            cardsBox.revalidate()
            // revalidate alone leaves stale pixels where removed cards were
            // (eGPU unplug, driver restart) until something else repaints.
            cardsBox.repaint()
        }
        snap.adapters.forEachIndexed { i, a -> cards.getOrNull(i)?.update(a) }

        val note = GpuStatusText.processNote(snap)
        procNote.text = note ?: ""
        procNote.isVisible = note != null
        procModel.rowCount = 0
        for (p in snap.processes) {
            procModel.addRow(arrayOf<Any>(p.pid, safeText(p.name), String.format("%.1f", p.util), p.memMB.toInt()))
        }
    }

    override fun dispose() {
        disposed = true
        pending.set(null)
    }
}
