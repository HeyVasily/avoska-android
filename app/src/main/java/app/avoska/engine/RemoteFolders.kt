package app.avoska.engine

/** What a connected computer does with a folder the phone shares with it; Syncthing knows it from the computer's cluster configuration. */
enum class RemoteFolder { SHARED, NOT_SHARED, PAUSED }

/**
 * Whether each connected computer shares the phone's folders and lets them run. A computer sends a
 * new cluster configuration when it connects and after each change of it, so Syncthing is asked
 * once for each: a count over the whole index comes with every answer.
 */
internal data class RemoteFolders(
    /** How many cluster configurations each connected computer sent on its connection. */
    private val received: Map<String, Int> = emptyMap(),
    private val read: Map<String, Answer> = emptyMap(),
) {
    /** What Syncthing said after the computer's [received]th configuration, by folder. */
    internal data class Answer(val received: Int, val folders: Map<String, RemoteFolder>)

    /** The [folders] of [device] to ask about. */
    data class Question(val device: String, val received: Int, val folders: List<String>)

    fun reduce(events: List<SyncthingEvent>): RemoteFolders = events.fold(this) { state, event ->
        val id = event.device
        when {
            id == null -> state
            event.type == "ClusterConfigReceived" -> state.copy(received = state.received + (id to (state.received[id] ?: 0) + 1))
            event.type == "DeviceDisconnected" -> RemoteFolders(state.received - id, state.read - id)
            else -> state
        }
    }

    /** What is not known yet of [folders], each with its computers. */
    fun questions(folders: Map<String, List<String>>): List<Question> = received.mapNotNull { (device, count) ->
        val known = read[device]?.takeIf { it.received == count }?.folders.orEmpty()
        folders.filter { (id, computers) -> device in computers && id !in known }.keys.toList()
            .takeIf { it.isNotEmpty() }?.let { Question(device, count, it) }
    }

    /** With the [answers] to [question]; those from before a newer configuration are asked again. */
    fun with(question: Question, answers: Map<String, RemoteFolder>): RemoteFolders {
        if (received[question.device] != question.received) return this
        val before = read[question.device]?.takeIf { it.received == question.received }?.folders.orEmpty()
        return copy(read = read + (question.device to Answer(question.received, before + answers)))
    }

    /** Asks about everything again. */
    fun forgotten(): RemoteFolders = copy(read = emptyMap())

    /** The computers known to hold [folderId] in [state]; an answer stands until the next one replaces it. */
    fun computers(folderId: String, state: RemoteFolder): Set<String> =
        read.filterValues { it.folders[folderId] == state }.keys
}
