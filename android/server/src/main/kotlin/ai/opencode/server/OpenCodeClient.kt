package ai.opencode.server

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.server.live.MarkdownImageCache
import ai.opencode.server.live.markdownImageCacheKey
import ai.opencode.server.live.requestActiveSessionParents
import ai.opencode.server.live.requestAgents
import ai.opencode.server.live.requestArchiveSession
import ai.opencode.server.live.requestArchivedSessions
import ai.opencode.server.live.requestAssistantReply
import ai.opencode.server.live.requestCallMCPAppTool
import ai.opencode.server.live.requestCancelForm
import ai.opencode.server.live.requestCancelIntegrationOAuth
import ai.opencode.server.live.requestCancelPendingInput
import ai.opencode.server.live.requestClearRevert
import ai.opencode.server.live.requestCommands
import ai.opencode.server.live.requestCompactSession
import ai.opencode.server.live.requestCompleteIntegrationOAuth
import ai.opencode.server.live.requestConnectIntegrationKey
import ai.opencode.server.live.requestContextUsage
import ai.opencode.server.live.requestCreateSession
import ai.opencode.server.live.requestDefaultDirectory
import ai.opencode.server.live.requestDeleteSession
import ai.opencode.server.live.requestExportSession
import ai.opencode.server.live.requestFamilyPendingRequests
import ai.opencode.server.live.requestFindFiles
import ai.opencode.server.live.requestForkSession
import ai.opencode.server.live.requestGetSession
import ai.opencode.server.live.requestHealth
import ai.opencode.server.live.requestHistoryPage
import ai.opencode.server.live.requestHomeAttentionSharingWindows
import ai.opencode.server.live.requestHomeSnapshotSharingWindows
import ai.opencode.server.live.requestIntegrationOAuthStatus
import ai.opencode.server.live.requestIntegrations
import ai.opencode.server.live.requestInterrupt
import ai.opencode.server.live.requestIsSessionActive
import ai.opencode.server.live.requestListDirectory
import ai.opencode.server.live.requestMCPAppResource
import ai.opencode.server.live.requestMarkdownImage
import ai.opencode.server.live.requestMentionSessions
import ai.opencode.server.live.requestMessage
import ai.opencode.server.live.requestModelCatalog
import ai.opencode.server.live.requestMoveSession
import ai.opencode.server.live.requestMoveToBackground
import ai.opencode.server.live.requestPendingInputs
import ai.opencode.server.live.requestPrimaryAgents
import ai.opencode.server.live.requestRedeemPairing
import ai.opencode.server.live.requestRenameSession
import ai.opencode.server.live.requestReplyForm
import ai.opencode.server.live.requestMutedPushSessions
import ai.opencode.server.live.requestOffersPush
import ai.opencode.server.live.requestRegisterPushDevice
import ai.opencode.server.live.requestRemovePushDevice
import ai.opencode.server.live.requestReplyPermission
import ai.opencode.server.live.requestRunMessages
import ai.opencode.server.live.requestRunReply
import ai.opencode.server.live.requestRunningShells
import ai.opencode.server.live.requestSearchSessions
import ai.opencode.server.live.requestSessionPage
import ai.opencode.server.live.requestSendCommand
import ai.opencode.server.live.requestSendDeliveredPrompt
import ai.opencode.server.live.requestSendPrompt
import ai.opencode.server.live.requestServerCapabilities
import ai.opencode.server.live.requestSessionFamily
import ai.opencode.server.live.requestSetMCPConnected
import ai.opencode.server.live.requestSetPendingInputDelivery
import ai.opencode.server.live.requestSetPushSessionMuted
import ai.opencode.server.live.requestShell
import ai.opencode.server.live.requestShellOutput
import ai.opencode.server.live.requestSkills
import ai.opencode.server.live.requestStageRevert
import ai.opencode.server.live.requestStartIntegrationOAuth
import ai.opencode.server.live.requestStartIntegrationOAuthMethod
import ai.opencode.server.live.requestStopShell
import ai.opencode.server.live.requestRunningJobs
import ai.opencode.server.live.requestCancelJob
import ai.opencode.server.live.requestGenerate
import ai.opencode.server.live.requestGoal
import ai.opencode.server.live.requestSwitchAgent
import ai.opencode.server.live.requestSwitchModel
import ai.opencode.server.live.requestTranscript
import ai.opencode.server.live.requestUnarchiveSession
import ai.opencode.server.live.requestViewSession
import ai.opencode.server.live.requestWaitForIdle
import ai.opencode.server.live.subscribeEventsSharingWindows
import ai.opencode.server.live.uploadFile
import ai.opencode.server.codexpp.CodexPlusAdapter
import ai.opencode.server.codexpp.codexPlusUnsupported
import ai.opencode.server.model.FileReadTarget
import ai.opencode.server.model.OpenCodeAutocompleteAgent
import ai.opencode.server.model.OpenCodeAutocompleteCommand
import ai.opencode.server.model.OpenCodeAutocompleteFile
import ai.opencode.server.model.OpenCodeAutocompleteMentions
import ai.opencode.server.model.OpenCodeAutocompleteSkill
import ai.opencode.server.model.OpenCodeContextReading
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodeDirectoryListing
import ai.opencode.server.model.OpenCodeFileReference
import ai.opencode.server.model.OpenCodeFormValue
import ai.opencode.server.model.OpenCodeGeneration
import ai.opencode.server.model.OpenCodeHomeSnapshot
import ai.opencode.server.model.OpenCodeIntegration
import ai.opencode.server.model.OpenCodeModelCatalog
import ai.opencode.server.model.OpenCodeModelRef
import ai.opencode.server.model.OpenCodeOAuthAttempt
import ai.opencode.server.model.OpenCodeOAuthStatus
import ai.opencode.server.model.OpenCodeOutgoingAttachment
import ai.opencode.server.model.OpenCodePendingInput
import ai.opencode.server.model.OpenCodePendingRequests
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodeRunMessagesPage
import ai.opencode.server.model.OpenCodeServerCapabilities
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeSessionPage
import ai.opencode.server.model.OpenCodeSessionPageRequest
import ai.opencode.server.model.OpenCodeSessionFamily
import ai.opencode.server.model.OpenCodeShell
import ai.opencode.server.model.OpenCodeGoal
import ai.opencode.server.model.OpenCodeJob
import ai.opencode.server.model.OpenCodeShellOutputPage
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.model.OpenCodeTranscriptPage
import ai.opencode.server.model.OpenCodeUploadEvent
import ai.opencode.server.retry.RequestIdempotency
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import java.io.File
import ai.opencode.server.live.requestActivateCredential
import ai.opencode.server.live.requestCancelIntegrationCommand
import ai.opencode.server.live.requestConnectIntegrationExternal
import ai.opencode.server.live.requestIntegrationCommandStatus
import ai.opencode.server.live.requestRemoveCredential
import ai.opencode.server.live.requestRenameCredential
import ai.opencode.server.live.requestStartIntegrationCommand
import ai.opencode.server.model.OpenCodeCommandStatus
import ai.opencode.server.model.OpenCodeFormAnswer

