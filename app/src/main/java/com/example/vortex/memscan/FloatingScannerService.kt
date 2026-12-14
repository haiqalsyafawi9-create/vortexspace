package com.example.vortex.memscan

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.vortex.model.MemoryMatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

class FloatingScannerService : Service() {

    companion object {
        const val EXTRA_PID = "extra_pid"
        const val EXTRA_SCANNER_ENABLED = "extra_scanner_enabled"

        private var activeController: LazyMemoryScannerController? = null

        fun attachController(controller: LazyMemoryScannerController?) {
            activeController = controller
        }

        fun startOverlay(context: Context, pid: Int, scannerEnabled: Boolean = true) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                } catch (_: Exception) {
                }
                return
            }
            val intent = Intent(context, FloatingScannerService::class.java).apply {
                putExtra(EXTRA_PID, pid)
                putExtra(EXTRA_SCANNER_ENABLED, scannerEnabled)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startService(intent)
        }

        fun stopOverlay(context: Context) {
            context.stopService(Intent(context, FloatingScannerService::class.java))
        }
    }

    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var windowManager: WindowManager? = null
    private var bubbleView: View? = null
    private var panelView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panelParams: WindowManager.LayoutParams? = null

    private var targetPid: Int = android.os.Process.myPid()
    private var results: List<MemoryMatch> = emptyList()
    private var currentJob: Job? = null

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.let {
            val pid = it.getIntExtra(EXTRA_PID, 0)
            if (pid > 0) targetPid = pid
        }
        val controller = activeController
        if (controller != null) {
            controller.initializeIfAllowed(true)
        }
        if (bubbleView == null) {
            showBubble()
        }
        return START_STICKY
    }

    private fun showBubble() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 260
        }
        bubbleParams = params

        val bubble = TextView(this).apply {
            text = "MEM"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(28, 22, 28, 22)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#D91E293B"))
                setStroke(3, Color.parseColor("#38BDF8"))
            }
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    params.x = (startX + dx).coerceAtLeast(0)
                    params.y = (startY + dy).coerceAtLeast(0)
                    runCatching { wm.updateViewLayout(bubble, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        togglePanel()
                    }
                    true
                }
                else -> false
            }
        }

        bubbleView = bubble
        runCatching { wm.addView(bubble, params) }
    }

    private fun togglePanel() {
        val wm = windowManager ?: return
        if (panelView != null) {
            runCatching { wm.removeView(panelView) }
            panelView = null
            panelParams = null
            return
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 120
        }
        panelParams = params

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            background = GradientDrawable().apply {
                cornerRadius = 24f
                setColor(Color.parseColor("#F20F172A"))
                setStroke(2, Color.parseColor("#334155"))
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleView = TextView(this).apply {
            text = "Floating Scanner (PID $targetPid)"
            setTextColor(Color.WHITE)
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnClose = Button(this).apply {
            text = "X"
            textSize = 12f
            setOnClickListener { togglePanel() }
        }

        headerRow.addView(titleView)
        headerRow.addView(btnClose)
        root.addView(headerRow)

        val statusView = TextView(this).apply {
            text = "Siap scan Int32"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12f
            setPadding(0, 8, 0, 8)
        }
        root.addView(statusView)

        val valInput = EditText(this).apply {
            hint = "Nilai target (Int32)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
        }
        root.addView(valInput)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 8, 0, 8)
        }

        val btnScan = Button(this).apply {
            text = "Scan"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnRefine = Button(this).apply {
            text = "Refine"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnReset = Button(this).apply {
            text = "Reset"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        actionRow.addView(btnScan)
        actionRow.addView(btnRefine)
        actionRow.addView(btnReset)
        root.addView(actionRow)

        val patchInput = EditText(this).apply {
            hint = "Nilai baru untuk Patch"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
        }
        root.addView(patchInput)

        val resultContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 320)
            addView(resultContainer)
        }
        root.addView(scroll)

        fun renderResults(list: List<MemoryMatch>) {
            resultContainer.removeAllViews()
            list.take(25).forEach { match ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 6, 0, 6)
                }
                val hex = "0x" + match.address.toULong().toString(16).uppercase()
                val tv = TextView(this).apply {
                    text = "$hex = ${match.currentValue}"
                    setTextColor(Color.parseColor("#E2E8F0"))
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val btnWrite = Button(this).apply {
                    text = "Write"
                    textSize = 11f
                    setOnClickListener {
                        val newVal = patchInput.text.toString().trim().toIntOrNull()
                        val ctrl = activeController
                        if (newVal != null && ctrl != null) {
                            scope.launch {
                                val ok = ctrl.writeInt32(targetPid, match.address, newVal)
                                statusView.text = if (ok) "Patch $hex -> $newVal berhasil" else "Gagal patch $hex"
                            }
                        } else {
                            statusView.text = "Isi nilai baru dulu"
                        }
                    }
                }
                row.addView(tv)
                row.addView(btnWrite)
                resultContainer.addView(row)
            }
        }

        btnScan.setOnClickListener {
            val v = valInput.text.toString().trim().toIntOrNull() ?: run {
                statusView.text = "Nilai tidak valid"
                return@setOnClickListener
            }
            val ctrl = activeController ?: run {
                statusView.text = "Controller scanner belum aktif"
                return@setOnClickListener
            }
            currentJob?.cancel()
            currentJob = scope.launch {
                ctrl.initializeIfAllowed(true)
                val regions = ctrl.inspectRegionCount(targetPid)
                val found = ctrl.firstScanInt32(targetPid, v)
                results = found
                renderResults(found)
                statusView.text = "Scan: ${found.size} hasil (rw-p: $regions)"
            }
        }

        btnRefine.setOnClickListener {
            val v = valInput.text.toString().trim().toIntOrNull() ?: run {
                statusView.text = "Nilai refine tidak valid"
                return@setOnClickListener
            }
            val ctrl = activeController ?: return@setOnClickListener
            currentJob?.cancel()
            currentJob = scope.launch {
                val refined = ctrl.refineScanInt32(targetPid, v)
                results = refined
                renderResults(refined)
                statusView.text = "Refine: ${refined.size} alamat tersisa"
            }
        }

        btnReset.setOnClickListener {
            activeController?.resetSessionBuffers()
            results = emptyList()
            resultContainer.removeAllViews()
            statusView.text = "Buffer scanner direset"
        }

        panelView = root
        runCatching { wm.addView(root, params) }
    }

    override fun onDestroy() {
        currentJob?.cancel()
        scope.cancel()
        windowManager?.let { wm ->
            panelView?.let { runCatching { wm.removeView(it) } }
            bubbleView?.let { runCatching { wm.removeView(it) } }
        }
        panelView = null
        bubbleView = null
        super.onDestroy()
    }
}
