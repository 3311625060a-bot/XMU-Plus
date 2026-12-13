package cn.edu.xmu.plus.data

import android.app.Application
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cn.edu.xmu.plus.auth.AuthState
import cn.edu.xmu.plus.auth.SessionStore
import cn.edu.xmu.plus.auth.XmuAuthClient
import cn.edu.xmu.plus.debug.DebugLogStore
import cn.edu.xmu.plus.network.CheckInApiResult
import cn.edu.xmu.plus.network.TronClassApi
import cn.edu.xmu.plus.network.VideoUploadMetadata
import cn.edu.xmu.plus.reminder.DdlNotificationHelper
import cn.edu.xmu.plus.reminder.DdlReminderWorker
import cn.edu.xmu.plus.widget.DdlGlanceWidget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

@Immutable
data class PickedLocalFile(
    val uriString: String,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String,
)

@Immutable
data class XmuDashboardState(
    val isDemoMode: Boolean = true,
    val isRefreshing: Boolean = false,
    val activeRollcalls: List<ActiveRollcall> = DemoData.activeRollcalls,
    val semesters: List<SemesterItem> = emptyList(),
    val selectedSemesterId: Long? = null,
    val courses: List<CourseItem> = DemoData.courses,
    val homeworks: List<HomeworkItem> = DemoData.homeworks,
    val lastSyncText: String? = null,
    val errorMessage: String? = null,
)

@Immutable
data class CourseDetailUiState(
    val isLoading: Boolean = false,
    val homeworks: List<HomeworkItem> = emptyList(),
    val coursewares: List<CoursewareItem> = emptyList(),
    val bulletins: List<BulletinItem> = emptyList(),
    val errorMessage: String? = null,
)

@Immutable
data class HomeworkDetailUiState(
    val isLoading: Boolean = false,
    val detail: HomeworkItem? = null,
    val errorMessage: String? = null,
)

@Immutable
data class RollcallHistoryUiState(
    val isLoading: Boolean = false,
    val records: List<RollcallHistoryItem> = DemoData.rollcallHistory,
    val errorMessage: String? = null,
    val lastSyncText: String? = null,
)

class XmuMainViewModel(application: Application) : AndroidViewModel(application) {

    private val cacheStore = OfflineCacheStore(application.applicationContext)

    private var authClientRef: XmuAuthClient? = null
    private var api: TronClassApi? = null
    private var sessionStore: SessionStore? = null
    private var currentUserId: Long? = null

    private val _uiState = MutableStateFlow(XmuDashboardState())
    val uiState: StateFlow<XmuDashboardState> = _uiState.asStateFlow()

    private val _courseDetails = MutableStateFlow<Map<Long, CourseDetailUiState>>(emptyMap())
    val courseDetails: StateFlow<Map<Long, CourseDetailUiState>> = _courseDetails.asStateFlow()

    private val _homeworkDetails = MutableStateFlow<Map<Long, HomeworkDetailUiState>>(emptyMap())
    val homeworkDetails: StateFlow<Map<Long, HomeworkDetailUiState>> = _homeworkDetails.asStateFlow()

    private val _rollcallHistory = MutableStateFlow(RollcallHistoryUiState())
    val rollcallHistory: StateFlow<RollcallHistoryUiState> = _rollcallHistory.asStateFlow()

    private val _isIndexingSearch = MutableStateFlow(false)
    val isIndexingSearch: StateFlow<Boolean> = _isIndexingSearch.asStateFlow()

    private var remindersEnabled = false
    private val courseDetailFetchedAt = ConcurrentHashMap<Long, Long>()
    private val homeworkDetailFetchedAt = ConcurrentHashMap<Long, Long>()
    @Volatile
    private var rollcallHistoryFetchedAt: Long = 0L

    companion object {
        private const val DETAIL_FRESH_TTL_MS = 45_000L
        private const val HOMEWORK_DETAIL_FRESH_TTL_MS = 30_000L
    }

    fun updateReminderPreference(enabled: Boolean) {
        remindersEnabled = enabled
        val ctx = getApplication<Application>().applicationContext
        if (enabled) {
            DdlReminderWorker.schedulePeriodic(ctx)
            DdlReminderWorker.runOnceNow(ctx)
        } else {
            DdlReminderWorker.cancelPeriodic(ctx)
        }
    }

