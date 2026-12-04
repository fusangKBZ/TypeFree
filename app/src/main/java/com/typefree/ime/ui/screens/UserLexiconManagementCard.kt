package com.typefree.ime.ui.screens

import android.Manifest
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.core.ime.lexicon.CuratedLexiconCatalog
import com.typefree.core.ime.lexicon.ExternalLexiconParseResult
import com.typefree.core.ime.lexicon.RemoteLexiconCatalog
import com.typefree.core.ime.lexicon.ShortcutPhraseCandidate
import com.typefree.core.ime.lexicon.UserLexiconDescriptor
import com.typefree.core.ime.lexicon.UserLexiconSource
import com.typefree.core.ime.lexicon.UserRimeLexiconManager
import com.typefree.ime.TypeFreeApp
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.LocalContactsReader
import com.typefree.ime.data.SnippetEntry
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.ime.ui.theme.TypeFreeEmerald
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Unified user extension lexicon & local-only contacts name import card.
 *
 * All enabled extension tables are mounted into `rime_ice.dict.yaml` so 14-key Flypy,
 * 26-key Flypy, Full Pinyin, and T9 share them automatically.
 */
@Composable
fun UserLexiconManagementCard(
    repository: AppRepository,
    rimeDeployState: RimeDeploymentState,
    metadataVersion: Long
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rimeDataManager = TypeFreeApp.instance.rimeDataManager
    val isDeploying = rimeDeployState is RimeDeploymentState.Deploying

    var isBusy by remember { mutableStateOf(false) }
    var showAllCuratedPacks by remember { mutableStateOf(false) }
    var showRemoteOpenCatalog by remember { mutableStateOf(false) }
    var pendingPreview by remember { mutableStateOf<ExternalLexiconParseResult?>(null) }
    var pendingDeleteTarget by remember { mutableStateOf<UserLexiconDescriptor?>(null) }

    val lexicons = remember(metadataVersion, rimeDeployState) {
        rimeDataManager.listUserLexicons()
    }
    val curatedPacks = remember {
        rimeDataManager.listCuratedLexiconPacks()
    }
    val remotePresets = remember {
        rimeDataManager.listRemoteOpenLexiconPresets()
    }
    val lexiconById = remember(lexicons) {
        lexicons.associateBy { it.id }
    }
    val enabledCuratedCount = remember(curatedPacks, lexiconById) {
        curatedPacks.count { lexiconById[it.id]?.enabled == true }
    }
    val installedRemoteCount = remember(remotePresets, lexiconById) {
        remotePresets.count { lexiconById.containsKey(it.id) }
    }
    val customImportedLexicons = remember(lexicons) {
        lexicons.filterNot {
            CuratedLexiconCatalog.isCuratedPackId(it.id) || RemoteLexiconCatalog.isRemotePresetId(it.id)
        }
    }
    val contactsLexicon = remember(lexiconById) {
        lexiconById[UserRimeLexiconManager.CONTACTS_LEXICON_ID]
    }

    fun runLocalContactsImport() {
        scope.launch {
            isBusy = true
            try {
                val names = withContext(Dispatchers.IO) {
                    LocalContactsReader.readDisplayNames(context)
                }
                val summary = rimeDataManager.importLocalContactNames(names)
                val msg = if (summary.importedCount > 0) {
                    "✓ 已本地导入 ${summary.importedCount} 位联系人姓名（忽略 ${summary.skippedCount} 条非中文/噪音项）"
                } else {
                    "未识别到可导入的 2～4 字中文联系人姓名"
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(
                    context,
                    "通讯录读取失败: ${e.message ?: "请检查权限"}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                isBusy = false
            }
        }
    }

    val contactsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            runLocalContactsImport()
        } else {
            Toast.makeText(context, "未授予通讯录权限，未读取任何联系人数据", Toast.LENGTH_SHORT).show()
        }
    }

    val lexiconFilePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isBusy = true
            try {
                val displayName = queryFileName(context, uri) ?: "custom_lexicon.txt"
                val parsed = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        rimeDataManager.previewExternalLexicon(displayName, stream)
                    } ?: throw IllegalArgumentException("无法打开所选词库文件")
                }
                if (parsed.rimeEntries.isEmpty() && parsed.shortcutCandidates.isEmpty()) {
                    Toast.makeText(
                        context,
                        "未解析到可导入词条（共检查 ${parsed.totalRawEntries} 条，拦截隐私 ${parsed.privacyFiltered.size} 条）",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    pendingPreview = parsed
                }
            } catch (e: Exception) {
                Toast.makeText(
                    context,
                    "解析词库失败: ${e.message ?: "文件格式不受支持"}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                isBusy = false
            }
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.52f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = "扩展词库与本地通讯录",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "支持 Gboard (.txt/.zip)、搜狗细胞词库 (.scel)、Rime (.dict.yaml) 与纯词单 (.txt)，自动本地注音并同步生效于 14 键 / 26 键小鹤双拼与全拼。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 17.sp
                    )
                }
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .size(18.dp),
                        strokeWidth = 2.dp
                    )
                }
            }

            if (isBusy || isDeploying) {
                val busyLabel = (rimeDeployState as? RimeDeploymentState.Deploying)?.message
                    ?: "正在后台解析并编译扩展词库，期间键盘保持响应…"
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = busyLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = TypeFreeEmerald,
                        fontWeight = FontWeight.SemiBold
                    )
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            Button(
                onClick = {
                    lexiconFilePickerLauncher.launch(arrayOf("*/*"))
                },
                enabled = !isDeploying && !isBusy,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "导入外部词库 (.txt / .scel / .dict.yaml / .zip)",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

            // Local-only Contacts Name Import Section
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = TypeFreeEmerald.copy(alpha = 0.08f),
                border = BorderStroke(0.8.dp, TypeFreeEmerald.copy(alpha = 0.35f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "本机通讯录人名词库",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = TypeFreeEmerald.copy(alpha = 0.16f)
                        ) {
                            Text(
                                text = "纯本地 · 绝不上传",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = TypeFreeEmerald,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }

                    Text(
                        text = if (contactsLexicon != null) {
                            "已本地挂载 ${contactsLexicon.wordCount} 位联系人姓名（按常见姓氏多音字注音）。仅读姓名，不读号码/邮箱/备注，不进语音热词，已排除系统云备份。"
                        } else {
                            "仅按需读取联系人姓名并本地注音（内置单/解/曾/查/区等姓氏多音字修正），不读号码与备注，不写入语音热词，已排除系统云备份。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 16.sp
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            onClick = {
                                if (LocalContactsReader.hasReadContactsPermission(context)) {
                                    runLocalContactsImport()
                                } else {
                                    contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                                }
                            },
                            enabled = !isDeploying && !isBusy,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = if (contactsLexicon != null) "重新同步通讯录人名" else "导入本机通讯录人名",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        if (contactsLexicon != null) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        isBusy = true
                                        try {
                                            rimeDataManager.clearContactsLexicon()
                                            Toast.makeText(context, "已彻底清空本地通讯录词库", Toast.LENGTH_SHORT).show()
                                        } catch (e: Exception) {
                                            Toast.makeText(context, "清空失败: ${e.message}", Toast.LENGTH_SHORT).show()
                                        } finally {
                                            isBusy = false
                                        }
                                    }
                                },
                                enabled = !isDeploying && !isBusy,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    text = "一键清空",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            // Built-in Curated Open-Domain Packs (8 packs, one-tap toggle, shared across all 4 schemes)
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "内置精选词包（${curatedPacks.size} 套一键启停）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                if (enabledCuratedCount > 0) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = TypeFreeEmerald.copy(alpha = 0.16f)
                    ) {
                        Text(
                            text = "已启 $enabledCuratedCount/${curatedPacks.size}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = TypeFreeEmerald,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
            }
            Text(
                text = "纯本地零隐私词包，覆盖俗语、生活、流行热词、社区热梗、体育、科技、娱乐与游戏；开启后 4 方案与 L1 联想同步生效。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 16.sp
            )
            val displayedCuratedPacks = remember(curatedPacks, showAllCuratedPacks) {
                if (showAllCuratedPacks) curatedPacks else curatedPacks.take(4)
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (pack in displayedCuratedPacks) {
                    val mounted = lexiconById[pack.id]
                    val isPackEnabled = mounted?.enabled == true
                    val displayWordCount = mounted?.wordCount?.takeIf { it > 0 } ?: pack.wordCount
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = if (isPackEnabled) {
                            TypeFreeEmerald.copy(alpha = 0.08f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
                        },
                        border = BorderStroke(
                            0.8.dp,
                            if (isPackEnabled) TypeFreeEmerald.copy(alpha = 0.40f)
                            else MaterialTheme.colorScheme.outline.copy(alpha = 0.28f)
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = pack.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "${displayWordCount} 词",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isPackEnabled) TypeFreeEmerald else MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                Text(
                                    text = pack.subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    lineHeight = 15.sp
                                )
                            }

                            Switch(
                                checked = isPackEnabled,
                                enabled = !isDeploying && !isBusy,
                                onCheckedChange = { nextEnabled ->
                                    scope.launch {
                                        isBusy = true
                                        try {
                                            rimeDataManager.setCuratedLexiconPackEnabled(pack.id, nextEnabled)
                                            Toast.makeText(
                                                context,
                                                if (nextEnabled) "✓ 已启用精选词包「${pack.displayName}」"
                                                else "已停用精选词包「${pack.displayName}」",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        } catch (e: Exception) {
                                            Toast.makeText(
                                                context,
                                                "切换词包失败: ${e.message ?: "请重试"}",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        } finally {
                                            isBusy = false
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }
            if (curatedPacks.size > 4) {
                OutlinedButton(
                    onClick = { showAllCuratedPacks = !showAllCuratedPacks },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = if (showAllCuratedPacks) {
                            "收起部分内置词包"
                        } else {
                            "展开全部 ${curatedPacks.size} 套垂直词包（含体育 / 科技 / 影视 / 游戏）"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // Online Open-Source Community & Domain Lexicons (Moegirl / Rime Frost / THUOCL / ZhWiki)
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = "开源社区与垂直词库在线下载（萌娘 / 白霜 / THUOCL / 维基）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "按需下载万级～数十万级开源词库（萌娘百科热梗、白霜热词/游戏/体育、THUOCL 各领域、维基网络用语与百科），不占安装包体积。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 15.sp
                    )
                }
                TextButton(
                    onClick = { showRemoteOpenCatalog = !showRemoteOpenCatalog },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = if (showRemoteOpenCatalog) {
                            "收起"
                        } else if (installedRemoteCount > 0) {
                            "管理 ($installedRemoteCount)"
                        } else {
                            "展开 (${remotePresets.size})"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            if (showRemoteOpenCatalog) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (preset in remotePresets) {
                        val mounted = lexiconById[preset.id]
                        val isInstalled = mounted != null
                        val isPresetEnabled = mounted?.enabled == true
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = if (isPresetEnabled) {
                                TypeFreeEmerald.copy(alpha = 0.08f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
                            },
                            border = BorderStroke(
                                0.8.dp,
                                if (isPresetEnabled) TypeFreeEmerald.copy(alpha = 0.40f)
                                else MaterialTheme.colorScheme.outline.copy(alpha = 0.28f)
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = preset.displayName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            text = if (isInstalled) "${mounted!!.wordCount} 词" else preset.sizeLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (isPresetEnabled) TypeFreeEmerald else MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                    Text(
                                        text = "${preset.categoryLabel} · ${preset.subtitle}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        lineHeight = 15.sp
                                    )
                                }

                                if (isInstalled) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Switch(
                                            checked = isPresetEnabled,
                                            enabled = !isDeploying && !isBusy,
                                            onCheckedChange = { nextEnabled ->
                                                scope.launch {
                                                    isBusy = true
                                                    try {
                                                        rimeDataManager.setUserLexiconEnabled(preset.id, nextEnabled)
                                                        Toast.makeText(
                                                            context,
                                                            if (nextEnabled) "已启用「${preset.displayName}」"
                                                            else "已停用「${preset.displayName}」",
                                                            Toast.LENGTH_SHORT
                                                        ).show()
                                                    } catch (e: Exception) {
                                                        Toast.makeText(context, "切换失败: ${e.message}", Toast.LENGTH_SHORT).show()
                                                    } finally {
                                                        isBusy = false
                                                    }
                                                }
                                            }
                                        )
                                        IconButton(
                                            onClick = { pendingDeleteTarget = mounted },
                                            enabled = !isDeploying && !isBusy
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Delete,
                                                contentDescription = "卸载词库",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                } else {
                                    FilledTonalButton(
                                        onClick = {
                                            scope.launch {
                                                isBusy = true
                                                try {
                                                    val desc = rimeDataManager.downloadRemoteOpenLexicon(preset.id)
                                                    Toast.makeText(
                                                        context,
                                                        "✓ 已下载并挂载「${preset.displayName}」(${desc.wordCount} 词)",
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                } catch (e: Exception) {
                                                    Toast.makeText(
                                                        context,
                                                        "下载失败: ${e.message ?: "请检查网络"}",
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                } finally {
                                                    isBusy = false
                                                }
                                            }
                                        },
                                        enabled = !isDeploying && !isBusy,
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Text(
                                            text = "下载",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Mounted user lexicons list (external imports & local contacts; built-in & remote packs shown above)
            if (customImportedLexicons.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                Text(
                    text = "已挂载扩展词库 (${customImportedLexicons.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (item in customImportedLexicons) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.30f))
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = item.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "${item.source.label} · ${item.wordCount} 词条",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Switch(
                                        checked = item.enabled,
                                        enabled = !isDeploying && !isBusy,
                                        onCheckedChange = { enabled ->
                                            scope.launch {
                                                isBusy = true
                                                try {
                                                    rimeDataManager.setUserLexiconEnabled(item.id, enabled)
                                                    Toast.makeText(
                                                        context,
                                                        if (enabled) "已启用「${item.displayName}」" else "已停用「${item.displayName}」",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                } catch (e: Exception) {
                                                    Toast.makeText(context, "切换失败: ${e.message}", Toast.LENGTH_SHORT).show()
                                                } finally {
                                                    isBusy = false
                                                }
                                            }
                                        }
                                    )
                                    IconButton(
                                        onClick = { pendingDeleteTarget = item },
                                        enabled = !isDeploying && !isBusy
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "删除词库",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Import Preview & Confirm Dialog
    val preview = pendingPreview
    if (preview != null) {
        ExternalLexiconPreviewDialog(
            preview = preview,
            onDismiss = { pendingPreview = null },
            onConfirm = { customName, importShortcuts ->
                pendingPreview = null
                scope.launch {
                    isBusy = true
                    try {
                        var rimeImportedCount = 0
                        if (preview.rimeEntries.isNotEmpty()) {
                            val desc = rimeDataManager.importParsedUserLexicon(
                                displayName = customName.trim().ifEmpty { preview.suggestedName },
                                source = UserLexiconSource.fromFormat(preview.format),
                                entries = preview.rimeEntries
                            )
                            rimeImportedCount = desc.wordCount
                        }

                        var snippetAddedCount = 0
                        if (importShortcuts && preview.shortcutCandidates.isNotEmpty()) {
                            snippetAddedCount = withContext(Dispatchers.IO) {
                                appendShortcutCandidatesToSnippets(
                                    repository = repository,
                                    candidates = preview.shortcutCandidates
                                )
                            }
                        }

                        val summaryParts = buildList {
                            if (rimeImportedCount > 0) add("主词库 +$rimeImportedCount 词")
                            if (snippetAddedCount > 0) add("编码短语 ;xx +$snippetAddedCount 条")
                        }.joinToString("，")
                        Toast.makeText(
                            context,
                            "✓ 导入完成：$summaryParts",
                            Toast.LENGTH_LONG
                        ).show()
                    } catch (e: Exception) {
                        Toast.makeText(
                            context,
                            "导入失败: ${e.message ?: "请重试"}",
                            Toast.LENGTH_LONG
                        ).show()
                    } finally {
                        isBusy = false
                    }
                }
            }
        )
    }

    // Delete Confirmation Dialog
    val delTarget = pendingDeleteTarget
    if (delTarget != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteTarget = null },
            title = { Text("删除扩展词库？", fontWeight = FontWeight.Bold) },
            text = {
                Text("将从本地移除「${delTarget.displayName}」（${delTarget.wordCount} 词条）并重新编译 Rime 词库。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDeleteTarget = null
                        scope.launch {
                            isBusy = true
                            try {
                                rimeDataManager.deleteUserLexicon(delTarget.id)
                                Toast.makeText(context, "已删除「${delTarget.displayName}」", Toast.LENGTH_SHORT).show()
                            } catch (e: Exception) {
                                Toast.makeText(context, "删除失败: ${e.message}", Toast.LENGTH_SHORT).show()
                            } finally {
                                isBusy = false
                            }
                        }
                    }
                ) {
                    Text("确认删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteTarget = null }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun ExternalLexiconPreviewDialog(
    preview: ExternalLexiconParseResult,
    onDismiss: () -> Unit,
    onConfirm: (displayName: String, importShortcuts: Boolean) -> Unit
) {
    var displayName by remember(preview) { mutableStateOf(preview.suggestedName) }
    var importShortcuts by remember(preview) {
        mutableStateOf(preview.shortcutCandidates.size in 1..30)
    }
    val canConfirm = preview.rimeEntries.isNotEmpty() || (importShortcuts && preview.shortcutCandidates.isNotEmpty())

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("导入词库预览", fontWeight = FontWeight.Bold)
                Text(
                    text = "识别格式：${preview.format.label}",
                    style = MaterialTheme.typography.labelMedium,
                    color = TypeFreeEmerald
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("词库显示名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text(
                    text = buildString {
                        append("• 纯中文可注音词条：${preview.rimeEntries.size} 条（写入主词库，14/26 键双拼与全拼通用）")
                        if (preview.skippedUnconvertibleCount > 0) {
                            append("\n• 无法注音或非标准项已跳过：${preview.skippedUnconvertibleCount} 条")
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 18.sp
                )

                if (preview.privacyFiltered.isNotEmpty()) {
                    val sampleText = preview.privacyFiltered.take(3).joinToString("、") { it.word }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
                    ) {
                        Text(
                            text = "已自动拦截 ${preview.privacyFiltered.size} 条疑似隐私/个人账号项（如：$sampleText），不会导入。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(10.dp),
                            lineHeight = 16.sp
                        )
                    }
                }

                if (preview.shortcutCandidates.isNotEmpty()) {
                    val sampleShortcuts = preview.shortcutCandidates
                        .take(3)
                        .joinToString("、") { ";${it.shortcut}→${it.word}" }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top
                    ) {
                        Checkbox(
                            checked = importShortcuts,
                            onCheckedChange = { importShortcuts = it }
                        )
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "将 ${preview.shortcutCandidates.size} 条中英/英文快捷码追加到「编码短语 ;xx」",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "示例：$sampleShortcuts（自动跳过已存在快捷码，不污染双拼候选）",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(displayName, importShortcuts) },
                enabled = canConfirm
            ) {
                Text("确认导入")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

internal fun appendShortcutCandidatesToSnippets(
    repository: AppRepository,
    candidates: List<ShortcutPhraseCandidate>
): Int {
    var addedCount = 0
    repository.updateSettings { curr ->
        val existingCodes = curr.snippets
            .map { it.flypyCode.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toHashSet()
        val existingPairs = curr.snippets
            .map { it.flypyCode.trim().lowercase() to it.content.trim() }
            .toHashSet()

        val additions = ArrayList<SnippetEntry>()
        for (cand in candidates) {
            val code = ";${cand.shortcut.trim().lowercase()}"
            val content = cand.word.trim()
            if (content.isEmpty() || code in existingCodes || (code to content) in existingPairs) {
                continue
            }
            existingCodes.add(code)
            existingPairs.add(code to content)
            additions.add(
                SnippetEntry(
                    title = content,
                    voiceTriggers = "",
                    flypyCode = code,
                    content = content,
                    enabled = true
                )
            )
        }
        addedCount = additions.size
        if (additions.isEmpty()) curr else curr.copy(snippets = curr.snippets + additions)
    }
    return addedCount
}

private fun queryFileName(context: Context, uri: Uri): String? {
    return try {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex != -1 && cursor.moveToFirst()) {
                cursor.getString(nameIndex)
            } else {
                null
            }
        }
    } catch (_: Exception) {
        null
    }
}
