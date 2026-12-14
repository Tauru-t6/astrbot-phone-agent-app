package com.tauru.astrbotphoneagent.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tauru.astrbotphoneagent.data.*
import kotlinx.coroutines.launch

internal fun deviceRoleLabel(role: String): String = when (role) {
    "personal" -> "个人手机"
    "bot" -> "Bot 手机"
    else -> "待分配用途"
}

/**
 * Device roles and the on-device permissions a UI task needs. Tasks themselves
 * are requested in chat; nothing here starts one.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UiTaskSheet(appState: AppState, onDismiss: () -> Unit) {
    val overview by appState.autonomyOverview.collectAsState(initial = AutonomyOverview())
    val automation by appState.automationSettings.collectAsState(initial = AutomationSettings())
    val scope = rememberCoroutineScope()
    var roleTarget by remember { mutableStateOf<RegisteredPhone?>(null) }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<ActionFeedback?>(null) }
    var showAutomation by remember { mutableStateOf(false) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val botDevices = overview.devices.filter { it.role == "bot" }
    // The permissions below live on the Bot itself; another phone cannot grant them.
    val botIsThisPhone = botDevices.any { it.deviceId == overview.currentDeviceId }

    if (showAutomation) {
        AutomationSettingsSheet(appState) { showAutomation = false }
        return
    }

    ModalBottomSheet(onDismissRequest = { if (!busy) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { !busy })) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding()
            .padding(horizontal = 22.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("手机与执行授权", style = MaterialTheme.typography.headlineSmall)
            Text("手机任务直接在聊天里说就行，批准也在聊天里完成。这里只管每台手机的用途，以及 Bot 机执行任务需要的授权。",
                color = muted)

            Text("已配对的手机", style = MaterialTheme.typography.titleSmall)
            if (overview.devices.isEmpty()) {
                Text("还没有配对的手机。", style = MaterialTheme.typography.bodySmall, color = muted)
            }
            overview.devices.forEach { phone ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("${phone.label} · ${deviceRoleLabel(phone.role)}${if (phone.deviceId == overview.currentDeviceId) " · 本机" else ""} · ${if (phone.online) "在线" else "离线"}",
                        style = MaterialTheme.typography.bodyLarge)
                    Text("App ${phone.appVersion.ifBlank { "版本未知" }} · ${phone.deviceId}", style = MaterialTheme.typography.bodySmall, color = muted)
                    TextButton(onClick = { roleTarget = phone }, enabled = !busy) { Text("设置用途或名称") }
                }
            }
            val unassigned = overview.devices.count { it.role == "unassigned" }
            if (unassigned > 0) {
                Text("有 $unassigned 台设备尚未分配用途。只有设为 Bot 手机后才能执行界面任务。", style = MaterialTheme.typography.bodySmall, color = muted)
            }
            if (botDevices.isEmpty()) {
                Text("还没有 Bot 手机。界面任务只能在 Bot 专用机上执行：在另一台手机安装 Bot 版并扫码配对，然后在这里把它设为 Bot。", style = MaterialTheme.typography.bodySmall, color = muted)
            }

            HorizontalDivider()
            Text("Bot 机的执行授权", style = MaterialTheme.typography.titleSmall)
            if (botIsThisPhone) {
                PhoneControlInputMethodEntry()
                val continuousReady = automation.autoApproveActions.containsAll(setOf("ui_snapshot", "ui_action"))
                Text(if (continuousReady) "连续操作已获本机授权；每次任务仍需你单独批准。"
                    else "连续操作尚未授权。请在下方手动开启「读取界面节点」和「操作界面」免确认，否则每一步都会弹窗确认，任务可能因超时停止。",
                    style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { showAutomation = true }, enabled = !busy) { Text("管理本机连续操作授权") }
            } else {
                Text("这些授权只存在于 Bot 手机本身，其它手机无法代为开启。请在 Bot 机上打开这个页面，启用任务输入法并允许读取界面节点、操作界面。",
                    style = MaterialTheme.typography.bodySmall, color = muted)
            }

            feedback?.let { FeedbackNotice(it) }
        }
    }
    roleTarget?.let { target -> DeviceRoleDialog(target, saving = busy, onDismiss = { roleTarget = null }) { role, label ->
        busy = true
        scope.launch {
            try { feedback = appState.setDeviceRole(target.deviceId, role, label) }
            finally { busy = false; roleTarget = null }
        }
    } }
}

@Composable
private fun DeviceRoleDialog(phone: RegisteredPhone, saving: Boolean, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var role by remember(phone.deviceId) { mutableStateOf(phone.role) }
    var label by remember(phone.deviceId) { mutableStateOf(phone.label) }
    AlertDialog(onDismissRequest = { if (!saving) onDismiss() }, title = { Text("设置设备用途") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("为 ${phone.deviceId} 明确分工。设置用途不会批准任务，也不会改变另一台手机的用途。")
                OutlinedTextField(value = label, onValueChange = { label = it.take(60) }, label = { Text("设备名称") }, singleLine = true, enabled = !saving)
                if (phone.role == "personal") {
                    Text("这台个人手机的用途已固定。可修改名称；健康数据与日常关怀继续属于这台手机。", style = MaterialTheme.typography.bodySmall)
                } else if (phone.deviceKind == "bot" || phone.role == "bot") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = role == "bot", onClick = { role = "bot" }, label = { Text("Bot 手机") }, enabled = !saving)
                        FilterChip(selected = role == "unassigned", onClick = { role = "unassigned" }, label = { Text("暂停分配") }, enabled = !saving)
                    }
                    Text("同时只启用一台专用 Bot 手机。暂停分配后，该设备不能执行新界面任务。", style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("新增个人版设备不会覆盖已有个人手机。若要新增专用执行设备，请安装独立 Bot 版。", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(enabled = !saving && role in setOf("personal", "bot", "unassigned"), onClick = { onSave(role, label) }) { Text(if (saving) "保存中…" else "保存") } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") } },
    )
}