    fun bindAuth(
        authClient: XmuAuthClient,
        sessionStore: SessionStore,
        authState: AuthState,
    ) {
        this.authClientRef = authClient
        this.api = TronClassApi(authClient)
        this.sessionStore = sessionStore

        when (authState) {
            is AuthState.LoggedIn -> {
                val userId = authState.profile.id
                if (currentUserId != userId) {
                    currentUserId = userId
                    loadCachedDashboardThenRefresh(userId)
                }
            }

            AuthState.LoggedOut -> {
                if (currentUserId != null) {
                    currentUserId = null
                    viewModelScope.launch {
                        cacheStore.clearAll()
                        publishWidgetSnapshot(isLoggedIn = false, homeworks = emptyList(), updatedAtText = "")
                    }
                }
                _courseDetails.value = emptyMap()
                _homeworkDetails.value = emptyMap()
                _rollcallHistory.value = RollcallHistoryUiState()
                courseDetailFetchedAt.clear()
                homeworkDetailFetchedAt.clear()
                rollcallHistoryFetchedAt = 0L
                _uiState.value = XmuDashboardState(isDemoMode = true)
            }

            AuthState.Checking -> Unit
        }
    }

    private fun loadCachedDashboardThenRefresh(userId: Long) {
        viewModelScope.launch {
            val cached = cacheStore.getJson(dashboardCacheKey(userId), DashboardCacheSnapshot.serializer())
            if (cached != null) {
                val syncLabel = "离线缓存 · ${formatClock(cached.updatedAtMillis)}"
                _uiState.update {
                    it.copy(
                        isDemoMode = false,
                        semesters = cached.data.semesters,
                        selectedSemesterId = cached.data.selectedSemesterId,
                        courses = cached.data.courses,
                        homeworks = cached.data.homeworks,
                        activeRollcalls = emptyList(),
                        lastSyncText = syncLabel,
                    )
                }
                // Warm in-memory courseDetails from offline SQLite cache in a single batch query
                val keyToCourseId = cached.data.courses.associate { "course_detail_${it.id}" to it.id }
                val cachedDetailMap = cacheStore.getJsonMap(
                    keys = keyToCourseId.keys.toList(),
                    serializer = CourseDetailCacheSnapshot.serializer(),
                )
                if (cachedDetailMap.isNotEmpty()) {
                    val restoredDetails = LinkedHashMap<Long, CourseDetailUiState>(cachedDetailMap.size)
                    cachedDetailMap.forEach { (key, entry) ->
                        val cid = keyToCourseId[key] ?: return@forEach
                        val detail = entry.data
                        restoredDetails[cid] = CourseDetailUiState(
                            isLoading = false,
                            homeworks = detail.homeworks,
                            coursewares = detail.coursewares,
                            bulletins = detail.bulletins,
                        )
                    }
                    if (restoredDetails.isNotEmpty()) {
                        _courseDetails.update { it + restoredDetails }
                    }
                }
                publishWidgetSnapshot(
                    isLoggedIn = true,
                    homeworks = cached.data.homeworks,
                    updatedAtText = syncLabel,
                )
            } else {
                _uiState.update {
                    it.copy(
                        isDemoMode = false,
                        activeRollcalls = emptyList(),
                        courses = emptyList(),
                        homeworks = emptyList(),
                    )
                }
            }
            refreshAll()
        }
    }

