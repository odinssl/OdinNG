package com.v2ray.ang.ui.mobile.main.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.R
import com.v2ray.ang.dto.LocateTarget
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.ServersCache
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.extension.moveItem
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.ui.mobile.compose.ReorderableGridItem
import com.v2ray.ang.ui.mobile.compose.colorConfigType
import com.v2ray.ang.ui.mobile.compose.colorOdinActiveDot
import com.v2ray.ang.ui.mobile.compose.colorPing
import com.v2ray.ang.ui.mobile.compose.colorPingRed
import com.v2ray.ang.ui.mobile.compose.verticalScrollbar
import com.v2ray.ang.ui.mobile.main.MainAction
import com.v2ray.ang.util.RealSpeedtestUtil
import com.v2ray.ang.vm.MainViewModel
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyGridState
import kotlin.math.abs

private val GROUP_SUFFIX_REGEX = Regex("^(.*?)\\s+C\\d+\\b.*$")

internal fun extractServerGroupName(remarks: String?): String {
    val clean = remarks?.trim().orEmpty()
    if (clean.isEmpty()) return "Other"
    val match = GROUP_SUFFIX_REGEX.find(clean)
    if (match != null) {
        val prefix = match.groupValues[1].trim()
        if (prefix.isNotEmpty()) return prefix
    }
    return clean.split(Regex("\\s+"), limit = 2).firstOrNull()?.takeIf { it.isNotEmpty() } ?: "Other"
}

internal fun isNoticeRow(row: ServerRowUiModel): Boolean =
    row.profile.server?.trim() == "1111"

internal data class ServerCategoryGroup(
    val groupName: String,
    val rows: List<ServerRowUiModel>,
    val isExpanded: Boolean,
    val isActive: Boolean,
    val statusText: String,
)

internal data class ServerRowUiModel(
    val guid: String,
    val profile: ProfileItem,
    val remarks: String,
    val statistics: String,
    val typeDescription: String,
    val testDelayMillis: Long,
    val subscriptionBadge: String,
)

internal data class ServerGroupUiState(
    val servers: List<ServersCache> = emptyList(),
    val rows: List<ServerRowUiModel> = emptyList(),
    val isFiltered: Boolean = false,
) {
    fun canReorder(groupId: String, searchQuery: String): Boolean =
        groupId.isNotEmpty() && searchQuery.isEmpty() && !isFiltered

    fun moveServer(fromGuid: String, toGuid: String): ServerGroupUiState? {
        if (isFiltered) return null
        val from = servers.indexOfFirst { it.guid == fromGuid }
        val to = servers.indexOfFirst { it.guid == toGuid }
        if (from == to || from < 0 || to < 0) return null
        return ServerGroupUiState(
            servers = servers.toMutableList().apply { moveItem(from, to) },
            rows = rows.toMutableList().apply { moveItem(from, to) }
        )
    }
}

internal fun buildServerRowUiModel(
    server: ServersCache,
    subscriptionRemarks: String,
): ServerRowUiModel {
    val profile = server.profile
    return ServerRowUiModel(
        guid = server.guid,
        profile = profile,
        remarks = profile.remarks,
        statistics = profile.description.nullIfBlank()
            ?: AngConfigManager.generateDescription(profile),
        typeDescription = serverProtocolDescription(profile),
        testDelayMillis = server.testDelayMillis,
        subscriptionBadge = subscriptionRemarks.firstOrNull()?.toString().orEmpty(),
    )
}

private fun serverProtocolDescription(profile: ProfileItem): String {
    if (profile.configType.isComplexType()) return profile.configType.name
    val parts = mutableListOf(profile.configType.name)
    profile.network?.let { network ->
        if (network.isNotBlank() && !network.equals("tcp", ignoreCase = true)) {
            parts.add(network)
        }
    }
    profile.security?.let { security ->
        if (security.isNotBlank()) {
            parts.add(
                if (profile.insecure == true && security.equals("tls", ignoreCase = true)) {
                    "$security insecure"
                } else {
                    security
                }
            )
        }
    }
    return parts.joinToString(" / ")
}