/**
 * The V2 OpenCode server client: a value of suspend functions, read with
 * `dependency(OpenCodeClient)` and overridden in tests with `copy(...)`. Every call throws
 * [OpenCodeClientError] (or `CancellationException`); every request goes through `NetworkRetry`
 * exactly once. Run a loop that owns its retries under `withRetryPolicy(RetryPolicy.once) { … }`.
 */
data class OpenCodeClient(
    val health: suspend (server: OpenCodeServer) -> Unit,
    /** Redeems a one-time `opencode pair` link for a token-authenticated server, with its other addresses. */
    val redeemPairing: suspend (link: OpenCodePairingLink) -> OpenCodeServer,
    val homeSnapshot: suspend (server: OpenCodeServer) -> OpenCodeHomeSnapshot,
    /** Resolves `childID → parentID` links for active sessions after the Home snapshot publishes. */
    val activeSessionParents: suspend (server: OpenCodeServer, activeIDs: Set<String>, roots: List<String>) -> Map<String, String>,
    /**
     * Root sessions with a pending request among [directories]. Each directory costs location-scoped
     * reads that boot that location: pass a bounded hot set, never the whole history.
     */
    val homeAttention: suspend (server: OpenCodeServer, roots: List<OpenCodeSession>, directories: List<String>) -> Set<String>,
    /** Root sessions whose title contains `query`, newest first (`GET /api/session?search=`). */
    val searchSessions: suspend (server: OpenCodeServer, query: String, limit: Int) -> List<OpenCodeSession>,
    /**
     * One page of root sessions for the drawer: a search's first page, or the page after a
     * cursor (`GET /api/session`). Not location-scoped.
     */
    val sessionPage: suspend (server: OpenCodeServer, request: OpenCodeSessionPageRequest, limit: Int) -> OpenCodeSessionPage =
        { _, _, _ -> OpenCodeSessionPage(emptyList(), null) },
    val transcript: suspend (server: OpenCodeServer, sessionID: String, limit: Int) -> List<OpenCodeTranscriptItem>,
    /** One authoritative message projection. */
    val message: suspend (server: OpenCodeServer, sessionID: String, messageID: String) -> List<OpenCodeTranscriptItem>,
    /** `text` is what the user typed; `files` are uploaded path references folded into the model-visible text. */
    val sendPrompt: suspend (
        server: OpenCodeServer,
        sessionID: String,
        text: String,
        attachments: List<OpenCodeOutgoingAttachment>,
        files: List<OpenCodeFileReference>,
        messageID: String,
        delivery: OpenCodeDelivery,
    ) -> Unit,
    val sendDeliveredPrompt: suspend (server: OpenCodeServer, sessionID: String, text: String, delivery: OpenCodeDelivery?) -> String,
    /**
     * What a retry of this server's prompt POST may assume once a failure leaves its outcome
     * open. [RequestIdempotency.Idempotent] only when the server admits the client message ID;
     * a text-only send (Codex++) cannot tell a replay from a new prompt and is Unsafe.
     */
    val promptSendIdempotency: (server: OpenCodeServer) -> RequestIdempotency = { RequestIdempotency.Idempotent },
    /** The first completed assistant text after `afterMessageID`, or null when the run produced none. */
    val assistantReply: suspend (server: OpenCodeServer, sessionID: String, afterMessageID: String) -> String?,
    /** The reply of the run a prompt was steered into, past later voice delegations. */
    val runReply: suspend (server: OpenCodeServer, sessionID: String, afterMessageID: String) -> String?,
    /** Streams a local file into the server's temporary directory and finishes with its absolute path. */
    val uploadFile: (server: OpenCodeServer, directory: String?, file: File, name: String) -> Flow<OpenCodeUploadEvent>,
    val waitForIdle: suspend (server: OpenCodeServer, sessionID: String) -> Unit,
    val isSessionActive: suspend (server: OpenCodeServer, sessionID: String) -> Boolean,
    /** One page of a session's history as a voice watch reads a run, newest page first; `cursor` is the previous page's `next`. */
    val runMessages: suspend (server: OpenCodeServer, sessionID: String, cursor: String?) -> OpenCodeRunMessagesPage,
    /** Stops the run and resumes its pending steering messages (`resume=true`). True when a run was going. */
    val interrupt: suspend (server: OpenCodeServer, sessionID: String) -> Boolean,
    /** `id`, when given, names the session: creating it again returns the same one. */
    val createSession: suspend (server: OpenCodeServer, directory: String, id: String?) -> OpenCodeSession,
    val deleteSession: suspend (server: OpenCodeServer, sessionID: String) -> Unit,
    val sessionFamily: suspend (server: OpenCodeServer, root: OpenCodeSession) -> OpenCodeSessionFamily,
    val modelCatalog: suspend (server: OpenCodeServer, directory: String?) -> OpenCodeModelCatalog,
    /** The folders in one directory on the server (its default folder when `path` is null). Never location-scoped. */
    val listDirectory: suspend (server: OpenCodeServer, path: String?) -> OpenCodeDirectoryListing,
    /** The folder the server was started in (`GET /api/location`); null when it doesn't say. */
    val defaultDirectory: suspend (server: OpenCodeServer) -> String?,
    val switchModel: suspend (server: OpenCodeServer, sessionID: String, model: OpenCodeModelRef) -> Unit,
    val familyPendingRequests: suspend (server: OpenCodeServer, sessionIDs: List<String>, directory: String) -> OpenCodePendingRequests,
    val pendingInputs: suspend (server: OpenCodeServer, sessionID: String) -> List<OpenCodePendingInput>,
    /** Moves an undelivered message between steering and queued delivery. */
    val setPendingInputDelivery: suspend (server: OpenCodeServer, sessionID: String, inputID: String, delivery: OpenCodeDelivery) -> Unit,
    /** Withdraws an undelivered message. Already delivered items are a no-op. */
    val cancelPendingInput: suspend (server: OpenCodeServer, sessionID: String, inputID: String) -> Unit,
    /** `message` tells the agent what to do instead; with one, a denial lets it continue. */
    val replyPermission: suspend (server: OpenCodeServer, sessionID: String, requestID: String, reply: OpenCodePermissionReply, message: String?) -> Unit,
    val replyForm: suspend (server: OpenCodeServer, sessionID: String, formID: String, answer: Map<String, OpenCodeFormValue>) -> Unit,
    val cancelForm: suspend (server: OpenCodeServer, sessionID: String, formID: String, message: String?) -> Unit,
    val getSession: suspend (server: OpenCodeServer, sessionID: String) -> OpenCodeSession,
    /** Location-scoped: pass only the open session's directory. */
    val runningShells: suspend (server: OpenCodeServer, directory: String) -> List<OpenCodeShell>,
    /** The session's running background jobs, its descendants' included (`GET /api/experimental/job`). */
    val runningJobs: suspend (server: OpenCodeServer, sessionID: String) -> List<OpenCodeJob>,
    /** Cancels a running job and the work it started; one already finished is a no-op. */
    val cancelJob: suspend (server: OpenCodeServer, jobID: String) -> Unit,
    /** The session's goal, or null without one (`POST /api/rpc/opencode.goal/get`). Location-scoped: pass the session's directory. */
    val goal: suspend (server: OpenCodeServer, directory: String, sessionID: String) -> OpenCodeGoal?,
    /** A model's answer to [prompt] from what the session holds, which it leaves as it was. */
    val generate: suspend (server: OpenCodeServer, sessionID: String, prompt: OpenCodeGeneration) -> String,
    /** One shell's status, including exited ones the server still retains. */
    val shell: suspend (server: OpenCodeServer, directory: String, shellID: String) -> OpenCodeShell,
    val shellOutput: suspend (server: OpenCodeServer, directory: String, shellID: String, cursor: Int, limit: Int) -> OpenCodeShellOutputPage,
    /** Terminates the shell and discards its retained output. */
    val stopShell: suspend (server: OpenCodeServer, directory: String, shellID: String) -> Unit,
    /** Moves the session's blocking shells to the background. */
    val moveToBackground: suspend (server: OpenCodeServer, sessionID: String) -> Unit,
    val viewSession: suspend (server: OpenCodeServer, sessionID: String, idle: Long) -> Unit,
    /** Reads the session's newest messages for the context the last reply filled. */
    val contextUsage: suspend (server: OpenCodeServer, sessionID: String) -> OpenCodeContextReading,
    val renameSession: suspend (server: OpenCodeServer, sessionID: String, title: String) -> Unit,
    /** Moves the session to another folder on the computer (`POST …/move`), at once when its own folder is gone. */
    val moveSession: suspend (server: OpenCodeServer, sessionID: String, directory: String) -> Unit,
    /** Archives the session (`PATCH {archived: true}`), as the desktop Inbox does. */
    val archiveSession: suspend (server: OpenCodeServer, sessionID: String) -> Unit,
    /** Unarchives the session (`PATCH {archived: false}`), as desktop's Unarchive does. */
    val unarchiveSession: suspend (server: OpenCodeServer, sessionID: String) -> Unit,
    /** The newest archived root sessions (`archived=true`) matching `search` (all when empty), as desktop's Archived list. */
    val archivedSessions: suspend (server: OpenCodeServer, search: String, limit: Int) -> List<OpenCodeSession>,
    /** Queues a compaction; it runs after the session's current run. */
    val compactSession: suspend (server: OpenCodeServer, sessionID: String) -> Unit,
    /** Undoes from a message on (V2's `revert/stage`, as the TUI's `/undo`). */
    val stageRevert: suspend (server: OpenCodeServer, sessionID: String, messageID: String) -> Unit,
    /** Redo: brings back what `stageRevert` hid, files included. */
    val clearRevert: suspend (server: OpenCodeServer, sessionID: String) -> Unit,
    /** Copies the whole session into a new root session. */
    val forkSession: suspend (server: OpenCodeServer, sessionID: String) -> OpenCodeSession,
    /** The `SessionTransfer` JSON body (`{"data": {"info", "messages"}}`). */
    val exportSession: suspend (server: OpenCodeServer, sessionID: String) -> ByteArray,
    val historyPage: suspend (server: OpenCodeServer, sessionID: String, cursor: String?) -> OpenCodeTranscriptPage,
    /** Settings › Developer › Server Details: MCP servers, skills, and sign-ins for the server's own location. */
    val serverCapabilities: suspend (server: OpenCodeServer) -> OpenCodeServerCapabilities,
    val setMCPConnected: suspend (server: OpenCodeServer, name: String, connected: Boolean) -> Unit,
    /** A resource an MCP App's view reads in a session, such as the view's own HTML: its contents. */
    val mcpAppResource: suspend (server: OpenCodeServer, directory: String?, sessionID: String, mcpServer: String, uri: String) -> List<JsonObject>,
    /** A tool call from an MCP App's view, which asks permission as the model's call would: the tool's result. */
    val callMCPAppTool: suspend (server: OpenCodeServer, directory: String?, sessionID: String, mcpServer: String, name: String, arguments: JsonObject) -> JsonObject,
    val startIntegrationOAuth: suspend (server: OpenCodeServer, integrationID: String) -> OpenCodeOAuthAttempt,
    val integrationOAuthStatus: suspend (server: OpenCodeServer, integrationID: String, attemptID: String) -> OpenCodeOAuthStatus,
    val completeIntegrationOAuth: suspend (server: OpenCodeServer, integrationID: String, attemptID: String, code: String) -> Unit,
    val cancelIntegrationOAuth: suspend (server: OpenCodeServer, integrationID: String, attemptID: String) -> Unit,
    /** Settings › Connections: the providers the server can connect (`GET /api/integration`). */
    val integrations: suspend (server: OpenCodeServer) -> List<OpenCodeIntegration>,
    val connectIntegrationKey: suspend (server: OpenCodeServer, integrationID: String, key: String, answer: OpenCodeFormAnswer) -> Unit,
    val startIntegrationOAuthMethod: suspend (server: OpenCodeServer, integrationID: String, methodID: String, answer: OpenCodeFormAnswer) -> OpenCodeOAuthAttempt,
    /** Connects with a login already on the server's machine (`POST /api/integration/{id}/connect/external`). */
    val connectIntegrationExternal: suspend (server: OpenCodeServer, integrationID: String, methodID: String, answer: OpenCodeFormAnswer) -> Unit,
    /** Has the server run a method's login command (`POST /api/integration/{id}/connect/command`): the attempt's ID. */
    val startIntegrationCommand: suspend (server: OpenCodeServer, integrationID: String, methodID: String) -> String,
    val integrationCommandStatus: suspend (server: OpenCodeServer, integrationID: String, attemptID: String) -> OpenCodeCommandStatus,
    val cancelIntegrationCommand: suspend (server: OpenCodeServer, integrationID: String, attemptID: String) -> Unit,
    /** Makes a saved credential the one its provider uses (`POST /api/credential/{id}/activate`). */
    val activateCredential: suspend (server: OpenCodeServer, credentialID: String) -> Unit,
    val renameCredential: suspend (server: OpenCodeServer, credentialID: String, label: String) -> Unit,
    val removeCredential: suspend (server: OpenCodeServer, credentialID: String) -> Unit,
    /** Skills available in `directory` (`GET /api/skill`). */
    val skills: suspend (server: OpenCodeServer, directory: String?) -> List<OpenCodeAutocompleteSkill>,
    /** Subagents available in `directory` (`GET /api/agent`). */
    val agents: suspend (server: OpenCodeServer, directory: String?) -> List<OpenCodeAutocompleteAgent>,
    /** Primary agents a person can choose in `directory`. */
    val primaryAgents: suspend (server: OpenCodeServer, directory: String?) -> List<OpenCodeAutocompleteAgent>,
    /** Switches the agent for the session's next turns (`POST /api/session/{id}/agent`). */
    val switchAgent: suspend (server: OpenCodeServer, sessionID: String, agent: String) -> Unit,
    /** Slash commands available in `directory` (`GET /api/command`). */
    val commands: suspend (server: OpenCodeServer, directory: String?) -> List<OpenCodeAutocompleteCommand>,
    /** Files and folders for the composer's @ picker. */
    val findMentionPaths: suspend (server: OpenCodeServer, directory: String, query: String, limit: Int) -> List<OpenCodeAutocompleteFile>,
    /** Files matching `query` in `directory` (`GET /api/fs/find`). */
    val findFiles: suspend (server: OpenCodeServer, directory: String, query: String, limit: Int) -> List<OpenCodeAutocompleteFile>,
    /** Root, unarchived sessions to @-mention, newest first. */
    val mentionSessions: suspend (server: OpenCodeServer, search: String, limit: Int) -> List<OpenCodeSession>,
    /** Runs a slash command in `sessionID` (`POST /api/session/{id}/command`). */
    val sendCommand: suspend (
        server: OpenCodeServer,
        sessionID: String,
        name: String,
        text: String,
        mentions: OpenCodeAutocompleteMentions,
        delivery: OpenCodeDelivery,
    ) -> Unit,
    /** Previously fetched Markdown image bytes for a [markdownImageCacheKey], if cached in memory. */
    val cachedMarkdownImage: (cacheKey: String) -> ByteArray?,
    /** Decodes a `data:image/` URL or fetches and caches a Markdown image's bytes from `server`. */
    val markdownImage: suspend (server: OpenCodeServer, directory: String?, source: String, fallback: FileReadTarget?) -> ByteArray?,
    /** Long-lived SSE subscription; the flow throws on disconnect and the caller owns reconnecting. */
    val events: (server: OpenCodeServer) -> Flow<OpenCodeServerEvent>,
    /**
     * Registers this phone for the server's push notifications
     * (`PUT /api/experimental/push/device/:deviceID`) and returns the server's public key for it.
     * `expiresAt` is the callback's expiry in milliseconds since the epoch; `level` is `all` or `attention`.
     */
    val registerPushDevice: suspend (
        server: OpenCodeServer,
        deviceID: String,
        callbackURL: String,
        expiresAt: Long,
        publicKey: String,
        name: String,
        level: String,
    ) -> String,
    /** Stops the server's push notifications to this phone (`DELETE /api/experimental/push/device/:deviceID`). */
    val removePushDevice: suspend (server: OpenCodeServer, deviceID: String) -> Unit,
    /** Whether the server sends push notifications at all (`GET /api/experimental/push`). */
    val offersPush: suspend (server: OpenCodeServer) -> Boolean,
    /**
     * The sessions this phone gets no push notifications for (`GET /api/experimental/push`: its
     * session bells at level `none`); null when the phone isn't registered.
     */
    val mutedPushSessions: suspend (server: OpenCodeServer, deviceID: String) -> Set<String>?,
    /**
     * Stops this phone's push notifications for one session, or lets them follow its level again
     * (`PUT` or `DELETE /api/experimental/push/device/:deviceID/session/:sessionID`).
     */
    val setPushSessionMuted: suspend (server: OpenCodeServer, deviceID: String, sessionID: String, muted: Boolean) -> Unit,
) {
    companion object Key : DependencyKey<OpenCodeClient> {
        /** The cache key [cachedMarkdownImage] takes for a Markdown image on `server`. */
        fun markdownImageKey(server: OpenCodeServer, directory: String?, source: String): String =
            markdownImageCacheKey(server, directory, source).removePrefix("markdown:")

        /** A prompt's reply in a `/message` page. */
        fun assistantReply(messagesJSON: ByteArray, afterMessageID: String, acrossSteers: Boolean = false): String? =
            ai.opencode.server.live.assistantReply(messagesJSON, afterMessageID, acrossSteers)

        /** A `/message` page's transcript items. */
        fun decodeTranscript(data: ByteArray): List<ai.opencode.server.model.OpenCodeTranscriptItem> =
            ai.opencode.server.live.decodeTranscript(data)

        override val liveValue: OpenCodeClient = OpenCodeClient(
            health = ::requestHealth,
            redeemPairing = ::requestRedeemPairing,
            homeSnapshot = ::requestHomeSnapshotSharingWindows,
            activeSessionParents = ::requestActiveSessionParents,
            homeAttention = ::requestHomeAttentionSharingWindows,
            searchSessions = ::requestSearchSessions,
            sessionPage = ::requestSessionPage,
            transcript = ::requestTranscript,
            message = ::requestMessage,
            sendPrompt = ::requestSendPrompt,
            sendDeliveredPrompt = ::requestSendDeliveredPrompt,
            assistantReply = ::requestAssistantReply,
            runReply = ::requestRunReply,
            uploadFile = ::uploadFile,
            waitForIdle = { server, sessionID -> requestWaitForIdle(server, sessionID, dependency(Clock)) },
            isSessionActive = ::requestIsSessionActive,
            runMessages = ::requestRunMessages,
            interrupt = ::requestInterrupt,
            createSession = ::requestCreateSession,
            deleteSession = ::requestDeleteSession,
            sessionFamily = ::requestSessionFamily,
            modelCatalog = ::requestModelCatalog,
            listDirectory = ::requestListDirectory,
            defaultDirectory = ::requestDefaultDirectory,
            switchModel = ::requestSwitchModel,
            familyPendingRequests = ::requestFamilyPendingRequests,
            pendingInputs = ::requestPendingInputs,
            setPendingInputDelivery = ::requestSetPendingInputDelivery,
            cancelPendingInput = ::requestCancelPendingInput,
            replyPermission = ::requestReplyPermission,
            replyForm = ::requestReplyForm,
            cancelForm = ::requestCancelForm,
            getSession = ::requestGetSession,
            runningShells = ::requestRunningShells,
            runningJobs = ::requestRunningJobs,
            cancelJob = ::requestCancelJob,
            goal = ::requestGoal,
            generate = ::requestGenerate,
            shell = ::requestShell,
            shellOutput = ::requestShellOutput,
            stopShell = ::requestStopShell,
            moveToBackground = ::requestMoveToBackground,
            viewSession = ::requestViewSession,
            contextUsage = ::requestContextUsage,
            renameSession = ::requestRenameSession,
            moveSession = ::requestMoveSession,
            archiveSession = ::requestArchiveSession,
            unarchiveSession = ::requestUnarchiveSession,
            archivedSessions = ::requestArchivedSessions,
            compactSession = ::requestCompactSession,
            stageRevert = ::requestStageRevert,
            clearRevert = ::requestClearRevert,
            forkSession = ::requestForkSession,
            exportSession = ::requestExportSession,
            historyPage = ::requestHistoryPage,
            serverCapabilities = ::requestServerCapabilities,
            setMCPConnected = ::requestSetMCPConnected,
            mcpAppResource = ::requestMCPAppResource,
            callMCPAppTool = ::requestCallMCPAppTool,
            startIntegrationOAuth = ::requestStartIntegrationOAuth,
            integrationOAuthStatus = ::requestIntegrationOAuthStatus,
            completeIntegrationOAuth = ::requestCompleteIntegrationOAuth,
            cancelIntegrationOAuth = ::requestCancelIntegrationOAuth,
            integrations = ::requestIntegrations,
            connectIntegrationKey = ::requestConnectIntegrationKey,
            startIntegrationOAuthMethod = ::requestStartIntegrationOAuthMethod,
            connectIntegrationExternal = ::requestConnectIntegrationExternal,
            startIntegrationCommand = ::requestStartIntegrationCommand,
            integrationCommandStatus = ::requestIntegrationCommandStatus,
            cancelIntegrationCommand = ::requestCancelIntegrationCommand,
            activateCredential = ::requestActivateCredential,
            renameCredential = ::requestRenameCredential,
            removeCredential = ::requestRemoveCredential,
            skills = ::requestSkills,
            agents = ::requestAgents,
            primaryAgents = ::requestPrimaryAgents,
            switchAgent = ::requestSwitchAgent,
            commands = ::requestCommands,
            findMentionPaths = { server, directory, query, limit -> requestFindFiles(server, directory, query, limit, filesOnly = false) },
            findFiles = { server, directory, query, limit -> requestFindFiles(server, directory, query, limit, filesOnly = true) },
            mentionSessions = ::requestMentionSessions,
            sendCommand = ::requestSendCommand,
            cachedMarkdownImage = { dependency(MarkdownImageCache).image("markdown:$it") },
            markdownImage = { server, directory, source, fallback -> requestMarkdownImage(server, directory, source, fallback) },
            events = ::subscribeEventsSharingWindows,
            registerPushDevice = ::requestRegisterPushDevice,
            removePushDevice = ::requestRemovePushDevice,
            offersPush = ::requestOffersPush,
            mutedPushSessions = ::requestMutedPushSessions,
            setPushSessionMuted = ::requestSetPushSessionMuted,
        ).withCodexPlus()

        /**
         * Inert: endpoints a test doesn't override throw `AssertionError`, except routine reads
         * (context, capabilities, autocomplete, background moves, Markdown images), which default
         * to inert values.
         */
        override val testValue: OpenCodeClient
            get() {
                val images = MarkdownImageCache()
                return OpenCodeClient(
                    health = { unimplemented("health") },
                    redeemPairing = { unimplemented("redeemPairing") },
                    homeSnapshot = { unimplemented("homeSnapshot") },
                    activeSessionParents = { _, _, _ -> emptyMap() },
                    homeAttention = { _, _, _ -> unimplemented("homeAttention") },
                    searchSessions = { _, _, _ -> unimplemented("searchSessions") },
                    transcript = { _, _, _ -> unimplemented("transcript") },
                    message = { _, _, _ -> unimplemented("message") },
                    sendPrompt = { _, _, _, _, _, _, _ -> unimplemented("sendPrompt") },
                    sendDeliveredPrompt = { _, _, _, _ -> unimplemented("sendDeliveredPrompt") },
                    assistantReply = { _, _, _ -> unimplemented("assistantReply") },
                    runReply = { _, _, _ -> unimplemented("runReply") },
                    uploadFile = { _, _, _, _ -> unimplemented("uploadFile") },
                    waitForIdle = { _, _ -> unimplemented("waitForIdle") },
                    isSessionActive = { _, _ -> unimplemented("isSessionActive") },
                    runMessages = { _, _, _ -> unimplemented("runMessages") },
                    interrupt = { _, _ -> unimplemented("interrupt") },
                    createSession = { _, _, _ -> unimplemented("createSession") },
                    deleteSession = { _, _ -> unimplemented("deleteSession") },
                    sessionFamily = { _, _ -> unimplemented("sessionFamily") },
                    modelCatalog = { _, _ -> unimplemented("modelCatalog") },
                    listDirectory = { _, _ -> unimplemented("listDirectory") },
                    defaultDirectory = { null },
                    switchModel = { _, _, _ -> unimplemented("switchModel") },
                    familyPendingRequests = { _, _, _ -> unimplemented("familyPendingRequests") },
                    pendingInputs = { _, _ -> unimplemented("pendingInputs") },
                    setPendingInputDelivery = { _, _, _, _ -> unimplemented("setPendingInputDelivery") },
                    cancelPendingInput = { _, _, _ -> unimplemented("cancelPendingInput") },
                    replyPermission = { _, _, _, _, _ -> unimplemented("replyPermission") },
                    replyForm = { _, _, _, _ -> unimplemented("replyForm") },
                    cancelForm = { _, _, _, _ -> unimplemented("cancelForm") },
                    getSession = { _, _ -> unimplemented("getSession") },
                    runningShells = { _, _ -> unimplemented("runningShells") },
                    runningJobs = { _, _ -> emptyList() },
                    cancelJob = { _, _ -> },
                    goal = { _, _, _ -> null },
                    generate = { _, _, _ -> unimplemented("generate") },
                    shell = { _, _, _ -> unimplemented("shell") },
                    shellOutput = { _, _, _, _, _ -> unimplemented("shellOutput") },
                    stopShell = { _, _, _ -> unimplemented("stopShell") },
                    moveToBackground = { _, _ -> },
                    viewSession = { _, _, _ -> unimplemented("viewSession") },
                    contextUsage = { _, _ -> OpenCodeContextReading.Inconclusive },
                    renameSession = { _, _, _ -> unimplemented("renameSession") },
                    moveSession = { _, _, _ -> throw OpenCodeClientError("Unstubbed") },
                    archiveSession = { _, _ -> unimplemented("archiveSession") },
                    unarchiveSession = { _, _ -> unimplemented("unarchiveSession") },
                    archivedSessions = { _, _, _ -> unimplemented("archivedSessions") },
                    compactSession = { _, _ -> unimplemented("compactSession") },
                    stageRevert = { _, _, _ -> unimplemented("stageRevert") },
                    clearRevert = { _, _ -> unimplemented("clearRevert") },
                    forkSession = { _, _ -> unimplemented("forkSession") },
                    exportSession = { _, _ -> unimplemented("exportSession") },
                    historyPage = { _, _, _ -> unimplemented("historyPage") },
                    serverCapabilities = { OpenCodeServerCapabilities.empty },
                    setMCPConnected = { _, _, _ -> },
                    mcpAppResource = { _, _, _, _, _ -> unimplemented("mcpAppResource") },
                    callMCPAppTool = { _, _, _, _, _, _ -> unimplemented("callMCPAppTool") },
                    startIntegrationOAuth = { _, _ -> throw OpenCodeClientError("Unstubbed") },
                    integrationOAuthStatus = { _, _, _ -> OpenCodeOAuthStatus.Pending },
                    completeIntegrationOAuth = { _, _, _, _ -> },
                    cancelIntegrationOAuth = { _, _, _ -> },
                    integrations = { emptyList() },
                    connectIntegrationKey = { _, _, _, _ -> },
                    startIntegrationOAuthMethod = { _, _, _, _ -> throw OpenCodeClientError("Unstubbed") },
                    connectIntegrationExternal = { _, _, _, _ -> },
                    startIntegrationCommand = { _, _, _ -> throw OpenCodeClientError("Unstubbed") },
                    integrationCommandStatus = { _, _, _ -> OpenCodeCommandStatus(OpenCodeOAuthStatus.Pending, "") },
                    cancelIntegrationCommand = { _, _, _ -> },
                    activateCredential = { _, _ -> },
                    renameCredential = { _, _, _ -> },
                    removeCredential = { _, _ -> },
                    skills = { _, _ -> emptyList() },
                    agents = { _, _ -> emptyList() },
                    primaryAgents = { _, _ -> emptyList() },
                    switchAgent = { _, _, _ -> },
                    commands = { _, _ -> emptyList() },
                    findMentionPaths = { _, _, _, _ -> emptyList() },
                    findFiles = { _, _, _, _ -> emptyList() },
                    mentionSessions = { _, _, _ -> emptyList() },
                    sendCommand = { _, _, _, _, _, _ -> },
                    cachedMarkdownImage = { images.image("markdown:$it") },
                    markdownImage = { server, directory, source, fallback -> requestMarkdownImage(server, directory, source, fallback, images) },
                    events = { unimplemented("events") },
                    registerPushDevice = { _, _, _, _, _, _, _ -> unimplemented("registerPushDevice") },
                    removePushDevice = { _, _ -> unimplemented("removePushDevice") },
                    offersPush = { unimplemented("offersPush") },
                    mutedPushSessions = { _, _ -> unimplemented("mutedPushSessions") },
                    setPushSessionMuted = { _, _, _, _ -> unimplemented("setPushSessionMuted") },
                )
            }

        private fun unimplemented(name: String): Nothing = throw AssertionError("Unimplemented: OpenCodeClient.$name")
    }
}