    fun refreshAll() {
        val currentApi = api ?: return
        val userId = currentUserId ?: return

        viewModelScope.launch {
            val syncStartMs = System.currentTimeMillis()
            _uiState.update { it.copy(isRefreshing = true, errorMessage = null) }
            courseDetailFetchedAt.clear()
            homeworkDetailFetchedAt.clear()
            rollcallHistoryFetchedAt = 0L
            try {
                coroutineScope {
                    val preselectedSemesterId = _uiState.value.selectedSemesterId
                    val rollcallsDeferred = async { currentApi.getOngoingRollcalls() }
                    val semestersDeferred = async { currentApi.getMySemesters() }
                    val todosDeferred = async { currentApi.getTodos() }
                    // Start fetching courses immediately when selectedSemesterId is known (avoid serial waterfall)
                    val specCoursesDeferred = preselectedSemesterId?.let { semId ->
                        async { currentApi.getUserCourses(userId = userId, semesterId = semId) }
                    }

                    val semesters = semestersDeferred.await().getOrElse { _uiState.value.semesters }
                    val targetSemesterId = preselectedSemesterId
                        ?: semesters.firstOrNull { it.isActive }?.id
                        ?: semesters.firstOrNull()?.id
                    val semesterNames = semesters.associate { it.id to it.name }

                    val rawCourses = if (specCoursesDeferred != null && targetSemesterId == preselectedSemesterId) {
                        specCoursesDeferred.await().getOrElse { _uiState.value.courses }
                    } else {
                        currentApi.getUserCourses(
                            userId = userId,
                            semesterId = targetSemesterId,
                            semesterNames = semesterNames,
                        ).getOrElse { _uiState.value.courses }
                    }
                    val courses = rawCourses.map { c ->
                        val label = semesterNames[targetSemesterId]
                        if (label != null && c.semester == "当前学期") c.copy(semester = label) else c
                    }

                    val todos = todosDeferred.await().getOrElse { emptyList() }
                    val rollcalls = rollcallsDeferred.await().getOrElse { emptyList() }

                    // Phase 1 progressive first paint: surface courses, pending todos & rollcalls immediately
                    val sortedTodos = todos.sortedBy {
                        TimeFormatUtils.parseIsoInstant(it.endTimeIso)?.toEpochMilli() ?: Long.MAX_VALUE
                    }
                    val todoPendingByCourse = sortedTodos.groupingBy { it.courseId }.eachCount()
                    val quickCourses = courses.map { c ->
                        val p = todoPendingByCourse[c.id] ?: c.pendingHomeworkCount
                        c.copy(pendingHomeworkCount = p)
                    }
                    _uiState.update { state ->
                        state.copy(
                            isDemoMode = false,
                            isRefreshing = true,
                            activeRollcalls = rollcalls,
                            semesters = semesters,
                            selectedSemesterId = targetSemesterId,
                            courses = quickCourses,
                            homeworks = if (state.homeworks.isEmpty()) sortedTodos else state.homeworks,
                            lastSyncText = "正在同步各科作业…",
                            errorMessage = null,
                        )
                    }

                    // Phase 2 bounded fan-out across courses with per-course timeout guard
                    val sem = Semaphore(6)
                    val courseHomeworks = courses.take(15).map { course ->
                        async {
                            sem.withPermit {
                                withTimeoutOrNull(8_000L) {
                                    currentApi.getCourseHomeworks(course.id, course.name)
                                        .getOrElse { emptyList() }
                                } ?: emptyList()
                            }
                        }
                    }.awaitAll().flatten()

                    val mergedMap = LinkedHashMap<Long, HomeworkItem>()
                    todos.forEach { mergedMap[it.id] = it }
                    courseHomeworks.forEach { hw -> mergedMap[hw.id] = hw }

                    val sortedHomeworks = mergedMap.values.sortedWith(
                        compareBy<HomeworkItem>(
                            {
                                when (it.status) {
                                    HomeworkStatus.PENDING -> 0
                                    HomeworkStatus.SUBMITTED -> 1
                                    HomeworkStatus.GRADED -> 2
                                }
                            },
                            { TimeFormatUtils.parseIsoInstant(it.endTimeIso)?.toEpochMilli() ?: Long.MAX_VALUE },
                        ),
                    )

                    val pendingByCourse = sortedHomeworks
                        .filter { it.status == HomeworkStatus.PENDING }
                        .groupingBy { it.courseId }
                        .eachCount()

                    val enrichedCourses = courses.map { c ->
                        c.copy(pendingHomeworkCount = pendingByCourse[c.id] ?: 0)
                    }

                    val syncLabel = "刚刚同步 · ${formatClock(System.currentTimeMillis())}"
                    _uiState.update {
                        it.copy(
                            isDemoMode = false,
                            isRefreshing = false,
                            activeRollcalls = rollcalls,
                            semesters = semesters,
                            selectedSemesterId = targetSemesterId,
                            courses = enrichedCourses,
                            homeworks = sortedHomeworks,
                            lastSyncText = syncLabel,
                            errorMessage = null,
                        )
                    }

                    // Persist offline SQLite cache & update widget off the UI completion critical path
                    launch(Dispatchers.IO) {
                        runCatching {
                            cacheStore.putJson(
                                key = dashboardCacheKey(userId),
                                value = DashboardCacheSnapshot(
                                    semesters = semesters,
                                    selectedSemesterId = targetSemesterId,
                                    courses = enrichedCourses,
                                    homeworks = sortedHomeworks,
                                ),
                                serializer = DashboardCacheSnapshot.serializer(),
                            )
                            publishWidgetSnapshot(
                                isLoggedIn = true,
                                homeworks = sortedHomeworks,
                                updatedAtText = syncLabel,
                            )
                        }
                    }

                    val elapsedMs = System.currentTimeMillis() - syncStartMs
                    DebugLogStore.log(
                        "SYNC",
                        "semesters=${semesters.size}, courses=${enrichedCourses.size}, homeworks=${sortedHomeworks.size}, rollcalls=${rollcalls.size} in ${elapsedMs}ms",
                    )
                }
            } catch (e: Exception) {
                DebugLogStore.log("SYNC", "refreshAll failed: ${e.message}", "ERR")
                _uiState.update {
                    it.copy(
                        isRefreshing = false,
                        errorMessage = e.message ?: "同步失败，请稍后重试",
                    )
                }
            }
        }
    }

