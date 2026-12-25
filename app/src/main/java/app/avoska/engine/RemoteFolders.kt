package app.avoska.engine

/** What a connected computer does with a folder the phone shares with it; Syncthing knows it from the computer's cluster configuration. */
enum class RemoteFolder { SHARED, NOT_SHARED, PAUSED }

/**
 * Whether each connected computer shares the phone's folders and lets them run. A computer sends a
 * new cluster configuration when it connects and after each change of it, so Syncthing is asked
 * once for each: a count over the whole index comes with every answer.
 */
internal data class RemoteFolders(private val computers: Map<String, Computer> = emptyMap()) {
    /** The answers about one connected computer, by folder: each stands until the next one replaces it. */
    internal data class Computer(
        /** How many cluster configurations it sent on its connection. */
        val received: Int = 0,
        val answers: Map<String, RemoteFolder> = emptyMap(),
        /** The folders whose answer came after the last configuration, and how often it was asked since. */
        val current: Set<String> = emptySet(),
        val asked: Int = 0,
    )

    /** The [folders] of [device] to ask about, after its [received]th configuration. */
    data class Question(val device: String, val received: Int, val folders: List<String>)

    fun reduce(events: List<SyncthingEvent>): RemoteFolders = events.fold(this) { state, event ->
        val id = event.device
        when {
            id == null -> state
            event.type == "ClusterConfigReceived" -> {
                val before = state.computers[id] ?: Computer()
                RemoteFolders(state.computers + (id to Computer(before.received + 1, before.answers)))
            }
            event.type == "DeviceDisconnected" -> RemoteFolders(state.computers - id)
            else -> state
        }
    }

    /** What is not known yet of [folders], each with its computers. */
    fun questions(folders: Map<String, List<String>>): List<Question> = computers.mapNotNull { (device, computer) ->
        folders.filter { (id, devices) -> device in devices && id !in computer.current }.keys.toList()
            .takeIf { it.isNotEmpty() }?.let { Question(device, computer.received, it) }
    }

    /** With the [answers] to [question], also when some are missing; those from before a newer configuration are asked again. */
    fun with(question: Question, answers: Map<String, RemoteFolder>): RemoteFolders {
        val computer = computers[question.device]?.takeIf { it.received == question.received } ?: return this
        val next = computer.copy(answers = computer.answers + answers, current = computer.current + answers.keys, asked = computer.asked + 1)
        return RemoteFolders(computers + (question.device to next))
    }

    /** Whether to ask again soon about [folders] although no event came: until an answer, or [MAX_ASKED] times. */
    fun askAgain(folders: Map<String, List<String>>): Boolean = questions(folders).any { computers.getValue(it.device).asked < MAX_ASKED }

    /** The computers known to hold [folderId] in [state]. */
    fun computers(folderId: String, state: RemoteFolder): Set<String> = computers.filterValues { it.answers[folderId] == state }.keys

    /** The computers without any answer about [folderId], as long as one is still expected. */
    fun unknown(folderId: String): Set<String> = computers.filterValues { folderId !in it.answers && it.asked < MAX_ASKED }.keys

    internal companion object {
        /** A folder that has just been added or changed runs within a second or two. */
        const val MAX_ASKED = 5
    }
}