/**
 * Routes calls made for a saved Codex++ server to [CodexPlusAdapter]. Stock servers take the
 * original paths untouched; a Codex++ server never reaches stock routes through this client.
 */
private fun OpenCodeClient.withCodexPlus(): OpenCodeClient = copy(
    health = { server -> if (server.isCodexPlus) CodexPlusAdapter.health(server) else health(server) },
    redeemPairing = { link ->
        if (link.protocol == OpenCodeProtocol.CodexPlus) {
            val validated = link.validatedCodexPlus()
                ?: throw OpenCodeClientError("Invalid Codex++ pairing link.")
            CodexPlusAdapter.redeemPairing(validated)
        } else redeemPairing(link)
    },
    homeSnapshot = { server ->
        if (server.isCodexPlus) CodexPlusAdapter.homeSnapshot(server) else homeSnapshot(server)
    },
    activeSessionParents = { server, activeIDs, roots ->
        if (server.isCodexPlus) emptyMap() else activeSessionParents(server, activeIDs, roots)
    },
    homeAttention = { server, roots, directories ->
        if (server.isCodexPlus) CodexPlusAdapter.attention(server, roots, directories) else homeAttention(server, roots, directories)
    },
    searchSessions = { server, query, limit ->
        if (server.isCodexPlus) {
            CodexPlusAdapter.sessionPage(server, OpenCodeSessionPageRequest.Search(query), limit).sessions
        } else {
            searchSessions(server, query, limit)
        }
    },
    sessionPage = { server, request, limit ->
        if (server.isCodexPlus) CodexPlusAdapter.sessionPage(server, request, limit) else sessionPage(server, request, limit)
    },
    transcript = { server, sessionID, limit ->
        if (server.isCodexPlus) CodexPlusAdapter.transcript(server, sessionID, limit) else transcript(server, sessionID, limit)
    },
    message = { server, sessionID, messageID ->
        if (server.isCodexPlus) CodexPlusAdapter.message(server, sessionID, messageID) else message(server, sessionID, messageID)
    },
    sendPrompt = { server, sessionID, text, attachments, files, messageID, delivery ->
        if (server.isCodexPlus) {
            CodexPlusAdapter.sendPrompt(server, sessionID, text, attachments, files, messageID, delivery)
        } else {
            sendPrompt(server, sessionID, text, attachments, files, messageID, delivery)
        }
    },
    sendDeliveredPrompt = { server, sessionID, text, delivery ->
        if (server.isCodexPlus) {
            CodexPlusAdapter.sendDeliveredPrompt(server, sessionID, text, delivery)
        } else {
            sendDeliveredPrompt(server, sessionID, text, delivery)
        }
    },
    promptSendIdempotency = { server ->
        if (server.isCodexPlus) RequestIdempotency.Unsafe else promptSendIdempotency(server)
    },
    assistantReply = { server, sessionID, afterMessageID ->
        if (server.isCodexPlus) null else assistantReply(server, sessionID, afterMessageID)
    },
    runReply = { server, sessionID, afterMessageID ->
        if (server.isCodexPlus) null else runReply(server, sessionID, afterMessageID)
    },
    uploadFile = { server, directory, file, name ->
        if (server.isCodexPlus) {
            flow { throw codexPlusUnsupported("Attachments and file uploads are not supported by Codex++ yet.") }
        } else {
            uploadFile(server, directory, file, name)
        }
    },
    isSessionActive = { server, sessionID ->
        if (server.isCodexPlus) CodexPlusAdapter.isSessionActive(server, sessionID) else isSessionActive(server, sessionID)
    },
    interrupt = { server, sessionID ->
        if (server.isCodexPlus) CodexPlusAdapter.interrupt(server, sessionID) else interrupt(server, sessionID)
    },
    createSession = { server, directory, id ->
        if (server.isCodexPlus) CodexPlusAdapter.createSession(server, directory, id) else createSession(server, directory, id)
    },
    sessionFamily = { server, root ->
        if (server.isCodexPlus) CodexPlusAdapter.sessionFamily(server, root) else sessionFamily(server, root)
    },
    getSession = { server, sessionID ->
        if (server.isCodexPlus) CodexPlusAdapter.getSession(server, sessionID) else getSession(server, sessionID)
    },
    historyPage = { server, sessionID, cursor ->
        if (server.isCodexPlus) CodexPlusAdapter.historyPage(server, sessionID, cursor) else historyPage(server, sessionID, cursor)
    },
    defaultDirectory = { server ->
        if (server.isCodexPlus) CodexPlusAdapter.defaultDirectory(server) else defaultDirectory(server)
    },
    events = { server ->
        if (server.isCodexPlus) CodexPlusAdapter.events(server) else events(server)
    },
    // Codex++ has no equivalents for these stock reads yet. Inert values keep stock screens from
    // calling stock routes, while the transport guard still rejects any unstubbed mutation.
    runningShells = { server, directory ->
        if (server.isCodexPlus) emptyList() else runningShells(server, directory)
    },
    runningJobs = { server, sessionID ->
        if (server.isCodexPlus) emptyList() else runningJobs(server, sessionID)
    },
    goal = { server, directory, sessionID ->
        if (server.isCodexPlus) null else goal(server, directory, sessionID)
    },
    viewSession = { server, sessionID, idle ->
        if (!server.isCodexPlus) viewSession(server, sessionID, idle)
    },
    waitForIdle = { server, sessionID ->
        if (server.isCodexPlus) CodexPlusAdapter.waitForIdle(server, sessionID) else waitForIdle(server, sessionID)
    },
    runMessages = { server, sessionID, cursor ->
        if (server.isCodexPlus) OpenCodeRunMessagesPage(emptyList(), null) else runMessages(server, sessionID, cursor)
    },
    switchModel = { server, sessionID, model ->
        if (server.isCodexPlus) {
            CodexPlusAdapter.switchModel(server, sessionID, model)
        } else {
            switchModel(server, sessionID, model)
        }
    },
    switchAgent = { server, sessionID, agent ->
        if (server.isCodexPlus) {
            CodexPlusAdapter.switchAgent(server, sessionID, agent)
        } else {
            switchAgent(server, sessionID, agent)
        }
    },
    contextUsage = { server, sessionID ->
        if (server.isCodexPlus) OpenCodeContextReading.Inconclusive else contextUsage(server, sessionID)
    },
    modelCatalog = { server, directory ->
        if (server.isCodexPlus) CodexPlusAdapter.modelCatalog(server, directory) else modelCatalog(server, directory)
    },
    listDirectory = { server, path ->
        if (server.isCodexPlus) OpenCodeDirectoryListing(path.orEmpty(), emptyList()) else listDirectory(server, path)
    },
    familyPendingRequests = { server, sessionIDs, directory ->
        if (server.isCodexPlus) {
            CodexPlusAdapter.pendingRequests(server, sessionIDs)
        } else {
            familyPendingRequests(server, sessionIDs, directory)
        }
    },
    replyPermission = { server, sessionID, requestID, reply, message ->
        if (server.isCodexPlus) {
            CodexPlusAdapter.replyPermission(server, sessionID, requestID, reply, message)
        } else {
            requestReplyPermission(server, sessionID, requestID, reply, message)
        }
    },
    replyForm = { server, sessionID, formID, answer ->
        if (server.isCodexPlus) {
            throw codexPlusUnsupported("Codex++ questions and forms are not supported on Android yet.")
        } else {
            requestReplyForm(server, sessionID, formID, answer)
        }
    },
    cancelForm = { server, sessionID, formID, message ->
        if (server.isCodexPlus) {
            throw codexPlusUnsupported("Codex++ questions and forms are not supported on Android yet.")
        } else {
            requestCancelForm(server, sessionID, formID, message)
        }
    },
    pendingInputs = { server, sessionID ->
        if (server.isCodexPlus) CodexPlusAdapter.pendingInputs(server, sessionID) else pendingInputs(server, sessionID)
    },
    setPendingInputDelivery = { server, sessionID, inputID, delivery ->
        if (server.isCodexPlus) {
            CodexPlusAdapter.setPendingInputDelivery(server, sessionID, inputID, delivery)
        } else {
            setPendingInputDelivery(server, sessionID, inputID, delivery)
        }
    },
    cancelPendingInput = { server, sessionID, inputID ->
        if (server.isCodexPlus) {
            CodexPlusAdapter.cancelPendingInput(server, sessionID, inputID)
        } else {
            cancelPendingInput(server, sessionID, inputID)
        }
    },
    serverCapabilities = { server ->
        if (server.isCodexPlus) OpenCodeServerCapabilities.empty else serverCapabilities(server)
    },
    integrations = { server ->
        if (server.isCodexPlus) emptyList() else integrations(server)
    },
    skills = { server, directory ->
        if (server.isCodexPlus) emptyList() else skills(server, directory)
    },
    agents = { server, directory ->
        if (server.isCodexPlus) emptyList() else agents(server, directory)
    },
    primaryAgents = { server, directory ->
        if (server.isCodexPlus) CodexPlusAdapter.primaryAgents(server, directory) else primaryAgents(server, directory)
    },
    commands = { server, directory ->
        if (server.isCodexPlus) emptyList() else commands(server, directory)
    },
    findMentionPaths = { server, directory, query, limit ->
        if (server.isCodexPlus) emptyList() else findMentionPaths(server, directory, query, limit)
    },
    findFiles = { server, directory, query, limit ->
        if (server.isCodexPlus) emptyList() else findFiles(server, directory, query, limit)
    },
    mentionSessions = { server, search, limit ->
        if (server.isCodexPlus) emptyList() else mentionSessions(server, search, limit)
    },
    offersPush = { server ->
        if (server.isCodexPlus) false else offersPush(server)
    },
    mutedPushSessions = { server, deviceID ->
        if (server.isCodexPlus) null else mutedPushSessions(server, deviceID)
    },
    markdownImage = { server, directory, source, fallback ->
        // Stock image reads bypass the guarded transport, so Codex++ stops them here.
        if (server.isCodexPlus) null else markdownImage(server, directory, source, fallback)
    },
)