    fun selectSemester(semesterId: Long?) {
        _uiState.update { it.copy(selectedSemesterId = semesterId) }
        refreshAll()
    }

    fun refreshRollcalls() {
        val currentApi = api ?: return
        if (currentUserId == null) return
        viewModelScope.launch {
            currentApi.getOngoingRollcalls().onSuccess { list ->
                _uiState.update { it.copy(activeRollcalls = list) }
            }
        }
    }

    fun loadCourseDetail(course: CourseItem) {
        val currentApi = api ?: return
        if (currentUserId == null) {
            _courseDetails.update { map ->
                map + (course.id to CourseDetailUiState(
                    isLoading = false,
                    homeworks = DemoData.homeworks.filter { it.courseId == course.id },
                    coursewares = DemoData.coursewares.filter { it.courseId == course.id },
                    bulletins = DemoData.bulletins.filter { it.courseId == course.id },
                ))
            }
            return
        }

        val lastFetched = courseDetailFetchedAt[course.id]
        if (lastFetched != null &&
            System.currentTimeMillis() - lastFetched < DETAIL_FRESH_TTL_MS &&
            _courseDetails.value[course.id]?.isLoading == false
        ) {
            return
        }

        viewModelScope.launch {
            val cacheKey = "course_detail_${course.id}"
            val cached = cacheStore.getJson(cacheKey, CourseDetailCacheSnapshot.serializer())
            if (cached != null) {
                _courseDetails.update { map ->
                    map + (course.id to CourseDetailUiState(
                        isLoading = true,
                        homeworks = cached.data.homeworks,
                        coursewares = cached.data.coursewares,
                        bulletins = cached.data.bulletins,
                    ))
                }
            } else {
                _courseDetails.update { map ->
                    map + (course.id to CourseDetailUiState(isLoading = true))
                }
            }

            coroutineScope {
                val hwDeferred = async { currentApi.getCourseHomeworks(course.id, course.name) }
                val cwDeferred = async { currentApi.getCoursewares(course.id) }
                val blDeferred = async { currentApi.getCourseBulletins(course.id) }

                val hws = hwDeferred.await().getOrElse { cached?.data?.homeworks.orEmpty() }
                val cws = cwDeferred.await().getOrElse { cached?.data?.coursewares.orEmpty() }
                val bls = blDeferred.await().getOrElse { cached?.data?.bulletins.orEmpty() }

                courseDetailFetchedAt[course.id] = System.currentTimeMillis()

                cacheStore.putJson(
                    key = cacheKey,
                    value = CourseDetailCacheSnapshot(homeworks = hws, coursewares = cws, bulletins = bls),
                    serializer = CourseDetailCacheSnapshot.serializer(),
                )

                _courseDetails.update { map ->
                    map + (course.id to CourseDetailUiState(
                        isLoading = false,
                        homeworks = hws,
                        coursewares = cws,
                        bulletins = bls,
                    ))
                }
            }
        }
    }