@Composable
fun GroupPagerPage(
    groupId: String,
    mainViewModel: MainViewModel,
    selectedGuid: String?,
    isRunning: Boolean,
    expandedGroups: Set<String>,
    groupStatusMap: Map<String, String>,
    locateTarget: LocateTarget?,
    doubleColumnDisplay: Boolean,
    searchQuery: String,
    onSelectServer: (String) -> Unit,
    onConnectServer: (String) -> Unit,
    onToggleGroupExpand: (String) -> Unit,
    onQuickConnectGroup: (String, List<String>) -> Unit,
    onDisconnect: () -> Unit,
    onEditServer: (String, ProfileItem) -> Unit,
    onShareServer: (String, ProfileItem) -> Unit,
    onMoreServer: (String, ProfileItem) -> Unit,
    onRemoveServer: (String, String) -> Unit,
    contentPadding: PaddingValues,
    headerContent: (@Composable (hasServers: Boolean) -> Unit)? = null
) {
    val groupStateFlow = remember(groupId) {
        mainViewModel.serverGroupState(groupId)
    }
    val groupState by groupStateFlow.collectAsStateWithLifecycle()
    val canReorder = groupState.canReorder(groupId, searchQuery)
    val groupLocateTarget = locateTarget?.takeIf { it.groupId == groupId }
    val actions = remember(
        onSelectServer,
        onConnectServer,
        onEditServer,
        onShareServer,
        onMoreServer,
        onRemoveServer,
    ) {
        ServerRowActions(
            select = onSelectServer,
            connect = onConnectServer,
            edit = onEditServer,
            share = onShareServer,
            more = onMoreServer,
            remove = onRemoveServer,
        )
    }

    ServerListPage(
        rows = groupState.rows,
        selectedGuid = selectedGuid,
        isRunning = isRunning,
        expandedGroups = expandedGroups,
        groupStatusMap = groupStatusMap,
        locateTarget = groupLocateTarget,
        canReorder = canReorder,
        doubleColumnDisplay = doubleColumnDisplay,
        actions = actions,
        onToggleGroupExpand = onToggleGroupExpand,
        onQuickConnectGroup = onQuickConnectGroup,
        onDisconnect = onDisconnect,
        onLocateHandled = { groupLocateTarget?.let { mainViewModel.onAction(MainAction.LocateHandled(it)) } },
        onMoveServer = { from, to ->
            mainViewModel.onAction(MainAction.MoveServer(groupId, from, to))
        },
        contentPadding = contentPadding,
        headerContent = headerContent
    )
}

private class ServerRowActions(
    val select: (String) -> Unit,
    val connect: (String) -> Unit,
    val edit: (String, ProfileItem) -> Unit,
    val share: (String, ProfileItem) -> Unit,
    val more: (String, ProfileItem) -> Unit,
    val remove: (String, String) -> Unit,
)

