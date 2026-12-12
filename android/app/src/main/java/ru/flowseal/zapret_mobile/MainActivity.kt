package ru.flowseal.zapret_mobile

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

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

        // Persist strategy selection.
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
        // Keep stats fresh while the activity is in the foreground.
        refreshStatsIfOn()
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
            UiState.ON, UiState.STARTING -> stopBypass()
            else -> startBypass()
        }
    }

    private fun startBypass() {
        val prepare = VpnService.prepare(this)
        if (prepare != null) {
            startActivityForResult(prepare, REQ_VPN)
            return
        }
        doStart()
    }

    private fun doStart() {
        uiState = UiState.STARTING
        updateUi()
        ZapretVpnService.start(this)
        scheduleStatePoll()
    }

    private fun stopBypass() {
        uiState = UiState.OFF
        updateUi()
        ZapretVpnService.stop(this)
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
                if (Engine.running()) {
                    if (uiState == UiState.STARTING) {
                        uiState = UiState.ON
                        updateUi()
                    }
                    statsText.text = Engine.stats()
                    statePoll = this
                    clock.postDelayed(this, 1000)
                } else {
                    if (uiState == UiState.STARTING && ticks >= POLL_TIMEOUT) {
                        uiState = UiState.ERROR
                        updateUi()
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

    private fun cancelPolling() {
        statePoll?.let { clock.removeCallbacks(it) }
        statePoll = null
    }

    private fun refreshStatsIfOn() {
        if (uiState != UiState.ON) return
        statsText.text = Engine.stats()
    }

    private fun updateUi() {
        statusIconOn.visibility = if (uiState == UiState.ON) ImageView.VISIBLE else ImageView.GONE
        statusIconOff.visibility = if (uiState == UiState.ON) ImageView.GONE else ImageView.VISIBLE
        when (uiState) {
            UiState.OFF -> {
                statusTitle.text = getString(R.string.status_off_title)
                statusHint.text = getString(R.string.hint_vpn)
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
                statusHint.text = getString(R.string.error_engine_start)
                toggleButton.text = getString(R.string.button_start)
            }
        }
        refreshStatsIfOn()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                doStart()
            } else {
                statusHint.text = getString(R.string.not_allowed_hint)
                Toast.makeText(this, R.string.not_allowed_hint, Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        private const val REQ_VPN = 1001
        private const val POLL_TIMEOUT = 10 // ~5 s of failed polls

        private const val TAG_STRATEGY = "strategy"
    }
}
