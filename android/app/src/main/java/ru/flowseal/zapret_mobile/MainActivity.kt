package ru.flowseal.zapret_mobile

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import ru.flowseal.zapret_mobile.StatusRingView.Style

class MainActivity : AppCompatActivity() {

    private enum class UiState { OFF, STARTING, ON, STOPPING, ERROR }

    private enum class Strategy(val id: Int, val labelRes: Int, val descRes: Int) {
        GENERAL(Engine.STRATEGY_GENERAL, R.string.strategy_general, R.string.strategy_general_desc),
        ALT(Engine.STRATEGY_ALT, R.string.strategy_alt, R.string.strategy_alt_desc),
        FAKE(Engine.STRATEGY_FAKE, R.string.strategy_fake, R.string.strategy_fake_desc)
    }

    private lateinit var ringArea: android.view.FrameLayout
    private lateinit var statusRing: StatusRingView
    private lateinit var statusText: TextView
    private lateinit var statusHint: TextView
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

        ringArea = findViewById(R.id.ringArea)
        statusRing = findViewById(R.id.statusRing)
        statusText = findViewById(R.id.statusText)
        statusHint = findViewById(R.id.statusHint)
        strategySpinner = findViewById(R.id.strategySpinner)
        strategyDesc = findViewById(R.id.strategyDesc)
        statsText = findViewById(R.id.statsText)

        val savedStrategy = prefs.getInt("strategy", 0)
        strategy = when (savedStrategy) {
            Engine.STRATEGY_ALT -> Strategy.ALT
            Engine.STRATEGY_FAKE -> Strategy.FAKE
            else -> Strategy.GENERAL
        }

        configurationSpinner()
        updateStrategyDescription()
        updateUi()

        ringArea.setOnClickListener { onToggleClick() }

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
        // Re-sync with whatever the service is doing right now.
        if (Engine.isReady && Engine.running()) {
            if (uiState != UiState.ON) {
                uiState = UiState.ON
                updateUi()
            }
            statsText.text = currentStats()
            scheduleStatsPoll()
        }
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
            UiState.STARTING, UiState.STOPPING -> return
            UiState.ON -> stopBypass()
            else -> startBypass()
        }
    }

    private fun startBypass() {
        if (!Engine.isReady) {
            showError(getString(R.string.error_load, Engine.loadError.orEmpty()))
            return
        }
        val prepare = VpnService.prepare(this)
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
        ZapretVpnService.start(this)
        scheduleStatePoll()
    }

    private fun stopBypass() {
        errorMessage = null
        uiState = UiState.STOPPING
        updateUi()
        ZapretVpnService.stop(this)
        cancelPolling()
        scheduleStatePoll(stopping = true)
    }

    // ----------------------------------------------------------------------
    // State polling (simple, no foreground-service callbacks)
    // ----------------------------------------------------------------------

    private fun scheduleStatePoll(stopping: Boolean = false) {
        cancelPolling()
        val poll = object : Runnable {
            var ticks = 0
            override fun run() {
                ticks++
                val running = Engine.isReady && Engine.running()
                when {
                    stopping -> {
                        if (!running) {
                            uiState = UiState.OFF
                            updateUi()
                            cancelPolling()
                            return
                        }
                        if (ticks >= STOP_TIMEOUT) {
                            uiState = UiState.OFF
                            updateUi()
                            cancelPolling()
                            return
                        }
                    }
                    uiState == UiState.STARTING -> {
                        if (running) {
                            uiState = UiState.ON
                            updateUi()
                            statsText.text = currentStats()
                            cancelPolling()
                            // Keep stats flowing while ON — re-arm a slower poll.
                            scheduleStatsPoll()
                            return
                        }
                        if (ticks >= POLL_TIMEOUT) {
                            uiState = UiState.ERROR
                            updateUi()
                            statsText.text = "—"
                            cancelPolling()
                            return
                        }
                    }
                }
                statePoll = this
                clock.postDelayed(this, 500)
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
        if (Engine.isReady && Engine.running()) Engine.stats() else "—"
    } catch (t: Throwable) {
        lastStats
    }.also { lastStats = it }

    private fun showError(message: String) {
        errorMessage = message
        uiState = UiState.ERROR
        updateUi()
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun updateUi() {
        statusRing.style = when (uiState) {
            UiState.STARTING, UiState.STOPPING -> Style.CONNECTING
            UiState.ON -> Style.ON
            else -> Style.OFF
        }

        val (centerText, hint) = when (uiState) {
            UiState.OFF -> getString(R.string.status_text_off) to getString(R.string.hint_vpn)
            UiState.STARTING -> getString(R.string.status_text_starting) to getString(R.string.hint_vpn)
            UiState.ON -> getString(R.string.status_text_on) to getString(R.string.hint_test)
            UiState.STOPPING -> getString(R.string.status_text_stopping) to getString(R.string.hint_vpn)
            UiState.ERROR -> getString(R.string.status_text_error) to (errorMessage ?: getString(R.string.error_engine_start))
        }

        statusText.text = centerText
        statusHint.text = hint

        // Strategy is editable only when the bypass is not live.
        strategySpinner.isEnabled = uiState != UiState.ON && uiState != UiState.STARTING && uiState != UiState.STOPPING
        strategySpinner.alpha = if (strategySpinner.isEnabled) 1f else 0.55f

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
        private const val REQ_VPN = 1001
        private const val POLL_TIMEOUT = 10 // ~5 s of failed polls
        private const val STOP_TIMEOUT = 12 // ~6 s of failed stop polls
    }
}
