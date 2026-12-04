package org.staacks.alpharemote.service

import android.Manifest
import android.annotation.SuppressLint
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ActivityCompat
import org.staacks.alpharemote.MainActivity
import org.staacks.alpharemote.R
import org.staacks.alpharemote.SettingsStore
import org.staacks.alpharemote.camera.ButtonCode
import org.staacks.alpharemote.camera.CAButton
import org.staacks.alpharemote.camera.CACountdown
import org.staacks.alpharemote.camera.CAJog
import org.staacks.alpharemote.camera.CAWaitFor
import org.staacks.alpharemote.camera.CameraAction
import org.staacks.alpharemote.camera.CameraActionStep
import org.staacks.alpharemote.camera.CameraBLE
import org.staacks.alpharemote.camera.CameraStateIdentified
import org.staacks.alpharemote.camera.CameraStateReady
import org.staacks.alpharemote.camera.WaitTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.staacks.alpharemote.camera.CameraActionPreset
import org.staacks.alpharemote.camera.JogCode
import org.staacks.alpharemote.ui.settings.CompanionDeviceHelper
import java.io.Serializable
import java.util.LinkedList
import java.util.Timer
import java.util.TimerTask
import kotlin.concurrent.schedule
import kotlin.math.max
import kotlin.math.roundToLong


