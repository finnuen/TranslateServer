package lemon.translateserver.service

sealed interface ServerState {
    data object Stopped : ServerState
    data class Loading(val modelId: String) : ServerState
    data class Running(val modelId: String, val port: Int, val startedAt: Long) : ServerState
    data class Failed(val message: String) : ServerState
}
