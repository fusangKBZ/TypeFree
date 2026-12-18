package com.typefree.ime.ime.engine

import android.content.Context
import com.typefree.core.ime.enhancer.BriefPrefixIndex
import com.typefree.core.ime.enhancer.OpenWordFrequencyTable
import com.typefree.core.ime.enhancer.DirectCommandEngine
import com.typefree.core.ime.enhancer.RimeCodeProber
import com.typefree.core.ime.enhancer.ShadowDictManager
import com.typefree.core.ime.importer.CustomUserPhraseFileEditor
import com.typefree.core.ime.importer.ImportMode
import com.typefree.core.ime.importer.SchemaImportResult
import com.typefree.core.ime.importer.SchemaPackageImporter
import com.typefree.core.ime.importer.SubDictToggleManager
import com.typefree.core.ime.lexicon.CuratedLexiconCatalog
import com.typefree.core.ime.lexicon.CuratedLexiconPackSpec
import com.typefree.core.ime.lexicon.ExternalLexiconParseResult
import com.typefree.core.ime.lexicon.ExternalLexiconParser
import com.typefree.core.ime.lexicon.LexiconWordEntry
import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.core.ime.lexicon.RemoteLexiconCatalog
import com.typefree.core.ime.lexicon.RemoteLexiconFormat
import com.typefree.core.ime.lexicon.RemoteLexiconPreset
import com.typefree.core.ime.lexicon.RemoteLexiconSourcePart
import com.typefree.core.ime.lexicon.ScelParser
import com.typefree.core.ime.lexicon.UserLexiconDescriptor
import com.typefree.core.ime.lexicon.UserLexiconSource
import com.typefree.core.ime.lexicon.UserRimeLexiconManager
import com.typefree.core.ime.overlay.SymbolTrie
import com.typefree.core.ime.profile.SchemaInspector
import com.typefree.core.ime.profile.SchemaProfile
import com.typefree.core.ime.profile.TypeFreeTomlParser
import com.typefree.ime.BuildConfig
import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.v2.Tdat2DeltaWriter
import com.typefree.imecore.TypeNeoV2Bridge
import com.typefree.rime.NeuralRerankerBridge
import com.typefree.rime.RimeBridge
import com.typefree.rime.RimeSessionClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.lang.ref.SoftReference
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

sealed interface LiveLexiconSyncResult {
    data class Updated(val descriptor: UserLexiconDescriptor) : LiveLexiconSyncResult
    data class AlreadyUpToDate(val descriptor: UserLexiconDescriptor) : LiveLexiconSyncResult
}

sealed interface RimeDeploymentState {
    data object Idle : RimeDeploymentState

    data class Deploying(
        val progress: Float,
        val message: String
    ) : RimeDeploymentState

    data class Ready(
        val wordCount: Int,
        val hasFullRimeIce: Boolean,
        val activeSchemaId: String,
        val customSchemaName: String? = null,
        val deployDurationMs: Long = 0L,
        val hasExtRimeIce: Boolean = false,
        val hasTencentRimeIce: Boolean = false,
        val activeGrammarModelId: String? = null,
        val activeNeuralModelId: String? = null
    ) : RimeDeploymentState

    data class Error(
        val message: String
    ) : RimeDeploymentState
}

/**
 * Manages `filesDir/rime/shared` and `filesDir/rime/user`, background `librime` deployment,
 * SHA-256-verified on-demand `rime-ice` full lexicon downloading, and `.zip` Rime schema importing.
 */