class AlphaRemoteService : CompanionDeviceService() {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + job)

    private var timer: TimerTask? = null
    private var countdownRunning = false
    private var unacknowledgedWrites = 0   //Button/jog writes of the current sequence not yet acknowledged by the camera
    private var writeGeneration = 0        //Incremented on cancellation to ignore acknowledgements of old sequences
    private var expectedExposureCount = 0  //Exposure count the camera reaches with the last shutter press, see checkWaitAction
    private var exposureTimeout: TimerTask? = null
    private var notificationUI: NotificationUI? = null

    private lateinit var pendingActionsWakeLock: PowerManager.WakeLock

    companion object {

        private var cameraBLE: CameraBLE? = null
        private var deviceAppearedCount = 0

        private val _serviceState = MutableStateFlow<ServiceState>(ServiceStateGone())
        val serviceState: StateFlow<ServiceState> = _serviceState.asStateFlow()

        fun disconnect() {
            cameraBLE?.disconnectFromDevice()
        }

        fun sendCameraAction(context: Context, cameraAction: CameraAction, down: Boolean = true, up: Boolean = true) {
            if (serviceState.value !is ServiceRunning)
                return
            val intent = Intent(context, AlphaRemoteService::class.java).apply {
                action = BUTTON_INTENT_ACTION
                putExtra(BUTTON_INTENT_CAMERA_ACTION_EXTRA, cameraAction as Serializable)
                putExtra(BUTTON_INTENT_CAMERA_ACTION_DOWN_EXTRA, down)
                putExtra(BUTTON_INTENT_CAMERA_ACTION_UP_EXTRA, up)
            }
            context.startService(intent)
        }

        const val BUTTON_INTENT_ACTION = "NOTIFICATION_BUTTON"
        const val BUTTON_INTENT_CAMERA_ACTION_EXTRA = "camera_action"
        const val BUTTON_INTENT_CAMERA_ACTION_DOWN_EXTRA = "down"
        const val BUTTON_INTENT_CAMERA_ACTION_UP_EXTRA = "up"

        const val ADVANCED_SEQUENCE_INTENT_ACTION = "ADVANCED_SEQUENCE"
        const val ADVANCED_SEQUENCE_INTENT_BULB_DURATION_EXTRA = "duration"
        const val ADVANCED_SEQUENCE_INTENT_INTERVAL_DURATION_EXTRA = "interval"
        const val ADVANCED_SEQUENCE_INTENT_INTERVAL_COUNT_EXTRA = "count"
        const val ADVANCED_SEQUENCE_INTENT_FOCUS_BRACKETING_AMOUNT_EXTRA = "focus_step"
        const val ADVANCED_SEQUENCE_INTENT_FOCUS_BRACKETING_PULSES_EXTRA = "focus_pulses"

        private const val FOCUS_PULSE_REST = 0.1f

        private const val EXPOSURE_START_TIMEOUT = 5000L

        private var pendingActionSteps = LinkedList<CameraActionStep>()
        var broadcastControl = false
    }

    override fun onCreate() {
        super.onCreate()
        pendingActionsWakeLock = (getSystemService(POWER_SERVICE) as PowerManager).run {
            newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AlphaRemoteService::PendingActionsWakeLock")
        }
    }

    override fun onDeviceAppeared(address: String) {
        Log.d(MainActivity.TAG, "Device appeared: $address")
        try {
            super.onDeviceAppeared(address) //This is abstract on Android 12
        } catch (_: AbstractMethodError) {}

        if (ActivityCompat.checkSelfPermission(applicationContext, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            Log.w(MainActivity.TAG, "Missing Bluetooth permission. Launching activity instead.")
            val intent = Intent(applicationContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.NAVIGATE_TO_INTENT_EXTRA, R.id.navigation_settings)
            }
            startActivity(intent)
            stopSelf()
            return
        }

        val settingsStore = SettingsStore(application)
        notificationUI = notificationUI ?: (NotificationUI(applicationContext).also { notificationUI ->
            scope.launch {
                settingsStore.customButtonSettings.stateIn(
                    scope = this,
                    started = SharingStarted.WhileSubscribed(5000),
                    initialValue = SettingsStore.CustomButtonSettings(null, 1.0f)
                ).collectLatest {
                    notificationUI.updateCustomButtons(it.customButtonList, it.scale)
                }
            }
            scope.launch {
                settingsStore.permissions.collectLatest {
                    if (it.notification) //Refresh notification if notification permission has been granted after it was not granted previously
                        notificationUI.updateNotification()
                    broadcastControl = it.broadcastControl
                }
            }
        })

        if (cameraBLE == null) {
            cancelPendingActionSteps()
            deviceAppearedCount = 1
            cameraBLE = CameraBLE(scope, application, address, ::onConnect, ::onDisconnect).apply {
                scope.launch {
                    cameraState.collect {
                        when (it) {
                            is CameraStateReady -> checkWaitAction(it)
                            is CameraStateIdentified -> settingsStore.setCameraId(it.name, it.address)
                            else -> cancelPendingActionSteps()
                        }
                    }
                }
                scope.launch {
                    cameraState.collectLatest { cameraState ->
                        _serviceState.update {
                            (it as? ServiceRunning)?.copy(cameraState = cameraState) ?: ServiceRunning(cameraState, null, null)
                        }
                        notificationUI?.onCameraStateUpdate(cameraState)
                    }
                }
            }
        } else {
            Log.w(MainActivity.TAG, "onDeviceAppeared ignored as cameraBLE has already been instantiated.")
            deviceAppearedCount++
            return
        }
    }

    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        super.onDeviceAppeared(associationInfo)
        Log.d(MainActivity.TAG, "API33 onDeviceAppeared: $associationInfo")
    }

    override fun onDeviceDisappeared(address: String) {
        Log.d(MainActivity.TAG, "Device disappeared: $address")
        try {
            super.onDeviceDisappeared(address) //This is abstract on Android 12
        } catch (_: AbstractMethodError) {}
        deviceAppearedCount--

        if (deviceAppearedCount == 0) {
            cameraBLE?.disconnectFromDevice()
            cameraBLE = null
            if (pendingActionsWakeLock.isHeld) {
                pendingActionsWakeLock.release()
            }
            job.cancelChildren()
            stopSelf()
        }
    }

    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        super.onDeviceDisappeared(associationInfo)
        Log.d(MainActivity.TAG, "API33 onDeviceDisappeared: $associationInfo")
    }

    private fun onConnect() {
        Log.d(MainActivity.TAG, "onConnect")
        notificationUI?.let {
            startForeground(
                it.notificationId,
                it.start(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
            )
        }
    }

    private fun onDisconnect() {
        Log.d(MainActivity.TAG, "onDisconnect")
        _serviceState.value = ServiceStateGone()
        cancelPendingActionSteps()
        stopForeground(STOP_FOREGROUND_REMOVE)
        notificationUI?.stop()
        cameraBLE = null
    }

    private fun executeCameraAction(cameraAction: CameraAction, down: Boolean, up: Boolean) {
        var translatedUp = up
        var translatedDown = down

        // Translate toggle release to down or up depending on button state
        if (cameraAction.toggle) {
            translatedDown = false // Toggle only acts on button release. Do not pass through down events
            if (translatedUp) {
                ((serviceState.value as? ServiceRunning)?.cameraState as? CameraStateReady)?.let { cameraState ->
                    translatedUp = cameraAction.preset.template.referenceButton in cameraState.pressedButtons
                    translatedDown = !translatedUp
                }
            }
        }

        if (translatedDown && translatedUp) //Simple click, i.e. button in notification area
            startCameraAction(cameraAction.getClickStepList(this))
        else if (translatedDown) //Button released
            startCameraAction(cameraAction.getPressStepList(this))
        else if (translatedUp) //Button pressed
            startCameraAction(cameraAction.getReleaseStepList())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(MainActivity.TAG, "onStartCommand: $intent")
        when (intent?.action) {
            BUTTON_INTENT_ACTION -> {
                val cameraAction = intent.getSerializableExtra(BUTTON_INTENT_CAMERA_ACTION_EXTRA) as CameraAction
                val down = intent.getBooleanExtra(BUTTON_INTENT_CAMERA_ACTION_DOWN_EXTRA, true)
                val up = intent.getBooleanExtra(BUTTON_INTENT_CAMERA_ACTION_UP_EXTRA, true)

                executeCameraAction(cameraAction, down, up)
            }
            ADVANCED_SEQUENCE_INTENT_ACTION -> {
                val bulbDuration = intent.getSerializableExtra(ADVANCED_SEQUENCE_INTENT_BULB_DURATION_EXTRA) as Float
                val intervalDuration = intent.getSerializableExtra(ADVANCED_SEQUENCE_INTENT_INTERVAL_DURATION_EXTRA) as Float
                val intervalCount = intent.getSerializableExtra(ADVANCED_SEQUENCE_INTENT_INTERVAL_COUNT_EXTRA) as Int
                val focusBracketingAmount = intent.getSerializableExtra(ADVANCED_SEQUENCE_INTENT_FOCUS_BRACKETING_AMOUNT_EXTRA) as Float
                val focusBracketingPulses = intent.getIntExtra(ADVANCED_SEQUENCE_INTENT_FOCUS_BRACKETING_PULSES_EXTRA, 0)

                val stepSequencePrepare: MutableList<CameraActionStep> = mutableListOf()
                stepSequencePrepare += CAButton(pressed = true, ButtonCode.SHUTTER_HALF)
                if (intervalDuration > 0) {
                    stepSequencePrepare += CACountdown(getString(R.string.camera_advanced_interval_timer_label), intervalDuration)
                }

                val stepSequenceTrigger: MutableList<CameraActionStep> = mutableListOf()
                stepSequenceTrigger += CAButton(pressed = true, ButtonCode.SHUTTER_FULL, isSequenceTrigger = true)
                if (bulbDuration > 0) {
                    stepSequenceTrigger += CAWaitFor(WaitTarget.SHUTTER)
                }
                stepSequenceTrigger += CAButton(pressed = false, ButtonCode.SHUTTER_FULL)
                stepSequenceTrigger += CAButton(pressed = false, ButtonCode.SHUTTER_HALF)
                if (bulbDuration > 0) {
                    stepSequenceTrigger += listOf(
                        CACountdown(getString(R.string.camera_advanced_bulb_timer_label), bulbDuration),
                        CAButton(pressed = true, ButtonCode.SHUTTER_HALF),
                        CAButton(pressed = true, ButtonCode.SHUTTER_FULL),
                        CAButton(pressed = false, ButtonCode.SHUTTER_FULL),
                        CAButton(pressed = false, ButtonCode.SHUTTER_HALF),
                    )
                }

                val focusSequenceStart = listOf(
                    CAWaitFor(WaitTarget.SHUTTER, true), //Wait for the exposure to finish
                    CAButton(pressed = true, ButtonCode.SHUTTER_HALF), //Dismiss immediate preview by half pressing shutter
                    CAButton(pressed = false, ButtonCode.SHUTTER_HALF),
                )
                val focusSequence = if (focusBracketingPulses > 0) {
                    //Alternative strategy: A number of short pulses, each as short as the BLE round trip allows
                    focusSequenceStart + List(focusBracketingPulses) {
                        listOf(
                            CAJog(true, JogCode.FOCUS_FAR.maxStep, JogCode.FOCUS_FAR),
                            CAJog(false, JogCode.FOCUS_FAR.maxStep, JogCode.FOCUS_FAR)
                        )
                    }.flatten() + listOf(
                        //Short rest before the next picture. measuresHold makes it start once all pulses have been acknowledged
                        CACountdown(getString(R.string.camera_advanced_focus_bracketing_timer_label), FOCUS_PULSE_REST, measuresHold = true)
                    )
                } else if (focusBracketingAmount > 0) {
                    focusSequenceStart + listOf(
                        CAJog(true, JogCode.FOCUS_FAR.maxStep, JogCode.FOCUS_FAR),
                        CACountdown(getString(R.string.camera_advanced_focus_bracketing_timer_label), focusBracketingAmount, measuresHold = true),
                        CAJog(false, JogCode.FOCUS_FAR.maxStep, JogCode.FOCUS_FAR)
                    )
                } else listOf()

                startCameraAction(
                    stepSequencePrepare + stepSequenceTrigger
                            + List(max(intervalCount-1, 0)) {stepSequencePrepare + focusSequence + stepSequenceTrigger}.flatten()
                )
            }
        }

        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        scope.launch {
            SettingsStore(application).getCustomButtonList().let { customButtonList ->
                SettingsStore(application).getNotificationButtonSize()?.let { notificationButtonSize ->
                    notificationUI?.updateCustomButtons(customButtonList, notificationButtonSize)
                }
            }
        }
    }

    @Synchronized
    fun cancelPendingActionSteps(): Boolean {
        var pendingStepsCancelled = false
        timer?.cancel()
        countdownRunning = false
        unacknowledgedWrites = 0
        writeGeneration++
        expectedExposureCount = 0
        exposureTimeout?.cancel()
        exposureTimeout = null
        if (pendingActionSteps.isNotEmpty()) {
            pendingActionSteps.clear()
            // Commands of the cancelled sequence that are still waiting in the BLE queue (like
            // the remaining focus pulses of a step) would otherwise delay the cancellation. Any
            // release dropped here is replaced by the releases below.
            cameraBLE?.dropPendingWrites()
            for (button in ButtonCode.entries) {
                cameraBLE?.executeCameraActionStep(CAButton(false, button))
            }
            for (jog in JogCode.entries) {
                cameraBLE?.executeCameraActionStep(CAJog(false, -1, jog))
            }
            pendingStepsCancelled = true
            updatePendingActionStatistics()
        }
        _serviceState.update {
            (it as? ServiceRunning)?.copy(countdown = null, countdownLabel = null) ?: it
        }
        notificationUI?.hideCountdown()
        if (pendingActionsWakeLock.isHeld) {
            pendingActionsWakeLock.release()
        }
        return pendingStepsCancelled
    }

    private fun isLongRunningSequence(steps: List<CameraActionStep>): Boolean {
        for (step in steps) {
            when (step) {
                is CACountdown -> return true
                is CAWaitFor -> return true
                else -> {}
            }
        }
        return false
    }

    @Synchronized
    @SuppressLint("WakelockTimeout")
    fun startCameraAction(steps: List<CameraActionStep>) {
        if (cancelPendingActionSteps() && isLongRunningSequence(steps))
            return //If this is more than a simple button press and there were pending action, this button press is only used as a cancellation of the previous sequence
        pendingActionSteps.addAll(steps)
        if (!pendingActionsWakeLock.isHeld) {
            pendingActionsWakeLock.acquire()
        }
        executeNextCameraActionStep()
    }

    @Synchronized
    fun updatePendingActionStatistics() {
        var pendingTriggerCount = 0
        for (actionStep in pendingActionSteps) {
            if (actionStep is CAButton && actionStep.isSequenceTrigger)
                pendingTriggerCount++
        }
        if (pendingActionSteps.isEmpty() && pendingActionsWakeLock.isHeld) {
            pendingActionsWakeLock.release()
        }
        _serviceState.update {
            (it as? ServiceRunning)?.copy(pendingTriggerCount = pendingTriggerCount) ?: it
        }
    }

    @Synchronized
    fun onCameraActionStepWritten(generation: Int) {
        if (generation != writeGeneration)
            return //Belongs to a cancelled sequence
        unacknowledgedWrites--
        if (unacknowledgedWrites > 0)
            return
        when (pendingActionSteps.peek()) {
            is CACountdown -> if (!countdownRunning) executeNextCameraActionStep() //Countdown was waiting for these writes
            is CAWaitFor -> currentCameraState()?.let { checkWaitAction(it) }
            else -> {}
        }
    }

    private fun currentCameraState(): CameraStateReady? = cameraBLE?.cameraState?.value as? CameraStateReady

    @Synchronized
    fun executeNextCameraActionStep() {
        updatePendingActionStatistics()
        while ((pendingActionSteps.peek() is CAButton || pendingActionSteps.peek() is CAJog)) {
            pendingActionSteps.poll()?.let {
                updatePendingActionStatistics()
                if (it is CAButton && it.button == ButtonCode.SHUTTER_FULL && it.pressed) {
                    // A press while the shutter is open (closing a bulb exposure) does not start a new exposure
                    currentCameraState()?.let { state ->
                        if (!state.shutter.state)
                            expectedExposureCount = state.exposureCount + 1
                    }
                }
                val generation = writeGeneration
                if (cameraBLE?.executeCameraActionStep(it) { onCameraActionStepWritten(generation) } == true)
                    unacknowledgedWrites++
            }
        }
        // Countdowns that measure how long a button or jog is held only start once the camera
        // has received all previous events. Otherwise BLE latency (one or more connection
        // intervals per write) is subtracted from the hold time, which makes short focus steps
        // erratic. Other countdowns (interval, bulb) keep their timing relative to the sequence.
        if ((pendingActionSteps.peek() as? CACountdown)?.measuresHold == true && unacknowledgedWrites > 0)
            return
        (pendingActionSteps.peek() as? CACountdown)?.let { step ->
            val time = (step.duration * 1000).roundToLong()
            timer?.cancel()
            countdownRunning = true
            timer = Timer().schedule(time) {
                countdownActionComplete()
            }
            val targetTime = SystemClock.elapsedRealtime() + time
            _serviceState.update {
                (it as? ServiceRunning)?.copy(countdown = targetTime, countdownLabel = step.label) ?: it
            }
            notificationUI?.showCountdown(targetTime, step.label)
            return
        }
        currentCameraState()?.let { checkWaitAction(it) }
    }

    @Synchronized
    fun countdownActionComplete() {
        countdownRunning = false
        _serviceState.update {
            (it as? ServiceRunning)?.copy(countdown = null, countdownLabel = null) ?: it
        }
        notificationUI?.hideCountdown()
        val nextAction = pendingActionSteps.peek()
        if (nextAction is CACountdown) {
            pendingActionSteps.removeFirst()
            executeNextCameraActionStep()
        }
    }

    @Synchronized
    fun checkWaitAction(state: CameraStateReady) {
        val nextAction = pendingActionSteps.peek() as? CAWaitFor ?: return
        // The state is only meaningful once the camera has received all previous commands.
        // Otherwise, for example, a wait for the end of an exposure would pass immediately
        // while the shutter press is still in the BLE queue.
        if (unacknowledgedWrites > 0)
            return
        val satisfied = when (nextAction.target) {
            WaitTarget.FOCUS -> state.focus.state != nextAction.invert
            WaitTarget.SHUTTER -> if (expectedExposureCount == 0) {
                state.shutter.state != nextAction.invert
            } else {
                // A shutter wait refers to the exposure of the last shutter press. Exposure
                // starts are counted, as short exposures can start and end between two checks.
                val started = state.exposureCount >= expectedExposureCount
                if (!started)
                    startExposureTimeout()
                started && (!nextAction.invert || !state.shutter.state)
            }
            WaitTarget.RECORDING -> state.recording.state != nextAction.invert
        }
        if (satisfied) {
            exposureTimeout?.cancel()
            exposureTimeout = null
            pendingActionSteps.removeFirst()
            executeNextCameraActionStep()
        }
    }

    private fun startExposureTimeout() {
        if (exposureTimeout != null)
            return
        val generation = writeGeneration
        exposureTimeout = Timer().schedule(EXPOSURE_START_TIMEOUT) {
            synchronized(this@AlphaRemoteService) {
                if (generation != writeGeneration || exposureTimeout == null)
                    return@schedule
                exposureTimeout = null
                // The camera did not start an exposure (for example because it was busy). Do not
                // block the sequence forever, but continue as if this shutter press was lost.
                Log.w(MainActivity.TAG, "No exposure reported after shutter press, continuing.")
                currentCameraState()?.let {
                    expectedExposureCount = it.exposureCount
                    checkWaitAction(it)
                }
            }
        }
    }

}