    fun loadHomeworkDetail(homeworkId: Long) {
        val currentApi = api ?: return
        val userId = currentUserId ?: return

        val lastFetched = homeworkDetailFetchedAt[homeworkId]
        if (lastFetched != null &&
            System.currentTimeMillis() - lastFetched < HOMEWORK_DETAIL_FRESH_TTL_MS &&
            _homeworkDetails.value[homeworkId]?.detail != null &&
            _homeworkDetails.value[homeworkId]?.isLoading == false
        ) {
            return
        }

        val fallback = _uiState.value.homeworks.find { it.id == homeworkId }
            ?: _homeworkDetails.value[homeworkId]?.detail

        viewModelScope.launch {
            val cacheKey = "hw_detail_${userId}_$homeworkId"
            val cached = cacheStore.getJson(cacheKey, HomeworkItem.serializer())
            val initial = cached?.data ?: fallback
            _homeworkDetails.update { map ->
                map + (homeworkId to HomeworkDetailUiState(isLoading = true, detail = initial))
            }

            currentApi.getHomeworkDetail(homeworkId, userId, initial).fold(
                onSuccess = { rich ->
                    homeworkDetailFetchedAt[homeworkId] = System.currentTimeMillis()
                    cacheStore.putJson(cacheKey, rich, HomeworkItem.serializer())
                    _homeworkDetails.update { map ->
                        map + (homeworkId to HomeworkDetailUiState(isLoading = false, detail = rich))
                    }
                    _uiState.update { state ->
                        state.copy(
                            homeworks = state.homeworks.map { if (it.id == homeworkId) rich else it },
                        )
                    }
                },
                onFailure = { err ->
                    _homeworkDetails.update { map ->
                        map + (homeworkId to HomeworkDetailUiState(
                            isLoading = false,
                            detail = initial,
                            errorMessage = err.message,
                        ))
                    }
                },
            )
        }
    }

    suspend fun submitPasscodeCheckIn(rollcallId: Long, code: String): CheckInApiResult {
        if (_uiState.value.isDemoMode || currentUserId == null) {
            delay(500)
            return if (code == "0000") {
                CheckInApiResult.Error("签到码不正确（演示：0000 触发错误抖动）", isWrongCode = true)
            } else {
                CheckInApiResult.Success("密码签到成功（演示预览模式）")
            }
        }
        val currentApi = api ?: return CheckInApiResult.Error("网络客户端未就绪")
        val store = sessionStore ?: return CheckInApiResult.Error("会话存储未就绪")
        val deviceId = store.getOrCreateDeviceId()
        DebugLogStore.log("ROLLCALL", "提交密码签到 rollcallId=$rollcallId, digits=${code.length}")
        val result = currentApi.answerNumberRollcall(rollcallId, code, deviceId)
        when (result) {
            is CheckInApiResult.Success -> {
                DebugLogStore.log("ROLLCALL", "密码签到成功: ${result.message}")
                refreshRollcalls()
            }
            is CheckInApiResult.Error -> {
                DebugLogStore.log("ROLLCALL", "密码签到失败 code=${result.errorCode} msg=${result.message}", "ERR")
            }
        }
        return result
    }

    suspend fun submitRadarCheckIn(rollcallId: Long, position: RadarPosition): CheckInApiResult {
        if (_uiState.value.isDemoMode || currentUserId == null) {
            delay(500)
            return CheckInApiResult.Success("雷达定位签到成功（演示预览模式）")
        }
        val currentApi = api ?: return CheckInApiResult.Error("网络客户端未就绪")
        val store = sessionStore ?: return CheckInApiResult.Error("会话存储未就绪")
        val deviceId = store.getOrCreateDeviceId()
        DebugLogStore.log(
            "ROLLCALL",
            "提交雷达签到 rollcallId=$rollcallId provider=${position.provider.ifBlank { "unknown" }} acc=${position.accuracy?.toInt() ?: -1}m",
        )
        val result = currentApi.answerRadarRollcall(rollcallId, position, deviceId)
        when (result) {
            is CheckInApiResult.Success -> {
                DebugLogStore.log("ROLLCALL", "雷达签到成功: ${result.message}")
                refreshRollcalls()
            }
            is CheckInApiResult.Error -> {
                DebugLogStore.log("ROLLCALL", "雷达签到失败 code=${result.errorCode} msg=${result.message}", "ERR")
            }
        }
        return result
    }

