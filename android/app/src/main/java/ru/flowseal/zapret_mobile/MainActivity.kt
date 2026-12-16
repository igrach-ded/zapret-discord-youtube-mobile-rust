package ru.flowseal.zapret_mobile

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import android.widget.Button

class MainActivity : AppCompatActivity() {

    private enum class UiState { OFF, STARTING, ON, ERROR }

    private enum class Strategy(val id: Int, val labelRes: Int, val descRes: Int) {
        GENERAL(Engine.STRATEGY_GENERAL, R.string.strategy_general, R.string.strategy_general_desc),
        ALT(Engine.STRATEGY_ALT, R.string.strategy_alt, R.string.strategy_alt_desc),
        FAKE(Engine.STRATEGY_FAKE, R.string.strategy_fake, R.string.strategy_fake_desc)
    }

    private lateinit var statusTitle: TextView
    private lateinit var statusHint: TextView
    private lateinit var statusIconOn: ImageView
    private lateinit var statusIconOff: ImageView
    private lateinit var toggleButton: Button
    private lateinit var strategySpinner: Spinner
    private lateinit var strategyDesc: TextView
    private lateinit var statsText: TextView

    private var uiState = UiState.OFF
    private var strategy = Strategy.GENERAL
    private var lastStats = "—"
    private var errorMessage: String? = null

    private val prefs by lazy { getSharedPreferences("zapret_prefs", Context.MODE_PRIVATE) }
    private val clock = Handler(Looper.getMainLooper())
    private var statePoll: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusTitle = findViewById(R.id.statusTitle)
        statusHint = findViewById(R.id.statusHint)
        statusIconOn = findViewById(R.id.statusIconOn)
        statusIconOff = findViewById(R.id.statusIconOff)
        toggleButton = findViewById(R.id.toggleButton)
        strategySpinner = findViewById(R.id.strategySpinner)
        strategyDesc = findViewById(R.id.strategyDesc)
        statsText = findViewById(R.id.statsText)

        installCrashLogging()

        val savedStrategy = prefs.getInt("strategy", 0)
        strategy = when (savedStrategy) {
            Engine.STRATEGY_ALT -> Strategy.ALT
            Engine.STRATEGY_FAKE -> Strategy.FAKE
            else -> Strategy.GENERAL
        }

        configurationSpinner()
        updateStrategyDescription()
        updateUi()

        toggleButton.setOnClickListener { onToggleClick() }

        strategySpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                val selected = Strategy.values()[position]
                strategy = selected
                prefs.edit().putInt("strategy", selected.id).apply()
                updateStrategyDescription()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
    }

    override fun onResume() {
        super.onResume()
        // JNI calls only when the UI shows ON — starting the engine is done
        // via the service, and a native running() call before it is started
        // is not guaranteed to be safe.
        if (uiState != UiState.ON) return
        // Re-sync with whatever the service is doing right now. If it was
        // killed or never started, reset to OFF instead of showing a stale ON.
        val running = Engine.isReady && Engine.running()
        if (!running) {
            uiState = UiState.OFF
            updateUi()
            cancelPolling()
            return
        }
        statsText.text = currentStats()
        scheduleStatsPoll()
    }

    override fun onPause() {
        super.onPause()
        cancelPolling()
    }

    override fun onDestroy() {
        cancelPolling()
        super.onDestroy()
    }

    // ----------------------------------------------------------------------
    // Spinner
    // ----------------------------------------------------------------------

    private fun configurationSpinner() {
        val adapter = android.widget.ArrayAdapter(
            this,
            android.R.layout.simple_dropdown_item_1line,
            Strategy.values().map { getString(it.labelRes) }
        )
        strategySpinner.adapter = adapter
        strategySpinner.setSelection(Strategy.values().indexOf(strategy))
    }

    private fun updateStrategyDescription() {
        strategyDesc.text = getString(strategy.descRes)
    }

    // ----------------------------------------------------------------------
    // Toggle
    // ----------------------------------------------------------------------

    private fun onToggleClick() {
        when (uiState) {
            // Ignore clicks mid-transition to avoid starting/stopping twice.
            UiState.STARTING -> return
            UiState.ON -> stopBypass()
            else -> startBypass()
        }
    }

    private fun startBypass() {
        if (!Engine.isReady) {
            showError(getString(R.string.error_load, Engine.loadError.orEmpty()))
            return
        }
        // prepare() can raise system exceptions; guard it so a system error
        // shows an error instead of crashing the app.
        val prepare = try {
            VpnService.prepare(this)
        } catch (t: Throwable) {
            Log.e(TAG, "VpnService.prepare failed", t)
            showError(getString(R.string.error_foreground, t.message.orEmpty()))
            return
        }
        if (prepare != null) {
            startActivityForResult(prepare, REQ_VPN)
            return
        }
        doStart()
    }

    private fun doStart() {
        errorMessage = null
        uiState = UiState.STARTING
        updateUi()
        cancelPolling()
        // Starting the service can fail — e.g. the system refuses the
        // foreground-service start from this state (ForegroundServiceStartNotAllowedException,
        // IllegalArgumentException on Android 12+). Show the error instead of
        // letting the exception escape and crash the app.
        try {
            ZapretVpnService.start(this)
        } catch (t: Throwable) {
            Log.e(TAG, "foreground service start failed", t)
            uiState = UiState.ERROR
            errorMessage = getString(R.string.error_foreground, t.message.orEmpty())
            updateUi()
            cancelPolling()
            Toast.makeText(this, errorMessage, Toast.LENGTH_SHORT).show()
            return
        }
        scheduleStatePoll()
    }

    private fun stopBypass() {
        errorMessage = null
        uiState = UiState.OFF
        updateUi()
        try {
            ZapretVpnService.stop(this)
        } catch (t: Throwable) {
            Log.e(TAG, "foreground service stop failed", t)
        }
        cancelPolling()
        statsText.text = getString(R.string.notify_stopped)
    }

    // ----------------------------------------------------------------------
    // State polling (simple, no foreground-service callbacks)
    // ----------------------------------------------------------------------

    private fun scheduleStatePoll() {
        cancelPolling()
        val poll = object : Runnable {
            var ticks = 0
            override fun run() {
                ticks++
                val running = Engine.isReady && Engine.running()
                if (running) {
                    if (uiState == UiState.STARTING) {
                        uiState = UiState.ON
                        updateUi()
                    }
                    statsText.text = currentStats()
                    statePoll = this
                    clock.postDelayed(this, 1000)
                } else {
                    if (uiState == UiState.STARTING && ticks >= POLL_TIMEOUT) {
                        uiState = UiState.ERROR
                        updateUi()
                        statsText.text = "—"
                        cancelPolling()
                        return
                    }
                    statePoll = this
                    clock.postDelayed(this, 500)
                }
            }
        }
        statePoll = poll
        clock.postDelayed(poll, 500)
    }

    private fun scheduleStatsPoll() {
        cancelPolling()
        val poll = object : Runnable {
            override fun run() {
                if (uiState == UiState.ON) {
                    statsText.text = currentStats()
                    statePoll = this
                    clock.postDelayed(this, 1500)
                } else {
                    cancelPolling()
                }
            }
        }
        statePoll = poll
        clock.postDelayed(poll, 1500)
    }

    private fun cancelPolling() {
        statePoll?.let { clock.removeCallbacks(it) }
        statePoll = null
    }

    private fun currentStats(): String = try {
        // The native stats call can return null on JVM-side errors; keep
        // the last good value rather than showing "—".
        val base = if (Engine.isReady && Engine.running()) Engine.stats() ?: lastStats else "—"
        // hev traffic counters (tx/rx pkts+bytes) for a quick look at what
        // actually flows through the tunnel.
        val hev = HevTunnel.stats()
        if (hev != null && hev.size >= 4 && (hev[0] > 0 || hev[1] > 0 || hev[2] > 0 || hev[3] > 0)) {
            "$base | hev ↑${hev[1]}B ←${hev[3]}B"
        } else {
            base
        }
    } catch (t: Throwable) {
        lastStats
    }.also { lastStats = it }

    /**
     * Writes every uncaught exception to cacheDir/crash.log so a crash that
     * the sandbox cannot reproduce (native crash, system exception, JVM-side
     * bug) is readable on the user's device via adb/files access. The process
     * is still killed afterwards so the system crash reporting still shows
     * up; this handler only adds the persisted log.
     */
    private fun installCrashLogging() {
        Thread.setDefaultUncaughtExceptionHandler(object : Thread.UncaughtExceptionHandler {
            override fun uncaughtException(thread: Thread, e: Throwable) {
                try {
                    val crashLog = File(cacheDir, CRASH_LOG_NAME)
                    crashLog.appendText(
                        "--- ${java.util.Date()} thread=${thread.name} ---\n" +
                            Log.getStackTraceString(e) + "\n"
                    )
                } catch (_: Throwable) {
                    // best-effort; logging must never throw
                }
                Log.e(TAG, "uncaught exception in ${thread.name}", e)
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        })
    }

    private fun showError(message: String) {
        errorMessage = message
        uiState = UiState.ERROR
        updateUi()
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun updateUi() {
        statusIconOn.visibility = if (uiState == UiState.ON) ImageView.VISIBLE else ImageView.GONE
        statusIconOff.visibility = if (uiState == UiState.ON) ImageView.GONE else ImageView.VISIBLE
        when (uiState) {
            UiState.OFF -> {
                statusTitle.text = getString(R.string.status_off_title)
                statusHint.text = ""
                toggleButton.text = getString(R.string.button_start)
            }
            UiState.STARTING -> {
                statusTitle.text = getString(R.string.status_starting_title)
                statusHint.text = getString(R.string.hint_vpn)
                toggleButton.text = getString(R.string.button_stop)
            }
            UiState.ON -> {
                statusTitle.text = getString(R.string.status_on_title)
                statusHint.text = getString(R.string.hint_test)
                toggleButton.text = getString(R.string.button_stop)
            }
            UiState.ERROR -> {
                statusTitle.text = getString(R.string.error_title)
                statusHint.text = errorMessage ?: getString(R.string.error_engine_start)
                toggleButton.text = getString(R.string.button_start)
            }
        }
        if (uiState != UiState.ON) {
            statsText.text = "—"
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                doStart()
            } else {
                showError(getString(R.string.not_allowed_hint))
            }
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val CRASH_LOG_NAME = "crash.log"
        private const val REQ_VPN = 1001
        private const val POLL_TIMEOUT = 10 // ~5 s of failed polls
    }
}
