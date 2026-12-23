package dev.agentic.core.network.hub

import android.util.Log
import dev.agentic.core.data.ConversationRepository
import dev.agentic.core.data.ProjectRepository
import dev.agentic.core.model.Conversation
import dev.agentic.core.model.Message
import dev.agentic.core.model.Project
import dev.agentic.core.model.Role
import dev.agentic.core.model.Workspace
import dev.agentic.core.model.WorkspaceType
import dev.agentic.core.network.jetski.LanguageServerGrpcWebHandler
import dev.agentic.core.network.jetski.CascadeTrajectoryRecord
import dev.agentic.core.network.jetski.CascadeStepRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant

sealed class SyncState {
    object Idle : SyncState()
    data class Syncing(val stage: String) : SyncState()
    data class Success(val summary: String, val syncedAtIso: String = Instant.now().toString()) : SyncState()
    data class Error(val message: String, val cause: Throwable? = null) : SyncState()
}

data class SyncSummary(
    val projectsCount: Int,
    val conversationsCount: Int,
    val totalStepsCount: Int,
    val userName: String?,
    val userEmail: String?,
    val planTier: String?,
    val genuineProjectsCount: Int = 0,
    val genuineConversationsCount: Int = 0
)

/**
 * Production coordinator that synchronizes genuine desktop Antigravity Hub state
 * (projects, conversations, trajectories, step history, quota, skills, MCP servers)
 * into Android application repositories upon authentication load (Phase P3.7 / Completion).
 */
