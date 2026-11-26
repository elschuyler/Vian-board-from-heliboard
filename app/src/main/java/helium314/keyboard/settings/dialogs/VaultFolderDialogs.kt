// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.dialogs

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import helium314.keyboard.latin.R
import helium314.keyboard.security.vault.data.VaultEntryEntity
import helium314.keyboard.security.vault.data.VaultGroupEntity

data class VaultFolderNode(
    val group: VaultGroupEntity,
    val depth: Int,
    val directEntryCount: Int
)

fun buildVaultFolderHierarchy(
    groups: List<VaultGroupEntity>,
    entries: List<VaultEntryEntity>
): List<VaultFolderNode> {
    if (groups.isEmpty()) return emptyList()
    val entryCountByGroup = entries.groupingBy { it.groupUuid }.eachCount()
    val groupIds = groups.mapTo(HashSet()) { it.groupUuid }
    val roots = groups.filter { it.parentGroupUuid == null || it.parentGroupUuid !in groupIds }
        .sortedWith(compareBy<VaultGroupEntity> { it.parentGroupUuid != null }.thenBy { it.name.lowercase() })
    val childrenByParent = groups.groupBy { it.parentGroupUuid }

    val ordered = mutableListOf<VaultFolderNode>()
    val visited = HashSet<String>()

    fun dfs(group: VaultGroupEntity, depth: Int) {
        if (!visited.add(group.groupUuid)) return
        ordered.add(
            VaultFolderNode(
                group = group,
                depth = depth,
                directEntryCount = entryCountByGroup[group.groupUuid] ?: 0
            )
        )
        val children = childrenByParent[group.groupUuid].orEmpty()
            .sortedBy { it.name.lowercase() }
        for (child in children) {
            dfs(child, depth + 1)
        }
    }

    for (root in roots) {
        dfs(root, 0)
    }
    return ordered
}

fun buildVaultBreadcrumbPath(
    targetGroupUuid: String?,
    groups: List<VaultGroupEntity>
): List<VaultGroupEntity> {
    if (groups.isEmpty() || targetGroupUuid.isNullOrBlank()) return emptyList()
    val groupMap = groups.associateBy { it.groupUuid }
    val chain = mutableListOf<VaultGroupEntity>()
    val visited = HashSet<String>()
    var cursor = groupMap[targetGroupUuid]
    while (cursor != null && visited.add(cursor.groupUuid)) {
        chain.add(cursor)
        cursor = cursor.parentGroupUuid?.let { groupMap[it] }
    }
    chain.reverse()
    return chain
}

fun formatVaultGroupPath(
    groupUuid: String?,
    groups: List<VaultGroupEntity>
): String {
    val path = buildVaultBreadcrumbPath(groupUuid, groups)
    return path.joinToString(" / ") { it.name }
}

@Composable
fun VaultFolderNameDialog(
    title: String,
    subtitle: String? = null,
    initialName: String = "",
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var folderName by remember(initialName) { mutableStateOf(initialName) }
    val trimmed = folderName.trim()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = title, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedTextField(
                    value = folderName,
                    onValueChange = { folderName = it },
                    label = { Text(stringResource(R.string.vault_folder_name_label)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("vault_folder_name_input"),
                    shape = RoundedCornerShape(12.dp)
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(trimmed) },
                enabled = trimmed.isNotEmpty(),
                modifier = Modifier.testTag("vault_folder_confirm_button")
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("vault_folder_cancel_button")
            ) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}

@Composable
fun VaultFolderPickerDialog(
    title: String,
    folderNodes: List<VaultFolderNode>,
    disabledGroupUuids: Set<String> = emptySet(),
    currentGroupUuid: String? = null,
    quickMoveUpGroup: VaultGroupEntity? = null,
    onDismiss: () -> Unit,
    onSelectGroup: (VaultGroupEntity) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = title, fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (quickMoveUpGroup != null && quickMoveUpGroup.groupUuid !in disabledGroupUuids) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelectGroup(quickMoveUpGroup) }
                            .testTag("vault_move_up_shortcut"),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_dpad_up_rounded),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = stringResource(R.string.vault_move_up_to, quickMoveUpGroup.name),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    HorizontalDivider()
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 340.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(folderNodes, key = { it.group.groupUuid }) { node ->
                        val isDisabled = node.group.groupUuid in disabledGroupUuids
                        val isCurrent = node.group.groupUuid == currentGroupUuid
                        val isRoot = node.group.parentGroupUuid == null
                        val clickable = !isDisabled

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .then(
                                    if (isCurrent) {
                                        Modifier.background(
                                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                                        )
                                    } else Modifier
                                )
                                .clickable(enabled = clickable) { onSelectGroup(node.group) }
                                .alpha(if (isDisabled) 0.42f else 1f)
                                .padding(
                                    start = (10 + node.depth * 16).dp,
                                    end = 10.dp,
                                    top = 12.dp,
                                    bottom = 12.dp
                                )
                                .testTag("vault_picker_folder_${node.group.groupUuid}"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_folder),
                                contentDescription = null,
                                tint = if (isDisabled) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = node.group.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isRoot || isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (isDisabled) {
                                Text(
                                    text = stringResource(R.string.vault_move_unavailable_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else if (isCurrent) {
                                Text(
                                    text = stringResource(R.string.vault_move_current_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            } else if (isRoot) {
                                Text(
                                    text = stringResource(R.string.vault_move_root_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("vault_folder_picker_cancel")
            ) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}