    suspend fun submitQrCheckIn(rawQrContent: String): CheckInApiResult {
        val formatKind = when {
            rawQrContent.trim().startsWith("{") -> "JSON"
            rawQrContent.contains("_p=") -> "URL_JSON"
            rawQrContent.contains("p=") -> "URL_COMPACT"
            else -> "UNKNOWN"
        }
        val parsed = QrRollcallParser.parse(rawQrContent)
        if (parsed == null) {
            DebugLogStore.log("QR", "解析失败 format=$formatKind len=${rawQrContent.length}", "ERR")
            return CheckInApiResult.Error("未识别为有效的厦大畅课签到二维码")
        }
        DebugLogStore.log(
            "QR",
            "解析成功 format=$formatKind rollcallId=${parsed.rollcallId} courseId=${parsed.courseId} dataLen=${parsed.data.length}",
        )

        if (_uiState.value.isDemoMode || currentUserId == null) {
            delay(500)
            return CheckInApiResult.Success("已解析点名 #${parsed.rollcallId}（演示预览模式）")
        }

        val currentApi = api ?: return CheckInApiResult.Error("网络客户端未就绪")
        val store = sessionStore ?: return CheckInApiResult.Error("会话存储未就绪")
        val deviceId = store.getOrCreateDeviceId()
        val result = currentApi.answerQrRollcall(parsed.rollcallId, parsed.data, deviceId)
        when (result) {
            is CheckInApiResult.Success -> {
                DebugLogStore.log("QR", "扫码签到成功: ${result.message}")
                refreshRollcalls()
            }
            is CheckInApiResult.Error -> {
                DebugLogStore.log("QR", "扫码签到失败 code=${result.errorCode} msg=${result.message}", "ERR")
            }
        }
        return result
    }

    suspend fun submitHomeworkWithFiles(
        context: Context,
        homeworkId: Long,
        comment: String,
        pickedFiles: List<PickedLocalFile>,
        existingSubmissionId: Long?,
        onProgress: (Float, String) -> Unit,
    ): Result<Unit> {
        if (_uiState.value.isDemoMode || currentUserId == null) {
            for (i in 1..10) {
                onProgress(i / 10f, "演示模式模拟上传…")
                delay(70)
            }
            return Result.success(Unit)
        }

        val currentApi = api ?: return Result.failure(IllegalStateException("网络客户端未就绪"))
        val uploadedIds = mutableListOf<Long>()
        val total = pickedFiles.size.coerceAtLeast(1)

        pickedFiles.forEachIndexed { index, file ->
            onProgress(
                (index.toFloat() / total) * 0.8f,
                "正在准备并上传附件 (${index + 1}/${pickedFiles.size})：${file.name}",
            )
            val stagedFile = stageUriToTempFile(
                context = context,
                uri = Uri.parse(file.uriString),
                fileName = file.name,
            ).getOrElse {
                return Result.failure(it)
            }
            val uploaded = try {
                val videoMeta = extractVideoMetadataIfApplicable(
                    file = stagedFile,
                    fileName = file.name,
                    mimeType = file.mimeType,
                )
                currentApi.uploadHomeworkFile(
                    fileName = file.name,
                    mimeType = file.mimeType,
                    file = stagedFile,
                    videoMetadata = videoMeta,
                    onProgress = { filePct ->
                        onProgress(
                            ((index + filePct) / total) * 0.8f,
                            "正在上传附件 (${index + 1}/${pickedFiles.size})：${file.name}",
                        )
                    },
                )
            } finally {
                runCatching { stagedFile.delete() }
            }.getOrElse { return Result.failure(it) }
            uploadedIds.add(uploaded.id)
        }

        onProgress(0.90f, "正在提交作业至畅课平台…")
        val submitRes = currentApi.submitHomework(
            homeworkId = homeworkId,
            comment = comment,
            uploadIds = uploadedIds,
            existingSubmissionId = existingSubmissionId,
        )
        if (submitRes.isSuccess) {
            onProgress(1.0f, "提交成功")
            homeworkDetailFetchedAt.remove(homeworkId)
            loadHomeworkDetail(homeworkId)
            refreshAll()
        }
        return submitRes
    }

    suspend fun resolveAttachmentUrl(uploadId: Long): Result<String> {
        val currentApi = api ?: return Result.failure(IllegalStateException("请先登录统一身份认证"))
        return currentApi.getUploadDownloadUrl(uploadId)
    }

    suspend fun resolveAttachmentPreview(uploadId: Long, fileName: String): Result<AttachmentPreviewInfo> {
        if (_uiState.value.isDemoMode || currentUserId == null || uploadId <= 0L) {
            return Result.success(
                AttachmentPreviewInfo(
                    uploadId = uploadId,
                    fileName = fileName,
                    fileType = fileName.substringAfterLast('.', "").uppercase().ifBlank { "FILE" },
                ),
            )
        }
        val currentApi = api ?: return Result.failure(IllegalStateException("请先登录统一身份认证"))
        return currentApi.resolveAttachmentPreview(uploadId, fileName)
    }

    suspend fun downloadPreviewFile(url: String, destFile: File): Result<File> {
        val currentApi = api ?: return Result.failure(IllegalStateException("请先登录统一身份认证"))
        return currentApi.downloadUrlToFile(url, destFile)
    }

