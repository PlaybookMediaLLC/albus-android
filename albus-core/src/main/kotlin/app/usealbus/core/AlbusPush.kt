package app.usealbus.core

/** Parsing, workspace matching, and foreground suppression helpers for Albus/Quills push payloads. */
object AlbusPush {
    private val SAFE_ID = Regex("^[A-Za-z0-9_-]{1,200}$")

    private val CANDIDATE_PATHS: List<List<String>> = listOf(
        emptyList(),
        listOf("data"),
        listOf("userInfo"),
        listOf("notification", "data"),
        listOf("request", "content", "data"),
        listOf("notification", "request", "content", "data"),
    )

    /**
     * Extracts a validated v1 push payload from an FCM flat map (`quills_v = "1"`, `workspace`,
     * `conversation_id`, `message_id`), nested `data`/`userInfo` maps, or APNs `quills` shape.
     */
    fun parse(data: Map<String, Any?>?): AlbusPushPayload? {
        if (data == null) return null
        for (path in CANDIDATE_PATHS) {
            val candidate = digMap(data, path) ?: continue
            val parsed = parseApnsShape(candidate) ?: parseFcmShape(candidate)
            if (parsed != null) return parsed
        }
        return null
    }

    /** Returns true when a push notification payload originated from Albus/Quills customer push. */
    fun isAlbusPush(data: Map<String, Any?>?): Boolean = parse(data) != null

    /** Case-insensitive match against configured workspace identifier or canonical workspace slug. */
    fun matchesWorkspace(
        payloadWorkspace: String,
        configuredWorkspace: String?,
        resolvedSlug: String?,
    ): Boolean {
        if (!configuredWorkspace.isNullOrEmpty() &&
            configuredWorkspace.equals(payloadWorkspace, ignoreCase = true)
        ) {
            return true
        }
        if (!resolvedSlug.isNullOrEmpty() &&
            resolvedSlug.equals(payloadWorkspace, ignoreCase = true)
        ) {
            return true
        }
        return configuredWorkspace.isNullOrEmpty() && resolvedSlug.isNullOrEmpty()
    }

    /**
     * Returns `false` to suppress foreground banners when the messenger is already open on the
     * matching workspace (and active conversation, if known); returns `true` otherwise.
     */
    fun shouldShowForeground(
        data: Map<String, Any?>?,
        isOpen: Boolean,
        activeConversationId: String?,
        workspace: String?,
        workspaceSlug: String?,
    ): Boolean {
        val parsed = parse(data) ?: return true
        if (!isOpen) return true
        if (!matchesWorkspace(parsed.workspace, workspace, workspaceSlug)) return true
        if (!activeConversationId.isNullOrEmpty() &&
            activeConversationId != parsed.conversationId
        ) {
            return true
        }
        return false
    }

    private fun digMap(root: Map<String, Any?>, path: List<String>): Map<*, *>? {
        var current: Any? = root
        for (segment in path) {
            val map = current as? Map<*, *> ?: return null
            current = map[segment]
        }
        return current as? Map<*, *>
    }

    private fun parseApnsShape(raw: Map<*, *>): AlbusPushPayload? {
        val quills = raw["quills"] as? Map<*, *> ?: return null
        if (!isVersionOne(quills["v"])) return null
        val workspace = asSafeId(quills["workspace"]) ?: return null
        val conversationId = asSafeId(quills["conversationId"]) ?: return null
        val messageId = asSafeId(quills["messageId"]) ?: return null
        return AlbusPushPayload(
            version = 1,
            workspace = workspace,
            conversationId = conversationId,
            messageId = messageId,
        )
    }

    private fun parseFcmShape(raw: Map<*, *>): AlbusPushPayload? {
        if (!isVersionOne(raw["quills_v"])) return null
        val workspace = asSafeId(raw["workspace"]) ?: return null
        val conversationId = asSafeId(raw["conversation_id"]) ?: return null
        val messageId = asSafeId(raw["message_id"]) ?: return null
        return AlbusPushPayload(
            version = 1,
            workspace = workspace,
            conversationId = conversationId,
            messageId = messageId,
        )
    }

    private fun isVersionOne(value: Any?): Boolean =
        value == 1 || value == 1L || value == "1"

    private fun asSafeId(value: Any?): String? {
        val text = value as? String ?: return null
        return text.takeIf { SAFE_ID.matches(it) }
    }
}