@Composable
private fun ServerListPage(
    rows: List<ServerRowUiModel>,
    selectedGuid: String?,
    isRunning: Boolean,
    expandedGroups: Set<String>,
    groupStatusMap: Map<String, String>,
    locateTarget: LocateTarget?,
    canReorder: Boolean,
    doubleColumnDisplay: Boolean,
    actions: ServerRowActions,
    onToggleGroupExpand: (String) -> Unit,
    onQuickConnectGroup: (String, List<String>) -> Unit,
    onDisconnect: () -> Unit,
    onLocateHandled: () -> Unit,
    onMoveServer: (String, String) -> Unit,
    contentPadding: PaddingValues,
    headerContent: (@Composable (hasServers: Boolean) -> Unit)? = null
) {
    fun move(from: Any?, to: Any?) {
        if (from is String && to is String) onMoveServer(from, to)
    }

    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    if (doubleColumnDisplay) {
        val serverRows = remember(rows) { rows.filterNot(::isNoticeRow) }
        val reorderableGridState = if (canReorder) {
            rememberReorderableLazyGridState(gridState) { from, to ->
                move(from.key, to.key)
            }
        } else null

        LocateTargetEffect(locateTarget, serverRows, gridState, onLocateHandled)

        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            state = gridState,
            modifier = Modifier
                .fillMaxSize()
                .verticalScrollbar(gridState),
            contentPadding = contentPadding
        ) {
            if (headerContent != null) {
                item(key = "hero_header", span = { GridItemSpan(maxLineSpan) }) {
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        headerContent(serverRows.isNotEmpty())
                    }
                }
            }

            if (serverRows.isEmpty()) {
                item(key = "empty_profiles", span = { GridItemSpan(maxLineSpan) }) {
                    EmptyProfilesCard()
                }
            }

            itemsIndexed(items = serverRows, key = { _, item -> item.guid }) { _, row ->
                val content: @Composable () -> Unit = {
                    ServerGridCard(
                        row = row,
                        isSelected = row.guid == selectedGuid,
                        actions = actions
                    )
                }
                if (canReorder && reorderableGridState != null) {
                    ReorderableItem(
                        reorderableGridState,
                        key = row.guid
                    ) { isDragging ->
                        ReorderableGridItem(
                            scope = this,
                            isDragging = isDragging
                        ) { content() }
                    }
                } else {
                    content()
                }
            }
        }
    } else {
        val notices = remember(rows) { rows.filter(::isNoticeRow) }
        val serverRows = remember(rows) { rows.filterNot(::isNoticeRow) }
        val categories = remember(serverRows, expandedGroups, groupStatusMap, selectedGuid, isRunning) {
            val grouped = linkedMapOf<String, MutableList<ServerRowUiModel>>()
            serverRows.forEach { row ->
                val groupName = extractServerGroupName(row.remarks)
                grouped.getOrPut(groupName) { mutableListOf() }.add(row)
            }
            grouped.map { (groupName, groupRows) ->
                val containsSelected = selectedGuid != null && groupRows.any { it.guid == selectedGuid }
                val statusText = groupStatusMap[groupName].orEmpty()
                val isActive = (isRunning && containsSelected) || statusText.startsWith("Connected")
                ServerCategoryGroup(
                    groupName = groupName,
                    rows = groupRows,
                    isExpanded = expandedGroups.contains(groupName),
                    isActive = isActive,
                    statusText = statusText
                )
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .verticalScrollbar(listState),
            horizontalAlignment = Alignment.CenterHorizontally,
            contentPadding = contentPadding
        ) {
            if (headerContent != null) {
                item(key = "hero_header") {
                    headerContent(serverRows.isNotEmpty())
                }
            }

            items(items = notices, key = { "notice_${it.guid}" }) { notice ->
                NoticeBannerCard(notice = notice)
            }

            if (categories.isEmpty()) {
                item(key = "empty_profiles") {
                    EmptyProfilesCard()
                }
            }

            items(
                items = categories,
                key = { category -> "category_${category.groupName}" }
            ) { category ->
                StreisandCategoryCard(
                    category = category,
                    selectedGuid = selectedGuid,
                    actions = actions,
                    onToggleExpand = { onToggleGroupExpand(category.groupName) },
                    onQuickConnect = {
                        onQuickConnectGroup(
                            category.groupName,
                            category.rows.map { it.guid }
                        )
                    },
                    onDisconnect = onDisconnect
                )
            }
        }
    }
}

@Composable
internal fun EmptyProfilesCard(modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 560.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.65f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Image(
                painter = painterResource(R.drawable.img_odinssl_logo),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(14.dp))
            )
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = stringResource(R.string.home_empty_profiles_title),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onSurface,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.home_empty_profiles_hint),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun NoticeBannerCard(notice: ServerRowUiModel) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 560.dp)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp),
        color = colors.primaryContainer.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.35f))
    ) {
        Text(
            text = notice.remarks,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurface
        )
    }
}

/**
 * Streisand-inspired unified rounded category card:
 * Header shows category name, count badge, live status, Quick-Connect / Disconnect buttons,
 * and expand chevron; expanding reveals clean profile rows separated by hairline dividers.
 */
