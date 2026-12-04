// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

/**
 * IPC message definitions and data keys for communication between
 * the main IME process and VoiceInputService.
 */
object VoiceIpcProtocol {
    // Client -> Service Commands
    const val CMD_REGISTER_CLIENT = 1
    const val CMD_UNREGISTER_CLIENT = 2
    const val CMD_START_RECORDING = 3
    const val CMD_PAUSE_RECORDING = 4
    const val CMD_RESUME_RECORDING = 5
    const val CMD_STOP_RECORDING = 6
    const val CMD_SET_GAIN = 7
    const val CMD_FORCE_RELEASE = 8
    const val CMD_TRIM_MEMORY = 9

    // Service -> Client Events
    const val EVENT_STATE_CHANGED = 101
    const val EVENT_RMS_UPDATE = 102
    const val EVENT_SPEECH_ACTIVITY = 103
    const val EVENT_ERROR = 104
    const val EVENT_TRANSCRIPTION_PREVIEW = 105
    const val EVENT_FINAL_TRANSCRIPTION = 106
    const val EVENT_FINALIZATION_COMPLETE = 107

    // Bundle Data Keys
    const val KEY_RMS = "key_rms"
    const val KEY_ERROR_MESSAGE = "key_error_message"
    const val KEY_TRANSCRIPTION_TEXT = "key_transcription_text"
    const val KEY_FINAL_TEXT = "key_final_text"

    // Service States
    enum class ServiceState {
        IDLE,
        RECORDING,
        PAUSED,
        ERROR
    }

    // Main <-> :voice Worker Service Commands
    const val WORKER_CMD_REGISTER = 201
    const val WORKER_CMD_PREWARM = 202
    const val WORKER_CMD_TRANSCRIBE = 203
    const val WORKER_CMD_UNLOAD = 204

    // :voice Worker Service -> Main Events
    const val WORKER_EVENT_PREWARM_RESULT = 301
    const val WORKER_EVENT_TRANSCRIBE_RESULT = 302
    const val WORKER_EVENT_LOG = 303

    // Worker Bundle Data Keys
    const val KEY_REQUEST_ID = "key_request_id"
    const val KEY_GENERATION = "key_generation"
    const val KEY_IS_FINAL = "key_is_final"
    const val KEY_MODEL_PATH = "key_model_path"
    const val KEY_NUM_THREADS = "key_num_threads"
    const val KEY_USE_BEAM_SEARCH = "key_use_beam_search"
    const val KEY_INITIAL_PROMPT = "key_initial_prompt"
    const val KEY_SUPPRESS_ANNOTATIONS = "key_suppress_annotations"
    const val KEY_SAMPLE_COUNT = "key_sample_count"
    const val KEY_TRANSPORT_MODE = "key_transport_mode"
    const val KEY_SHARED_MEMORY = "key_shared_memory"
    const val KEY_PIPE_FD = "key_pipe_fd"
    const val KEY_RAW_TEXT = "key_raw_text"
    const val KEY_ELAPSED_MS = "key_elapsed_ms"
    const val KEY_RTF = "key_rtf"
    const val KEY_SUCCESS = "key_success"
    const val KEY_NATIVE_AVAILABLE = "key_native_available"
    const val KEY_MODEL_NAME = "key_model_name"
    const val KEY_LOG_LEVEL = "key_log_level"
    const val KEY_LOG_TAG = "key_log_tag"
    const val KEY_LOG_MESSAGE = "key_log_message"
}
