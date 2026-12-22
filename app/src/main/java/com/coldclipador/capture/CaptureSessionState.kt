package com.coldclipador.capture

/**
 * Single-owner capture lifecycle. UI/configuration code should call
 * requireConfigurable() before accepting any setting changes.
 */
class CaptureSessionState {
    enum class Mode { CLIP_BUFFER, MANUAL }
    enum class State { IDLE, PREPARING, BUFFERING, MANUAL_RECORDING, MANUAL_PAUSED, STOPPING }

    private val lock = Any()
    private var currentState = State.IDLE
    private var currentMode: Mode? = null

    fun state(): State = synchronized(lock) { currentState }
    fun mode(): Mode? = synchronized(lock) { currentMode }

    fun requireConfigurable() = synchronized(lock) {
        check(currentState == State.IDLE) {
            "Pare a captura e remova a bolinha antes de alterar as configurações."
        }
    }

    fun begin(mode: Mode) = synchronized(lock) {
        check(currentState == State.IDLE) { "Já existe uma sessão de captura ativa." }
        currentMode = mode
        currentState = State.PREPARING
    }

    fun markReady() = synchronized(lock) {
        check(currentState == State.PREPARING)
        currentState = when (currentMode) {
            Mode.CLIP_BUFFER -> State.BUFFERING
            Mode.MANUAL -> State.MANUAL_RECORDING
            null -> error("Modo de captura não definido")
        }
    }

    fun pauseManual() = synchronized(lock) {
        check(currentMode == Mode.MANUAL && currentState == State.MANUAL_RECORDING)
        currentState = State.MANUAL_PAUSED
    }

    fun resumeManual() = synchronized(lock) {
        check(currentMode == Mode.MANUAL && currentState == State.MANUAL_PAUSED)
        currentState = State.MANUAL_RECORDING
    }

    fun stop() = synchronized(lock) {
        check(currentState != State.IDLE && currentState != State.STOPPING)
        currentState = State.STOPPING
    }

    /** Call only after encoders, projection, audio, and overlay are released. */
    fun finishStop() = synchronized(lock) {
        check(currentState == State.STOPPING)
        currentMode = null
        currentState = State.IDLE
    }
}