class HubDataSyncManager(
    private val hubConnectionManager: RemoteHubConnectionManager,
    private val projectRepository: ProjectRepository,
    private val conversationRepository: ConversationRepository,
    private val rpcHandler: LanguageServerGrpcWebHandler? = null,
    val accountSyncManager: AccountSyncManager? = null
) {
    companion object {
        private const val TAG = "HubDataSyncManager"
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val _syncState = MutableStateFlow<SyncState>(SyncState.Idle)
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    private val syncMutex = Mutex()
    @Volatile
    private var lastSyncedAtMs: Long = 0L
    @Volatile
    private var lastSyncSummary: SyncSummary? = null
    @Volatile
    private var isLowBatteryDeferred: Boolean = false
    @Volatile
    private var isThermalThrottled: Boolean = false

    fun isPowerThrottled(): Boolean = isLowBatteryDeferred || isThermalThrottled

    /**
     * Updates device battery and thermal status. When low battery (< 15% and not charging)
     * or severe thermal pressure (`thermalStatus >= 3` / THERMAL_STATUS_SEVERE) is active,
     * non-essential background sync requests are deferred to preserve power and thermals.
     */
    fun updatePowerAndThermalState(batteryPercent: Int, isCharging: Boolean, thermalStatus: Int = 0) {
        val nextBattery = !isCharging && batteryPercent in 1..14
        val nextThermal = thermalStatus >= 3
        if (nextBattery != isLowBatteryDeferred || nextThermal != isThermalThrottled) {
            isLowBatteryDeferred = nextBattery
            isThermalThrottled = nextThermal
            if (isPowerThrottled()) {
                runCatching {
                    Log.i(TAG, "Power/thermal throttling active (battery=${batteryPercent}%, charging=$isCharging, thermal=$thermalStatus); deferring non-critical sync.")
                }
            } else {
                runCatching {
                    Log.i(TAG, "Power/thermal state normal (battery=${batteryPercent}%, thermal=$thermalStatus); sync throttle relaxed.")
                }
            }
        }
    }

    fun updateBatteryState(batteryPercent: Int, isCharging: Boolean) {
        updatePowerAndThermalState(batteryPercent, isCharging, if (isThermalThrottled) 3 else 0)
    }

    /**
     * Executes a full synchronization of user status, workspace projects, cascade trajectories,
     * message histories, skills, and customization metadata.
     */
    suspend fun syncAll(force: Boolean = false): Result<SyncSummary> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val now = System.currentTimeMillis()
            val cached = lastSyncSummary
            if (!force && cached != null && (now - lastSyncedAtMs) < 3_000L) {
                return@withContext Result.success(cached)
            }
            if (!force && isPowerThrottled() && cached != null && (now - lastSyncedAtMs) < 60_000L) {
                Log.i(TAG, "Background sync deferred due to battery/thermal throttling; returning cached summary.")
                return@withContext Result.success(cached)
            }

            _syncState.value = SyncState.Syncing("Connecting and verifying account status...")
            Log.i(TAG, "Starting full Antigravity auth load synchronization...")

            try {
                // 1. Reuse existing connected status if already authenticated, otherwise refresh once
                val currentConnected = hubConnectionManager.connectionState.value as? HubConnectionState.Connected
                val userStatus = currentConnected?.status?.takeIf { !it.userName.isNullOrBlank() }
                    ?: hubConnectionManager.refreshUserStatus().getOrNull()
                Log.i(TAG, "User status synced: ${userStatus?.userName} (${userStatus?.userEmail}), tier: ${userStatus?.teamsTier}")

                // 1b. Account-based bidirectional synchronisation (projects & conversations)
                try {
                    accountSyncManager?.synchronizeAccountData()
                } catch (syncEx: Exception) {
                    Log.w(TAG, "AccountSyncManager non-fatal error: ${syncEx.message}")
                }

                // 2. Sync Projects
                _syncState.value = SyncState.Syncing("Syncing workspace projects...")
                val projects = syncProjects()

                // 3. Sync Conversations & Trajectories (only genuine backend conversations)
                _syncState.value = SyncState.Syncing("Syncing conversation trajectories...")
                val (conversations, genuineConvIds) = syncConversations()

                // 4. Sync Message History:
                //    In ORIGINAL_DESKTOP_HUB mode, use SmartOfflineCacheSync (Pending queue + Top 30 diffed)
                //    instead of blindly downloading all ~449 conversations on every connect.
                var totalSteps = 0
                val isDesktopMirror = (rpcHandler?.backendMode == BackendMode.ORIGINAL_DESKTOP_HUB)
                val cacheStore = rpcHandler?.hubProxyHandler?.conversationCache
                if (isDesktopMirror && cacheStore != null) {
                    _syncState.value = SyncState.Syncing("Caching pending & top 30 recent chats...")
                    val smartSync = SmartOfflineCacheSync(hubConnectionManager, cacheStore)
                    val report = smartSync.syncPendingAndTopRecent(
                        maxRecent = SmartOfflineCacheSync.DEFAULT_TOP_RECENT_COUNT,
                        refreshSummariesFromHub = true
                    )
                    totalSteps = report.fetched
                } else {
                    _syncState.value = SyncState.Syncing("Syncing conversation step histories...")
                    val projectIdByConv = conversations.associate { it.id to it.projectId }
                    for (convId in genuineConvIds) {
                        val stepCount = syncConversationSteps(convId, projectIdByConv[convId] ?: "outside-of-project")
                        totalSteps += stepCount
                    }
                }

                // 5. Sync Skills & Customizations into local fallback/runtime
                _syncState.value = SyncState.Syncing("Syncing skills and MCP server states...")
                syncSkillsAndCustomizations()

                val genuineProjCount = projects.count { p ->
                    p.id != "outside-of-project" &&
                        dev.agentic.core.data.InMemoryProjectRepository.DEFAULT_PROJECTS.none { it.id == p.id }
                }
                val summary = SyncSummary(
                    projectsCount = projects.size,
                    conversationsCount = conversations.size,
                    totalStepsCount = totalSteps,
                    userName = userStatus?.userName,
                    userEmail = userStatus?.userEmail,
                    planTier = userStatus?.teamsTier,
                    genuineProjectsCount = genuineProjCount,
                    genuineConversationsCount = genuineConvIds.size
                )

                val summaryText = "Synced ${projects.size} projects, ${conversations.size} conversations ($totalSteps steps) for ${userStatus?.userName ?: "Authenticated User"}"
                lastSyncSummary = summary
                lastSyncedAtMs = System.currentTimeMillis()
                _syncState.value = SyncState.Success(summaryText)
                Log.i(TAG, "Auth load sync completed successfully: $summaryText")
                Result.success(summary)

            } catch (e: Exception) {
                Log.e(TAG, "Auth load sync failed: ${e.message}", e)
                _syncState.value = SyncState.Error("Sync failed: ${e.message}", e)
                Result.failure(e)
            }
        }
    }

    private suspend fun syncProjects(): List<Project> {
        val listResult = hubConnectionManager.executeUnaryRpc("ListProjects", "{}")
        val projectIds = if (listResult.isSuccess) {
            val root = json.parseToJsonElement(listResult.getOrThrow()).jsonObject
            root["projectIds"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content } ?: emptyList()
        } else {
            emptyList()
        }

        val allIds = (projectIds + listOf("outside-of-project")).distinct()

        val readPayload = "{\"ids\": [${allIds.joinToString(",") { "\"$it\"" }}]}"
        val readResult = hubConnectionManager.executeUnaryRpc("ReadProjects", readPayload)

        val projectList = mutableListOf<Project>()
        val workspaceList = mutableListOf<Workspace>()

        if (readResult.isSuccess) {
            val root = json.parseToJsonElement(readResult.getOrThrow()).jsonObject
            val projArray = root["projects"]?.jsonArray
            if (projArray != null) {
                for (elem in projArray) {
                    val pObj = elem.jsonObject
                    val id = pObj["id"]?.jsonPrimitive?.content ?: continue
                    val name = pObj["name"]?.jsonPrimitive?.content ?: "Workspace ($id)"
                    val folderUri = pObj["projectResources"]?.jsonObject
                        ?.get("resources")?.jsonArray
                        ?.firstOrNull()?.jsonObject
                        ?.get("folderUri")?.jsonPrimitive?.content
                        ?: ""

                    projectList.add(
                        Project(
                            id = id,
                            name = name,
                            description = if (id == "outside-of-project") "Unlinked and global tasks" else "Antigravity Workspace",
                            rootPath = folderUri
                        )
                    )

                    if (folderUri.isNotBlank()) {
                        workspaceList.add(
                            Workspace(
                                id = "ws-$id",
                                projectId = id,
                                type = WorkspaceType.REMOTE_HOST,
                                path = folderUri
                            )
                        )
                    }
                }
            }
        }

        // If Hub had no projects or returned empty, ensure the known desktop projects are maintained
        if (projectList.isEmpty()) {
            projectList.addAll(dev.agentic.core.data.InMemoryProjectRepository.DEFAULT_PROJECTS)
            workspaceList.addAll(dev.agentic.core.data.InMemoryProjectRepository.DEFAULT_WORKSPACES)
        }

        projectRepository.setProjects(projectList, workspaceList)
        Log.i(TAG, "Successfully synced ${projectList.size} projects to ProjectRepository")
        return projectList
    }

    private suspend fun syncConversations(): Pair<List<Conversation>, List<String>> {
        val trajectoriesResult = hubConnectionManager.executeUnaryRpc("GetAllCascadeTrajectories", "{}")
        val conversationMap = mutableMapOf<String, Conversation>()
        val genuineIds = mutableListOf<String>()

        if (trajectoriesResult.isSuccess) {
            val root = json.parseToJsonElement(trajectoriesResult.getOrThrow()).jsonObject
            val summaries = root["trajectorySummaries"]?.jsonObject
            if (summaries != null) {
                for ((id, item) in summaries) {
                    genuineIds.add(id)
                    val itemObj = item.jsonObject
                    val summary = itemObj["summary"]?.jsonPrimitive?.content ?: "Untitled Conversation"
                    val stepCount = itemObj["stepCount"]?.jsonPrimitive?.intOrNull ?: 0
                    val status = itemObj["status"]?.jsonPrimitive?.content ?: "CASCADE_RUN_STATUS_IDLE"
                    val projectId = itemObj["trajectoryMetadata"]?.jsonObject
                        ?.get("projectId")?.jsonPrimitive?.content
                        ?: "outside-of-project"
                    val folderUri = itemObj["workspaces"]?.jsonArray
                        ?.firstOrNull()?.jsonObject
                        ?.get("workspaceFolderAbsoluteUri")?.jsonPrimitive?.content

                    conversationMap[id] = Conversation(
                        id = id,
                        projectId = projectId,
                        title = summary,
                        stepCount = stepCount,
                        status = status,
                        workspaceUri = folderUri
                    )
                }
            }
        }

        // Merge known desktop fallback conversations only when Hub returned none
        if (conversationMap.isEmpty()) {
            for (defaultConv in dev.agentic.core.data.InMemoryConversationRepository.DEFAULT_CONVERSATIONS) {
                conversationMap[defaultConv.id] = defaultConv
            }
        }

        val list = conversationMap.values.toList()
        conversationRepository.setConversations(list)
        Log.i(TAG, "Successfully synced ${list.size} conversations (${genuineIds.size} from Hub) to ConversationRepository")
        return list to genuineIds
    }

    /**
     * Synchronizes all steps and turns for a given conversation ID via [GetCascadeTrajectorySteps].
     */
    suspend fun syncConversationSteps(cascadeId: String, resolvedProjectId: String = "outside-of-project"): Int {
        val payload = "{\"cascadeId\": \"$cascadeId\", \"stepOffset\": 0}"
        val stepsResult = hubConnectionManager.executeUnaryRpc("GetCascadeTrajectorySteps", payload)

        if (!stepsResult.isSuccess) {
            Log.w(TAG, "Could not fetch steps for cascade $cascadeId: ${stepsResult.exceptionOrNull()?.message}")
            return 0
        }

        try {
            val root = json.parseToJsonElement(stepsResult.getOrThrow()).jsonObject
            val stepsArray = root["steps"]?.jsonArray ?: return 0
            val messages = mutableListOf<Message>()

            for ((idx, stepElem) in stepsArray.withIndex()) {
                val stepObj = stepElem.jsonObject
                val type = stepObj["type"]?.jsonPrimitive?.content ?: ""

                // 1. User Input Step
                val userInput = stepObj["userInput"]?.jsonObject
                val userText = userInput?.get("items")?.jsonArray
                    ?.firstOrNull()?.jsonObject
                    ?.get("text")?.jsonPrimitive?.content
                    ?: stepObj["userText"]?.jsonPrimitive?.content

                if (!userText.isNullOrBlank()) {
                    messages.add(
                        Message(
                            id = "msg-$cascadeId-step-$idx-user",
                            conversationId = cascadeId,
                            role = Role.USER,
                            content = userText
                        )
                    )
                }

                // 2. Planner Response Step
                val plannerResp = stepObj["plannerResponse"]?.jsonObject
                val assistantText = plannerResp?.get("message")?.jsonPrimitive?.content
                    ?: stepObj["plannerResponseText"]?.jsonPrimitive?.content
                    ?: plannerResp?.get("toolCalls")?.jsonArray?.let { calls ->
                        if (calls.isNotEmpty()) "Executing agent tools..." else null
                    }

                if (!assistantText.isNullOrBlank()) {
                    messages.add(
                        Message(
                            id = "msg-$cascadeId-step-$idx-assistant",
                            conversationId = cascadeId,
                            role = Role.ASSISTANT,
                            content = assistantText
                        )
                    )
                }
            }

            if (messages.isNotEmpty()) {
                conversationRepository.setMessages(cascadeId, messages)
                Log.i(TAG, "Loaded ${messages.size} messages for conversation $cascadeId")

                // Inject into rpcHandler so that the in-process fallback and Jetski Web UI can immediately display them
                rpcHandler?.let { handler ->
                    val now = Instant.now().toString()
                    val stepRecords = java.util.concurrent.CopyOnWriteArrayList<CascadeStepRecord>()
                    for ((stepIdx, msg) in messages.withIndex()) {
                        val isUser = msg.role == Role.USER
                        stepRecords.add(
                            CascadeStepRecord(
                                stepIndex = stepIdx,
                                type = if (isUser) "CORTEX_STEP_TYPE_USER_INPUT" else "CORTEX_STEP_TYPE_PLANNER_RESPONSE",
                                status = "CORTEX_STEP_STATUS_DONE",
                                createdAtIso = now,
                                completedAtIso = now,
                                userText = if (isUser) msg.content else null,
                                plannerResponseText = if (!isUser) msg.content else null
                            )
                        )
                    }
                    val trajectoryRecord = CascadeTrajectoryRecord(
                        cascadeId = cascadeId,
                        trajectoryId = "traj-$cascadeId",
                        projectId = resolvedProjectId,
                        summary = messages.firstOrNull { it.role == Role.USER }?.content?.take(60) ?: "Synced Conversation",
                        status = "CASCADE_RUN_STATUS_IDLE",
                        fullyIdle = true,
                        createdTimeIso = now,
                        lastModifiedTimeIso = now,
                        steps = stepRecords
                    )
                    handler.importTrajectory(trajectoryRecord)
                }
            }
            return stepsArray.size

        } catch (e: Exception) {
            Log.w(TAG, "Error parsing steps for $cascadeId: ${e.message}")
            return 0
        }
    }

    private suspend fun syncSkillsAndCustomizations() {
        hubConnectionManager.executeUnaryRpc("GetAllSkills", "{}")
        hubConnectionManager.executeUnaryRpc("GetCustomizationStates", "{}")
        hubConnectionManager.executeUnaryRpc("GetMcpServerStates", "{}")
        hubConnectionManager.executeUnaryRpc("GetCascadeNuxes", "{}")
    }
}
