package com.example.sensores

import android.content.Context
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.annotation.ColorRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.ViewModel
import com.example.sensores.databinding.ActivityMainBinding
import java.util.Locale
import kotlin.math.roundToInt

/** Estado que debe sobrevivir si el sistema recrea la Activity. */
class VaultViewModel : ViewModel() {
    val engine = SafeGameEngine()
    var angleDeg = 0.0
    var samplingPeriodUs = SensorManager.SENSOR_DELAY_GAME
    var xrayEnabled = false
    var telemetryOpen = false
}

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var sensors: SafeSensorController
    private lateinit var sound: SafeSoundEngine
    private lateinit var haptics: HapticFeedbackManager

    private val state: VaultViewModel by viewModels()
    private val engine: SafeGameEngine get() = state.engine
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    private val choreographer: Choreographer by lazy { Choreographer.getInstance() }
    private var lastFrameNanos = 0L
    private var nextTelemetryTextAt = 0L

    private var flashMessage: String? = null
    private var flashColor = 0
    private var flashUntil = 0L
    private var shownStatus: String? = null
    private var shownStatusColor = 0

    private val showVictoryRunnable = Runnable { showVictory() }
    private val resetHintRunnable = Runnable { binding.btnHint.setText(R.string.telemetry_hint_button) }

    /** Bucle del juego, sincronizado con el refresco de pantalla. */
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val dt = if (lastFrameNanos == 0L) 0f else (frameTimeNanos - lastFrameNanos) * 1e-9f
            lastFrameNanos = frameTimeNanos
            step(dt.coerceIn(0f, 0.1f))
            choreographer.postFrameCallback(this)
        }
    }

    private val closeTelemetryOnBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = setTelemetryOpen(open = false, animate = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val barColor = color(R.color.vault_background)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(barColor),
            navigationBarStyle = SystemBarStyle.dark(barColor),
        )
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = AudioManager.STREAM_MUSIC

        ViewCompat.setOnApplyWindowInsetsListener(binding.main) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        sensors = SafeSensorController(this)
        sensors.restoreAngle(state.angleDeg)
        applyDifficultyToSensors()
        haptics = HapticFeedbackManager(this)
        sound = SafeSoundEngine(this)
        sound.muted = prefs.getBoolean(KEY_MUTED, false)

        setupTopBar()
        setupBottomBar()
        setupTelemetry()
        setupSensorFallbacks()
        binding.btnNewVault.setOnClickListener { startNewGame() }
        onBackPressedDispatcher.addCallback(this, closeTelemetryOnBack)

        if (engine.phase == GamePhase.UNLOCKED) {
            binding.vaultView.showUnlockedImmediately()
            showVictory()
        }
    }

    override fun onResume() {
        super.onResume()
        sensors.start(state.samplingPeriodUs)
        sound.onResume()
        lastFrameNanos = 0L
        choreographer.postFrameCallback(frameCallback)
    }

    override fun onPause() {
        super.onPause()
        choreographer.removeFrameCallback(frameCallback)
        state.angleDeg = sensors.angleDeg
        sensors.stop()
        sound.onPause()
        haptics.cancel()
        if (binding.telemetryPanel.isVisible) updateTelemetryText(sensors.snapshot())
    }

    override fun onDestroy() {
        binding.root.removeCallbacks(showVictoryRunnable)
        binding.root.removeCallbacks(resetHintRunnable)
        sound.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ Bucle de juego

    private fun step(dt: Float) {
        val snapshot = sensors.snapshot()
        val events = engine.update(snapshot.dialNumber, snapshot.stabilityScore, snapshot.angularSpeed, dt)
        for (event in events) handle(event)
        binding.vaultView.render(snapshot, engine, dt)
        updateStatus(snapshot)
        if (state.telemetryOpen) updateTelemetry(snapshot)
    }

    private fun handle(event: GameEvent) {
        when (event) {
            is GameEvent.Tick -> {
                sound.play(SafeSoundEngine.Sfx.TICK)
                haptics.dialTick(event.distance)
            }
            GameEvent.EnteredHotZone -> sound.play(SafeSoundEngine.Sfx.HOT_CLICK)
            is GameEvent.PinSecured -> {
                sound.play(SafeSoundEngine.Sfx.CLUNK)
                binding.vaultView.pulsePinSecured()
                if (engine.phase != GamePhase.UNLOCKED) {
                    haptics.pinSecured()
                    flash(getString(R.string.status_pin_secured, event.index + 1), R.color.vault_green)
                }
            }
            is GameEvent.StabilityLost -> {
                sound.play(SafeSoundEngine.Sfx.FAIL)
                haptics.stabilityLost()
                binding.vaultView.flashFailure()
                flashUntil = 0L
            }
            is GameEvent.Unlocked -> {
                sound.play(SafeSoundEngine.Sfx.UNLOCK)
                haptics.unlocked()
                binding.vaultView.playUnlockAnimation()
                binding.root.postDelayed(showVictoryRunnable, VICTORY_DELAY_MS)
            }
        }
    }

    private fun updateStatus(snapshot: SensorSnapshot) {
        val phase = engine.phase
        val message: String
        val colorRes: Int
        when {
            phase == GamePhase.UNLOCKED -> {
                message = getString(R.string.status_unlocked)
                colorRes = R.color.vault_green
            }
            phase == GamePhase.PENALTY -> {
                message = engine.lastDroppedPin
                    ?.let { getString(R.string.status_penalty_drop, it + 1) }
                    ?: getString(R.string.status_penalty)
                colorRes = R.color.vault_red
            }
            engine.needsLeveling -> {
                message = getString(R.string.status_need_level)
                colorRes = R.color.vault_amber
            }
            phase == GamePhase.HOLDING -> {
                message = getString(R.string.status_holding, (engine.holdProgress * 100).toInt())
                colorRes = R.color.vault_green
            }
            flashMessage != null && SystemClock.uptimeMillis() < flashUntil -> {
                message = flashMessage.orEmpty()
                colorRes = flashColor
            }
            snapshot.stabilityScore < SafeGameEngine.STABILITY_THRESHOLD -> {
                message = getString(R.string.status_not_level)
                colorRes = R.color.vault_amber
            }
            engine.heat == Heat.HOT -> {
                message = getString(R.string.status_hot)
                colorRes = R.color.vault_red
            }
            engine.heat == Heat.WARM -> {
                message = getString(R.string.status_warm)
                colorRes = R.color.vault_amber
            }
            else -> {
                message = getString(R.string.status_idle)
                colorRes = R.color.vault_text_dim
            }
        }
        if (message != shownStatus || colorRes != shownStatusColor) {
            binding.lockIcon.setImageResource(
                if (phase == GamePhase.UNLOCKED) R.drawable.ic_lock_open else R.drawable.ic_lock_closed
            )
            shownStatus = message
            shownStatusColor = colorRes
            binding.statusText.text = message
            binding.statusText.setTextColor(color(colorRes))
        }
    }

    private fun flash(message: String, @ColorRes colorRes: Int) {
        flashMessage = message
        flashColor = colorRes
        flashUntil = SystemClock.uptimeMillis() + FLASH_MS
    }

    // ------------------------------------------------------------------ Acciones

    private fun startNewGame(
        difficulty: Difficulty = engine.difficulty,
        @StringRes message: Int = R.string.status_new_game,
    ) {
        binding.root.removeCallbacks(showVictoryRunnable)
        hideVictory()
        engine.newGame(difficulty)
        applyDifficultyToSensors()
        sensors.calibrateZero()
        binding.vaultView.onDialReset()
        binding.vaultView.resetVault(animate = true)
        resetHint()
        flash(getString(message), R.color.vault_cyan)
    }

    private fun calibrate() {
        sensors.calibrateZero()
        engine.onDialReset()
        binding.vaultView.onDialReset()
        haptics.calibrated()
        flash(getString(R.string.status_calibrated), R.color.vault_cyan)
    }

    private fun applyDifficultyToSensors() {
        sensors.maxTiltDeg = engine.difficulty.maxTiltDeg
        sensors.jerkLimit = engine.difficulty.jerkLimit
    }

    // ------------------------------------------------------------------ Configuración de la UI

    private fun setupTopBar() {
        binding.btnXray.isSelected = state.xrayEnabled
        binding.vaultView.setXRay(state.xrayEnabled, animate = false)
        binding.btnXray.setOnClickListener {
            state.xrayEnabled = !state.xrayEnabled
            it.isSelected = state.xrayEnabled
            binding.vaultView.setXRay(state.xrayEnabled, animate = true)
        }

        binding.btnTelemetry.setOnClickListener {
            setTelemetryOpen(open = !state.telemetryOpen, animate = true)
        }

        renderSoundButton()
        binding.btnSound.setOnClickListener {
            val muted = !sound.muted
            sound.muted = muted
            prefs.edit { putBoolean(KEY_MUTED, muted) }
            renderSoundButton()
        }
    }

    private fun renderSoundButton() {
        val muted = sound.muted
        binding.btnSound.setImageResource(if (muted) R.drawable.ic_sound_off else R.drawable.ic_sound_on)
        binding.btnSound.isSelected = !muted
        binding.btnSound.contentDescription =
            getString(if (muted) R.string.cd_sound_off else R.string.cd_sound_on)
    }

    private fun setupBottomBar() {
        // La marca inicial se pone antes de añadir el listener, para no reiniciar la partida.
        binding.difficultyGroup.check(
            if (engine.difficulty == Difficulty.EXPERT) R.id.btnExpert else R.id.btnNormal
        )
        binding.difficultyGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val selected = if (checkedId == R.id.btnExpert) Difficulty.EXPERT else Difficulty.NORMAL
            if (selected != engine.difficulty) {
                startNewGame(
                    difficulty = selected,
                    message = if (selected == Difficulty.EXPERT) {
                        R.string.status_mode_expert
                    } else {
                        R.string.status_mode_normal
                    },
                )
            }
        }
        binding.btnCalibrate.setOnClickListener { calibrate() }
        binding.btnNewCombination.setOnClickListener { startNewGame() }
    }

    private fun setupTelemetry() {
        binding.rateGroup.check(
            if (state.samplingPeriodUs == SensorManager.SENSOR_DELAY_UI) R.id.btnRateUi else R.id.btnRateGame
        )
        binding.rateGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val period = if (checkedId == R.id.btnRateUi) {
                SensorManager.SENSOR_DELAY_UI
            } else {
                SensorManager.SENSOR_DELAY_GAME
            }
            state.samplingPeriodUs = period
            sensors.setSamplingPeriod(period)
        }
        binding.btnCloseTelemetry.setOnClickListener { setTelemetryOpen(open = false, animate = true) }
        binding.btnHint.setOnClickListener {
            binding.btnHint.text = getString(R.string.telemetry_hint_value, formatCode(engine.combination))
            binding.root.removeCallbacks(resetHintRunnable)
            binding.root.postDelayed(resetHintRunnable, HINT_MS)
        }
        setTelemetryOpen(open = state.telemetryOpen, animate = false)
    }

    private fun resetHint() {
        binding.root.removeCallbacks(resetHintRunnable)
        binding.btnHint.setText(R.string.telemetry_hint_button)
    }

    private fun setupSensorFallbacks() {
        val warning = when {
            !sensors.hasGyroscope && !sensors.hasAccelerometer -> R.string.warning_no_sensors
            !sensors.hasGyroscope -> R.string.warning_no_gyro
            !sensors.hasAccelerometer -> R.string.warning_no_accel
            else -> null
        }
        binding.sensorWarning.isVisible = warning != null
        warning?.let { binding.sensorWarning.setText(it) }
        if (!sensors.hasGyroscope) {
            // El dial sigue al dedo, y el número bajo el puntero cambia en sentido contrario.
            binding.vaultView.onDragRotate = { delta -> sensors.addManualRotation(-delta) }
        }
    }

    // ------------------------------------------------------------------ Telemetría

    private fun setTelemetryOpen(open: Boolean, animate: Boolean) {
        state.telemetryOpen = open
        binding.btnTelemetry.isSelected = open
        closeTelemetryOnBack.isEnabled = open

        val panel = binding.telemetryPanel
        panel.animate().cancel()
        val offset = -16f * resources.displayMetrics.density
        if (open) {
            if (!panel.isVisible) binding.telemetryGraph.clear()
            panel.isVisible = true
            nextTelemetryTextAt = 0L
            if (animate) {
                panel.alpha = 0f
                panel.translationY = offset
                panel.animate().alpha(1f).translationY(0f).setDuration(220L).start()
            } else {
                panel.alpha = 1f
                panel.translationY = 0f
            }
        } else {
            resetHint()
            if (animate && panel.isVisible) {
                panel.animate().alpha(0f).translationY(offset).setDuration(180L)
                    .withEndAction { panel.visibility = View.GONE }
                    .start()
            } else {
                panel.visibility = View.GONE
            }
        }
    }

    private fun updateTelemetry(snapshot: SensorSnapshot) {
        binding.telemetryGraph.addSample(snapshot.gyroZ, snapshot.accelMagnitude)
        val now = SystemClock.uptimeMillis()
        if (now < nextTelemetryTextAt) return
        nextTelemetryTextAt = now + TELEMETRY_TEXT_MS
        updateTelemetryText(snapshot)
    }

    private fun updateTelemetryText(s: SensorSnapshot) {
        binding.sensorStateText.setText(
            if (s.isActive) R.string.telemetry_state_active else R.string.telemetry_state_paused
        )
        binding.sensorStateText.setTextColor(color(if (s.isActive) R.color.vault_green else R.color.vault_amber))

        fun fmt(pattern: String, vararg args: Any) = String.format(Locale.US, pattern, *args)
        val gyroRate = if (s.hasGyroscope) fmt("%5.1f Hz", s.gyroHz) else "   --   "
        val accelRate = if (s.hasAccelerometer) fmt("%5.1f Hz", s.accelHz) else "   --   "
        binding.telemetryText.text = buildString {
            appendLine("Tasa real   giro $gyroRate · acel $accelRate")
            appendLine("── GIROSCOPIO (Z) ─────────────")
            if (s.hasGyroscope) {
                appendLine(fmt("Velocidad    %+8.3f rad/s", s.gyroZ))
            } else {
                appendLine("Velocidad    no disponible")
            }
            appendLine(fmt("Ángulo       %+8.1f °", s.angleDeg))
            appendLine(fmt("Dial         %8.2f  →  %02d", s.dialPosition, s.dialNumber))
            appendLine("── ACELERÓMETRO ───────────────")
            if (s.hasAccelerometer) {
                appendLine(fmt("Crudo X      %+8.2f m/s²", s.accelX))
                appendLine(fmt("Crudo Y      %+8.2f m/s²", s.accelY))
                appendLine(fmt("Crudo Z      %+8.2f m/s²", s.accelZ))
                appendLine(fmt("Inclinación  %8.1f °     (pasa-bajos)", s.tiltDeg))
                appendLine(fmt("Temblor      %8.2f m/s²  (pasa-altos)", s.tremor))
                append(fmt("Estabilidad  %8.0f %%", s.stabilityScore * 100f))
            } else {
                append("no disponible")
            }
        }
    }

    // ------------------------------------------------------------------ Victoria

    private fun showVictory() {
        val result = engine.result ?: return
        if (engine.phase != GamePhase.UNLOCKED) return
        setTelemetryOpen(open = false, animate = false)

        binding.victoryCode.text = formatCode(result.code)
        binding.victoryTime.text = formatTime(result.timeSeconds)
        binding.victoryStability.text =
            String.format(Locale.US, "%d%%", (result.averageStability * 100f).roundToInt())
        binding.victoryMode.setText(
            if (result.difficulty == Difficulty.EXPERT) R.string.mode_expert else R.string.mode_normal
        )
        binding.victoryFailures.text = String.format(Locale.US, "%d", result.failures)

        val overlay = binding.victoryOverlay
        overlay.animate().cancel()
        overlay.alpha = 0f
        overlay.isVisible = true
        overlay.animate().alpha(1f).setDuration(350L).start()

        val card = binding.victoryCard
        card.animate().cancel()
        card.translationY = 48f * resources.displayMetrics.density
        card.animate().translationY(0f).setDuration(420L).start()
    }

    private fun hideVictory() {
        binding.victoryOverlay.animate().cancel()
        binding.victoryOverlay.visibility = View.GONE
    }

    // ------------------------------------------------------------------ Utilidades

    private fun formatCode(code: List<Int>): String =
        code.joinToString(" · ") { String.format(Locale.US, "%02d", it) }

    private fun formatTime(seconds: Float): String {
        val tenths = (seconds * 10f).roundToInt()
        return String.format(Locale.US, "%02d:%02d.%d", tenths / 600, tenths / 10 % 60, tenths % 10)
    }

    private fun color(@ColorRes id: Int): Int = ContextCompat.getColor(this, id)

    private companion object {
        const val PREFS_NAME = "vaultcracker"
        const val KEY_MUTED = "muted"
        const val FLASH_MS = 1800L
        const val HINT_MS = 4000L
        const val VICTORY_DELAY_MS = 1700L
        const val TELEMETRY_TEXT_MS = 100L
    }
}