    fun syncCookiesToWebView() {
        authClientRef?.syncCookiesToWebView()
    }

    fun loadAllRollcallHistory(forceRefresh: Boolean = false) {
        if (_uiState.value.isDemoMode || currentUserId == null) {
            _rollcallHistory.value = RollcallHistoryUiState(
                isLoading = false,
                records = DemoData.rollcallHistory,
                lastSyncText = "演示考勤数据",
            )
            return
        }
        val currentApi = api ?: return
        val userId = currentUserId ?: return
        val courses = _uiState.value.courses
        val semesterKey = _uiState.value.selectedSemesterId ?: 0L
        val cacheKey = "rollcall_history_${userId}_$semesterKey"

        if (!forceRefresh) {
            if (_rollcallHistory.value.isLoading) return
            if (rollcallHistoryFetchedAt > 0L &&
                System.currentTimeMillis() - rollcallHistoryFetchedAt < DETAIL_FRESH_TTL_MS &&
                _rollcallHistory.value.records.isNotEmpty()
            ) {
                return
            }
        }

        viewModelScope.launch {
            val cached = cacheStore.getJson(cacheKey, RollcallHistoryCacheSnapshot.serializer())
            if (cached != null) {
                _rollcallHistory.update {
                    it.copy(
                        isLoading = true,
                        records = cached.data.records,
                        errorMessage = null,
                        lastSyncText = "缓存 · ${formatClock(cached.updatedAtMillis)}",
                    )
                }
            } else {
                _rollcallHistory.update {
                    it.copy(
                        isLoading = true,
                        records = if (forceRefresh) it.records else emptyList(),
                        errorMessage = null,
                    )
                }
            }

            try {
                if (courses.isEmpty()) {
                    _rollcallHistory.update {
                        it.copy(isLoading = false, records = emptyList(), lastSyncText = "当前学期暂无课程")
                    }
                    return@launch
                }

                val sem = Semaphore(10)
                val allRecords = coroutineScope {
                    courses.map { course ->
                        async {
                            sem.withPermit {
                                currentApi.getCourseRollcallsOfStudent(course.id, course.name, userId)
                                    .getOrElse { emptyList() }
                            }
                        }
                    }.awaitAll().flatten()
                }

                val sorted = allRecords
                    .distinctBy { "${it.courseId}_${it.id}" }
                    .sortedByDescending {
                        TimeFormatUtils.parseIsoInstant(it.rollcallTimeIso)?.toEpochMilli() ?: it.id
                    }

                rollcallHistoryFetchedAt = System.currentTimeMillis()
                cacheStore.putJson(
                    key = cacheKey,
                    value = RollcallHistoryCacheSnapshot(records = sorted),
                    serializer = RollcallHistoryCacheSnapshot.serializer(),
                )

                val syncLabel = "已同步 · ${formatClock(System.currentTimeMillis())}"
                _rollcallHistory.update {
                    it.copy(
                        isLoading = false,
                        records = sorted,
                        errorMessage = null,
                        lastSyncText = syncLabel,
                    )
                }
                DebugLogStore.log("ROLLCALL", "Synced rollcall history count=${sorted.size} across ${courses.size} courses")
            } catch (e: Exception) {
                DebugLogStore.log("ROLLCALL", "loadAllRollcallHistory failed: ${e.message}", "ERR")
                _rollcallHistory.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = e.message ?: "获取签到记录失败",
                    )
                }
            }
        }
    }

    fun resolvePickedFile(context: Context, uri: Uri): PickedLocalFile {
        var name = "附件_${System.currentTimeMillis()}"
        var size = 0L
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
            }
        }
        if (size <= 0L) {
            size = runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    afd.length.takeIf { it > 0L }
                }
            }.getOrNull() ?: 0L
        }
        val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
        return PickedLocalFile(
            uriString = uri.toString(),
            name = name,
            sizeBytes = size,
            mimeType = mime,
        )
    }

    private suspend fun stageUriToTempFile(
        context: Context,
        uri: Uri,
        fileName: String,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val tmpDir = File(context.cacheDir, "upload_tmp").apply { mkdirs() }
            val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
            tmpDir.listFiles()?.forEach { stale ->
                if (stale.lastModified() < cutoff) stale.delete()
            }
            val safeName = fileName.replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_")
                .takeLast(80)
                .ifBlank { "upload.bin" }
            val dest = File(tmpDir, "stage_${System.nanoTime()}_$safeName")
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            output.write(buf, 0, read)
                        }
                    }
                } ?: error("无法读取选中的文件")
                if (!dest.exists() || dest.length() <= 0L) {
                    error("所选文件内容为空，无法上传")
                }
                dest
            } catch (t: Throwable) {
                dest.delete()
                throw t
            }
        }
    }

    private suspend fun extractVideoMetadataIfApplicable(
        file: File,
        fileName: String,
        mimeType: String,
    ): VideoUploadMetadata? = withContext(Dispatchers.IO) {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val isVideo = mimeType.startsWith("video/", ignoreCase = true) ||
            ext in setOf("mp4", "mov", "m4v", "mkv", "webm", "avi", "3gp")
        if (!isVideo) return@withContext null
        runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toDoubleOrNull() ?: 0.0
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 0
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 0
                if (durationMs > 0.0) {
                    VideoUploadMetadata(
                        durationSeconds = durationMs / 1000.0,
                        width = width,
                        height = height,
                    )
                } else {
                    null
                }
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrNull()
    }

    fun indexAllCoursesForSearch() {
        val currentApi = api ?: return
        if (currentUserId == null || _isIndexingSearch.value) return
        val courses = _uiState.value.courses
        if (courses.isEmpty()) return

        viewModelScope.launch {
            _isIndexingSearch.value = true
            try {
                val sem = Semaphore(6)
                val existing = _courseDetails.value
                val targets = courses.filter { existing[it.id] == null }
                if (targets.isNotEmpty()) {
                    coroutineScope {
                        val loaded = targets.map { course ->
                            async {
                                sem.withPermit {
                                    val cacheKey = "course_detail_${course.id}"
                                    val (hws, cws, bls) = coroutineScope {
                                        val hwDef = async { currentApi.getCourseHomeworks(course.id, course.name).getOrElse { emptyList() } }
                                        val cwDef = async { currentApi.getCoursewares(course.id).getOrElse { emptyList() } }
                                        val blDef = async { currentApi.getCourseBulletins(course.id).getOrElse { emptyList() } }
                                        Triple(hwDef.await(), cwDef.await(), blDef.await())
                                    }
                                    courseDetailFetchedAt[course.id] = System.currentTimeMillis()
                                    cacheStore.putJson(
                                        key = cacheKey,
                                        value = CourseDetailCacheSnapshot(
                                            homeworks = hws,
                                            coursewares = cws,
                                            bulletins = bls,
                                        ),
                                        serializer = CourseDetailCacheSnapshot.serializer(),
                                    )
                                    course.id to CourseDetailUiState(
                                        isLoading = false,
                                        homeworks = hws,
                                        coursewares = cws,
                                        bulletins = bls,
                                    )
                                }
                            }
                        }.awaitAll()
                        _courseDetails.update { it + loaded }
                    }
                }
            } finally {
                _isIndexingSearch.value = false
            }
        }
    }

    private suspend fun publishWidgetSnapshot(
        isLoggedIn: Boolean,
        homeworks: List<HomeworkItem>,
        updatedAtText: String,
    ) {
        val pending = homeworks
            .filter { it.status == HomeworkStatus.PENDING }
            .map { hw ->
                WidgetDdlItem(
                    id = hw.id,
                    courseName = hw.courseName,
                    title = hw.title,
                    deadlineText = hw.deadlineText,
                    remainingText = hw.remainingText,
                    endTimeIso = hw.endTimeIso,
                    urgency = hw.urgency,
                )
            }
        val snapshot = WidgetDdlSnapshot(
            isLoggedIn = isLoggedIn,
            pendingCount = pending.size,
            items = pending.take(8),
            updatedAtText = updatedAtText,
        )
        cacheStore.putJson(
            key = DdlReminderWorker.WIDGET_SNAPSHOT_KEY,
            value = snapshot,
            serializer = WidgetDdlSnapshot.serializer(),
        )
        val ctx = getApplication<Application>().applicationContext
        DdlGlanceWidget.updateAllWidgets(ctx)
        if (remindersEnabled && isLoggedIn && pending.isNotEmpty()) {
            DdlNotificationHelper.dispatchPendingReminders(ctx, pending)
        }
    }

    private fun dashboardCacheKey(userId: Long) = "dashboard_v1_$userId"

    private fun formatClock(millis: Long): String =
        SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(millis))
}