@Composable
private fun StreisandCategoryCard(
    category: ServerCategoryGroup,
    selectedGuid: String?,
    actions: ServerRowActions,
    onToggleExpand: () -> Unit,
    onQuickConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val chevronRotation by animateFloatAsState(
        targetValue = if (category.isExpanded) 180f else 0f,
        label = "categoryChevron"
    )
    val isTesting = category.statusText == "Testing..."
    val isError = category.statusText == "No working config"

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 560.dp)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainer,
        border = BorderStroke(
            width = 1.dp,
            color = if (category.isActive) {
                colorPing.copy(alpha = 0.55f)
            } else {
                colors.outlineVariant.copy(alpha = 0.65f)
            }
        )
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Card Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 56.dp)
                    .background(
                        if (category.isActive) {
                            colorPing.copy(alpha = 0.08f)
                        } else {
                            Color.Transparent
                        }
                    )
                    .clickable(onClick = onToggleExpand)
                    .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp)
                    .testTag("category_card_header_${category.groupName}"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (category.isActive) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(colorPing)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(
                            text = category.groupName,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.surfaceContainerHigh)
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = "${category.rows.size}",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }

                    if (category.statusText.isNotBlank()) {
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = category.statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = when {
                                isError -> colorPingRed
                                isTesting -> colors.primary
                                else -> colorPing
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                IconButton(
                    onClick = onQuickConnect,
                    modifier = Modifier
                        .size(40.dp)
                        .testTag("category_quick_connect_${category.groupName}")
                ) {
                    Icon(
                        painterResource(R.drawable.ic_play_24dp),
                        contentDescription = "Quick Connect",
                        tint = colors.primary,
                        modifier = Modifier.size(21.dp)
                    )
                }

                IconButton(
                    onClick = onDisconnect,
                    modifier = Modifier
                        .size(40.dp)
                        .testTag("category_disconnect_${category.groupName}")
                ) {
                    Icon(
                        painterResource(R.drawable.ic_stop_24dp),
                        contentDescription = "Disconnect",
                        tint = colorPingRed,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Icon(
                    painter = painterResource(R.drawable.ic_expand_more_24dp),
                    contentDescription = if (category.isExpanded) "Collapse" else "Expand",
                    modifier = Modifier
                        .padding(start = 2.dp, end = 6.dp)
                        .size(22.dp)
                        .rotate(chevronRotation),
                    tint = colors.primary
                )
            }

            // Expandable Profile List inside the card
            AnimatedVisibility(
                visible = category.isExpanded,
                enter = expandVertically(),
                exit = shrinkVertically()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    category.rows.forEachIndexed { index, row ->
                        HorizontalDivider(
                            modifier = Modifier.padding(start = if (index == 0) 0.dp else 28.dp),
                            thickness = 0.6.dp,
                            color = colors.outlineVariant.copy(alpha = 0.55f)
                        )
                        StreisandServerRow(
                            row = row,
                            isSelected = row.guid == selectedGuid,
                            actions = actions
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StreisandServerRow(
    row: ServerRowUiModel,
    isSelected: Boolean,
    actions: ServerRowActions
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val realSpeedMap by RealSpeedtestUtil.resultsFlow.collectAsStateWithLifecycle()
    val realSpeedText = realSpeedMap[row.guid]
    val testResult = realSpeedText ?: if (row.testDelayMillis == 0L) {
        ""
    } else {
        stringResource(R.string.server_test_delay_value, row.testDelayMillis)
    }
    val isResultError = if (realSpeedText != null) {
        realSpeedText.startsWith("FAILED", ignoreCase = true) || realSpeedText.contains("Stalled", ignoreCase = true)
    } else {
        row.testDelayMillis < 0L
    }
    val selectedStateDescription = if (isSelected) {
        stringResource(R.string.acc_selected_server)
    } else {
        null
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 62.dp)
            .background(
                if (isSelected) colors.primary.copy(alpha = 0.09f) else Color.Transparent
            )
            .semantics {
                if (selectedStateDescription != null) {
                    stateDescription = selectedStateDescription
                }
            }
            .clickable { actions.select(row.guid) }
            .padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Active dot indicator (inspired by Streisand's yellow active marker)
        Box(
            modifier = Modifier.width(14.dp),
            contentAlignment = Alignment.Center
        ) {
            if (isSelected) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(colorOdinActiveDot)
                )
            }
        }

        Spacer(modifier = Modifier.width(4.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = row.remarks,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    lineBreak = LineBreak.Paragraph
                ),
                color = colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(3.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = row.typeDescription.uppercase(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        letterSpacing = 0.4.sp
                    ),
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (testResult.isNotBlank()) {
                    Text(
                        text = testResult,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = if (isResultError) colorPingRed else colorPing,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Compact inline actions: Connect, Real Speedtest, and Streisand-style Info/More
        IconButton(
            onClick = { actions.connect(row.guid) },
            modifier = Modifier.size(38.dp)
        ) {
            Icon(
                painterResource(R.drawable.ic_play_24dp),
                contentDescription = "Connect",
                tint = colors.primary,
                modifier = Modifier.size(20.dp)
            )
        }
        IconButton(
            onClick = { RealSpeedtestUtil.testSingleAsync(context, row.guid) },
            modifier = Modifier.size(38.dp)
        ) {
            Icon(
                painterResource(R.drawable.ic_stopwatch_24dp),
                contentDescription = stringResource(R.string.acc_real_speedtest),
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(19.dp)
            )
        }
        IconButton(
            onClick = { actions.more(row.guid, row.profile) },
            modifier = Modifier.size(38.dp)
        ) {
            Icon(
                painterResource(R.drawable.ic_info_outline_24dp),
                contentDescription = stringResource(R.string.acc_more),
                tint = colors.primary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun ServerGridCard(
    row: ServerRowUiModel,
    isSelected: Boolean,
    actions: ServerRowActions
) {
    val colors = MaterialTheme.colorScheme
    val realSpeedMap by RealSpeedtestUtil.resultsFlow.collectAsStateWithLifecycle()
    val realSpeedText = realSpeedMap[row.guid]
    val testResult = realSpeedText ?: if (row.testDelayMillis == 0L) {
        ""
    } else {
        stringResource(R.string.server_test_delay_value, row.testDelayMillis)
    }
    val isResultError = if (realSpeedText != null) {
        realSpeedText.startsWith("FAILED", ignoreCase = true) || realSpeedText.contains("Stalled", ignoreCase = true)
    } else {
        row.testDelayMillis < 0L
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(6.dp),
        shape = RoundedCornerShape(14.dp),
        color = colors.surfaceContainer,
        border = BorderStroke(
            width = 1.dp,
            color = if (isSelected) colorOdinActiveDot.copy(alpha = 0.7f) else colors.outlineVariant.copy(alpha = 0.65f)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { actions.select(row.guid) }
                .padding(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(colorOdinActiveDot)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text(
                    text = row.remarks,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = { actions.more(row.guid, row.profile) },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        painterResource(R.drawable.ic_info_outline_24dp),
                        contentDescription = stringResource(R.string.acc_more),
                        tint = colors.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = row.typeDescription.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = colorConfigType,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (testResult.isNotBlank()) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = testResult,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (isResultError) colorPingRed else colorPing,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun LocateTargetEffect(
    target: LocateTarget?,
    rows: List<ServerRowUiModel>,
    state: LazyGridState,
    onHandled: () -> Unit,
) {
    if (target == null) return
    LaunchedEffect(target, rows) {
        val index = rows.indexOfFirst { it.guid == target.serverGuid }
        if (index < 0) return@LaunchedEffect
        state.scrollToItem(index, -state.layoutInfo.viewportSize.height / 3)
        onHandled()
    }
}

internal suspend fun PagerState.navigateToPageOptimized(
    targetPage: Int,
    animateAdjacentPage: Boolean = true
) {
    if (pageCount <= 0) return
    val target = targetPage.coerceIn(0, pageCount - 1)
    val current = settledPage.coerceIn(0, pageCount - 1)
    if (target == current) return

    if (abs(target - current) == 1 && animateAdjacentPage) {
        animateScrollToPage(target)
    } else {
        scrollToPage(target)
    }
}
