package com.skyworth.faceid.telemetry

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.skyworth.faceid.R
import com.skyworth.faceid.algorithm.IFaceIDAlgorithm
import com.skyworth.faceid.core.PushTarget
import com.skyworth.faceid.core.RelayDiscovery

/**
 * 头姿 / 视线局域网传输的共享 UI 控制器。
 *
 * 分心监测页（DistractionActivity）与融合监测页（FusionMonitorActivity）各持有一个实例：
 * - [toggleButton]：开始 / 停止发送（UDP → PC 的 Rerun 虚拟座舱）；
 * - [targetButton]：修改 PC 地址（复用 [PushTarget] 持久化配置，可选手动填或自动发现）；
 * - [statusText]：每秒刷新发送状态（已发帧数 / 异常）。
 *
 * 生命周期：Activity `onStop` 调用 [stop]（退出页面即停止发送），`onDestroy` 调用 [dispose]。
 */
class LanTelemetryUi(
    private val activity: AppCompatActivity,
    private val toggleButton: Button,
    targetButton: Button,
    private val statusText: TextView,
) {

    private var sender: LanTelemetrySender? = null
    private val handler = Handler(Looper.getMainLooper())
    private var disposed = false

    private val ticker = object : Runnable {
        override fun run() {
            refreshStatus()
            if (sender != null) handler.postDelayed(this, 1000L)
        }
    }

    init {
        PushTarget.init(activity.applicationContext)
        toggleButton.setOnClickListener { if (sender == null) start() else stop() }
        targetButton.setOnClickListener { showTargetDialog() }
        renderIdle()
    }

    /** 算法回调线程调用：仅在发送中才做转换与投递。 */
    fun offer(result: IFaceIDAlgorithm.FaceIDResult) {
        val s = sender ?: return
        val sample = HeadGazeSample.from(result) ?: return
        s.offer(sample)
    }

    /** 停止发送（可重复调用；Activity onStop 时调用）。 */
    fun stop() {
        handler.removeCallbacks(ticker)
        val s = sender
        sender = null
        s?.stop()
        if (!disposed) renderIdle()
    }

    /** 页面销毁：停止发送并清理回调。 */
    fun dispose() {
        stop()
        disposed = true
        handler.removeCallbacksAndMessages(null)
    }

    // ============================================================
    // 按钮 / 状态
    // ============================================================

    private fun start() {
        val s = LanTelemetrySender(PushTarget.host)
        sender = s
        s.start()
        toggleButton.setText(R.string.lan_telemetry_btn_stop)
        refreshStatus()
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 1000L)
    }

    private fun renderIdle() {
        toggleButton.setText(R.string.lan_telemetry_btn_start)
        statusText.text = activity.getString(
            R.string.lan_telemetry_idle, PushTarget.host, PushTarget.TELEMETRY_PORT
        )
    }

    private fun refreshStatus() {
        val s = sender ?: run {
            renderIdle()
            return
        }
        val err = s.lastError
        statusText.text = if (err != null) {
            activity.getString(R.string.lan_telemetry_error, err)
        } else {
            activity.getString(R.string.lan_telemetry_sending, s.destination, s.packetsSent)
        }
    }

    // ============================================================
    // 对端（PC）地址
    // ============================================================

    private fun showTargetDialog() {
        val input = EditText(activity).apply {
            setText(PushTarget.host)
            hint = "PC 的 IP 或主机名"
            setSingleLine()
            setPadding(48, 24, 48, 24)
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.lan_telemetry_target_title)
            .setMessage(
                activity.getString(
                    R.string.lan_telemetry_target_msg,
                    PushTarget.TELEMETRY_PORT,
                    PushTarget.host
                )
            )
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val value = input.text.toString().trim()
                if (value.isNotEmpty()) {
                    PushTarget.setHost(activity, value)
                    restartSender()
                }
            }
            .setNeutralButton("自动发现") { _, _ -> autoDiscover() }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 地址变更后若正在发送，按新地址重建发送器。 */
    private fun restartSender() {
        if (sender == null) {
            renderIdle()
            return
        }
        handler.removeCallbacks(ticker)
        sender?.stop()
        sender = null
        start()
    }

    /** 扫描本网段寻找 PC 上的中继（server.py）；未运行中继时需手动填 IP。 */
    private fun autoDiscover() {
        statusText.text = activity.getString(R.string.lan_telemetry_discovering)
        Thread {
            val ip = try {
                RelayDiscovery.findRelay()
            } catch (t: Throwable) {
                Log.e(TAG, "findRelay failed", t)
                null
            }
            activity.runOnUiThread {
                if (disposed) return@runOnUiThread
                if (ip == null) {
                    statusText.text = activity.getString(R.string.lan_telemetry_discover_fail)
                } else {
                    PushTarget.setHost(activity, ip)
                    restartSender()
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private companion object {
        const val TAG = "LanTelemetryUi"
    }
}