class RimeDataManager(
    val sharedDir: File,
    val userDir: File,
    val rimeBridge: RimeSessionClient = RimeBridge(),
    private val appContext: Context? = null
) {
    constructor(context: Context, rimeBridge: RimeSessionClient = RimeBridge()) : this(
        sharedDir = File(context.filesDir, "rime/shared"),
        userDir = File(context.filesDir, "rime/user"),
        rimeBridge = rimeBridge,
        appContext = context.applicationContext
    )

    private val _deploymentState = MutableStateFlow<RimeDeploymentState>(RimeDeploymentState.Idle)
    val deploymentState: StateFlow<RimeDeploymentState> = _deploymentState.asStateFlow()

    private val _metadataVersion = MutableStateFlow(0L)
    val metadataVersion: StateFlow<Long> = _metadataVersion.asStateFlow()

    private val _flypy14GrammarMode = MutableStateFlow(readPersistedFlypy14GrammarMode())
    val flypy14GrammarMode: StateFlow<Flypy14GrammarMode> = _flypy14GrammarMode.asStateFlow()

    private val backgroundReloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var activeSchemaProfile: SchemaProfile = SchemaProfile.defaultSentencePinyin()
        private set

    @Volatile
    var activeBriefIndex: BriefPrefixIndex = BriefPrefixIndex.empty()
        private set

    @Volatile
    var activeSymbolTrie: SymbolTrie = SymbolTrie.defaultXiaohe()
        private set

    private val deployLock = Any()

    @Volatile
    var activeReverseLookupMap: Map<String, List<String>> = emptyMap()
        private set

    @Volatile
    var activeLiveWordFrequencyLookup: ((String) -> Int)? = null
        private set

    val v2DeltaDir: File
        get() = File(userDir, "typeneo_v2_deltas")

    @Volatile
    var skipRimeRebuildWhenV2Active: () -> Boolean = { false }

    /**
     * Builds (or refreshes) a Layer-1 `TDAT2` delta shard for [descriptor] and hot-mounts it into
     * Engine v2 (`TypeNeoV2Bridge.mountDeltaShard`) in `< 50 ms` without touching Rime tables.
     */
    fun syncV2DeltaShardForDescriptor(descriptor: UserLexiconDescriptor): File? {
        if (!descriptor.enabled) {
            unmountV2DeltaShard(descriptor.id)
            return null
        }
        val dictFile = File(sharedDir, descriptor.relativeFilePath)
        if (!dictFile.isFile || dictFile.length() <= 0L) return null
        val deltaDir = v2DeltaDir.apply { mkdirs() }
        val safeId = descriptor.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val outFile = File(deltaDir, "$safeId.tdat")
        val flags = when (descriptor.source) {
            UserLexiconSource.REMOTE_OPEN_SOURCE,
            UserLexiconSource.CURATED_PACK -> Tdat2DeltaWriter.ENTRY_IS_HOTWORD
            UserLexiconSource.CONTACTS,
            UserLexiconSource.GBOARD,
            UserLexiconSource.SOGOU_SCEL,
            UserLexiconSource.RIME_DICT,
            UserLexiconSource.PLAIN_TEXT -> Tdat2DeltaWriter.ENTRY_IS_USER
        }
        val summary = runCatching {
            Tdat2DeltaWriter.buildDeltaFromRimeDictFile(
                dictFile = dictFile,
                outFile = outFile,
                shardName = descriptor.id,
                sourceFormat = descriptor.source.name.lowercase(),
                defaultFlags = flags
            )
        }.getOrNull() ?: return null
        if (summary.byteSize > 0 && outFile.isFile) {
            TypeNeoV2Bridge.mountDeltaShard(descriptor.id, outFile.absolutePath)
            return outFile
        }
        return null
    }

    fun unmountV2DeltaShard(shardId: String) {
        if (shardId.isBlank()) return
        TypeNeoV2Bridge.unmountDeltaShard(shardId)
        val safeId = shardId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        runCatching { File(v2DeltaDir, "$safeId.tdat").delete() }
    }

    fun mountAllEnabledV2DeltaShards(): Int {
        var mounted = 0
        for (desc in runCatching { listUserLexicons() }.getOrDefault(emptyList())) {
            if (!desc.enabled) continue
            val safeId = desc.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val existing = File(v2DeltaDir, "$safeId.tdat")
            val dictFile = File(sharedDir, desc.relativeFilePath)
            val needsRebuild = !existing.isFile ||
                existing.length() <= 0L ||
                (dictFile.isFile && dictFile.lastModified() > existing.lastModified())
            val mountedFile = if (needsRebuild) {
                syncV2DeltaShardForDescriptor(desc)
            } else {
                if (TypeNeoV2Bridge.mountDeltaShard(desc.id, existing.absolutePath)) existing else null
            }
            if (mountedFile != null) mounted++
        }
        return mounted
    }

    @Volatile
    private var cachedOpenWordFrequencyMap: Map<String, Int>? = null

    @Volatile
    private var cachedPinyinConverterRef: SoftReference<LocalHanziPinyinConverter>? = null

    data class ContactsImportSummary(
        val descriptor: UserLexiconDescriptor?,
        val importedCount: Int,
        val skippedCount: Int
    )

    internal var personalLexicon: Flypy14PersonalLexicon = Flypy14PersonalLexicon.shared

    internal var graphIndex: Flypy14GraphIndex = Flypy14GraphIndex.shared

    fun getUserLexiconManager(): UserRimeLexiconManager = UserRimeLexiconManager(sharedDir)

    fun refreshPersonalLexiconAsync() {
        personalLexicon.scheduleRefresh(sharedDir)
    }

    private fun graphIndexCacheDir(): File? {
        val ctx = appContext ?: return null
        return File(ctx.cacheDir, Flypy14GraphIndex.CACHE_DIR_NAME)
    }

    fun refreshGraphIndexAsync() {
        graphIndex.scheduleRefresh(sharedDir, cacheDir = graphIndexCacheDir())
    }

    fun listUserLexicons(): List<UserLexiconDescriptor> = getUserLexiconManager().listLexicons()

    fun listCuratedLexiconPacks(): List<CuratedLexiconPackSpec> = CuratedLexiconCatalog.allPacks()

    fun listRemoteOpenLexiconPresets(): List<RemoteLexiconPreset> = RemoteLexiconCatalog.allPresets()

    fun isCuratedLexiconPackEnabled(packId: String): Boolean {
        return getUserLexiconManager().findLexicon(packId)?.enabled == true
    }

    private fun getOrLoadPinyinConverter(): LocalHanziPinyinConverter {
        cachedPinyinConverterRef?.get()?.takeIf { it.charCount > 0 }?.let { return it }
        val charFile = File(sharedDir, CHAR_DICT_RELATIVE_PATH)
        val baseFile = File(sharedDir, BASE_DICT_RELATIVE_PATH)
        if (!charFile.isFile) {
            extractBuiltInAssetsIfNeeded(forceOverwrite = false)
        }
        val loaded = LocalHanziPinyinConverter.loadFromFiles(
            charDictFile = charFile,
            phraseDictFile = baseFile.takeIf { it.isFile }
        )
        if (loaded.charCount > 0) {
            cachedPinyinConverterRef = SoftReference(loaded)
        }
        return loaded
    }

    private fun getOrLoadOpenWordFrequencyMap(): Map<String, Int> {
        cachedOpenWordFrequencyMap?.let { return it }
        val loaded = OpenWordFrequencyTable.loadFromRimeDictFiles(
            listOf(
                File(sharedDir, BASE_DICT_RELATIVE_PATH),
                File(sharedDir, CHAR_DICT_RELATIVE_PATH)
            )
        )
        if (loaded.isNotEmpty()) {
            cachedOpenWordFrequencyMap = loaded
        }
        return loaded
    }

    val isReady: Boolean
        get() = _deploymentState.value is RimeDeploymentState.Ready

    fun hasFullRimeIceDictionary(): Boolean {
        val marker = File(sharedDir, FULL_DICT_MARKER_FILENAME)
        val baseDict = File(sharedDir, BASE_DICT_RELATIVE_PATH)
        return marker.exists() || (baseDict.exists() && baseDict.length() > 2_000_000L)
    }

    fun hasExtRimeIceDictionary(): Boolean {
        val extDict = File(sharedDir, EXT_DICT_RELATIVE_PATH)
        return extDict.isFile && extDict.length() > 500_000L
    }

    fun hasTencentRimeIceDictionary(): Boolean {
        val tencentDict = File(sharedDir, TENCENT_DICT_RELATIVE_PATH)
        return tencentDict.isFile && tencentDict.length() > 1_000_000L
    }

    fun installedGrammarModelId(): String? {
        if (!sharedDir.isDirectory) return null
        val gramFile = sharedDir.listFiles().orEmpty()
            .filter {
                it.isFile &&
                    it.name.endsWith(".gram") &&
                    GrammarModelPolicy.hasValidGramHeader(it)
            }
            .sortedByDescending { it.lastModified() }
            .firstOrNull()
        return gramFile?.name?.removeSuffix(".gram")
    }

    /**
     * Returns resume progress in `(0f, 1f)` if a valid partial `.gram.part` exists for [preset],
     * or `null` when no resumable partial download is present.
     */
    fun grammarPartialProgress(preset: GrammarModelPreset): Float? {
        if (!sharedDir.isDirectory) return null
        val cleanId = preset.id.trim().removeSuffix(".gram")
        val partFile = File(sharedDir, "$cleanId.gram.part")
        if (!partFile.isFile || partFile.length() <= 0L) return null
        if (partFile.length() >= GrammarModelPolicy.MIN_GRAM_FILE_BYTES &&
            !GrammarModelPolicy.hasValidGramHeader(partFile)
        ) {
            return null
        }
        val metaTotal = readGrammarPartMeta(File(sharedDir, "$cleanId.gram.part.meta"))?.first
        val total = metaTotal?.takeIf { it > 0L } ?: preset.expectedBytes
        if (total <= 0L || partFile.length() >= total) return null
        return (partFile.length().toFloat() / total.toFloat()).coerceIn(0.01f, 0.99f)
    }

    private fun readGrammarPartMeta(metaFile: File): Pair<Long, String?>? {
        if (!metaFile.isFile) return null
        return runCatching {
            val lines = metaFile.readLines(Charsets.UTF_8)
            val total = lines.getOrNull(0)?.trim()?.toLongOrNull() ?: -1L
            val etag = lines.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
            if (total > 0L || etag != null) total to etag else null
        }.getOrNull()
    }

    private fun writeGrammarPartMeta(metaFile: File, totalBytes: Long, etag: String?) {
        runCatching {
            metaFile.writeText(
                buildString {
                    appendLine(totalBytes)
                    if (!etag.isNullOrBlank()) appendLine(etag.trim())
                },
                Charsets.UTF_8
            )
        }
    }

    private fun cleanupGrammarPartFiles(excludeCleanId: String? = null) {
        if (!sharedDir.isDirectory) return
        sharedDir.listFiles().orEmpty().forEach { f ->
            if (!f.isFile) return@forEach
            val isPart = f.name.endsWith(".gram.part") ||
                f.name.endsWith(".gram.part.meta") ||
                f.name.endsWith(".gram.tmp")
            if (isPart) {
                val keep = excludeCleanId != null &&
                    (f.name == "$excludeCleanId.gram.part" || f.name == "$excludeCleanId.gram.part.meta")
                if (!keep) runCatching { f.delete() }
            }
        }
    }

    fun installedNeuralModelFile(): File? {
        if (!sharedDir.isDirectory) return null
        return sharedDir.listFiles().orEmpty()
            .filter {
                it.isFile &&
                    it.name.endsWith(".safetensors") &&
                    NeuralRerankerPolicy.hasValidSafetensorsHeader(it)
            }
            .sortedByDescending { it.lastModified() }
            .firstOrNull()
    }

    fun installedNeuralModelId(): String? =
        installedNeuralModelFile()?.name?.removeSuffix(".safetensors")

    /**
     * Synchronizes the native C++17 ARM64 NEON `NeuralRerankerBridge` with the active
     * `.safetensors` file in [sharedDir] (mmap load on presence, unload on absence).
     */
    fun syncNeuralRerankerRuntime(): Boolean {
        val file = installedNeuralModelFile()
        return if (file != null) {
            val classicOk = NeuralRerankerBridge.loadModel(file.absolutePath)
            val v2Ok = TypeNeoV2Bridge.loadNeuralModel(file.absolutePath)
            classicOk || v2Ok
        } else {
            NeuralRerankerBridge.unloadModel()
            TypeNeoV2Bridge.unloadNeuralModel()
            false
        }
    }

    fun neuralPartialProgress(preset: NeuralModelPreset): Float? {
        if (!sharedDir.isDirectory) return null
        val cleanId = sanitizeNeuralModelId(preset.id)
        val partFile = File(sharedDir, "$cleanId.safetensors.part")
        if (!partFile.isFile || partFile.length() <= 0L) return null
        val metaTotal = readGrammarPartMeta(File(sharedDir, "$cleanId.safetensors.part.meta"))?.first
        val total = metaTotal?.takeIf { it > 0L } ?: preset.expectedBytes
        if (total <= 0L || partFile.length() >= total) return null
        return (partFile.length().toFloat() / total.toFloat()).coerceIn(0.01f, 0.99f)
    }

    private fun sanitizeNeuralModelId(modelId: String): String {
        val cleanId = modelId.trim().removeSuffix(".safetensors")
        require(cleanId.isNotEmpty() && !cleanId.contains("/") && !cleanId.contains("..")) {
            "非法神经模型名称: $modelId"
        }
        return cleanId
    }

    private fun cleanupNeuralPartFiles(excludeCleanId: String? = null) {
        if (!sharedDir.isDirectory) return
        sharedDir.listFiles().orEmpty().forEach { f ->
            if (!f.isFile) return@forEach
            val isPart = f.name.endsWith(".safetensors.part") ||
                f.name.endsWith(".safetensors.part.meta") ||
                f.name.endsWith(".safetensors.tmp")
            if (isPart) {
                val keep = excludeCleanId != null &&
                    (f.name == "$excludeCleanId.safetensors.part" || f.name == "$excludeCleanId.safetensors.part.meta")
                if (!keep) runCatching { f.delete() }
            }
        }
    }

    private fun buildReadyState(
        wordCount: Int,
        deployDurationMs: Long,
        customSchemaName: String? = readCustomSchemaName()
    ): RimeDeploymentState.Ready {
        return RimeDeploymentState.Ready(
            wordCount = wordCount,
            hasFullRimeIce = hasFullRimeIceDictionary(),
            activeSchemaId = rimeBridge.activeSchemaId,
            customSchemaName = customSchemaName,
            deployDurationMs = deployDurationMs,
            hasExtRimeIce = hasExtRimeIceDictionary(),
            hasTencentRimeIce = hasTencentRimeIceDictionary(),
            activeGrammarModelId = installedGrammarModelId(),
            activeNeuralModelId = installedNeuralModelId()
        )
    }

    fun hasCustomSchemaImported(): Boolean {
        val meta = File(sharedDir, CUSTOM_SCHEMA_META_FILENAME)
        return meta.exists() && meta.length() > 0L
    }

    fun hasXiaoheSchemaInstalled(): Boolean = File(sharedDir, "flypy.schema.yaml").exists()

    fun resolveCustomSchemaId(): String {
        val idFile = File(sharedDir, CUSTOM_SCHEMA_ID_FILENAME)
        if (idFile.exists()) {
            val saved = runCatching { idFile.readText(Charsets.UTF_8).trim() }.getOrNull()
            if (!saved.isNullOrBlank()) return saved
        }
        val builtinSchemas = setOf(
            "rime_ice.schema.yaml",
            "t9.schema.yaml",
            "double_pinyin_flypy.schema.yaml",
            "double_pinyin_flypy_14.schema.yaml",
            "flypy.schema.yaml"
        )
        val customSchemaFile = sharedDir.listFiles().orEmpty()
            .filter {
                it.isFile &&
                    it.name.endsWith(".schema.yaml") &&
                    it.name !in builtinSchemas &&
                    !it.name.endsWith("dz.schema.yaml")
            }
            .sortedBy { it.name }
            .firstOrNull()
        if (customSchemaFile != null) {
            val parsedId = parseSchemaMetadata(customSchemaFile).first
            if (!parsedId.isNullOrBlank()) return parsedId
        }
        val activeId = activeSchemaProfile.schemaId
        if (activeId.isNotBlank() && activeId != "rime_ice" && activeId != "t9" && activeId != "double_pinyin_flypy" && activeId != "double_pinyin_flypy_14") {
            return activeId
        }
        return if (hasXiaoheSchemaInstalled()) "flypy" else "custom"
    }

    fun isSchemeHandledByEnhancedEngine(scheme: InputScheme): Boolean = false

    fun activateEnhancedSchemeSync(scheme: InputScheme): Boolean = false

    data class InstalledCustomSchema(
        val schemaId: String,
        val displayName: String
    )

    fun listInstalledCustomSchemas(): List<InstalledCustomSchema> = emptyList()

    fun selectCustomSchemaSync(schemaId: String): Boolean = false

    fun readCustomSchemaName(): String? {
        val meta = File(sharedDir, CUSTOM_SCHEMA_META_FILENAME)
        if (!meta.exists()) return null
        return runCatching { meta.readText(Charsets.UTF_8).trim().ifEmpty { null } }.getOrNull()
    }

    /**
     * Extracts built-in `iDvel/rime-ice` schemas and dictionaries into [sharedDir]
     * and runs `librime` deployment (`RimeStartMaintenance` + `build/<schema>.bin` generation).
     */
    fun deployDefaultSync(initialScheme: InputScheme = InputScheme.RIME_PINYIN): RimeDeploymentState = synchronized(deployLock) {
        val t0 = System.currentTimeMillis()
        try {
            _deploymentState.value = RimeDeploymentState.Deploying(0.15f, "正在准备 Rime 共享词库目录…")
            sharedDir.mkdirs()
            userDir.mkdirs()

            extractBuiltInAssetsIfNeeded(forceOverwrite = false)
            syncRimeIceDictYaml()
            runCatching { refreshPersonalLexiconAsync() }
            runCatching { refreshGraphIndexAsync() }
            syncGrammarPatches(installedGrammarModelId())

            _deploymentState.value = RimeDeploymentState.Deploying(0.55f, "正在编译 librime 音节棱镜与词典表…")
            val schemaId = initialScheme.rimeSchemaId.ifBlank { "rime_ice" }
            ensureDefaultCustomYaml(sharedDir, primarySchemaId = schemaId)
            rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
            val ok = rimeBridge.deploy(schemaId)
            if (!ok && rimeBridge.isNativeLoaded) {
                throw IllegalStateException("librime 原生部署未完成 ($schemaId)")
            }
            runCatching { syncNeuralRerankerRuntime() }

            val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            val ready = buildReadyState(
                wordCount = rimeBridge.wordCount,
                deployDurationMs = elapsed
            )
            _deploymentState.value = ready
            ready
        } catch (e: Exception) {
            val err = RimeDeploymentState.Error(e.message ?: "Rime 部署失败")
            _deploymentState.value = err
            err
        }
    }

    suspend fun ensureDefaultDeployed(initialScheme: InputScheme = InputScheme.RIME_PINYIN): RimeDeploymentState {
        val current = _deploymentState.value
        if (current is RimeDeploymentState.Ready) return current
        return withContext(Dispatchers.IO) {
            deployDefaultSync(initialScheme)
        }
    }

    /**
     * Imports a Rime schema package (`.zip`) containing `.schema.yaml`, `.dict.yaml`, `.yaml`, `.tsv`, or `.txt`
     * into [sharedDir] and triggers a hot re-deploy.
     */
    fun importRimeSchemaZipSync(zipInputStream: InputStream): RimeDeploymentState {
        val t0 = System.currentTimeMillis()
        return try {
            _deploymentState.value = RimeDeploymentState.Deploying(0.10f, "正在解压 Rime 方案包 (.zip)…")
            sharedDir.mkdirs()
            userDir.mkdirs()
            extractBuiltInAssetsIfNeeded(forceOverwrite = false)

            var extractedFiles = 0
            var detectedSchemaId: String? = null
            var detectedSchemaName: String? = null

            val canonicalTargetRoot = sharedDir.canonicalPath + File.separator
            ZipInputStream(zipInputStream).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val cleanRelative = entry.name
                            .replace('\\', '/')
                            .trimStart('/')
                        val rawName = File(cleanRelative).name
                        val lower = rawName.lowercase()
                        val isYamlOrDict = lower.endsWith(".yaml") ||
                            lower.endsWith(".tsv") ||
                            lower.endsWith(".txt")
                        val isLuaScript = lower.endsWith(".lua") &&
                            (cleanRelative == "rime.lua" || cleanRelative.startsWith("lua/"))
                        val isOpenccAsset = cleanRelative.startsWith("opencc/") && (
                            lower.endsWith(".json") ||
                                lower.endsWith(".ocd2") ||
                                lower.endsWith(".ocd") ||
                                lower.endsWith(".txt")
                            )
                        val isAllowed = isYamlOrDict || isLuaScript || isOpenccAsset
                        if (isAllowed && !rawName.startsWith(".") && !cleanRelative.contains("..")) {
                            val preserveRelativeDir = cleanRelative == "rime.lua" ||
                                cleanRelative.startsWith("cn_dicts/") ||
                                cleanRelative.startsWith("lua/") ||
                                cleanRelative.startsWith("opencc/")
                            val outFile = if (preserveRelativeDir) {
                                File(sharedDir, cleanRelative)
                            } else {
                                File(sharedDir, rawName)
                            }
                            outFile.parentFile?.mkdirs()
                            val canonicalOut = outFile.canonicalPath
                            if (!canonicalOut.startsWith(canonicalTargetRoot)) {
                                throw SecurityException("非法压缩包路径: ${entry.name}")
                            }
                            FileOutputStream(outFile).use { fos ->
                                zis.copyTo(fos)
                            }
                            extractedFiles++

                            if (lower.endsWith(".schema.yaml")) {
                                val (sid, sname) = parseSchemaMetadata(outFile)
                                if (sid != null && detectedSchemaId == null) detectedSchemaId = sid
                                if (sname != null && detectedSchemaName == null) detectedSchemaName = sname
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            if (extractedFiles == 0) {
                throw IllegalArgumentException("压缩包内未找到有效的 Rime 词库或方案文件 (.yaml / .dict.yaml / .tsv / .txt)")
            }

            val metaLabel = detectedSchemaName ?: detectedSchemaId ?: "自定义 Rime 方案 ($extractedFiles 个文件)"
            File(sharedDir, CUSTOM_SCHEMA_META_FILENAME).writeText(metaLabel, Charsets.UTF_8)

            _deploymentState.value = RimeDeploymentState.Deploying(0.75f, "正在重新部署 Rime 方案「$metaLabel」…")
            val targetSchema = detectedSchemaId ?: rimeBridge.activeSchemaId
            File(sharedDir, CUSTOM_SCHEMA_ID_FILENAME).writeText(targetSchema, Charsets.UTF_8)
            runCatching { refreshGraphIndexAsync() }
            invalidateCompiledTableFiles()
            ensureDefaultCustomYaml(sharedDir, primarySchemaId = targetSchema)
            rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
            rimeBridge.deploy(targetSchema)

            val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            val ready = RimeDeploymentState.Ready(
                wordCount = rimeBridge.wordCount,
                hasFullRimeIce = hasFullRimeIceDictionary(),
                activeSchemaId = rimeBridge.activeSchemaId,
                customSchemaName = metaLabel,
                deployDurationMs = elapsed
            )
            _deploymentState.value = ready
            ready
        } catch (e: Exception) {
            val err = RimeDeploymentState.Error(e.message ?: "导入 Rime 方案包失败")
            _deploymentState.value = err
            throw e
        }
    }

    suspend fun importRimeSchemaZip(zipInputStream: InputStream): RimeDeploymentState {
        return withContext(Dispatchers.IO) {
            importRimeSchemaZipSync(zipInputStream)
        }
    }

    /**
     * Verifies the downloaded `rime-ice` `cn_dicts/base.dict.yaml` stream against [expectedSha256]
     * before replacing `cn_dicts/base.dict.yaml` and triggering `librime` table compilation.
     *
     * Rejects deployment with [SecurityException] and transitions [deploymentState] to
     * [RimeDeploymentState.Error] if the SHA-256 digest does not match.
     */
    fun installFullRimeIceFromStreamSync(
        inputStream: InputStream,
        expectedSha256: String = RIME_ICE_BASE_DICT_SHA256
    ): RimeDeploymentState {
        val t0 = System.currentTimeMillis()
        return try {
            sharedDir.mkdirs()
            userDir.mkdirs()
            extractBuiltInAssetsIfNeeded(forceOverwrite = false)

            _deploymentState.value = RimeDeploymentState.Deploying(0.40f, "正在校验雾凇拼音词库 SHA-256 签名…")
            val targetFile = File(sharedDir, BASE_DICT_RELATIVE_PATH)
            targetFile.parentFile?.mkdirs()
            val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")

            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var read = input.read(buffer)
                    while (read > 0) {
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        totalBytes += read
                        read = input.read(buffer)
                    }
                }
            }

            if (totalBytes <= 0L) {
                tmpFile.delete()
                throw IllegalArgumentException("下载的雾凇词库内容为空")
            }

            val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            val normalizedExpected = expectedSha256.trim().lowercase()
            if (normalizedExpected.isNotEmpty() && actualSha256 != normalizedExpected) {
                tmpFile.delete()
                throw SecurityException(
                    "词库 SHA-256 校验失败，已拒绝部署 (expected=${normalizedExpected.take(12)}…, actual=${actualSha256.take(12)}…)"
                )
            }

            val entryCount = countDictEntriesInFile(tmpFile)
            if (entryCount == 0) {
                tmpFile.delete()
                throw IllegalArgumentException("下载的雾凇词库格式无效（未找到有效词条）")
            }

            replaceFileAtomicallyOrInPlace(tmpFile, targetFile)
            File(sharedDir, FULL_DICT_MARKER_FILENAME).writeText(actualSha256, Charsets.UTF_8)
            syncRimeIceDictYaml()
            runCatching { refreshGraphIndexAsync() }
            syncGrammarPatches(installedGrammarModelId())

            _deploymentState.value = RimeDeploymentState.Deploying(0.80f, "正在编译完整雾凇词库 ($entryCount 词条)…")
            invalidateCompiledTableFiles()
            rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
            rimeBridge.deploy(rimeBridge.activeSchemaId)

            val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            val ready = buildReadyState(
                wordCount = rimeBridge.wordCount.takeIf { it > 0 } ?: entryCount,
                deployDurationMs = elapsed
            )
            _deploymentState.value = ready
            _metadataVersion.value++
            ready
        } catch (e: Exception) {
            val err = RimeDeploymentState.Error(e.message ?: "雾凇词库校验或部署失败")
            _deploymentState.value = err
            throw e
        }
    }

    /**
     * Downloads a single pinned file with SHA-256 verification and real-time progress reporting
     * into [targetFile] atomically via `.tmp`.
     */
    private fun downloadVerifiedFileSync(
        client: OkHttpClient,
        url: String,
        targetFile: File,
        expectedSha256: String,
        label: String,
        progressStart: Float,
        progressEnd: Float
    ): Long {
        targetFile.parentFile?.mkdirs()
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("$label 下载失败: HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IllegalStateException("$label 响应体为空")
            val contentLen = body.contentLength()
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            var lastReportMs = 0L

            try {
                body.byteStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        var read = input.read(buffer)
                        while (read > 0) {
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                            totalBytes += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 200L) {
                                lastReportMs = now
                                val frac = if (contentLen > 0L) {
                                    (totalBytes.toFloat() / contentLen.toFloat()).coerceIn(0f, 1f)
                                } else {
                                    0.5f
                                }
                                val pct = (frac * 100).toInt()
                                val mbDone = "%.1f".format(totalBytes / (1024.0 * 1024.0))
                                val detail = if (contentLen > 0L) {
                                    val mbTotal = "%.1f".format(contentLen / (1024.0 * 1024.0))
                                    "正在下载 $label ($mbDone / $mbTotal MB · $pct%)…"
                                } else {
                                    "正在下载 $label ($mbDone MB)…"
                                }
                                _deploymentState.value = RimeDeploymentState.Deploying(
                                    progress = progressStart + (progressEnd - progressStart) * frac,
                                    message = detail
                                )
                            }
                            read = input.read(buffer)
                        }
                    }
                }
            } catch (e: Exception) {
                tmpFile.delete()
                throw e
            }

            if (totalBytes <= 0L) {
                tmpFile.delete()
                throw IllegalStateException("$label 内容为空")
            }

            val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            val normalizedExpected = expectedSha256.trim().lowercase()
            if (normalizedExpected.isNotEmpty() && actualSha256 != normalizedExpected) {
                tmpFile.delete()
                throw SecurityException(
                    "$label SHA-256 校验失败 (expected=${normalizedExpected.take(12)}…, actual=${actualSha256.take(12)}…)"
                )
            }

            replaceFileAtomicallyOrInPlace(tmpFile, targetFile)
            return totalBytes
        }
    }

    private fun replaceFileAtomicallyOrInPlace(tmpFile: File, targetFile: File) {
        if (tmpFile.renameTo(targetFile)) return
        // On Windows, a concurrent background reader (personal lexicon / graph index scan) can
        // transiently block renameTo() or File.delete() inside kotlin.io.copyTo(overwrite=true).
        // Overwriting via FileOutputStream truncates in-place without unlinking the file handle.
        var lastErr: IOException? = null
        for (attempt in 0 until 5) {
            try {
                FileInputStream(tmpFile).use { input ->
                    FileOutputStream(targetFile, false).use { output ->
                        input.copyTo(output)
                        output.flush()
                    }
                }
                tmpFile.delete()
                return
            } catch (e: IOException) {
                lastErr = e
                if (attempt < 4) runCatching { Thread.sleep(25L * (attempt + 1)) }
            }
        }
        throw lastErr ?: IOException("Failed to replace ${targetFile.absolutePath}")
    }

    /**
     * Downloads the pinned upstream `iDvel/rime-ice` full standard suite (`base` + `ext` + `others`,
     * ~15.7 MB total, `tag 2026.06.30`) over HTTPS, verifies each file's SHA-256 digest, updates
     * `rime_ice.dict.yaml` import tables, and triggers `librime` deployment.
     */
    suspend fun downloadFullRimeIceDictionary(): RimeDeploymentState = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        try {
            sharedDir.mkdirs()
            userDir.mkdirs()
            extractBuiltInAssetsIfNeeded(forceOverwrite = false)

            val client = OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .build()

            _deploymentState.value = RimeDeploymentState.Deploying(
                progress = 0.05f,
                message = "正在从 GitHub 下载雾凇基础词库 (1/3)…"
            )
            downloadVerifiedFileSync(
                client = client,
                url = RIME_ICE_BASE_DICT_URL,
                targetFile = File(sharedDir, BASE_DICT_RELATIVE_PATH),
                expectedSha256 = RIME_ICE_BASE_DICT_SHA256,
                label = "雾凇基础词库 base (1/3)",
                progressStart = 0.05f,
                progressEnd = 0.25f
            )

            downloadVerifiedFileSync(
                client = client,
                url = RIME_ICE_EXT_DICT_URL,
                targetFile = File(sharedDir, EXT_DICT_RELATIVE_PATH),
                expectedSha256 = RIME_ICE_EXT_DICT_SHA256,
                label = "雾凇扩展词库 ext (2/3)",
                progressStart = 0.25f,
                progressEnd = 0.72f
            )

            downloadVerifiedFileSync(
                client = client,
                url = RIME_ICE_OTHERS_DICT_URL,
                targetFile = File(sharedDir, OTHERS_DICT_RELATIVE_PATH),
                expectedSha256 = RIME_ICE_OTHERS_DICT_SHA256,
                label = "雾凇补充词库 others (3/3)",
                progressStart = 0.72f,
                progressEnd = 0.76f
            )

            File(sharedDir, FULL_DICT_MARKER_FILENAME).writeText(RIME_ICE_BASE_DICT_SHA256, Charsets.UTF_8)
            syncRimeIceDictYaml()
            runCatching { refreshGraphIndexAsync() }
            syncGrammarPatches(installedGrammarModelId())

            val entryCount = countDictEntriesInFile(File(sharedDir, BASE_DICT_RELATIVE_PATH)) +
                countDictEntriesInFile(File(sharedDir, EXT_DICT_RELATIVE_PATH)) +
                countDictEntriesInFile(File(sharedDir, OTHERS_DICT_RELATIVE_PATH))
            _deploymentState.value = RimeDeploymentState.Deploying(
                progress = 0.82f,
                message = "正在编译完整雾凇词库 ($entryCount 词条，请稍候)…"
            )
            invalidateCompiledTableFiles()
            rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
            rimeBridge.deploy(rimeBridge.activeSchemaId)

            val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            val ready = buildReadyState(
                wordCount = rimeBridge.wordCount.takeIf { it > 0 } ?: entryCount,
                deployDurationMs = elapsed
            )
            _deploymentState.value = ready
            _metadataVersion.value++
            ready
        } catch (e: Exception) {
            val err = RimeDeploymentState.Error("下载或校验失败: ${e.message ?: "网络异常"}")
            _deploymentState.value = err
            throw e
        }
    }

    /**
     * Downloads the optional `iDvel/rime-ice` `cn_dicts/tencent.dict.yaml` (~17.3 MB)
     * with SHA-256 verification and mounts it into `rime_ice.dict.yaml`.
     */
    suspend fun downloadTencentRimeIceDictionary(): RimeDeploymentState = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        try {
            sharedDir.mkdirs()
            userDir.mkdirs()
            extractBuiltInAssetsIfNeeded(forceOverwrite = false)

            val client = OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .build()

            downloadVerifiedFileSync(
                client = client,
                url = RIME_ICE_TENCENT_DICT_URL,
                targetFile = File(sharedDir, TENCENT_DICT_RELATIVE_PATH),
                expectedSha256 = RIME_ICE_TENCENT_DICT_SHA256,
                label = "腾讯词向量扩展库",
                progressStart = 0.05f,
                progressEnd = 0.72f
            )

            syncRimeIceDictYaml()
            runCatching { refreshGraphIndexAsync() }
            syncGrammarPatches(installedGrammarModelId())

            _deploymentState.value = RimeDeploymentState.Deploying(
                progress = 0.80f,
                message = "正在编译腾讯词向量大词库（约需 10–25 秒）…"
            )
            invalidateCompiledTableFiles()
            rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
            rimeBridge.deploy(rimeBridge.activeSchemaId)

            val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            val ready = buildReadyState(
                wordCount = rimeBridge.wordCount,
                deployDurationMs = elapsed
            )
            _deploymentState.value = ready
            _metadataVersion.value++
            ready
        } catch (e: Exception) {
            val err = RimeDeploymentState.Error("腾讯词库下载或编译失败: ${e.message ?: "网络异常"}")
            _deploymentState.value = err
            throw e
        }
    }

    suspend fun removeTencentRimeIceDictionary(): RimeDeploymentState = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        runCatching { File(sharedDir, TENCENT_DICT_RELATIVE_PATH).delete() }
        runCatching { graphIndex.invalidateSource("tencent") }
        syncRimeIceDictYaml()
        runCatching { refreshGraphIndexAsync() }
        syncGrammarPatches(installedGrammarModelId())
        _deploymentState.value = RimeDeploymentState.Deploying(0.65f, "正在卸载腾讯词库并重新编译…")
        invalidateCompiledTableFiles()
        rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
        rimeBridge.deploy(rimeBridge.activeSchemaId)
        val ready = buildReadyState(
            wordCount = rimeBridge.wordCount,
            deployDurationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        )
        _deploymentState.value = ready
        _metadataVersion.value++
        ready
    }

    /**
     * Installs an octagram `.gram` language model stream into [sharedDir], verifies byte size,
     * `Rime::Grammar/` binary header, and optional SHA-256, cleans up older `.gram` files, writes
     * schema-tuned `grammar:` patches for all 4 schemes, and redeploys.
     */
    fun installGrammarModelFromStreamSync(
        modelId: String,
        inputStream: InputStream,
        expectedBytes: Long = -1L,
        label: String = modelId,
        expectedSha256: String? = null,
        isRollingTag: Boolean = false,
        minValidBytes: Long = GrammarModelPolicy.MIN_GRAM_FILE_BYTES,
        remoteContentLength: Long = -1L
    ): RimeDeploymentState = synchronized(deployLock) {
        val cleanId = sanitizeGrammarModelId(modelId)
        val t0 = System.currentTimeMillis()
        try {
            sharedDir.mkdirs()
            userDir.mkdirs()
            extractBuiltInAssetsIfNeeded(forceOverwrite = false)

            val tmpFile = File(sharedDir, "$cleanId.gram.tmp")
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            var lastReportMs = 0L
            val progressTargetBytes = remoteContentLength.takeIf { it > 0L } ?: expectedBytes

            try {
                inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var read = input.read(buffer)
                        while (read > 0) {
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            totalBytes += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 200L) {
                                lastReportMs = now
                                reportGrammarDownloadProgress(
                                    label = label,
                                    downloadedBytes = totalBytes,
                                    totalBytes = progressTargetBytes,
                                    resumed = false
                                )
                            }
                            read = input.read(buffer)
                        }
                    }
                }
            } catch (e: Exception) {
                tmpFile.delete()
                throw e
            }

            val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            activateStagedGrammarFileLocked(
                cleanId = cleanId,
                stagedFile = tmpFile,
                actualBytes = totalBytes,
                actualSha256 = actualSha256,
                label = label,
                presetExpectedBytes = expectedBytes,
                remoteContentLength = remoteContentLength,
                expectedSha256 = expectedSha256,
                isRollingTag = isRollingTag,
                minValidBytes = minValidBytes,
                startTimeMs = t0
            )
        } catch (e: Exception) {
            val err = RimeDeploymentState.Error("语法模型安装失败: ${e.message ?: "网络异常"}")
            _deploymentState.value = err
            throw e
        }
    }

    private fun sanitizeGrammarModelId(modelId: String): String {
        val cleanId = modelId.trim().removeSuffix(".gram")
        require(cleanId.isNotEmpty() && !cleanId.contains("/") && !cleanId.contains("..")) {
            "非法语法模型名称: $modelId"
        }
        return cleanId
    }

    private fun reportGrammarDownloadProgress(
        label: String,
        downloadedBytes: Long,
        totalBytes: Long,
        resumed: Boolean
    ) {
        val frac = if (totalBytes > 0L) {
            (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            0.5f
        }
        val pct = (frac * 100).toInt()
        val mbDone = "%.1f".format(downloadedBytes / (1024.0 * 1024.0))
        val verb = if (resumed) "正在续传语法模型" else "正在下载语法模型"
        val msg = if (totalBytes > 0L) {
            val mbTotal = "%.1f".format(totalBytes / (1024.0 * 1024.0))
            "$verb $label ($mbDone / $mbTotal MB · $pct%)…"
        } else {
            "正在安装语法模型 $label ($mbDone MB)…"
        }
        _deploymentState.value = RimeDeploymentState.Deploying(
            progress = 0.05f + 0.78f * frac,
            message = msg
        )
    }

    private fun activateStagedGrammarFileLocked(
        cleanId: String,
        stagedFile: File,
        actualBytes: Long,
        actualSha256: String,
        label: String,
        presetExpectedBytes: Long,
        remoteContentLength: Long,
        expectedSha256: String?,
        isRollingTag: Boolean,
        minValidBytes: Long,
        startTimeMs: Long
    ): RimeDeploymentState {
        try {
            GrammarModelPolicy.verifyStagedGrammarFile(
                file = stagedFile,
                actualBytes = actualBytes,
                actualSha256 = actualSha256,
                presetExpectedBytes = presetExpectedBytes,
                remoteContentLength = remoteContentLength,
                expectedSha256 = expectedSha256,
                isRollingTag = isRollingTag,
                minValidBytes = minValidBytes
            )
        } catch (e: Exception) {
            runCatching { stagedFile.delete() }
            runCatching { File(sharedDir, "$cleanId.gram.part.meta").delete() }
            throw e
        }

        val targetFile = File(sharedDir, "$cleanId.gram")
        // Remove previously installed .gram models & stale part files to save device storage
        sharedDir.listFiles().orEmpty().forEach { f ->
            if (f.isFile && f.name.endsWith(".gram") && f.name != targetFile.name) {
                runCatching { f.delete() }
            }
        }
        if (stagedFile != targetFile) {
            if (targetFile.exists()) runCatching { targetFile.delete() }
            if (!stagedFile.renameTo(targetFile)) {
                stagedFile.copyTo(targetFile, overwrite = true)
                stagedFile.delete()
            }
        }
        cleanupGrammarPartFiles(excludeCleanId = null)

        syncGrammarPatches(cleanId)
        _deploymentState.value = RimeDeploymentState.Deploying(0.88f, "正在启用八元组语法模型 ($label)…")
        // Only schema yaml build cache needs rebuild; dictionaries do not need full recompilation
        clearSchemaYamlBuildCache()
        rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
        rimeBridge.deploy(rimeBridge.activeSchemaId)

        val elapsed = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(1L)
        val ready = buildReadyState(
            wordCount = rimeBridge.wordCount,
            deployDurationMs = elapsed
        )
        _deploymentState.value = ready
        _metadataVersion.value++
        return ready
    }

    suspend fun downloadGrammarModel(
        preset: GrammarModelPreset,
        httpClient: OkHttpClient? = null
    ): RimeDeploymentState = withContext(Dispatchers.IO) {
        val cleanId = sanitizeGrammarModelId(preset.id)
        val t0 = System.currentTimeMillis()
        try {
            sharedDir.mkdirs()
            userDir.mkdirs()
            extractBuiltInAssetsIfNeeded(forceOverwrite = false)
            cleanupGrammarPartFiles(excludeCleanId = cleanId)

            val partFile = File(sharedDir, "$cleanId.gram.part")
            val metaFile = File(sharedDir, "$cleanId.gram.part.meta")

            // If a previously completed `.gram.part` already exists on disk (e.g. app killed right
            // before rename), try activating it directly without re-downloading.
            val savedMeta = readGrammarPartMeta(metaFile)
            val savedTotal = savedMeta?.first?.takeIf { it > 0L } ?: preset.expectedBytes
            if (partFile.isFile && savedTotal > 0L && partFile.length() == savedTotal &&
                GrammarModelPolicy.hasValidGramHeader(partFile)
            ) {
                _deploymentState.value = RimeDeploymentState.Deploying(
                    progress = 0.84f,
                    message = "检测到已完成缓存，正在校验 ${preset.displayName}…"
                )
                val cachedSha = computeFileSha256(partFile)
                val activated = runCatching {
                    synchronized(deployLock) {
                        activateStagedGrammarFileLocked(
                            cleanId = cleanId,
                            stagedFile = partFile,
                            actualBytes = partFile.length(),
                            actualSha256 = cachedSha,
                            label = preset.displayName,
                            presetExpectedBytes = preset.expectedBytes,
                            remoteContentLength = savedTotal,
                            expectedSha256 = preset.expectedSha256,
                            isRollingTag = preset.isRollingTag,
                            minValidBytes = preset.minValidBytes,
                            startTimeMs = t0
                        )
                    }
                }.getOrNull()
                if (activated != null) return@withContext activated
                runCatching { partFile.delete() }
                runCatching { metaFile.delete() }
            }

            val client = httpClient ?: OkHttpClient.Builder()
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(240, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()

            var attempt = 0
            while (attempt < 2) {
                attempt++
                val existingMeta = readGrammarPartMeta(metaFile)
                var resumeOffset = if (partFile.isFile) partFile.length() else 0L
                val knownTotal = existingMeta?.first?.takeIf { it > 0L } ?: preset.expectedBytes
                if (resumeOffset > 0L &&
                    ((knownTotal > 0L && resumeOffset >= knownTotal) ||
                        (resumeOffset >= GrammarModelPolicy.MIN_GRAM_FILE_BYTES &&
                            !GrammarModelPolicy.hasValidGramHeader(partFile)))
                ) {
                    runCatching { partFile.delete() }
                    runCatching { metaFile.delete() }
                    resumeOffset = 0L
                }

                val isResumeAttempt = resumeOffset > 0L
                _deploymentState.value = RimeDeploymentState.Deploying(
                    progress = if (isResumeAttempt && knownTotal > 0L) {
                        (0.05f + 0.78f * (resumeOffset.toFloat() / knownTotal.toFloat())).coerceIn(0.05f, 0.82f)
                    } else {
                        0.03f
                    },
                    message = if (isResumeAttempt) {
                        val mbDone = "%.1f".format(resumeOffset / (1024.0 * 1024.0))
                        "正在断点续传 ${preset.displayName} (已下载 $mbDone MB)…"
                    } else {
                        "正在连接下载 ${preset.displayName} (${preset.sizeLabel})…"
                    }
                )

                val reqBuilder = Request.Builder().url(preset.url).get()
                if (isResumeAttempt) {
                    reqBuilder.header("Range", "bytes=$resumeOffset-")
                    val savedEtag = existingMeta?.second
                    if (!savedEtag.isNullOrBlank()) {
                        reqBuilder.header("If-Range", savedEtag)
                    }
                }

                var retryFromZero = false
                var finalBytes = 0L
                var remoteTotalBytes = -1L
                var incrementalSha256: String? = null

                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val code = resp.code
                    if (code == 416 && isResumeAttempt && attempt == 1) {
                        runCatching { partFile.delete() }
                        runCatching { metaFile.delete() }
                        retryFromZero = true
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP $code")
                    }
                    val body = resp.body ?: throw IllegalStateException("空响应体")
                    val etag = resp.header("ETag")

                    val appendMode: Boolean
                    val startOffset: Long
                    if (code == 206 && isResumeAttempt) {
                        val parsedTotal = GrammarModelPolicy.parseContentRangeTotalBytes(
                            resp.header("Content-Range"),
                            expectedStart = resumeOffset
                        )
                        if (parsedTotal == null) {
                            if (attempt == 1) {
                                runCatching { partFile.delete() }
                                runCatching { metaFile.delete() }
                                retryFromZero = true
                                return@use
                            }
                            throw IllegalStateException("服务端返回异常断点范围 (Content-Range)")
                        }
                        appendMode = true
                        startOffset = resumeOffset
                        remoteTotalBytes = parsedTotal
                    } else {
                        // Server returned 200 OK (no Range support or remote file changed): restart cleanly
                        appendMode = false
                        startOffset = 0L
                        remoteTotalBytes = body.contentLength()
                        if (partFile.exists()) runCatching { partFile.delete() }
                    }

                    writeGrammarPartMeta(metaFile, remoteTotalBytes, etag)

                    val digest = if (!appendMode) MessageDigest.getInstance("SHA-256") else null
                    var written = startOffset
                    var lastReportMs = 0L
                    val progressTarget = remoteTotalBytes.takeIf { it > 0L } ?: preset.expectedBytes

                    body.byteStream().use { input ->
                        FileOutputStream(partFile, appendMode).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var read = input.read(buffer)
                            while (read > 0) {
                                output.write(buffer, 0, read)
                                digest?.update(buffer, 0, read)
                                written += read
                                val now = System.currentTimeMillis()
                                if (now - lastReportMs >= 200L) {
                                    lastReportMs = now
                                    reportGrammarDownloadProgress(
                                        label = preset.displayName,
                                        downloadedBytes = written,
                                        totalBytes = progressTarget,
                                        resumed = appendMode
                                    )
                                }
                                read = input.read(buffer)
                            }
                        }
                    }

                    finalBytes = written
                    incrementalSha256 = digest?.digest()?.joinToString("") { "%02x".format(it) }
                }

                if (retryFromZero) continue

                _deploymentState.value = RimeDeploymentState.Deploying(
                    progress = 0.85f,
                    message = "正在校验语法模型完整性 (${preset.displayName})…"
                )
                val fullSha256 = incrementalSha256 ?: computeFileSha256(partFile)
                return@withContext synchronized(deployLock) {
                    activateStagedGrammarFileLocked(
                        cleanId = cleanId,
                        stagedFile = partFile,
                        actualBytes = finalBytes,
                        actualSha256 = fullSha256,
                        label = preset.displayName,
                        presetExpectedBytes = preset.expectedBytes,
                        remoteContentLength = remoteTotalBytes,
                        expectedSha256 = preset.expectedSha256,
                        isRollingTag = preset.isRollingTag,
                        minValidBytes = preset.minValidBytes,
                        startTimeMs = t0
                    )
                }
            }
            throw IllegalStateException("语法模型断点续传重试超限")
        } catch (e: Exception) {
            val err = RimeDeploymentState.Error("语法模型下载失败: ${e.message ?: "网络异常"}")
            _deploymentState.value = err
            throw e
        }
    }

    fun removeGrammarModelSync(): RimeDeploymentState = synchronized(deployLock) {
        val t0 = System.currentTimeMillis()
        sharedDir.listFiles().orEmpty().forEach { f ->
            if (f.isFile && (f.name.endsWith(".gram") ||
                    f.name.endsWith(".gram.tmp") ||
                    f.name.endsWith(".gram.part") ||
                    f.name.endsWith(".gram.part.meta"))
            ) {
                runCatching { f.delete() }
            }
        }
        syncGrammarPatches(null)
        _deploymentState.value = RimeDeploymentState.Deploying(0.75f, "正在停用语法模型并重新加载…")
        clearSchemaYamlBuildCache()
        rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
        rimeBridge.deploy(rimeBridge.activeSchemaId)
        val ready = buildReadyState(
            wordCount = rimeBridge.wordCount,
            deployDurationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        )
        _deploymentState.value = ready
        _metadataVersion.value++
        ready
    }

    suspend fun removeGrammarModel(): RimeDeploymentState = withContext(Dispatchers.IO) {
        removeGrammarModelSync()
    }

    /**
     * Switches the independent grammar scoring mode for `double_pinyin_flypy_14` (`STANDARD`,
     * `LIGHT`, `OFF`), persists it to app-private storage, updates only `double_pinyin_flypy_14`'s
     * patch when a valid `.gram` model is installed (never deleting `.gram` or touching other
     * schemas), and rolls back persisted file, patch file, mode, and deployment state on failure.
     */
    suspend fun setFlypy14GrammarMode(mode: Flypy14GrammarMode): RimeDeploymentState = withContext(Dispatchers.IO) {
        setFlypy14GrammarModeSync(mode)
    }

    private fun setFlypy14GrammarModeSync(mode: Flypy14GrammarMode): RimeDeploymentState {
        return synchronized(deployLock) {
            val t0 = System.currentTimeMillis()
            val previousMode = _flypy14GrammarMode.value
            val previousState = _deploymentState.value
            val previousSchemaId = rimeBridge.activeSchemaId.ifBlank {
                (previousState as? RimeDeploymentState.Ready)?.activeSchemaId.orEmpty()
            }.ifBlank { GrammarModelPolicy.SCHEMA_ID_FLYPY_14 }
            val wasDeployedBefore = rimeBridge.isDeployed || previousState is RimeDeploymentState.Ready
            val modeFile = flypy14GrammarModeFile()
            val patchFile = File(sharedDir, "${GrammarModelPolicy.SCHEMA_ID_FLYPY_14}.custom.yaml")
            var previousModeSnapshot: FileSnapshot? = null
            var previousPatchSnapshot: FileSnapshot? = null
            var previousBuildYamlSnapshots: List<Pair<File, FileSnapshot>> = emptyList()
            var buildYamlCleared = false
            var attemptedRedeploy = false

            try {
                previousModeSnapshot = captureFileSnapshot(modeFile)
                previousPatchSnapshot = captureFileSnapshot(patchFile)

                val activeModelId = installedGrammarModelId()
                if (activeModelId == null) {
                    writeFileAtomically(modeFile, mode.name.toByteArray(Charsets.UTF_8))
                    val hadStalePatch = patchFile.exists()
                    if (hadStalePatch) {
                        if (!patchFile.delete() && patchFile.exists()) {
                            throw IOException("无法删除无效的 14 键语法补丁文件: ${patchFile.absolutePath}")
                        }
                        if (wasDeployedBefore) {
                            _deploymentState.value = RimeDeploymentState.Deploying(0.55f, "正在清理无效的 14 键语法补丁…")
                            val initialized = rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
                            if (!initialized) {
                                throw IllegalStateException("Rime 初始化失败，无法清理无效的 14 键语法补丁")
                            }
                            previousBuildYamlSnapshots = captureSchemaYamlBuildCacheSnapshots()
                            attemptedRedeploy = true
                            val deployed = if (rimeBridge is RimeBridge) {
                                rimeBridge.deployWithCleanup(previousSchemaId) {
                                    buildYamlCleared = true
                                    clearSchemaYamlBuildCacheStrict()
                                }
                            } else {
                                buildYamlCleared = true
                                clearSchemaYamlBuildCacheStrict()
                                rimeBridge.deploy(previousSchemaId)
                            }
                            if (!deployed) {
                                throw IllegalStateException("Rime 部署失败 ($previousSchemaId)，无法清理无效的 14 键语法补丁")
                            }
                        } else {
                            previousBuildYamlSnapshots = captureSchemaYamlBuildCacheSnapshots()
                            buildYamlCleared = true
                            clearSchemaYamlBuildCacheStrict()
                        }
                    }
                    _flypy14GrammarMode.value = mode
                    _metadataVersion.value++
                    val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    val ready = buildReadyState(
                        wordCount = rimeBridge.wordCount,
                        deployDurationMs = elapsed
                    )
                    if (previousState is RimeDeploymentState.Ready || (hadStalePatch && wasDeployedBefore)) {
                        _deploymentState.value = ready
                    }
                    return@synchronized ready
                }

                val desiredPatchYaml = GrammarModelPolicy.buildPatchYamlOrNull(
                    schemaId = GrammarModelPolicy.SCHEMA_ID_FLYPY_14,
                    modelId = activeModelId,
                    flypy14GrammarMode = mode
                )
                val modeFileAlreadySynced = previousModeSnapshot.existed &&
                    previousModeSnapshot.bytes?.toString(Charsets.UTF_8)?.trim() == mode.name
                val patchFileAlreadySynced = if (desiredPatchYaml == null) {
                    !previousPatchSnapshot.existed
                } else {
                    previousPatchSnapshot.existed &&
                        previousPatchSnapshot.bytes?.toString(Charsets.UTF_8) == desiredPatchYaml
                }
                if (mode == previousMode && modeFileAlreadySynced && patchFileAlreadySynced &&
                    previousState is RimeDeploymentState.Ready
                ) {
                    return@synchronized previousState
                }

                writeFileAtomically(modeFile, mode.name.toByteArray(Charsets.UTF_8))
                if (desiredPatchYaml == null) {
                    if (patchFile.exists() && !patchFile.delete() && patchFile.exists()) {
                        throw IOException("无法删除 14 键语法补丁文件: ${patchFile.absolutePath}")
                    }
                } else {
                    writeFileAtomically(patchFile, desiredPatchYaml.toByteArray(Charsets.UTF_8))
                }

                val statusMessage = when (mode) {
                    Flypy14GrammarMode.STANDARD -> "正在切换 14 键语法模式（标准）…"
                    Flypy14GrammarMode.LIGHT -> "正在切换 14 键语法模式（轻量）…"
                    Flypy14GrammarMode.OFF -> "正在关闭 14 键语法模型配置…"
                }
                _deploymentState.value = RimeDeploymentState.Deploying(0.55f, statusMessage)

                val initialized = rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
                if (!initialized) {
                    throw IllegalStateException("Rime 初始化失败，无法切换 14 键语法模式")
                }

                previousBuildYamlSnapshots = captureSchemaYamlBuildCacheSnapshots()
                attemptedRedeploy = true
                val deployed = if (rimeBridge is RimeBridge) {
                    rimeBridge.deployWithCleanup(previousSchemaId) {
                        buildYamlCleared = true
                        clearSchemaYamlBuildCacheStrict()
                    }
                } else {
                    buildYamlCleared = true
                    clearSchemaYamlBuildCacheStrict()
                    rimeBridge.deploy(previousSchemaId)
                }
                if (!deployed) {
                    throw IllegalStateException("Rime 部署失败 ($previousSchemaId)，无法切换 14 键语法模式")
                }

                _flypy14GrammarMode.value = mode
                val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                val ready = buildReadyState(
                    wordCount = rimeBridge.wordCount,
                    deployDurationMs = elapsed
                )
                _deploymentState.value = ready
                _metadataVersion.value++
                ready
            } catch (e: Exception) {
                val rollbackErrors = ArrayList<String>()
                if (previousModeSnapshot != null) {
                    try {
                        restoreFileSnapshot(modeFile, previousModeSnapshot)
                    } catch (re: Exception) {
                        rollbackErrors.add("模式文件回滚失败: ${re.message ?: re.javaClass.simpleName}")
                    }
                }
                if (previousPatchSnapshot != null) {
                    try {
                        restoreFileSnapshot(patchFile, previousPatchSnapshot)
                    } catch (re: Exception) {
                        rollbackErrors.add("补丁文件回滚失败: ${re.message ?: re.javaClass.simpleName}")
                    }
                }
                if (buildYamlCleared) {
                    for ((file, snapshot) in previousBuildYamlSnapshots) {
                        try {
                            restoreFileSnapshot(file, snapshot)
                        } catch (re: Exception) {
                            rollbackErrors.add("编译缓存回滚失败(${file.name}): ${re.message ?: re.javaClass.simpleName}")
                        }
                    }
                }
                _flypy14GrammarMode.value = previousMode

                if (rollbackErrors.isEmpty() && attemptedRedeploy && wasDeployedBefore) {
                    try {
                        val recoveredInit = rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
                        if (!recoveredInit) {
                            rollbackErrors.add("运行时恢复初始化失败")
                        } else {
                            val recoveredDeploy = rimeBridge.deploy(previousSchemaId)
                            if (!recoveredDeploy) {
                                rollbackErrors.add("运行时恢复部署失败($previousSchemaId)")
                            }
                        }
                    } catch (re: Exception) {
                        rollbackErrors.add("运行时恢复异常: ${re.message ?: re.javaClass.simpleName}")
                    }
                }

                val baseMessage = e.message?.takeIf { it.isNotBlank() } ?: "14 键语法模式切换失败"
                val finalError = if (rollbackErrors.isEmpty()) {
                    _deploymentState.value = previousState
                    RimeDeploymentState.Error(baseMessage)
                } else {
                    val combined = RimeDeploymentState.Error("$baseMessage；${rollbackErrors.joinToString("；")}")
                    _deploymentState.value = combined
                    combined
                }

                if (e is CancellationException) {
                    throw e
                }
                finalError
            }
        }
    }

    private class FileSnapshot(
        val existed: Boolean,
        val bytes: ByteArray?
    )

    private fun flypy14GrammarModeFile(): File = File(userDir, FLYPY14_GRAMMAR_MODE_FILENAME)

    private fun readPersistedFlypy14GrammarMode(): Flypy14GrammarMode {
        val file = flypy14GrammarModeFile()
        if (!file.isFile) return Flypy14GrammarMode.STANDARD
        return runCatching {
            Flypy14GrammarMode.fromStorageValue(file.readText(Charsets.UTF_8))
        }.getOrDefault(Flypy14GrammarMode.STANDARD)
    }

    private fun captureFileSnapshot(file: File): FileSnapshot {
        if (!file.exists()) return FileSnapshot(existed = false, bytes = null)
        if (!file.isFile) {
            throw IOException("目标路径不是普通文件: ${file.absolutePath}")
        }
        return FileSnapshot(existed = true, bytes = file.readBytes())
    }

    private fun writeFileAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("无法创建目录: ${parent.absolutePath}")
        }
        val tmp = File(parent ?: target.absoluteFile.parentFile, "${target.name}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!tmp.renameTo(target)) {
                FileOutputStream(target).use { out ->
                    out.write(bytes)
                    out.flush()
                    runCatching { out.fd.sync() }
                }
                if (tmp.exists()) {
                    tmp.delete()
                }
            }
        } catch (e: Exception) {
            if (tmp.exists()) {
                runCatching { tmp.delete() }
            }
            throw e
        }
    }

    private fun restoreFileSnapshot(file: File, snapshot: FileSnapshot) {
        if (snapshot.existed) {
            writeFileAtomically(file, snapshot.bytes ?: ByteArray(0))
        } else if (file.exists()) {
            if (!file.delete() && file.exists()) {
                throw IOException("无法删除回滚目标文件: ${file.absolutePath}")
            }
        }
    }

    private fun captureSchemaYamlBuildCacheSnapshots(): List<Pair<File, FileSnapshot>> {
        val snapshots = ArrayList<Pair<File, FileSnapshot>>()
        val dirs = listOf(File(userDir, "build"), File(sharedDir, "build"))
        for (dir in dirs) {
            if (!dir.isDirectory) continue
            dir.listFiles().orEmpty().forEach { f ->
                if (f.isFile && f.name.endsWith(".yaml")) {
                    snapshots.add(f to captureFileSnapshot(f))
                }
            }
        }
        return snapshots
    }

    private fun clearSchemaYamlBuildCacheStrict() {
        val dirs = listOf(File(userDir, "build"), File(sharedDir, "build"))
        for (dir in dirs) {
            if (!dir.isDirectory) continue
            dir.listFiles().orEmpty().forEach { f ->
                if (f.name.endsWith(".yaml") && f.exists() && !f.delete() && f.exists()) {
                    throw IOException("无法清理编译缓存文件: ${f.absolutePath}")
                }
            }
        }
    }

    /**
     * Installs an Apache-2.0 `chinese-ime-lm` `.safetensors` neural reranker from a stream,
     * verifies byte size, safetensors header, and SHA-256, removes any older `.safetensors`
     * file, and hot-loads it into [NeuralRerankerBridge] without requiring a Rime recompile.
     */
    fun installNeuralModelFromStreamSync(
        modelId: String,
        inputStream: InputStream,
        expectedBytes: Long = -1L,
        expectedSha256: String? = null,
        label: String = modelId
    ): RimeDeploymentState = synchronized(deployLock) {
        val cleanId = sanitizeNeuralModelId(modelId)
        val t0 = System.currentTimeMillis()
        try {
            sharedDir.mkdirs()
            val tmpFile = File(sharedDir, "$cleanId.safetensors.tmp")
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            var lastReportMs = 0L

            try {
                inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var read = input.read(buffer)
                        while (read > 0) {
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            totalBytes += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 200L) {
                                lastReportMs = now
                                reportNeuralDownloadProgress(label, totalBytes, expectedBytes, resumed = false)
                            }
                            read = input.read(buffer)
                        }
                    }
                }
            } catch (e: Exception) {
                tmpFile.delete()
                throw e
            }

            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            activateStagedNeuralModelLocked(
                cleanId = cleanId,
                stagedFile = tmpFile,
                actualBytes = totalBytes,
                actualSha256 = actualSha,
                expectedBytes = expectedBytes,
                expectedSha256 = expectedSha256,
                label = label,
                startTimeMs = t0
            )
        } catch (e: Exception) {
            val err = RimeDeploymentState.Error("神经重排模型安装失败: ${e.message ?: "网络异常"}")
            _deploymentState.value = err
            throw e
        }
    }

    private fun reportNeuralDownloadProgress(
        label: String,
        downloadedBytes: Long,
        totalBytes: Long,
        resumed: Boolean
    ) {
        val frac = if (totalBytes > 0L) {
            (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            0.5f
        }
        val pct = (frac * 100).toInt()
        val mbDone = "%.1f".format(downloadedBytes / (1024.0 * 1024.0))
        val verb = if (resumed) "正在续传神经重排模型" else "正在下载神经重排模型"
        val msg = if (totalBytes > 0L) {
            val mbTotal = "%.1f".format(totalBytes / (1024.0 * 1024.0))
            "$verb $label ($mbDone / $mbTotal MB · $pct%)…"
        } else {
            "正在安装神经重排模型 $label ($mbDone MB)…"
        }
        _deploymentState.value = RimeDeploymentState.Deploying(
            progress = 0.05f + 0.85f * frac,
            message = msg
        )
    }

    private fun activateStagedNeuralModelLocked(
        cleanId: String,
        stagedFile: File,
        actualBytes: Long,
        actualSha256: String,
        expectedBytes: Long,
        expectedSha256: String?,
        label: String,
        startTimeMs: Long
    ): RimeDeploymentState {
        try {
            NeuralRerankerPolicy.verifyStagedNeuralModelFile(
                file = stagedFile,
                actualBytes = actualBytes,
                actualSha256 = actualSha256,
                expectedBytes = expectedBytes,
                expectedSha256 = expectedSha256
            )
        } catch (e: Exception) {
            runCatching { stagedFile.delete() }
            runCatching { File(sharedDir, "$cleanId.safetensors.part.meta").delete() }
            throw e
        }

        // Unload existing mmap handle before replacing/deleting `.safetensors` files
        NeuralRerankerBridge.unloadModel()
        val targetFile = File(sharedDir, "$cleanId.safetensors")
        sharedDir.listFiles().orEmpty().forEach { f ->
            if (f.isFile && f.name.endsWith(".safetensors") && f.name != targetFile.name) {
                runCatching { f.delete() }
            }
        }
        if (stagedFile != targetFile) {
            if (targetFile.exists()) runCatching { targetFile.delete() }
            if (!stagedFile.renameTo(targetFile)) {
                stagedFile.copyTo(targetFile, overwrite = true)
                stagedFile.delete()
            }
        }
        cleanupNeuralPartFiles(excludeCleanId = null)

        _deploymentState.value = RimeDeploymentState.Deploying(0.94f, "正在内存映射加载神经重排模型 ($label)…")
        syncNeuralRerankerRuntime()

        val elapsed = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(1L)
        val ready = buildReadyState(
            wordCount = rimeBridge.wordCount,
            deployDurationMs = elapsed
        )
        _deploymentState.value = ready
        _metadataVersion.value++
        return ready
    }

    suspend fun downloadNeuralModel(
        preset: NeuralModelPreset,
        httpClient: OkHttpClient? = null
    ): RimeDeploymentState = withContext(Dispatchers.IO) {
        val cleanId = sanitizeNeuralModelId(preset.id)
        val t0 = System.currentTimeMillis()
        try {
            sharedDir.mkdirs()
            cleanupNeuralPartFiles(excludeCleanId = cleanId)

            val partFile = File(sharedDir, "$cleanId.safetensors.part")
            val metaFile = File(sharedDir, "$cleanId.safetensors.part.meta")

            val savedMeta = readGrammarPartMeta(metaFile)
            val savedTotal = savedMeta?.first?.takeIf { it > 0L } ?: preset.expectedBytes
            if (partFile.isFile && savedTotal > 0L && partFile.length() == savedTotal &&
                NeuralRerankerPolicy.hasValidSafetensorsHeader(partFile)
            ) {
                val cachedSha = computeFileSha256(partFile)
                val activated = runCatching {
                    synchronized(deployLock) {
                        activateStagedNeuralModelLocked(
                            cleanId = cleanId,
                            stagedFile = partFile,
                            actualBytes = partFile.length(),
                            actualSha256 = cachedSha,
                            expectedBytes = preset.expectedBytes,
                            expectedSha256 = preset.expectedSha256,
                            label = preset.displayName,
                            startTimeMs = t0
                        )
                    }
                }.getOrNull()
                if (activated != null) return@withContext activated
                runCatching { partFile.delete() }
                runCatching { metaFile.delete() }
            }

            val client = httpClient ?: OkHttpClient.Builder()
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(180, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()

            var attempt = 0
            while (attempt < 2) {
                attempt++
                val existingMeta = readGrammarPartMeta(metaFile)
                var resumeOffset = if (partFile.isFile) partFile.length() else 0L
                val knownTotal = existingMeta?.first?.takeIf { it > 0L } ?: preset.expectedBytes
                if (resumeOffset > 0L && knownTotal > 0L && resumeOffset >= knownTotal) {
                    runCatching { partFile.delete() }
                    runCatching { metaFile.delete() }
                    resumeOffset = 0L
                }

                val isResumeAttempt = resumeOffset > 0L
                _deploymentState.value = RimeDeploymentState.Deploying(
                    progress = if (isResumeAttempt && knownTotal > 0L) {
                        (0.05f + 0.85f * (resumeOffset.toFloat() / knownTotal.toFloat())).coerceIn(0.05f, 0.88f)
                    } else {
                        0.03f
                    },
                    message = if (isResumeAttempt) {
                        val mbDone = "%.1f".format(resumeOffset / (1024.0 * 1024.0))
                        "正在断点续传神经重排模型 ${preset.displayName} (已下载 $mbDone MB)…"
                    } else {
                        "正在连接下载神经重排模型 ${preset.displayName} (${preset.sizeLabel})…"
                    }
                )

                val reqBuilder = Request.Builder().url(preset.url).get()
                if (isResumeAttempt) {
                    reqBuilder.header("Range", "bytes=$resumeOffset-")
                    existingMeta?.second?.takeIf { it.isNotBlank() }?.let { etag ->
                        reqBuilder.header("If-Range", etag)
                    }
                }

                var retryFromZero = false
                var finalBytes = 0L
                var incrementalSha: String? = null

                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val code = resp.code
                    if (code == 416 && isResumeAttempt && attempt == 1) {
                        runCatching { partFile.delete() }
                        runCatching { metaFile.delete() }
                        retryFromZero = true
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP $code")
                    }
                    val body = resp.body ?: throw IllegalStateException("空响应体")
                    val etag = resp.header("ETag")

                    val appendMode: Boolean
                    val startOffset: Long
                    val remoteTotalBytes: Long
                    if (code == 206 && isResumeAttempt) {
                        val parsedTotal = GrammarModelPolicy.parseContentRangeTotalBytes(
                            resp.header("Content-Range"),
                            expectedStart = resumeOffset
                        )
                        if (parsedTotal == null) {
                            if (attempt == 1) {
                                runCatching { partFile.delete() }
                                runCatching { metaFile.delete() }
                                retryFromZero = true
                                return@use
                            }
                            throw IllegalStateException("服务端返回异常断点范围 (Content-Range)")
                        }
                        appendMode = true
                        startOffset = resumeOffset
                        remoteTotalBytes = parsedTotal
                    } else {
                        appendMode = false
                        startOffset = 0L
                        remoteTotalBytes = body.contentLength()
                        if (partFile.exists()) runCatching { partFile.delete() }
                    }

                    writeGrammarPartMeta(metaFile, remoteTotalBytes, etag)
                    val digest = if (!appendMode) MessageDigest.getInstance("SHA-256") else null
                    var written = startOffset
                    var lastReportMs = 0L
                    val progressTarget = remoteTotalBytes.takeIf { it > 0L } ?: preset.expectedBytes

                    body.byteStream().use { input ->
                        FileOutputStream(partFile, appendMode).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var read = input.read(buffer)
                            while (read > 0) {
                                output.write(buffer, 0, read)
                                digest?.update(buffer, 0, read)
                                written += read
                                val now = System.currentTimeMillis()
                                if (now - lastReportMs >= 200L) {
                                    lastReportMs = now
                                    reportNeuralDownloadProgress(preset.displayName, written, progressTarget, appendMode)
                                }
                                read = input.read(buffer)
                            }
                        }
                    }

                    finalBytes = written
                    incrementalSha = digest?.digest()?.joinToString("") { "%02x".format(it) }
                }

                if (retryFromZero) continue

                _deploymentState.value = RimeDeploymentState.Deploying(
                    progress = 0.91f,
                    message = "正在校验神经重排模型完整性 (${preset.displayName})…"
                )
                val fullSha = incrementalSha ?: computeFileSha256(partFile)
                return@withContext synchronized(deployLock) {
                    activateStagedNeuralModelLocked(
                        cleanId = cleanId,
                        stagedFile = partFile,
                        actualBytes = finalBytes,
                        actualSha256 = fullSha,
                        expectedBytes = preset.expectedBytes,
                        expectedSha256 = preset.expectedSha256,
                        label = preset.displayName,
                        startTimeMs = t0
                    )
                }
            }
            throw IllegalStateException("神经重排模型断点续传重试超限")
        } catch (e: Exception) {
            val err = RimeDeploymentState.Error("神经重排模型下载失败: ${e.message ?: "网络异常"}")
            _deploymentState.value = err
            throw e
        }
    }

    fun removeNeuralModelSync(): RimeDeploymentState = synchronized(deployLock) {
        val t0 = System.currentTimeMillis()
        NeuralRerankerBridge.unloadModel()
        sharedDir.listFiles().orEmpty().forEach { f ->
            if (f.isFile && (f.name.endsWith(".safetensors") ||
                    f.name.endsWith(".safetensors.tmp") ||
                    f.name.endsWith(".safetensors.part") ||
                    f.name.endsWith(".safetensors.part.meta"))
            ) {
                runCatching { f.delete() }
            }
        }
        val ready = buildReadyState(
            wordCount = rimeBridge.wordCount,
            deployDurationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        )
        _deploymentState.value = ready
        _metadataVersion.value++
        ready
    }

    suspend fun removeNeuralModel(): RimeDeploymentState = withContext(Dispatchers.IO) {
        removeNeuralModelSync()
    }

    /**
     * Dynamically writes `rime_ice.dict.yaml` based on which `.dict.yaml` sub-tables under
     * `cn_dicts/` exist in [sharedDir] (`8105`, `base`, plus optional `ext`, `tencent`, `others`).
     */
    fun syncRimeIceDictYaml() {
        val cnDicts = File(sharedDir, "cn_dicts")
        val tables = ArrayList<String>(6)
        if (File(cnDicts, "8105.dict.yaml").isFile) tables.add("cn_dicts/8105")
        if (File(cnDicts, "base.dict.yaml").isFile) tables.add("cn_dicts/base")
        if (File(cnDicts, "oral_guard.dict.yaml").isFile) tables.add("cn_dicts/oral_guard")
        if (File(cnDicts, "ext.dict.yaml").isFile) tables.add("cn_dicts/ext")
        if (File(cnDicts, "tencent.dict.yaml").isFile) tables.add("cn_dicts/tencent")
        if (File(cnDicts, "others.dict.yaml").isFile) tables.add("cn_dicts/others")
        if (tables.isEmpty()) {
            tables.add("cn_dicts/8105")
            tables.add("cn_dicts/base")
        }
        for (userTable in getUserLexiconManager().enabledImportTablePaths()) {
            if (userTable !in tables) {
                tables.add(userTable)
            }
        }
        val yaml = buildString {
            appendLine("# Auto-managed by TypeFree RimeDataManager (iDvel/rime-ice tag $RIME_ICE_RELEASE_TAG)")
            appendLine("# encoding: utf-8")
            appendLine()
            appendLine("---")
            appendLine("name: rime_ice")
            appendLine("version: \"$RIME_ICE_RELEASE_TAG\"")
            appendLine("import_tables:")
            for (t in tables) {
                appendLine("  - $t")
            }
            appendLine("...")
        }
        File(sharedDir, "rime_ice.dict.yaml").writeText(yaml, Charsets.UTF_8)
    }

    /**
     * Generates or removes schema-tuned `*.custom.yaml` patches enabling `librime-octagram`
     * grammar scoring across `rime_ice`, `double_pinyin_flypy`, `double_pinyin_flypy_14`, and `t9`,
     * honoring the persisted [Flypy14GrammarMode] for `double_pinyin_flypy_14`.
     */
    fun syncGrammarPatches(
        activeModelId: String?,
        flypy14Mode: Flypy14GrammarMode = _flypy14GrammarMode.value
    ) {
        val cleanId = activeModelId?.trim()?.takeIf {
            it.isNotEmpty() && GrammarModelPolicy.hasValidGramHeader(File(sharedDir, "$it.gram"))
        }
        var changed = false
        for (schema in GrammarModelPolicy.TARGET_SCHEMAS) {
            val customFile = File(sharedDir, "$schema.custom.yaml")
            val patchYaml = if (cleanId == null) {
                null
            } else {
                GrammarModelPolicy.buildPatchYamlOrNull(
                    schemaId = schema,
                    modelId = cleanId,
                    flypy14GrammarMode = flypy14Mode
                )
            }
            if (patchYaml == null) {
                if (customFile.exists()) {
                    if (!customFile.delete() && customFile.exists()) {
                        throw IOException("无法删除语法补丁文件: ${customFile.absolutePath}")
                    }
                    changed = true
                }
            } else {
                val existing = if (customFile.exists()) customFile.readText(Charsets.UTF_8) else null
                if (existing != patchYaml) {
                    writeFileAtomically(customFile, patchYaml.toByteArray(Charsets.UTF_8))
                    changed = true
                }
            }
        }
        if (changed) {
            clearSchemaYamlBuildCache()
        }
    }

    private fun clearSchemaYamlBuildCache() {
        val dirs = listOf(File(userDir, "build"), File(sharedDir, "build"))
        for (dir in dirs) {
            if (!dir.isDirectory) continue
            dir.listFiles().orEmpty().forEach { f ->
                if (f.name.endsWith(".yaml")) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    fun restoreDefaultRimeDataSync(scheme: InputScheme = InputScheme.RIME_PINYIN): RimeDeploymentState {
        NeuralRerankerBridge.unloadModel()
        File(sharedDir, FULL_DICT_MARKER_FILENAME).delete()
        File(sharedDir, CUSTOM_SCHEMA_META_FILENAME).delete()
        File(sharedDir, CUSTOM_SCHEMA_ID_FILENAME).delete()
        val builtinSet = BUILTIN_ASSET_FILES.toSet()
        sharedDir.listFiles().orEmpty().forEach { f ->
            if (f.isFile && f.name !in builtinSet) {
                f.delete()
            }
        }
        val cnDictsDir = File(sharedDir, "cn_dicts")
        if (cnDictsDir.exists()) {
            cnDictsDir.walkBottomUp().forEach { f ->
                if (f != cnDictsDir) {
                    val rel = f.relativeTo(sharedDir).invariantSeparatorsPath
                    if (f.isFile && rel !in builtinSet) {
                        f.delete()
                    } else if (f.isDirectory && f.listFiles().isNullOrEmpty()) {
                        f.delete()
                    }
                }
            }
        }
        File(sharedDir, "lua").deleteRecursively()
        File(sharedDir, "opencc").deleteRecursively()
        getUserLexiconManager().clearAllUserLexicons()
        personalLexicon.clear()
        graphIndex.clear()
        cachedPinyinConverterRef = null
        syncGrammarPatches(null)
        invalidateCompiledTableFiles()
        extractBuiltInAssetsIfNeeded(forceOverwrite = true)
        ensurePrecompiledXiaoheBinariesPresent()
        syncRimeIceDictYaml()
        val res = deployDefaultSync(scheme)
        _metadataVersion.value++
        return res
    }

    suspend fun restoreDefaultRimeData(scheme: InputScheme = InputScheme.RIME_PINYIN): RimeDeploymentState {
        return withContext(Dispatchers.IO) {
            restoreDefaultRimeDataSync(scheme)
        }
    }

    private fun invalidateCompiledTableFiles(preserveEnglishTables: Boolean = false) {
        // Never wipe precompiled binaries stored in `sharedDir/build/` (e.g. official Xiaohe `flypy.table.bin`
        // that has no `.dict.yaml` source). Only invalidate compiled outputs in `userDir/build/` and then
        // re-mirror any precompiled `sharedDir/build/*.bin` back into `userDir/build/`.
        val userBuildDir = File(userDir, "build")
        if (userBuildDir.exists()) {
            userBuildDir.listFiles().orEmpty().forEach { f ->
                val isEnglishBin = preserveEnglishTables && f.name.startsWith("melt_eng.") && f.name.endsWith(".bin")
                if (!isEnglishBin && (f.name.endsWith(".bin") || f.name.endsWith(".yaml"))) {
                    runCatching { f.delete() }
                }
            }
        }
        val sharedBuildDir = File(sharedDir, "build")
        if (sharedBuildDir.exists()) {
            sharedBuildDir.listFiles().orEmpty().forEach { f ->
                if (f.name.endsWith(".yaml")) {
                    runCatching { f.delete() }
                }
            }
            syncPrecompiledBinariesToUserBuild(sharedBuildDir)
        }
    }

    /**
     * Self-healing guard for precompiled Xiaohe bundles (`flypy.table.bin` without `flypy.dict.yaml`):
     * guarantees `shared/build/flypy.{table,prism,reverse}.bin` and `user/build/flypy.*.bin` exist
     * even after full `rime_ice` downloads, schema imports, or interrupted upgrades.
     */
    private fun ensurePrecompiledXiaoheBinariesPresent() {
        if (!File(sharedDir, "flypy.schema.yaml").exists()) return
        if (File(sharedDir, "flypy.dict.yaml").exists()) return
        val precompiledNames = listOf(
            "build/flypy.table.bin",
            "build/flypy.prism.bin",
            "build/flypy.reverse.bin"
        )
        val ctx = appContext
        if (ctx != null) {
            for (rel in precompiledNames) {
                val target = File(sharedDir, rel)
                if (!target.exists() || target.length() == 0L) {
                    target.parentFile?.mkdirs()
                    runCatching {
                        ctx.assets.open("rime/$rel").use { input ->
                            FileOutputStream(target).use { output -> input.copyTo(output) }
                        }
                    }
                }
            }
        }
        val sharedTable = File(sharedDir, "build/flypy.table.bin")
        val userTable = File(userDir, "build/flypy.table.bin")
        if (sharedTable.isFile && sharedTable.length() > 0L) {
            if (!userTable.isFile || userTable.length() != sharedTable.length()) {
                syncPrecompiledBinariesToUserBuild(File(sharedDir, "build"))
            }
        }
    }

    /**
     * Dual-track `.zip` schema package import (5.1 Plain `.dict.yaml` Staging Compile +
     * 5.2 Precompiled `build/<schema>.table.bin` Passthrough with 702-slot JNI dynamic probing).
     */
    fun importEnhancedSchemaPackageSync(zipInputStream: InputStream): SchemaImportResult {
        val t0 = System.currentTimeMillis()
        return try {
            _deploymentState.value = RimeDeploymentState.Deploying(0.50f, "正在导入并校验方案包…")
            sharedDir.mkdirs()
            userDir.mkdirs()
            extractBuiltInAssetsIfNeeded(forceOverwrite = false)

            val stagingRoot = File(appContext?.cacheDir ?: File(sharedDir.parentFile, "cache"), "schema_staging")
            val schemasRoot = File(sharedDir.parentFile ?: sharedDir, "schemas")
            val batchProber = object : RimeCodeProber {
                override fun probeCandidates(code: String, maxCount: Int): List<String> =
                    rimeBridge.probeCandidatesForCode(code, maxCount)

                override fun probeBatch(codes: List<String>, maxCount: Int): List<List<String>> =
                    rimeBridge.probeBatchCandidatesForCodes(codes, maxCount)
            }
            val importer = SchemaPackageImporter(
                stagingParentDir = stagingRoot,
                targetSchemasRootDir = schemasRoot,
                stagingCompiler = { dir, sid ->
                    val openccSrc = File(sharedDir, "opencc")
                    val stagedOpencc = File(dir, "opencc")
                    val copiedOpencc = if (openccSrc.exists() && openccSrc.isDirectory && !stagedOpencc.exists()) {
                        openccSrc.copyRecursively(stagedOpencc, overwrite = true)
                        true
                    } else {
                        false
                    }
                    val sharedDefault = File(sharedDir, "default.yaml")
                    val stagedDefault = File(dir, "default.yaml")
                    if (sharedDefault.exists()) {
                        sharedDefault.copyTo(stagedDefault, overwrite = true)
                    }
                    ensureDefaultCustomYaml(dir, primarySchemaId = sid)
                    try {
                        rimeBridge.initialize(dir.absolutePath, userDir.absolutePath)
                        if (rimeBridge.isNativeLoaded) rimeBridge.deploy(sid) else true
                    } finally {
                        if (copiedOpencc) stagedOpencc.deleteRecursively()
                        runCatching { stagedDefault.delete() }
                        runCatching { File(dir, "default.custom.yaml").delete() }
                    }
                },
                codeProberFactory = { dir, sid ->
                    val openccSrc = File(sharedDir, "opencc")
                    val stagedOpencc = File(dir, "opencc")
                    val copiedOpencc = if (openccSrc.exists() && openccSrc.isDirectory && !stagedOpencc.exists()) {
                        openccSrc.copyRecursively(stagedOpencc, overwrite = true)
                        true
                    } else {
                        false
                    }
                    val sharedDefault = File(sharedDir, "default.yaml")
                    val stagedDefault = File(dir, "default.yaml")
                    if (sharedDefault.exists() && !stagedDefault.exists()) {
                        sharedDefault.copyTo(stagedDefault, overwrite = true)
                    }
                    syncPrecompiledBinariesToUserBuild(File(dir, "build"))
                    ensureDefaultCustomYaml(dir, primarySchemaId = sid)
                    rimeBridge.initialize(dir.absolutePath, userDir.absolutePath)
                    if (rimeBridge.isNativeLoaded) {
                        // Reuse existing build/<sid>.table.bin and auto-upgrade legacy prism v3 -> v5
                        rimeBridge.deploy(sid)
                    } else {
                        rimeBridge.selectSchema(sid)
                    }
                    if (copiedOpencc) runCatching { stagedOpencc.deleteRecursively() }
                    batchProber
                }
            )
            val result = importer.importZip(zipInputStream)
            if (result.importMode == ImportMode.PRECOMPILED_BIN) {
                // Remove stale plain-text dict & brief snapshot from earlier installs so librime reuses the imported official table.bin
                runCatching { File(sharedDir, "${result.schemaId}.dict.yaml").delete() }
                runCatching { File(sharedDir, "${result.schemaId}.brief.idx").delete() }
            }
            // Sync imported schema files into active sharedDir without invalidating staging or precompiled build/*.bin
            result.installedDir.walkTopDown().filter { it.isFile }.forEach { src ->
                val rel = src.relativeTo(result.installedDir).invariantSeparatorsPath
                val dst = File(sharedDir, rel)
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = true)
            }
            ensureDefaultCustomYaml(sharedDir, primarySchemaId = result.schemaId)
            if (result.importMode == ImportMode.PRECOMPILED_BIN) {
                syncPrecompiledBinariesToUserBuild(File(result.installedDir, "build"))
                rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
                if (rimeBridge.isNativeLoaded) {
                    // Preserves official primary table.bin (`reuse existing table`) while upgrading prism v3 -> v5 & compiling schema YAML
                    rimeBridge.deploy(result.schemaId)
                } else {
                    rimeBridge.selectSchema(result.schemaId)
                }
            } else {
                rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
                rimeBridge.deploy(result.schemaId)
            }
            activeSchemaProfile = result.profile.copy(
                directCommandsEnabled = result.profile.schemaId == "flypy" && result.profile.directCommandsEnabled
            )
            activeBriefIndex = result.briefIndex
            activeSymbolTrie = result.quickSymbolTrie
            activeReverseLookupMap = emptyMap()
            refreshReverseLookupFromDir(sharedDir, result.profile.reverseLookupDict)
            File(sharedDir, CUSTOM_SCHEMA_META_FILENAME).writeText(result.displayName, Charsets.UTF_8)
            File(sharedDir, CUSTOM_SCHEMA_ID_FILENAME).writeText(result.schemaId, Charsets.UTF_8)
            val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            _deploymentState.value = RimeDeploymentState.Ready(
                wordCount = rimeBridge.wordCount,
                hasFullRimeIce = hasFullRimeIceDictionary(),
                activeSchemaId = result.schemaId,
                customSchemaName = result.displayName,
                deployDurationMs = elapsed
            )
            _metadataVersion.value++
            result
        } catch (e: Exception) {
            _deploymentState.value = RimeDeploymentState.Error(e.message ?: "导入方案包失败")
            throw e
        }
    }

    suspend fun importEnhancedSchemaPackage(zipInputStream: InputStream): SchemaImportResult {
        return withContext(Dispatchers.IO) {
            importEnhancedSchemaPackageSync(zipInputStream)
        }
    }

    suspend fun installPresetSchema(context: Context, assetPath: String): SchemaImportResult {
        return withContext(Dispatchers.IO) {
            context.assets.open(assetPath).use { stream ->
                importEnhancedSchemaPackageSync(stream)
            }
        }
    }

    fun getShadowDictManager(schemaId: String = activeSchemaProfile.schemaId): ShadowDictManager {
        val targetId = schemaId.ifBlank { activeSchemaProfile.schemaId }.ifBlank { "flypy" }
        return ShadowDictManager(sharedDir, targetId)
    }

    fun getUserPhraseEditor(schemaId: String = activeSchemaProfile.schemaId): CustomUserPhraseFileEditor {
        val targetId = schemaId.ifBlank { activeSchemaProfile.schemaId }.ifBlank { "flypy" }
        return CustomUserPhraseFileEditor(sharedDir, targetId)
    }

    fun getSubDictToggleManager(): SubDictToggleManager {
        return SubDictToggleManager(sharedDir) { sid ->
            refreshReverseLookupFromDir(sharedDir, activeSchemaProfile.reverseLookupDict)
            _metadataVersion.value++
            if (appContext != null) {
                backgroundReloadScope.launch {
                    runCatching { reloadActiveEnhancedSchemaSync(sid) }
                }
            }
        }
    }

    fun saveQuickSymbolsTrie(trie: SymbolTrie, schemaId: String = activeSchemaProfile.schemaId) {
        sharedDir.mkdirs()
        val serialized = trie.serializeQuickSymbolsYaml()
        File(sharedDir, "quick_symbols.yaml").writeText(serialized, Charsets.UTF_8)
        val targetId = schemaId.ifBlank { activeSchemaProfile.schemaId }
        if (targetId.isNotBlank()) {
            File(sharedDir, "$targetId.quick_symbols.yaml").writeText(serialized, Charsets.UTF_8)
        }
        if (targetId == activeSchemaProfile.schemaId || targetId.isBlank()) {
            activeSymbolTrie = trie
        }
        _metadataVersion.value++
    }

    fun resetQuickSymbolsToDefault(schemaId: String = activeSchemaProfile.schemaId): SymbolTrie {
        val defaultTrie = SymbolTrie.defaultXiaohe()
        saveQuickSymbolsTrie(defaultTrie, schemaId)
        return defaultTrie
    }

    suspend fun importExtSubDictionary(
        fileName: String,
        inputStream: InputStream,
        schemaId: String = activeSchemaProfile.schemaId
    ): SubDictToggleManager.SubDictDescriptor = withContext(Dispatchers.IO) {
        val targetId = schemaId.ifBlank { activeSchemaProfile.schemaId }.ifBlank { "flypy" }
        val mgr = SubDictToggleManager(sharedDir)
        val descriptor = mgr.importExtDict(
            sourceFileName = fileName,
            contentStream = inputStream,
            schemaId = targetId
        )
        reloadActiveEnhancedSchemaSync(targetId)
        descriptor
    }

    suspend fun previewExternalLexicon(
        fileName: String,
        inputStream: InputStream
    ): ExternalLexiconParseResult = withContext(Dispatchers.IO) {
        sharedDir.mkdirs()
        val converter = getOrLoadPinyinConverter()
        ExternalLexiconParser.parse(fileName, inputStream, converter)
    }

    suspend fun importParsedUserLexicon(
        displayName: String,
        source: UserLexiconSource,
        entries: List<LexiconWordEntry>,
        fixedId: String? = null
    ): UserLexiconDescriptor = withContext(Dispatchers.IO + NonCancellable) {
        sharedDir.mkdirs()
        userDir.mkdirs()
        extractBuiltInAssetsIfNeeded(forceOverwrite = false)
        val descriptor = getUserLexiconManager().saveLexicon(
            displayName = displayName,
            source = source,
            entries = entries,
            fixedId = fixedId,
            enabled = true
        )
        runCatching { personalLexicon.refreshFromSharedDirSync(sharedDir) }
        runCatching { syncV2DeltaShardForDescriptor(descriptor) }
        if (skipRimeRebuildWhenV2Active()) {
            _metadataVersion.value++
        } else {
            redeployRimeIceAfterUserLexiconChangeSync("正在挂载扩展词库「${descriptor.displayName}」…")
        }
        descriptor
    }

    suspend fun setUserLexiconEnabled(id: String, enabled: Boolean): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        val changed = getUserLexiconManager().setEnabled(id, enabled)
        if (changed) {
            runCatching { personalLexicon.refreshFromSharedDirSync(sharedDir) }
            if (enabled) {
                getUserLexiconManager().findLexicon(id)?.let { runCatching { syncV2DeltaShardForDescriptor(it) } }
            } else {
                runCatching { graphIndex.invalidateUserLexicon(id) }
                runCatching { unmountV2DeltaShard(id) }
            }
            if (skipRimeRebuildWhenV2Active()) {
                _metadataVersion.value++
            } else {
                redeployRimeIceAfterUserLexiconChangeSync("正在同步扩展词库配置…")
            }
        }
        changed
    }

    /**
     * Enables or disables one of the built-in curated packs (`builtin_idioms`,
     * `builtin_daily_life`, `builtin_slang_trends`) via [UserRimeLexiconManager] and triggers a
     * non-blocking hot redeploy so 14-key/26-key Flypy, Full Pinyin, and T9 share it immediately.
     */
    suspend fun setCuratedLexiconPackEnabled(
        packId: String,
        enabled: Boolean
    ): UserLexiconDescriptor? = withContext(Dispatchers.IO + NonCancellable) {
        val pack = CuratedLexiconCatalog.findPack(packId)
            ?: throw IllegalArgumentException("未知精选词包: $packId")
        val mgr = getUserLexiconManager()
        if (enabled) {
            sharedDir.mkdirs()
            userDir.mkdirs()
            extractBuiltInAssetsIfNeeded(forceOverwrite = false)
            val existing = mgr.findLexicon(packId)
            if (existing != null && existing.wordCount > 0 && File(sharedDir, existing.relativeFilePath).isFile) {
                if (!existing.enabled) {
                    mgr.setEnabled(packId, true)
                    mgr.findLexicon(packId)?.let { runCatching { syncV2DeltaShardForDescriptor(it) } }
                    if (skipRimeRebuildWhenV2Active()) {
                        _metadataVersion.value++
                    } else {
                        redeployRimeIceAfterUserLexiconChangeSync("正在启用精选词包「${pack.displayName}」…")
                    }
                }
                return@withContext mgr.findLexicon(packId)
            }
            val converter = getOrLoadPinyinConverter()
            val entries = CuratedLexiconCatalog.buildEntries(packId, converter)
            require(entries.isNotEmpty()) { "精选词包「${pack.displayName}」注音失败" }
            val descriptor = mgr.saveLexicon(
                displayName = pack.displayName,
                source = UserLexiconSource.CURATED_PACK,
                entries = entries,
                fixedId = pack.id,
                enabled = true
            )
            runCatching { syncV2DeltaShardForDescriptor(descriptor) }
            if (skipRimeRebuildWhenV2Active()) {
                _metadataVersion.value++
            } else {
                redeployRimeIceAfterUserLexiconChangeSync("正在挂载精选词包「${pack.displayName}」(${entries.size} 词)…")
            }
            descriptor
        } else {
            val existing = mgr.findLexicon(packId)
            if (existing != null && existing.enabled) {
                mgr.setEnabled(packId, false)
                runCatching { graphIndex.invalidateUserLexicon(packId) }
                runCatching { unmountV2DeltaShard(packId) }
                if (skipRimeRebuildWhenV2Active()) {
                    _metadataVersion.value++
                } else {
                    redeployRimeIceAfterUserLexiconChangeSync("正在停用精选词包「${pack.displayName}」…")
                }
            }
            mgr.findLexicon(packId)
        }
    }

    suspend fun deleteUserLexicon(id: String): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        val removed = getUserLexiconManager().deleteLexicon(id)
        runCatching { personalLexicon.refreshFromSharedDirSync(sharedDir) }
        runCatching { graphIndex.invalidateUserLexicon(id) }
        runCatching { unmountV2DeltaShard(id) }
        if (removed) {
            if (skipRimeRebuildWhenV2Active()) {
                _metadataVersion.value++
            } else {
                redeployRimeIceAfterUserLexiconChangeSync("正在移除扩展词库并重编译…")
            }
        }
        removed
    }

    suspend fun importLocalContactNames(
        rawDisplayNames: Iterable<String>
    ): ContactsImportSummary = withContext(Dispatchers.IO + NonCancellable) {
        sharedDir.mkdirs()
        userDir.mkdirs()
        extractBuiltInAssetsIfNeeded(forceOverwrite = false)
        val converter = getOrLoadPinyinConverter()
        val (entries, skipped) = ExternalLexiconParser.convertContactNamesToEntries(
            rawDisplayNames = rawDisplayNames,
            converter = converter
        )
        if (entries.isEmpty()) {
            return@withContext ContactsImportSummary(
                descriptor = null,
                importedCount = 0,
                skippedCount = skipped
            )
        }
        val descriptor = getUserLexiconManager().saveLexicon(
            displayName = "本机通讯录人名",
            source = UserLexiconSource.CONTACTS,
            entries = entries,
            fixedId = UserRimeLexiconManager.CONTACTS_LEXICON_ID,
            enabled = true
        )
        runCatching { personalLexicon.refreshFromSharedDirSync(sharedDir) }
        runCatching { syncV2DeltaShardForDescriptor(descriptor) }
        if (skipRimeRebuildWhenV2Active()) {
            _metadataVersion.value++
        } else {
            redeployRimeIceAfterUserLexiconChangeSync("正在挂载本地通讯录人名 (${entries.size} 条)…")
        }
        ContactsImportSummary(
            descriptor = descriptor,
            importedCount = entries.size,
            skippedCount = skipped
        )
    }

    suspend fun clearContactsLexicon(): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        val removed = getUserLexiconManager().deleteLexicon(UserRimeLexiconManager.CONTACTS_LEXICON_ID)
        runCatching { personalLexicon.refreshFromSharedDirSync(sharedDir) }
        runCatching { unmountV2DeltaShard(UserRimeLexiconManager.CONTACTS_LEXICON_ID) }
        if (removed) {
            if (skipRimeRebuildWhenV2Active()) {
                _metadataVersion.value++
            } else {
                redeployRimeIceAfterUserLexiconChangeSync("已清空通讯录词库，正在重编译…")
            }
        }
        removed
    }

    /**
     * Installs an open-source remote lexicon preset from an already-opened [InputStream]
     * (used both by [downloadRemoteOpenLexicon] and offline JVM integration tests).
     */
    fun installRemoteOpenLexiconFromStreamSync(
        preset: RemoteLexiconPreset,
        inputStream: InputStream
    ): UserLexiconDescriptor {
        sharedDir.mkdirs()
        userDir.mkdirs()
        extractBuiltInAssetsIfNeeded(forceOverwrite = false)
        val mgr = getUserLexiconManager()
        val descriptor = when (preset.format) {
            RemoteLexiconFormat.THUOCL_PLAIN_TSV -> {
                _deploymentState.value = RimeDeploymentState.Deploying(
                    progress = 0.72f,
                    message = "正在本地注音「${preset.displayName}」…"
                )
                mgr.saveThuoclTsv(
                    fixedId = preset.id,
                    displayName = preset.displayName,
                    inputStream = inputStream,
                    converter = getOrLoadPinyinConverter(),
                    enabled = true
                )
            }
            RemoteLexiconFormat.RIME_DICT_YAML -> {
                _deploymentState.value = RimeDeploymentState.Deploying(
                    progress = 0.72f,
                    message = "正在流式写入「${preset.displayName}」…"
                )
                mgr.saveStreamingRimeDictYaml(
                    fixedId = preset.id,
                    displayName = preset.displayName,
                    source = UserLexiconSource.REMOTE_OPEN_SOURCE,
                    inputStream = inputStream,
                    enabled = true
                )
            }
            RemoteLexiconFormat.SOGOU_SCEL -> {
                _deploymentState.value = RimeDeploymentState.Deploying(
                    progress = 0.72f,
                    message = "正在解析搜狗热词并清洗限权「${preset.displayName}」…"
                )
                val rawBytes = inputStream.readBytes()
                val yamlStream = if (ScelParser.isScelHeader(rawBytes)) {
                    convertScelBytesToRimeYamlStream(rawBytes)
                } else {
                    java.io.ByteArrayInputStream(rawBytes)
                }
                mgr.saveStreamingRimeDictYaml(
                    fixedId = preset.id,
                    displayName = preset.displayName,
                    source = UserLexiconSource.REMOTE_OPEN_SOURCE,
                    inputStream = yamlStream,
                    enabled = true
                )
            }
        }
        runCatching { syncV2DeltaShardForDescriptor(descriptor) }
        if (skipRimeRebuildWhenV2Active()) {
            _metadataVersion.value++
        } else {
            val compileHint = if (preset.isLargeWarning) {
                "正在编译「${preset.displayName}」(${descriptor.wordCount} 词，大词库首次编译约需 20–40 秒)…"
            } else {
                "正在编译挂载「${preset.displayName}」(${descriptor.wordCount} 词)…"
            }
            redeployRimeIceAfterUserLexiconChangeSync(compileHint)
        }
        return descriptor
    }

    /**
     * Installs a multi-part remote lexicon whose parts may mix binary `.scel` and text `.dict.yaml`
     * formats, normalizing every `.scel` part into clean `word\tpinyin\tweight` lines before
     * streaming through [UserRimeLexiconManager.saveStreamingRimeDictYaml] + `RimeDictSanitizePolicy`.
     */
    internal fun installRemoteOpenLexiconFromTypedFilesSync(
        preset: RemoteLexiconPreset,
        typedFiles: List<Pair<File, RemoteLexiconFormat>>
    ): UserLexiconDescriptor {
        require(typedFiles.isNotEmpty()) { "词库源列表为空" }
        val normalizedPreset = if (typedFiles.any { it.second == RemoteLexiconFormat.RIME_DICT_YAML } ||
            typedFiles.any { it.second == RemoteLexiconFormat.SOGOU_SCEL }
        ) {
            preset.copy(format = RemoteLexiconFormat.RIME_DICT_YAML)
        } else {
            preset
        }
        return openTypedSequentialFiles(typedFiles).use { mergedStream ->
            installRemoteOpenLexiconFromStreamSync(normalizedPreset, mergedStream)
        }
    }

    private fun convertScelBytesToRimeYamlStream(bytes: ByteArray): InputStream {
        val parsed = ScelParser.parse(bytes)
        if (parsed.entries.isEmpty()) {
            runCatching {
                android.util.Log.w(
                    "TypeFreeRime",
                    "ScelParser returned 0 entries (bytes=${bytes.size}, skipped=${parsed.skippedCount})"
                )
            }
        }
        val sb = StringBuilder(parsed.entries.size * 28)
        for (entry in parsed.entries) {
            sb.append(entry.word)
                .append('\t')
                .append(entry.pinyin)
                .append('\t')
                .append(entry.weight)
                .append('\n')
        }
        return java.io.ByteArrayInputStream(sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun openTypedSequentialFiles(typedFiles: List<Pair<File, RemoteLexiconFormat>>): InputStream {
        require(typedFiles.isNotEmpty()) { "词库源列表为空" }
        val streams = ArrayList<InputStream>(typedFiles.size * 2)
        typedFiles.forEachIndexed { idx, (file, fmt) ->
            if (idx > 0) streams.add(java.io.ByteArrayInputStream(byteArrayOf('\n'.code.toByte())))
            if (fmt == RemoteLexiconFormat.SOGOU_SCEL) {
                val bytes = file.readBytes()
                if (ScelParser.isScelHeader(bytes)) {
                    streams.add(convertScelBytesToRimeYamlStream(bytes))
                } else {
                    streams.add(java.io.ByteArrayInputStream(bytes))
                }
            } else {
                streams.add(FileInputStream(file))
            }
        }
        return if (streams.size == 1) streams.first()
        else SequenceInputStream(Collections.enumeration(streams))
    }

    private fun formatPartFingerprint(
        format: RemoteLexiconFormat,
        etag: String?,
        sha256Hex: String
    ): String {
        val cleanEtag = etag?.trim().orEmpty()
        val base = if (cleanEtag.isNotEmpty()) "etag:$cleanEtag" else "sha256:$sha256Hex"
        return if (format == RemoteLexiconFormat.SOGOU_SCEL) "$SCEL_FINGERPRINT_PREFIX$base" else base
    }

    private fun hasLegacyScelFingerprint(
        preset: RemoteLexiconPreset,
        savedFingerprints: List<String>
    ): Boolean {
        val parts = preset.allTypedSourceParts()
        if (savedFingerprints.size != parts.size) return true
        return parts.indices.any { idx ->
            parts[idx].format == RemoteLexiconFormat.SOGOU_SCEL &&
                !savedFingerprints[idx].startsWith(SCEL_FINGERPRINT_PREFIX)
        }
    }

    /**
     * Downloads a verified open-source lexicon preset (Daily Live Hotwords / Moegirl / Rime Frost /
     * Tsinghua THUOCL / Chinese Wiktionary / Chinese Wikipedia) via streaming HTTPS.
     * Supports mixed-format multi-file presets ([RemoteLexiconPreset.allTypedSourceParts]) with
     * per-part SHA-256 verification, single-source fault tolerance for rolling live presets,
     * and ETag/SHA-256 dual change fingerprints.
     */
    suspend fun downloadRemoteOpenLexicon(
        presetId: String,
        httpClient: OkHttpClient? = null,
        silentBackgroundCheck: Boolean = false
    ): UserLexiconDescriptor = withContext(Dispatchers.IO + NonCancellable) {
        val preset = RemoteLexiconCatalog.findPreset(presetId)
            ?: throw IllegalArgumentException("未知开源词库: $presetId")
        val cnDictsDir = File(sharedDir, "cn_dicts").apply { mkdirs() }
        val parts = preset.allTypedSourceParts()
        val typedFiles = ArrayList<Pair<File, RemoteLexiconFormat>>(parts.size)
        val tempFiles = ArrayList<File>(parts.size)
        val newFingerprints = MutableList(parts.size) { "" }
        val preserveReadyDuringNetworkPhase = silentBackgroundCheck && _deploymentState.value is RimeDeploymentState.Ready
        var enteredInstallPhase = false
        try {
            if (!preserveReadyDuringNetworkPhase) {
                _deploymentState.value = RimeDeploymentState.Deploying(
                    progress = 0.04f,
                    message = "正在连接下载「${preset.displayName}」(${preset.sizeLabel})…"
                )
            }
            val client = httpClient ?: OkHttpClient.Builder()
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(180, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()

            var cumulativeBytes = 0L
            var lastReportMs = 0L
            var firstError: Exception? = null
            parts.forEachIndexed { idx, part ->
                val partFile = File(cnDictsDir, ".${preset.id}.part$idx.download.tmp")
                tempFiles.add(partFile)
                try {
                    val req = Request.Builder()
                        .url(part.url)
                        .header("User-Agent", REMOTE_LEXICON_USER_AGENT)
                        .get()
                        .build()
                    val digest = MessageDigest.getInstance("SHA-256")
                    var partBytes = 0L
                    var responseEtag: String? = null

                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            throw IllegalStateException("HTTP ${resp.code}")
                        }
                        responseEtag = resp.header("ETag")
                        val body = resp.body ?: throw IllegalStateException("空响应体")
                        val expectedLen = preset.expectedBytes.takeIf { it > 0L } ?: body.contentLength()
                        body.byteStream().use { input ->
                            FileOutputStream(partFile).use { output ->
                                val buf = ByteArray(32 * 1024)
                                var n = input.read(buf)
                                while (n > 0) {
                                    output.write(buf, 0, n)
                                    digest.update(buf, 0, n)
                                    partBytes += n
                                    cumulativeBytes += n
                                    val now = System.currentTimeMillis()
                                    if (!preserveReadyDuringNetworkPhase && now - lastReportMs >= 200L) {
                                        lastReportMs = now
                                        val frac = if (expectedLen > 0L) {
                                            (cumulativeBytes.toFloat() / expectedLen.toFloat()).coerceIn(0f, 1f)
                                        } else {
                                            ((idx + 0.5f) / parts.size.toFloat()).coerceIn(0.1f, 0.9f)
                                        }
                                        val pct = (frac * 100).toInt()
                                        _deploymentState.value = RimeDeploymentState.Deploying(
                                            progress = 0.05f + 0.62f * frac,
                                            message = "正在下载「${preset.displayName}」($pct%)…"
                                        )
                                    }
                                    n = input.read(buf)
                                }
                            }
                        }
                    }
                    if (partBytes <= 0L) {
                        throw IllegalStateException("下载内容为空")
                    }
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    val expectedSha = part.expectedSha256?.trim()?.lowercase()
                    if (!expectedSha.isNullOrEmpty() && actualSha != expectedSha) {
                        throw SecurityException("SHA-256 校验未通过，已中止挂载")
                    }
                    newFingerprints[idx] = formatPartFingerprint(part.format, responseEtag, actualSha)
                    typedFiles.add(partFile to part.format)
                } catch (e: Exception) {
                    if (!preset.isLiveRolling || e is SecurityException) {
                        throw e
                    }
                    if (firstError == null) firstError = e
                    runCatching { partFile.delete() }
                }
            }

            if (typedFiles.isEmpty()) {
                throw firstError ?: IllegalStateException("所有热词源均不可用")
            }

            enteredInstallPhase = true
            val descriptor = installRemoteOpenLexiconFromTypedFilesSync(preset, typedFiles)
            if (preset.isLiveRolling) {
                writeRemoteLexiconEtags(preset.id, newFingerprints)
                writeLiveLexiconLastCheckMs(preset.id, System.currentTimeMillis())
            }
            descriptor
        } catch (e: Exception) {
            if (!preserveReadyDuringNetworkPhase || enteredInstallPhase) {
                _deploymentState.value = RimeDeploymentState.Error(
                    "开源词库下载失败: ${e.message ?: "请检查网络"}"
                )
            }
            throw e
        } finally {
            tempFiles.forEach { f -> runCatching { f.delete() } }
        }
    }

    /**
     * Checks and incrementally updates a rolling live lexicon preset (defaulting to daily hotwords)
     * using HTTP `ETag` / `If-None-Match` conditional requests (with content SHA-256 fallback for
     * endpoints like Sogou `.scel` that omit `ETag`). Returns [LiveLexiconSyncResult.AlreadyUpToDate]
     * immediately without recompiling Rime dictionaries when all reachable sources are unchanged.
     */
    suspend fun refreshLiveHotwordsLexicon(
        force: Boolean = false,
        httpClient: OkHttpClient? = null,
        silentBackgroundCheck: Boolean = false
    ): LiveLexiconSyncResult = refreshLiveRemoteLexicon(
        presetId = RemoteLexiconCatalog.ID_LIVE_DAILY_HOTWORDS,
        force = force,
        httpClient = httpClient,
        silentBackgroundCheck = silentBackgroundCheck
    )

    /**
     * Silently checks and refreshes the subscribed daily hotwords lexicon if it is installed,
     * enabled, and older than [maxAgeMillis] (default 24 hours). Never blocks IME startup.
     */
    suspend fun refreshLiveHotwordsIfStale(
        maxAgeMillis: Long = LIVE_HOTWORDS_AUTO_REFRESH_INTERVAL_MS,
        nowMillis: Long = System.currentTimeMillis(),
        httpClient: OkHttpClient? = null
    ): LiveLexiconSyncResult? {
        val presetId = RemoteLexiconCatalog.ID_LIVE_DAILY_HOTWORDS
        val existing = getUserLexiconManager().findLexicon(presetId) ?: return null
        if (!existing.enabled) return null
        val preset = RemoteLexiconCatalog.findPreset(presetId) ?: return null
        val savedFingerprints = readRemoteLexiconEtags(presetId)
        val needsParserMigration = hasLegacyScelFingerprint(preset, savedFingerprints)
        val lastCheck = maxOf(readLiveLexiconLastCheckMs(presetId), existing.updatedAtMs)
        if (!needsParserMigration && lastCheck > 0L && (nowMillis - lastCheck) < maxAgeMillis) {
            return null
        }
        return refreshLiveHotwordsLexicon(
            force = false,
            httpClient = httpClient,
            silentBackgroundCheck = true
        )
    }

    suspend fun refreshLiveRemoteLexicon(
        presetId: String,
        force: Boolean = false,
        httpClient: OkHttpClient? = null,
        silentBackgroundCheck: Boolean = false
    ): LiveLexiconSyncResult = withContext(Dispatchers.IO + NonCancellable) {
        val preset = RemoteLexiconCatalog.findPreset(presetId)
            ?: throw IllegalArgumentException("未知开源词库: $presetId")
        val existing = getUserLexiconManager().findLexicon(preset.id)
        val savedFingerprints = readRemoteLexiconEtags(preset.id)
        val parts = preset.allTypedSourceParts()

        if (force || existing == null || savedFingerprints.size != parts.size || savedFingerprints.all { it.isBlank() }) {
            val desc = downloadRemoteOpenLexicon(
                preset.id,
                httpClient = httpClient,
                silentBackgroundCheck = silentBackgroundCheck
            )
            return@withContext LiveLexiconSyncResult.Updated(desc)
        }

        val cnDictsDir = File(sharedDir, "cn_dicts").apply { mkdirs() }
        val client = httpClient ?: OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val downloadedPartFiles = arrayOfNulls<File>(parts.size)
        val latestFingerprints = savedFingerprints.toMutableList()
        var anyModified = false
        var reachableParts = 0
        var firstError: Exception? = null
        val preserveReadyDuringNetworkPhase = silentBackgroundCheck && _deploymentState.value is RimeDeploymentState.Ready
        var enteredInstallPhase = false

        try {
            if (!preserveReadyDuringNetworkPhase) {
                _deploymentState.value = RimeDeploymentState.Deploying(
                    progress = 0.12f,
                    message = "正在检查「${preset.displayName}」上游更新…"
                )
            }
            parts.forEachIndexed { idx, part ->
                val savedFp = savedFingerprints[idx]
                val isLegacyScelFp = part.format == RemoteLexiconFormat.SOGOU_SCEL &&
                    !savedFp.startsWith(SCEL_FINGERPRINT_PREFIX)
                val normalizedSavedFp = if (part.format == RemoteLexiconFormat.SOGOU_SCEL) {
                    savedFp.removePrefix(SCEL_FINGERPRINT_PREFIX)
                } else {
                    savedFp
                }
                val savedEtag = when {
                    isLegacyScelFp -> ""
                    normalizedSavedFp.startsWith("etag:") -> normalizedSavedFp.removePrefix("etag:").trim()
                    normalizedSavedFp.startsWith("sha256:") -> ""
                    else -> normalizedSavedFp.trim()
                }
                try {
                    val reqBuilder = Request.Builder()
                        .url(part.url)
                        .header("User-Agent", REMOTE_LEXICON_USER_AGENT)
                        .get()
                    if (savedEtag.isNotEmpty()) {
                        reqBuilder.header("If-None-Match", savedEtag)
                    }
                    client.newCall(reqBuilder.build()).execute().use { resp ->
                        when {
                            resp.code == 304 -> {
                                reachableParts++
                            }
                            resp.isSuccessful -> {
                                reachableParts++
                                val partFile = File(cnDictsDir, ".${preset.id}.live$idx.tmp")
                                val body = resp.body ?: throw IllegalStateException("空响应体")
                                val digest = MessageDigest.getInstance("SHA-256")
                                var bytes = 0L
                                body.byteStream().use { input ->
                                    FileOutputStream(partFile).use { output ->
                                        val buf = ByteArray(32 * 1024)
                                        var n = input.read(buf)
                                        while (n > 0) {
                                            output.write(buf, 0, n)
                                            digest.update(buf, 0, n)
                                            bytes += n
                                            n = input.read(buf)
                                        }
                                    }
                                }
                                if (bytes <= 0L) {
                                    runCatching { partFile.delete() }
                                    throw IllegalStateException("下载内容为空")
                                }
                                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                                val expectedSha = part.expectedSha256?.trim()?.lowercase()
                                if (!expectedSha.isNullOrEmpty() && actualSha != expectedSha) {
                                    runCatching { partFile.delete() }
                                    throw SecurityException("SHA-256 校验未通过，已中止挂载")
                                }
                                downloadedPartFiles[idx] = partFile
                                val nextFp = formatPartFingerprint(part.format, resp.header("ETag"), actualSha)
                                latestFingerprints[idx] = nextFp
                                val unchangedByFingerprint = !isLegacyScelFp &&
                                    savedFp.isNotEmpty() &&
                                    nextFp == savedFp
                                if (!unchangedByFingerprint) {
                                    anyModified = true
                                }
                            }
                            else -> throw IllegalStateException("HTTP ${resp.code}")
                        }
                    }
                } catch (e: Exception) {
                    if (!preset.isLiveRolling || e is SecurityException) {
                        throw e
                    }
                    if (firstError == null) firstError = e
                }
            }

            if (reachableParts == 0) {
                throw firstError ?: IllegalStateException("所有热词源均不可用")
            }

            if (!anyModified) {
                writeLiveLexiconLastCheckMs(preset.id, System.currentTimeMillis())
                if (!preserveReadyDuringNetworkPhase) {
                    val ready = buildReadyState(wordCount = rimeBridge.wordCount, deployDurationMs = 1L)
                    _deploymentState.value = ready
                }
                return@withContext LiveLexiconSyncResult.AlreadyUpToDate(existing)
            }

            // At least one part changed: fetch any remaining 304-skipped parts so we compile a complete table
            parts.forEachIndexed { idx, part ->
                if (downloadedPartFiles[idx] != null) return@forEachIndexed
                try {
                    val partFile = File(cnDictsDir, ".${preset.id}.live$idx.tmp")
                    val req = Request.Builder()
                        .url(part.url)
                        .header("User-Agent", REMOTE_LEXICON_USER_AGENT)
                        .get()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                        val body = resp.body ?: throw IllegalStateException("空响应体")
                        val digest = MessageDigest.getInstance("SHA-256")
                        var bytes = 0L
                        body.byteStream().use { input ->
                            FileOutputStream(partFile).use { output ->
                                val buf = ByteArray(32 * 1024)
                                var n = input.read(buf)
                                while (n > 0) {
                                    output.write(buf, 0, n)
                                    digest.update(buf, 0, n)
                                    bytes += n
                                    n = input.read(buf)
                                }
                            }
                        }
                        if (bytes <= 0L) {
                            runCatching { partFile.delete() }
                            throw IllegalStateException("下载内容为空")
                        }
                        val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                        val expectedSha = part.expectedSha256?.trim()?.lowercase()
                        if (!expectedSha.isNullOrEmpty() && actualSha != expectedSha) {
                            runCatching { partFile.delete() }
                            throw SecurityException("SHA-256 校验未通过，已中止挂载")
                        }
                        downloadedPartFiles[idx] = partFile
                        latestFingerprints[idx] = formatPartFingerprint(part.format, resp.header("ETag"), actualSha)
                    }
                } catch (e: Exception) {
                    if (!preset.isLiveRolling || e is SecurityException) {
                        throw e
                    }
                }
            }

            val typedFiles = ArrayList<Pair<File, RemoteLexiconFormat>>(parts.size)
            parts.forEachIndexed { idx, part ->
                val f = downloadedPartFiles[idx]
                if (f != null && f.isFile && f.length() > 0L) {
                    typedFiles.add(f to part.format)
                }
            }
            if (typedFiles.isEmpty()) {
                throw firstError ?: IllegalStateException("热词合并内容为空")
            }

            enteredInstallPhase = true
            val descriptor = installRemoteOpenLexiconFromTypedFilesSync(preset, typedFiles)
            writeRemoteLexiconEtags(preset.id, latestFingerprints)
            writeLiveLexiconLastCheckMs(preset.id, System.currentTimeMillis())
            LiveLexiconSyncResult.Updated(descriptor)
        } catch (e: Exception) {
            if (!preserveReadyDuringNetworkPhase || enteredInstallPhase) {
                _deploymentState.value = RimeDeploymentState.Error(
                    "热词更新失败: ${e.message ?: "请检查网络"}"
                )
            }
            throw e
        } finally {
            downloadedPartFiles.forEach { f -> if (f != null) runCatching { f.delete() } }
        }
    }

    private fun openSequentialFiles(files: List<File>): InputStream {
        require(files.isNotEmpty()) { "词库源列表为空" }
        if (files.size == 1) return FileInputStream(files.first())
        val streams = ArrayList<InputStream>(files.size * 2)
        files.forEachIndexed { idx, f ->
            if (idx > 0) streams.add(java.io.ByteArrayInputStream(byteArrayOf('\n'.code.toByte())))
            streams.add(FileInputStream(f))
        }
        return SequenceInputStream(Collections.enumeration(streams))
    }

    private fun remoteLexiconEtagFile(presetId: String): File =
        File(File(sharedDir, "cn_dicts"), ".etag_$presetId.txt")

    private fun readRemoteLexiconEtags(presetId: String): List<String> {
        val file = remoteLexiconEtagFile(presetId)
        if (!file.isFile) return emptyList()
        return runCatching { file.readLines(Charsets.UTF_8).map { it.trim() } }.getOrDefault(emptyList())
    }

    private fun writeRemoteLexiconEtags(presetId: String, etags: List<String>) {
        if (etags.isEmpty() || etags.all { it.isBlank() }) return
        runCatching {
            val file = remoteLexiconEtagFile(presetId)
            file.parentFile?.mkdirs()
            file.writeText(etags.joinToString("\n"), Charsets.UTF_8)
        }
    }

    private fun remoteLexiconLastCheckFile(presetId: String): File =
        File(File(sharedDir, "cn_dicts"), ".last_check_$presetId.txt")

    private fun readLiveLexiconLastCheckMs(presetId: String): Long {
        val file = remoteLexiconLastCheckFile(presetId)
        if (!file.isFile) return 0L
        return runCatching { file.readText(Charsets.UTF_8).trim().toLongOrNull() ?: 0L }.getOrDefault(0L)
    }

    private fun writeLiveLexiconLastCheckMs(presetId: String, timestampMs: Long) {
        runCatching {
            val file = remoteLexiconLastCheckFile(presetId)
            file.parentFile?.mkdirs()
            file.writeText(timestampMs.toString(), Charsets.UTF_8)
        }
    }

    suspend fun removeRemoteOpenLexicon(presetId: String): Boolean {
        runCatching { remoteLexiconEtagFile(presetId).delete() }
        runCatching { remoteLexiconLastCheckFile(presetId).delete() }
        return deleteUserLexicon(presetId)
    }

    private fun redeployRimeIceAfterUserLexiconChangeSync(statusLabel: String): RimeDeploymentState = synchronized(deployLock) {
        val t0 = System.currentTimeMillis()
        try {
            _deploymentState.value = RimeDeploymentState.Deploying(0.35f, statusLabel)
            sharedDir.mkdirs()
            userDir.mkdirs()
            syncRimeIceDictYaml()
            runCatching { refreshGraphIndexAsync() }
            syncGrammarPatches(installedGrammarModelId())
            val targetSchemaId = rimeBridge.activeSchemaId.ifBlank { "rime_ice" }
            if (!rimeBridge.isDeployed) {
                rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
            }
            val prepareBeforeMaintenance = {
                invalidateCompiledTableFiles(preserveEnglishTables = true)
                ensureDefaultCustomYaml(sharedDir, primarySchemaId = targetSchemaId)
            }
            val ok = if (rimeBridge is RimeBridge) {
                rimeBridge.deployWithCleanup(targetSchemaId, prepareBeforeMaintenance)
            } else {
                prepareBeforeMaintenance()
                rimeBridge.deploy(targetSchemaId)
            }
            if (!ok && rimeBridge.isNativeLoaded) {
                throw IllegalStateException("Rime 词库重编译未完成 ($targetSchemaId)")
            }
            val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            val ready = buildReadyState(
                wordCount = rimeBridge.wordCount,
                deployDurationMs = elapsed
            )
            _deploymentState.value = ready
            _metadataVersion.value++
            ready
        } catch (e: Exception) {
            val err = RimeDeploymentState.Error(e.message ?: "扩展词库部署失败")
            _deploymentState.value = err
            err
        }
    }

    fun reloadActiveEnhancedSchemaSync(schemaId: String = activeSchemaProfile.schemaId): RimeDeploymentState {
        val t0 = System.currentTimeMillis()
        val targetId = schemaId.ifBlank { activeSchemaProfile.schemaId }.ifBlank { "flypy" }
        return try {
            sharedDir.mkdirs()
            userDir.mkdirs()
            val dictFile = File(sharedDir, "$targetId.dict.yaml")
            val briefSnap = File(sharedDir, "$targetId.brief.idx")
            if (dictFile.exists() && briefSnap.exists()) {
                runCatching { briefSnap.delete() }
            }
            ensureDefaultCustomYaml(sharedDir, primarySchemaId = targetId)
            rimeBridge.initialize(sharedDir.absolutePath, userDir.absolutePath)
            val ok = rimeBridge.deploy(targetId)
            refreshEnhancedMetadataFromDir(sharedDir, targetId)
            if (!ok && rimeBridge.isNativeLoaded) {
                throw IllegalStateException("librime 原生重载未完成 ($targetId)")
            }
            val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            val ready = RimeDeploymentState.Ready(
                wordCount = rimeBridge.wordCount,
                hasFullRimeIce = hasFullRimeIceDictionary(),
                activeSchemaId = rimeBridge.activeSchemaId.ifBlank { targetId },
                customSchemaName = readCustomSchemaName(),
                deployDurationMs = elapsed
            )
            _deploymentState.value = ready
            _metadataVersion.value++
            ready
        } catch (e: Exception) {
            val err = RimeDeploymentState.Error(e.message ?: "Rime 重载失败")
            _deploymentState.value = err
            err
        }
    }

    suspend fun reloadActiveEnhancedSchema(
        schemaId: String = activeSchemaProfile.schemaId
    ): RimeDeploymentState = withContext(Dispatchers.IO) {
        reloadActiveEnhancedSchemaSync(schemaId)
    }

    private fun refreshEnhancedMetadataFromDir(dir: File, schemaId: String) {
        val schemaFile = File(dir, "$schemaId.schema.yaml")
        val tomlFile = File(dir, "typefree.toml")
        val dictFile = File(dir, "$schemaId.dict.yaml")
        val perSchemaQuickFile = File(dir, "$schemaId.quick_symbols.yaml")
        val quickFile = if (perSchemaQuickFile.exists()) perSchemaQuickFile else File(dir, "quick_symbols.yaml")
        val briefSnap = File(dir, "$schemaId.brief.idx")
        val topFile = File(dir, "${schemaId}_top.txt")
        val userFile = File(dir, "${schemaId}_user.txt")

        activeSymbolTrie = if (quickFile.exists()) {
            runCatching {
                SymbolTrie.parseQuickSymbolsYaml(quickFile.readText(Charsets.UTF_8))
            }.getOrDefault(SymbolTrie.defaultXiaohe())
        } else {
            SymbolTrie.defaultXiaohe()
        }
        if (schemaFile.exists()) {
            val matchingToml = if (tomlFile.exists()) {
                runCatching { tomlFile.readText(Charsets.UTF_8) }.getOrNull()?.takeIf { text ->
                    val parsed = TypeFreeTomlParser.parse(text)
                    parsed.schemaId == schemaId || !text.contains("schema_id")
                }
            } else {
                null
            }
            runCatching {
                val inspected = SchemaInspector.inspect(
                    schemaYaml = schemaFile.readText(Charsets.UTF_8),
                    dictYamlContent = if (dictFile.exists()) dictFile.readText(Charsets.UTF_8) else null,
                    tomlOverrideContent = matchingToml
                )
                activeSchemaProfile = inspected.copy(
                    directCommandsEnabled = inspected.schemaId == "flypy" && inspected.directCommandsEnabled
                )
            }
        } else {
            activeSchemaProfile = if (BuildConfig.IS_XIAOHE_FLAVOR && schemaId == "flypy") {
                SchemaProfile.defaultXiaoheFlypy()
            } else {
                SchemaProfile.defaultSentencePinyin(schemaId = schemaId)
            }
        }
        val canReuseBriefSnapshot = briefSnap.exists() &&
            isBriefSnapshotCurrentVersion(briefSnap) &&
            (!dictFile.exists() || (
                (!topFile.exists() || briefSnap.lastModified() >= topFile.lastModified()) &&
                    (!userFile.exists() || briefSnap.lastModified() >= userFile.lastModified())
                ))
        activeBriefIndex = if (activeSchemaProfile.reverseSplitEnabled) {
            runCatching {
                when {
                    canReuseBriefSnapshot -> BriefPrefixIndex.readSnapshot(briefSnap)
                    dictFile.exists() -> {
                        val built = BriefPrefixIndex.buildFromDictLines(
                            mainDictLines = dictFile.readLines(Charsets.UTF_8).asSequence(),
                            topDictLines = topFile.takeIf { it.exists() }
                                ?.readLines(Charsets.UTF_8).orEmpty().asSequence(),
                            userDictLines = userFile.takeIf { it.exists() }
                                ?.readLines(Charsets.UTF_8).orEmpty().asSequence(),
                            gt4GuardTwoPrefixes = activeSchemaProfile.gt4GuardPrefixes
                        )
                        runCatching { built.writeSnapshot(briefSnap) }
                        built
                    }
                    else -> {
                        val okLines = File(dir, "${schemaId}_ok.txt")
                            .takeIf { it.exists() }
                            ?.readLines(Charsets.UTF_8)
                            .orEmpty()
                            .asSequence()
                        val probed = BriefPrefixIndex.buildFrom702SlotProbing(
                            prober = object : RimeCodeProber {
                                override fun probeCandidates(code: String, maxCount: Int): List<String> =
                                    rimeBridge.probeCandidatesForCode(code, maxCount)

                                override fun probeBatch(codes: List<String>, maxCount: Int): List<List<String>> =
                                    rimeBridge.probeBatchCandidatesForCodes(codes, maxCount)
                            },
                            topDictLines = topFile.takeIf { it.exists() }
                                ?.readLines(Charsets.UTF_8).orEmpty().asSequence(),
                            userDictLines = userFile.takeIf { it.exists() }
                                ?.readLines(Charsets.UTF_8).orEmpty().asSequence(),
                            affixGuardPrefixes = activeSchemaProfile.gt4GuardPrefixes,
                            extraContinuationLines = okLines
                        )
                        if (probed.totalBrief1Entries > 0 || probed.totalBrief2Entries > 0) {
                            runCatching { probed.writeSnapshot(briefSnap) }
                        }
                        probed
                    }
                }
            }.getOrDefault(BriefPrefixIndex.empty())
        } else {
            BriefPrefixIndex.empty()
        }
        activeLiveWordFrequencyLookup = if (activeSchemaProfile.reverseSplitEnabled && !dictFile.exists()) {
            val freqMap = getOrLoadOpenWordFrequencyMap()
            if (freqMap.isNotEmpty()) {
                { word -> freqMap[word] ?: 0 }
            } else {
                null
            }
        } else {
            null
        }
        activeReverseLookupMap = emptyMap()
        refreshReverseLookupFromDir(dir, activeSchemaProfile.reverseLookupDict)
    }

    private fun refreshReverseLookupFromDir(dir: File, reverseDictName: String?) {
        val merged = LinkedHashMap<String, MutableList<String>>()
        if (!reverseDictName.isNullOrBlank()) {
            val dzFile = File(dir, "$reverseDictName.dict.yaml")
            if (dzFile.exists()) {
                runCatching {
                    val baseMap = DirectCommandEngine.loadReverseLookupFromDictLines(
                        dzFile.readLines(Charsets.UTF_8).asSequence()
                    )
                    for ((word, codes) in baseMap) {
                        val list = merged.getOrPut(word) { ArrayList(codes.size) }
                        for (code in codes) {
                            if (code !in list) list.add(code)
                        }
                    }
                }
            }
        }
        val extRoot = if (File(dir, "ext").isDirectory) dir else sharedDir
        runCatching {
            val extMap = SubDictToggleManager(extRoot).loadEnabledExtReverseLookup(activeSchemaProfile.schemaId)
            for ((word, codes) in extMap) {
                val list = merged.getOrPut(word) { ArrayList(codes.size) }
                for (code in codes) {
                    if (code !in list) list.add(code)
                }
            }
        }
        activeReverseLookupMap = merged
    }

    private fun isBriefSnapshotCurrentVersion(file: File): Boolean {
        if (!file.isFile || file.length() < 8L) return false
        return runCatching {
            java.io.DataInputStream(FileInputStream(file)).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                magic == 0x54464249 && version == BriefPrefixIndex.SNAPSHOT_VERSION
            }
        }.getOrDefault(false)
    }

    private fun ensureDefaultCustomYaml(dir: File, primarySchemaId: String? = null) {
        val discoveredIds = LinkedHashSet<String>()
        fun collectSchemaIdsFromDir(schemaDir: File) {
            if (!schemaDir.isDirectory) return
            schemaDir.listFiles().orEmpty()
                .filter { it.isFile && it.name.endsWith(".schema.yaml") }
                .sortedBy { it.name }
                .forEach { file ->
                    val sid = parseSchemaMetadata(file).first
                        ?: file.name.removeSuffix(".schema.yaml")
                    if (sid.isNotBlank() && (!sid.endsWith("dz") || sid == primarySchemaId)) {
                        discoveredIds.add(sid)
                    }
                }
        }
        collectSchemaIdsFromDir(dir)
        collectSchemaIdsFromDir(File(dir, "build"))

        val orderedIds = LinkedHashSet<String>()
        if (!primarySchemaId.isNullOrBlank() && primarySchemaId in discoveredIds) {
            orderedIds.add(primarySchemaId)
        }
        for (builtinId in listOf("rime_ice", "t9", "double_pinyin_flypy", "double_pinyin_flypy_14", "flypy")) {
            if (builtinId in discoveredIds) {
                orderedIds.add(builtinId)
            }
        }
        for (sid in discoveredIds) {
            orderedIds.add(sid)
        }
        if (orderedIds.isEmpty()) return

        val content = buildString {
            appendLine("# Auto-generated by TypeFree RimeDataManager")
            appendLine("patch:")
            appendLine("  schema_list:")
            for (sid in orderedIds) {
                appendLine("    - schema: $sid")
            }
        }
        File(dir, "default.custom.yaml").writeText(content, Charsets.UTF_8)
        // Clear cached compiled default.yaml so 1-second timestamp granularity never skips schema_list rebuild
        runCatching { File(dir, "build/default.yaml").delete() }
        runCatching { File(userDir, "build/default.yaml").delete() }
    }

    private fun needsBuiltInAssetRefresh(): Boolean {
        val versionFile = File(sharedDir, BUILTIN_ASSETS_VERSION_FILENAME)
        val recordedVersion = if (versionFile.exists()) {
            runCatching { versionFile.readText(Charsets.UTF_8).trim() }.getOrNull()
        } else {
            null
        }
        if (recordedVersion != BUILTIN_ASSETS_VERSION) return true

        val defaultYaml = File(sharedDir, "default.yaml")
        if (defaultYaml.exists()) {
            val defaultText = runCatching { defaultYaml.readText(Charsets.UTF_8) }.getOrDefault("")
            if (!defaultText.contains("double_pinyin_flypy_14")) return true
        }
        return false
    }

    private fun extractBuiltInAssetsIfNeeded(forceOverwrite: Boolean) {
        val ctx = appContext
        if (ctx != null) {
            val upgradeRefresh = needsBuiltInAssetRefresh()
            val effectiveForce = forceOverwrite || upgradeRefresh
            if (effectiveForce && !forceOverwrite) {
                invalidateCompiledTableFiles()
            }
            val preserveFullBaseDict = !forceOverwrite && hasFullRimeIceDictionary()
            for (assetName in BUILTIN_ASSET_FILES) {
                if (preserveFullBaseDict && assetName == BASE_DICT_RELATIVE_PATH) {
                    continue
                }
                val target = File(sharedDir, assetName)
                target.parentFile?.mkdirs()
                val shouldCopy = effectiveForce || !target.exists() || target.length() == 0L
                runCatching {
                    ctx.assets.open("rime/$assetName").use { input ->
                        if (shouldCopy) {
                            FileOutputStream(target).use { output ->
                                input.copyTo(output)
                            }
                        }
                    }
                }
            }
            if (effectiveForce) {
                for (obsolete in XIAOHE_FLAVOR_OPTIONAL_ASSETS) {
                    runCatching { File(sharedDir, obsolete).delete() }
                }
            }
            File(sharedDir, BUILTIN_ASSETS_VERSION_FILENAME).writeText(BUILTIN_ASSETS_VERSION, Charsets.UTF_8)
            return
        }

        // Unit-test fallback when appContext is null: copy from workspace assets/rime if present
        val localAssetDirs = listOf(
            File("src/main/assets/rime"),
            File("app/src/main/assets/rime"),
            File("../app/src/main/assets/rime")
        )
        val sourceDir = localAssetDirs.firstOrNull { it.exists() && it.isDirectory }
        if (sourceDir != null) {
            for (assetName in BUILTIN_ASSET_FILES) {
                val src = File(sourceDir, assetName)
                val dst = File(sharedDir, assetName)
                dst.parentFile?.mkdirs()
                if (src.exists() && (forceOverwrite || !dst.exists() || dst.length() == 0L)) {
                    src.copyTo(dst, overwrite = true)
                }
            }
        }
        if (BuildConfig.IS_XIAOHE_FLAVOR) {
            val xiaoheAssetDirs = listOf(
                File("src/xiaohe/assets/rime"),
                File("app/src/xiaohe/assets/rime"),
                File("../app/src/xiaohe/assets/rime")
            )
            val xiaoheDir = xiaoheAssetDirs.firstOrNull { it.exists() && it.isDirectory }
            if (xiaoheDir != null) {
                for (assetName in XIAOHE_FLAVOR_OPTIONAL_ASSETS) {
                    val src = File(xiaoheDir, assetName)
                    val dst = File(sharedDir, assetName)
                    dst.parentFile?.mkdirs()
                    if (src.exists() && (forceOverwrite || !dst.exists() || dst.length() == 0L)) {
                        src.copyTo(dst, overwrite = true)
                    }
                }
                if (File(xiaoheDir, "build/flypy.table.bin").exists() && !File(xiaoheDir, "flypy.dict.yaml").exists()) {
                    runCatching { File(sharedDir, "flypy.dict.yaml").delete() }
                    syncPrecompiledBinariesToUserBuild(File(sharedDir, "build"))
                }
            }
        }
        File(sharedDir, BUILTIN_ASSETS_VERSION_FILENAME).writeText(BUILTIN_ASSETS_VERSION, Charsets.UTF_8)
    }

    private fun syncPrecompiledBinariesToUserBuild(sourceBuildDir: File) {
        if (!sourceBuildDir.isDirectory) return
        val userBuildDir = File(userDir, "build").apply { mkdirs() }
        sourceBuildDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".bin") }
            .forEach { src ->
                runCatching { src.copyTo(File(userBuildDir, src.name), overwrite = true) }
            }
    }

    private fun countDictEntriesInFile(file: File): Int {
        if (!file.exists()) return 0
        var count = 0
        var inYamlHeader = false
        runCatching {
            file.forEachLine(Charsets.UTF_8) { raw ->
                val trimmed = raw.trim()
                if (trimmed == "---") {
                    inYamlHeader = true
                } else if (inYamlHeader) {
                    if (trimmed == "...") inYamlHeader = false
                } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && trimmed.contains('\t')) {
                    count++
                }
            }
        }
        return count
    }

    private fun parseSchemaMetadata(schemaFile: File): Pair<String?, String?> {
        var schemaId: String? = null
        var schemaName: String? = null
        runCatching {
            schemaFile.forEachLine(Charsets.UTF_8) { raw ->
                val line = raw.trim()
                if (line.startsWith("schema_id:")) {
                    schemaId = line.substringAfter("schema_id:").trim().trim('"', '\'')
                } else if (line.startsWith("name:") && schemaName == null) {
                    schemaName = line.substringAfter("name:").trim().trim('"', '\'')
                }
            }
        }
        return schemaId to schemaName
    }

    companion object {
        const val BASE_DICT_RELATIVE_PATH = "cn_dicts/base.dict.yaml"
        const val CHAR_DICT_RELATIVE_PATH = "cn_dicts/8105.dict.yaml"
        const val ORAL_GUARD_DICT_RELATIVE_PATH = "cn_dicts/oral_guard.dict.yaml"
        const val EXT_DICT_RELATIVE_PATH = "cn_dicts/ext.dict.yaml"
        const val OTHERS_DICT_RELATIVE_PATH = "cn_dicts/others.dict.yaml"
        const val TENCENT_DICT_RELATIVE_PATH = "cn_dicts/tencent.dict.yaml"
        const val FULL_DICT_MARKER_FILENAME = ".full_rime_ice_sha256"
        const val CUSTOM_SCHEMA_META_FILENAME = ".custom_schema_name"
        const val CUSTOM_SCHEMA_ID_FILENAME = ".custom_schema_id"
        const val FLYPY14_GRAMMAR_MODE_FILENAME = ".flypy14_grammar_mode"
        const val BUILTIN_ASSETS_VERSION_FILENAME = ".builtin_assets_version"
        const val BUILTIN_ASSETS_VERSION = "3.9.7-candidate-retrieval"
        const val LIVE_HOTWORDS_AUTO_REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L
        private const val REMOTE_LEXICON_USER_AGENT = "Mozilla/5.0 (Linux; Android 14) TypeNeo/3.9"
        private const val SCEL_FINGERPRINT_PREFIX = "scel-v2:"

        val OPENCC_ASSET_FILES = listOf(
            "opencc/s2tw.json",
            "opencc/s2t.json",
            "opencc/t2s.json",
            "opencc/s2twp.json",
            "opencc/s2hk.json",
            "opencc/t2tw.json",
            "opencc/tw2s.json",
            "opencc/CJK_Compatibility_Ideographs.ocd2",
            "opencc/STPhrases.ocd2",
            "opencc/STPhrases_GeneratedFromRegionalPhrases.ocd2",
            "opencc/STCharacters.ocd2",
            "opencc/TWVariantsPhrases.ocd2",
            "opencc/TWVariants.ocd2",
            "opencc/TWPhrases.ocd2",
            "opencc/TWVariantsRevPhrases.ocd2",
            "opencc/TWVariantsRev.ocd2",
            "opencc/HKVariantsPhrases.ocd2",
            "opencc/HKVariants.ocd2",
            "opencc/TSPhrases.ocd2",
            "opencc/TSCharactersExt.ocd2",
            "opencc/TSCharacters.ocd2"
        )

        val ENGLISH_MIX_ASSET_FILES = listOf(
            "melt_eng.dict.yaml",
            "en_dicts/en.dict.yaml",
            "en_dicts/en_ext.dict.yaml",
            "en_dicts/cn_en.txt",
            "en_dicts/cn_en_flypy.txt"
        )

        val BUILTIN_ASSET_FILES = listOf(
            "default.yaml",
            "rime_ice.schema.yaml",
            "t9.schema.yaml",
            "double_pinyin_flypy.schema.yaml",
            "double_pinyin_flypy_14.schema.yaml",
            "rime_ice.dict.yaml",
            CHAR_DICT_RELATIVE_PATH,
            BASE_DICT_RELATIVE_PATH,
            ORAL_GUARD_DICT_RELATIVE_PATH
        ) + ENGLISH_MIX_ASSET_FILES + OPENCC_ASSET_FILES

        val XIAOHE_FLAVOR_OPTIONAL_ASSETS = listOf(
            "flypy.schema.yaml",
            "flypy.dict.yaml",
            "flypy_top.txt",
            "flypy_sys.txt",
            "flypy_user.txt",
            "flypy_full.txt",
            "flypy_ok.txt",
            "flypydz.schema.yaml",
            "flypydz.dict.yaml",
            "quick_symbols.yaml",
            "typefree.toml",
            "build/flypy.table.bin",
            "build/flypy.prism.bin",
            "build/flypy.reverse.bin"
        )

        /**
         * Pinned upstream `iDvel/rime-ice` baseline (`2026.12.04`, commit `88bf44d41b4f33ed2578b896e9d9606b572f7592`)
         * and exact SHA-256 digests for `cn_dicts/{base,ext,others,tencent}.dict.yaml`.
         */
        const val RIME_ICE_RELEASE_TAG = "2026.12.04"
        const val RIME_ICE_RELEASE_COMMIT = "88bf44d41b4f33ed2578b896e9d9606b572f7592"
        const val RIME_ICE_BASE_DICT_URL =
            "https://raw.githubusercontent.com/iDvel/rime-ice/$RIME_ICE_RELEASE_COMMIT/cn_dicts/base.dict.yaml"
        const val RIME_ICE_BASE_DICT_SHA256 =
            "c1f07daa4680a437a04169211e4a80b19923fd61cff322753d3ee98a7e1bffc8"
        const val RIME_ICE_EXT_DICT_URL =
            "https://raw.githubusercontent.com/iDvel/rime-ice/$RIME_ICE_RELEASE_COMMIT/cn_dicts/ext.dict.yaml"
        const val RIME_ICE_EXT_DICT_SHA256 =
            "f713d82f5a3c38bf955fef631353c6bd08c3e1ae6674d7db0c4f286480d760a1"
        const val RIME_ICE_OTHERS_DICT_URL =
            "https://raw.githubusercontent.com/iDvel/rime-ice/$RIME_ICE_RELEASE_COMMIT/cn_dicts/others.dict.yaml"
        const val RIME_ICE_OTHERS_DICT_SHA256 =
            "c7475d773e619f61b88d47fa8ec789aba02aa0d1c98edaed309e53487b048b32"
        const val RIME_ICE_TENCENT_DICT_URL =
            "https://raw.githubusercontent.com/iDvel/rime-ice/$RIME_ICE_RELEASE_COMMIT/cn_dicts/tencent.dict.yaml"
        const val RIME_ICE_TENCENT_DICT_SHA256 =
            "af31db5df83239e50ee6da015ab5801953be544117fcf7419988ca315f55102b"

        /**
         * Open-source `librime-octagram` language models for Chinese sentence prediction & disambiguation.
         */
        val GRAMMAR_MODEL_PRESETS: List<GrammarModelPreset> = GrammarModelPolicy.PRESETS

        /**
         * Open-source Apache-2.0 `chinese-ime-lm` safetensors on-device neural sentence rerankers.
         */
        val NEURAL_MODEL_PRESETS: List<NeuralModelPreset> = NeuralRerankerPolicy.PRESETS

        fun computeFileSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(16 * 1024)
                var n = fis.read(buf)
                while (n > 0) {
                    digest.update(buf, 0, n)
                    n = fis.read(buf)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
