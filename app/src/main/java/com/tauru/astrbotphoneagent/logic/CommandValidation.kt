package com.tauru.astrbotphoneagent.logic

internal fun targetDeviceMismatch(command: CommandEnvelope, localDeviceId: String, requireTargetDevice: Boolean = false): Boolean =
    (requireTargetDevice && command.targetDeviceId == null) ||
        (command.targetDeviceId != null && command.targetDeviceId != localDeviceId)

internal fun commandValidationError(
    command: CommandEnvelope,
    nowSeconds: Double,
    requireTargetDevice: Boolean = false,
    isBotDevice: Boolean = requireTargetDevice,
): String? = when {
    command.type != "command" || command.schemaVersion != COMMAND_SCHEMA_VERSION -> "不支持的命令协议"
    !Regex("[A-Za-z0-9._-]{1,80}").matches(command.commandId) -> "命令 ID 无效"
    command.action !in COMMAND_ACTIONS -> "不支持的命令"
    command.action !in allowedCommandActions(isBotDevice) -> "当前设备角色不支持远程操控命令"
    command.targetDeviceId != null && !Regex("[A-Za-z0-9._-]{1,128}").matches(command.targetDeviceId) -> "命令目标设备无效"
    (requireTargetDevice || command.action in setOf("ui_snapshot", "ui_action","ui_visual_snapshot","ui_visual_action")) && command.targetDeviceId == null -> "命令必须指定目标设备"
    command.deadline !in 1..300 -> "命令时限无效"
    !command.createdAtEpochSec.isFinite() -> "命令时间无效"
    command.createdAtEpochSec > nowSeconds + 300 -> "设备与服务器时间不一致"
    nowSeconds >= command.createdAtEpochSec + command.deadline -> "命令已过期，请重新发起"
    else -> null
}
