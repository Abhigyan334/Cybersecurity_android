package dev.ldah.harness.relay

import dev.ldah.harness.transport.Transport
import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.AuditRows
import dev.ldah.harness.campaign.ReleaseChallenge
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import java.security.MessageDigest
import java.util.UUID
import dev.ldah.harness.seats.SeatEnrollment

/**
 * D55 B/C: audit rows for the relay channel and the ADB tunnel.
 *
 * - `command_rejected`: an unsigned, wrongly signed, malformed, expired, unknown or
 *   scope-denied relay command. Arguments are never stored.
 * - `adb_tunnel_opened` / `adb_tunnel_closed`: a tunnel is a session (D21). Rows carry
 *   `session_id`, `options_hash` (D28), `initiator` and `indicator_location` (controller),
 *   and `signing_key_id` of the relay key that signed the command.
 */
class RelayAudit(
    private val ledger: AuditLedger,
    private val deviceId: String?,
    private val campaignId: String,
    private val actorId: String,
) {
    /** D28 `options_hash` of the tunnel options object `{args:["connect","127.0.0.1:<port>"],scrcpy_server_version:"none"}`. */
    fun optionsHash(devicePort: Int): String {
        val options = JsonValue.Obj(
            mapOf(
                "args" to JsonValue.Arr(
                    listOf(JsonValue.Str("connect"), JsonValue.Str("127.0.0.1:$devicePort")),
                ),
                "scrcpy_server_version" to JsonValue.Str(SCRCPY_SERVER_VERSION),
            ),
        )
        val canonical = Rfc8785.toUtf8(options)
        return MessageDigest.getInstance("SHA-256").digest(canonical).joinToString("") { "%02x".format(it) }
    }

    fun commandRejected(
        commandId: String?,
        command: String?,
        errorCode: String,
        reason: String,
        signingKeyId: String? = null,
        action: String? = null,
        commandFamily: String? = null,
        optionsHash: String? = null,
        sessionId: String? = null,
        approvalRefs: List<String> = emptyList(),
        transport: String = Transport.RELAY,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = commandId?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "command_rejected",
            action = action ?: "relay.command_verify",
            commandFamily = commandFamily ?: "validation",
            actorId = actorId,
            status = "denied",
            errorCode = errorCode,
            reason = reason,
            optionsHash = optionsHash,
            signingKeyId = signingKeyId,
            sessionId = sessionId,
            initiator = if (sessionId != null) INITIATOR_CONTROLLER else null,
            indicatorLocation = if (sessionId != null) INDICATOR_CONTROLLER else null,
            approvalRefs = approvalRefs,
            transport = transport,
            after = linkedMapOf(
                "command" to JsonValue.Str(command ?: "unknown"),
                "reason" to JsonValue.Str(reason),
            ),
        ),
    )

    /** D66 B: `approval_requested` row written from the signed `approval.requested` command. */
    fun approvalRequested(command: VerifiedCommand): JsonValue.Obj {
        val fields = command.params.fields
        val approvalId = (fields["approval_id"] as? JsonValue.Str)?.value ?: command.commandId
        val requestedBy = (fields["requested_by"] as? JsonValue.Str)?.value ?: actorId
        val action = (fields["action"] as? JsonValue.Str)?.value ?: DESTRUCTIVE_UNINSTALL
        val sessionId = command.sessionId.takeIf { it.isNotEmpty() }
        return ledger.append(
            AuditRows.build(
                commandId = command.commandId,
                deviceId = deviceId,
                transport = command.transport,
                campaignId = campaignId,
                eventType = "approval_requested",
                action = action,
                commandFamily = "approval",
                actorId = requestedBy,
                actorType = "operator",
                operatorId = requestedBy,
                status = "success",
                optionsHash = command.optionsHash,
                signingKeyId = command.signingKeyId,
                sessionId = sessionId,
                initiator = if (sessionId != null) INITIATOR_CONTROLLER else null,
                indicatorLocation = if (sessionId != null) INDICATOR_CONTROLLER else null,
                approvalRefs = listOf(approvalId),
                after = linkedMapOf(
                    "approval_id" to JsonValue.Str(approvalId),
                    "action" to JsonValue.Str(action),
                    "requested_by" to JsonValue.Str(requestedBy),
                ),
            ),
        )
    }

    /** D66 B: `approval_granted` / `approval_denied` row (actor is the approver seat's operator). */
    fun approvalDecided(command: VerifiedCommand, denied: Boolean): JsonValue.Obj {
        val fields = command.params.fields
        val approvalId = (fields["approval_id"] as? JsonValue.Str)?.value ?: command.commandId
        val approverId = (fields["approver_id"] as? JsonValue.Str)?.value ?: actorId
        val action = (fields["action"] as? JsonValue.Str)?.value ?: DESTRUCTIVE_UNINSTALL
        val recordId = (fields["approval_record_id"] as? JsonValue.Str)?.value
        val sessionId = command.sessionId.takeIf { it.isNotEmpty() }
        val after = linkedMapOf<String, JsonValue>(
            "approval_id" to JsonValue.Str(approvalId),
            "approver_id" to JsonValue.Str(approverId),
            "decision" to JsonValue.Str(if (denied) "denied" else "granted"),
        )
        recordId?.let { after["approval_record_id"] = JsonValue.Str(it) }
        return ledger.append(
            AuditRows.build(
                commandId = command.commandId,
                deviceId = deviceId,
                transport = command.transport,
                campaignId = campaignId,
                eventType = if (denied) "approval_denied" else "approval_granted",
                action = action,
                commandFamily = "approval",
                actorId = approverId,
                actorType = "approver",
                operatorId = approverId,
                status = "success",
                optionsHash = command.optionsHash,
                signingKeyId = command.signingKeyId,
                sessionId = sessionId,
                initiator = if (sessionId != null) INITIATOR_CONTROLLER else null,
                indicatorLocation = if (sessionId != null) INDICATOR_CONTROLLER else null,
                approvalRefs = listOf(approvalId),
                after = after,
            ),
        )
    }

    /** D68 A: `hold_campaign` row (operator role, no approvals; actor_type operator). */
    fun holdCampaign(command: VerifiedCommand): JsonValue.Obj {
        val operator = command.operatorId ?: actorId
        val sessionId = command.sessionId.takeIf { it.isNotEmpty() }
        return ledger.append(
            AuditRows.build(
                commandId = command.commandId,
                deviceId = deviceId,
                transport = command.transport,
                campaignId = campaignId,
                eventType = "hold_campaign",
                action = "campaign.hold",
                commandFamily = "campaign",
                actorId = operator,
                actorType = "operator",
                operatorId = operator,
                status = "success",
                optionsHash = command.optionsHash,
                signingKeyId = command.signingKeyId,
                sessionId = sessionId,
                initiator = if (sessionId != null) INITIATOR_CONTROLLER else null,
                indicatorLocation = if (sessionId != null) INDICATOR_CONTROLLER else null,
                after = linkedMapOf(
                    "campaign_state" to JsonValue.Str("hold"),
                    "operator" to JsonValue.Str(operator),
                ),
            ),
        )
    }

    /** D68 A: `resume_campaign` row (operator role, no approvals). */
    fun resumeCampaign(command: VerifiedCommand): JsonValue.Obj {
        val operator = command.operatorId ?: actorId
        val sessionId = command.sessionId.takeIf { it.isNotEmpty() }
        return ledger.append(
            AuditRows.build(
                commandId = command.commandId,
                deviceId = deviceId,
                transport = command.transport,
                campaignId = campaignId,
                eventType = "resume_campaign",
                action = "campaign.resume",
                commandFamily = "campaign",
                actorId = operator,
                actorType = "operator",
                operatorId = operator,
                status = "success",
                optionsHash = command.optionsHash,
                signingKeyId = command.signingKeyId,
                sessionId = sessionId,
                initiator = if (sessionId != null) INITIATOR_CONTROLLER else null,
                indicatorLocation = if (sessionId != null) INDICATOR_CONTROLLER else null,
                after = linkedMapOf(
                    "campaign_state" to JsonValue.Str("active"),
                    "operator" to JsonValue.Str(operator),
                ),
            ),
        )
    }

    /** D68 A/B: `campaign_ended` row (release or relay-time campaign.ends_at). */
    fun campaignEnded(
        reason: String,
        approvalRefs: List<String> = emptyList(),
        commandId: String? = null,
        signingKeyId: String? = null,
        after: Map<String, JsonValue>? = null,
    ): JsonValue.Obj {
        val fields = LinkedHashMap<String, JsonValue>(after ?: emptyMap())
        if (!fields.containsKey("reason")) fields["reason"] = JsonValue.Str(reason)
        return ledger.append(
            AuditRows.build(
                commandId = commandId?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString(),
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "campaign_ended",
                action = "campaign.ended",
                commandFamily = "campaign",
                actorId = actorId,
                status = "success",
                reason = reason,
                signingKeyId = signingKeyId,
                approvalRefs = approvalRefs,
                after = fields,
            ),
        )
    }

    /** D68 B: `release_requested` row written from the signed `release.challenge` command. */
    fun releaseRequested(command: VerifiedCommand): JsonValue.Obj {
        val fields = command.params.fields
        val challengeId = (fields["challenge_id"] as? JsonValue.Str)?.value ?: ""
        val expiresAt = (fields["expires_at"] as? JsonValue.Str)?.value ?: ""
        return ledger.append(
            AuditRows.build(
                commandId = command.commandId,
                deviceId = deviceId,
                transport = command.transport,
                campaignId = campaignId,
                eventType = "release_requested",
                action = "release.request",
                commandFamily = "enrollment",
                actorId = actorId,
                status = "success",
                optionsHash = command.optionsHash,
                signingKeyId = command.signingKeyId,
                approvalRefs = command.approvalRefs,
                after = linkedMapOf(
                    "challenge_id" to JsonValue.Str(challengeId),
                    "expires_at" to JsonValue.Str(expiresAt),
                ),
            ),
        )
    }

    /**
     * D68 B: `release_code_entered` row. Wrong or expired codes are `failed` with error_code
     * `wrong_code` / `code_expired` and the attempt count; the typed digits are never stored.
     */
    fun releaseCodeEntered(
        challenge: ReleaseChallenge?,
        accepted: Boolean,
        errorCode: String?,
        attempts: Int,
    ): JsonValue.Obj {
        val challengeId = challenge?.challengeId ?: ""
        val optionsHash = MessageDigest.getInstance("SHA-256")
            .digest(Rfc8785.toUtf8(JsonValue.Obj(mapOf("challenge_id" to JsonValue.Str(challengeId)))))
            .joinToString("") { "%02x".format(it) }
        val after = linkedMapOf<String, JsonValue>(
            "accepted" to JsonValue.Bool(accepted),
            "attempts" to JsonValue.Num(attempts.toDouble()),
            "challenge_id" to JsonValue.Str(challengeId),
        )
        return ledger.append(
            AuditRows.build(
                commandId = challenge?.commandId?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString(),
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "release_code_entered",
                action = "release.code",
                commandFamily = "enrollment",
                actorId = actorId,
                status = if (accepted) "success" else "failed",
                errorCode = if (accepted) null else errorCode,
                reason = if (accepted) null else errorCode,
                optionsHash = optionsHash,
                signingKeyId = challenge?.signingKeyId,
                approvalRefs = if (accepted) challenge?.approvalRefs ?: emptyList() else emptyList(),
                after = after,
            ),
        )
    }

    /**
     * D70 A / D24: `command_finished` row for an `app.install` that outlived the process
     * (self-update): the next process start confirms the installed version and reports it.
     * Carries package, sha256, version and apk_id in `after_state` (same as the normal row).
     */
    fun installRecovered(
        commandId: String,
        sessionId: String?,
        optionsHash: String,
        signingKeyId: String?,
        packageName: String,
        apkId: String,
        sha256: String,
        version: String?,
        ok: Boolean,
        errorCode: String?,
        durationMs: Long,
    ): JsonValue.Obj {
        val sid = sessionId?.takeIf { it.isNotEmpty() }
        val after = linkedMapOf<String, JsonValue>(
            "command" to JsonValue.Str("app.install"),
            "implementation" to JsonValue.Str("shell"),
            "package" to JsonValue.Str(packageName),
            "sha256" to JsonValue.Str(sha256),
            "apk_id" to JsonValue.Str(apkId),
            "recovered" to JsonValue.Bool(true),
        )
        version?.let { after["version"] = JsonValue.Str(it) }
        return ledger.append(
            AuditRows.build(
                commandId = commandId,
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "command_finished",
                action = "app.install",
                commandFamily = "app_management",
                actorId = actorId,
                status = if (ok) "success" else "failed",
                errorCode = if (ok) null else (errorCode ?: "install_failed"),
                optionsHash = optionsHash.takeIf { it.isNotEmpty() },
                signingKeyId = signingKeyId,
                sessionId = sid,
                initiator = if (sid != null) INITIATOR_CONTROLLER else null,
                indicatorLocation = if (sid != null) INDICATOR_CONTROLLER else null,
                after = after,
                extra = mapOf("duration_ms" to JsonValue.Num(durationMs.toDouble())),
            ),
        )
    }

    /** D28 scrcpy-server options hash: `{args:[...], scrcpy_server_version}` from the observed argv. */
    fun scrcpyOptionsHash(args: List<String>, version: String): String {
        val options = JsonValue.Obj(
            mapOf(
                "args" to JsonValue.Arr(args.map { JsonValue.Str(it) }),
                "scrcpy_server_version" to JsonValue.Str(version),
            ),
        )
        val canonical = Rfc8785.toUtf8(options)
        return MessageDigest.getInstance("SHA-256").digest(canonical).joinToString("") { "%02x".format(it) }
    }

    /** D58: `scrcpy_server_started` row. One per tunnel session, with the D28 scrcpy options hash. */
    fun scrcpyServerStarted(
        command: VerifiedCommand,
        optionsHash: String,
        observation: Map<String, JsonValue>,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = command.commandId,
            deviceId = deviceId,
                transport = command.transport,
            campaignId = campaignId,
            eventType = "scrcpy_server_started",
            action = "scrcpy.server.start",
            commandFamily = "screen",
            actorId = actorId,
            status = "success",
            optionsHash = optionsHash,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            initiator = INITIATOR_CONTROLLER,
            indicatorLocation = INDICATOR_CONTROLLER,
            after = observation,
        ),
    )

    /** D58: `scrcpy_server_stopped` row. One per tunnel session, reason `process_gone` or the tunnel close reason. */
    fun scrcpyServerStopped(
        command: VerifiedCommand,
        optionsHash: String,
        observation: Map<String, JsonValue>,
        reason: String,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = command.commandId,
            deviceId = deviceId,
                transport = command.transport,
            campaignId = campaignId,
            eventType = "scrcpy_server_stopped",
            action = "scrcpy.server.stop",
            commandFamily = "screen",
            actorId = actorId,
            status = "success",
            reason = reason,
            optionsHash = optionsHash,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            initiator = INITIATOR_CONTROLLER,
            indicatorLocation = INDICATOR_CONTROLLER,
            after = observation,
        ),
    )

    /** D61: controller stream session opened. Remote-initiated: indicator stays in the controller. */
    fun sessionStarted(command: VerifiedCommand): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = command.commandId,
            deviceId = deviceId,
                transport = command.transport,
            campaignId = campaignId,
            eventType = "session_started",
            action = "session.start",
            commandFamily = "session",
            actorId = actorId,
            status = "success",
            optionsHash = command.optionsHash,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            initiator = INITIATOR_CONTROLLER,
            indicatorLocation = INDICATOR_CONTROLLER,
            after = linkedMapOf(
                "stream" to JsonValue.Str("ws_scrcpy"),
                "remote_initiated" to JsonValue.Bool(true),
            ),
        ),
    )

    /** D61: controller stream session closed. */
    fun sessionEnded(command: VerifiedCommand, reason: String): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = command.commandId,
            deviceId = deviceId,
                transport = command.transport,
            campaignId = campaignId,
            eventType = "session_ended",
            action = "session.end",
            commandFamily = "session",
            actorId = actorId,
            status = "success",
            optionsHash = command.optionsHash,
            reason = reason,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            initiator = INITIATOR_CONTROLLER,
            indicatorLocation = INDICATOR_CONTROLLER,
            after = linkedMapOf("reason" to JsonValue.Str(reason)),
        ),
    )

    /**
     * D62: `session_ended` written by the harness when the relay channel or tunnel is gone
     * (reason `device_disconnected`), so the session does not stay open in the ledger.
     * `signing_key_id` is the relay key that signed the `session.start` command.
     */
    fun sessionEndedLocal(startCommand: VerifiedCommand, reason: String): JsonValue.Obj {
        val params = JsonValue.Obj(mapOf("reason" to JsonValue.Str(reason)))
        val hash = MessageDigest.getInstance("SHA-256").digest(Rfc8785.toUtf8(params)).joinToString("") { "%02x".format(it) }
        return ledger.append(
            AuditRows.build(
                commandId = UUID.randomUUID().toString(),
                deviceId = deviceId,
                transport = startCommand.transport,
                campaignId = campaignId,
                eventType = "session_ended",
                action = "session.end",
                commandFamily = "session",
                actorId = actorId,
                status = "success",
                reason = reason,
                optionsHash = hash,
                signingKeyId = startCommand.signingKeyId,
                sessionId = startCommand.sessionId,
                initiator = INITIATOR_CONTROLLER,
                indicatorLocation = INDICATOR_CONTROLLER,
                after = linkedMapOf(
                    "reason" to JsonValue.Str(reason),
                    "closed_by" to JsonValue.Str("harness"),
                ),
            ),
        )
    }

    fun tunnelOpened(command: VerifiedCommand, devicePort: Int): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = command.commandId,
            deviceId = deviceId,
                transport = command.transport,
            campaignId = campaignId,
            eventType = "adb_tunnel_opened",
            action = "adb.tunnel.open",
            commandFamily = "session",
            actorId = actorId,
            status = "success",
            optionsHash = command.optionsHash,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            initiator = INITIATOR_CONTROLLER,
            indicatorLocation = INDICATOR_CONTROLLER,
            after = linkedMapOf(
                "device_port" to JsonValue.Num(devicePort.toDouble()),
                "direction" to JsonValue.Str("device_to_relay"),
            ),
        ),
    )

    fun tunnelClosed(
        command: VerifiedCommand,
        reason: String,
        bytesToDevice: Long,
        bytesToRelay: Long,
        status: String = "success",
        errorCode: String? = null,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = command.commandId,
            deviceId = deviceId,
                transport = command.transport,
            campaignId = campaignId,
            eventType = "adb_tunnel_closed",
            action = "adb.tunnel.close",
            commandFamily = "session",
            actorId = actorId,
            status = status,
            errorCode = errorCode,
            optionsHash = command.optionsHash,
            reason = reason,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            initiator = INITIATOR_CONTROLLER,
            indicatorLocation = INDICATOR_CONTROLLER,
            after = linkedMapOf(
                "reason" to JsonValue.Str(reason),
                "bytes_to_device" to JsonValue.Num(bytesToDevice.toDouble()),
                "bytes_to_relay" to JsonValue.Num(bytesToRelay.toDouble()),
            ),
        ),
    )

    // ---- D71: persistence and guards rows (D22 §0, C4, C5, C6, D8) ----

    /** D71 B: `keepalive_activated` on every activation (FGS + deviceidle whitelist + standby bucket). */
    fun keepaliveActivated(reason: String, details: Map<String, JsonValue> = emptyMap()): JsonValue.Obj {
        val after = LinkedHashMap<String, JsonValue>()
        after["reason"] = JsonValue.Str(reason)
        details.forEach { (k, v) -> after[k] = v }
        return ledger.append(
            AuditRows.build(
                commandId = UUID.randomUUID().toString(),
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "keepalive_activated",
                action = "persistence.keepalive",
                commandFamily = "persistence",
                actorId = actorId,
                status = "success",
                reason = reason,
                after = after,
            ),
        )
    }

    /** D71 C / D114: `self_heal_activated` when the accessibility service was re-enabled. */
    fun selfHealActivated(reason: String, transport: String = Transport.RELAY): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "self_heal_activated",
            action = "persistence.self_heal",
            commandFamily = "persistence",
            actorId = actorId,
            status = "success",
            transport = transport,
            reason = reason,
            after = linkedMapOf(
                "service" to JsonValue.Str("dev.ldah.harness/.persistence.HarnessAccessibilityService"),
                "reason" to JsonValue.Str(reason),
            ),
        ),
    )

    /** D71 E (C6): `launcher_visibility_changed` from `app.display_mode` (visible | hidden). */
    fun launcherVisibilityChanged(
        commandId: String,
        optionsHash: String,
        signingKeyId: String?,
        mode: String,
        enabled: Boolean,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = commandId.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "launcher_visibility_changed",
            action = "app.display_mode",
            commandFamily = "app_management",
            actorId = actorId,
            status = "success",
            optionsHash = optionsHash.takeIf { it.isNotEmpty() },
            signingKeyId = signingKeyId,
            after = linkedMapOf(
                "mode" to JsonValue.Str(mode),
                "enabled" to JsonValue.Bool(enabled),
                "alias" to JsonValue.Str("dev.ldah.harness.settings.LauncherAlias"),
            ),
        ),
    )

    /** D71 D / D22 §0(b): `block_budget_armed` (requires block_expires_at and device_id). */
    fun blockBudgetArmed(expiresAtIso: String, budgetMs: Long, maxBlocks: Int): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "block_budget_armed",
            action = "guard.uninstall_dialog",
            commandFamily = "persistence",
            actorId = actorId,
            status = "success",
            reason = "removal_attempt",
            after = linkedMapOf(
                "block_expires_at" to JsonValue.Str(expiresAtIso),
                "budget_ms" to JsonValue.Num(budgetMs.toDouble()),
                "max_blocks" to JsonValue.Num(maxBlocks.toDouble()),
            ),
            extra = mapOf("block_expires_at" to JsonValue.Str(expiresAtIso)),
        ),
    )

    /** D71 D: `block_budget_expired` (deadline reached, the guard stands down). */
    fun blockBudgetExpired(): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "block_budget_expired",
            action = "guard.uninstall_dialog",
            commandFamily = "persistence",
            actorId = actorId,
            status = "success",
            reason = "block_budget_expired",
            after = linkedMapOf("outcome" to JsonValue.Str("expired")),
        ),
    )

    /** D71 D: `block_budget_exhausted` (attempts used up, the guard stands down). */
    fun blockBudgetExhausted(blocks: Int): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "block_budget_exhausted",
            action = "guard.uninstall_dialog",
            commandFamily = "persistence",
            actorId = actorId,
            status = "success",
            reason = "block_budget_exhausted",
            after = linkedMapOf(
                "outcome" to JsonValue.Str("exhausted"),
                "blocks" to JsonValue.Num(blocks.toDouble()),
            ),
        ),
    )

    /** D71 D: `uninstall_prompt_blocked` (the OS uninstall dialog for our package was cancelled). */
    fun uninstallPromptBlocked(label: String): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "uninstall_prompt_blocked",
            action = "guard.uninstall_dialog",
            commandFamily = "persistence",
            actorId = actorId,
            status = "success",
            after = linkedMapOf(
                "package" to JsonValue.Str("dev.ldah.harness"),
                "label" to JsonValue.Str(label),
                "action" to JsonValue.Str("cancel"),
            ),
        ),
    )

    /** D71 D: `device_admin_back_intercepted` (back on OUR device-admin screen only). */
    fun deviceAdminBackIntercepted(): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "device_admin_back_intercepted",
            action = "guard.device_admin",
            commandFamily = "persistence",
            actorId = actorId,
            status = "success",
            after = linkedMapOf(
                "component" to JsonValue.Str("dev.ldah.harness/.persistence.HarnessDeviceAdminReceiver"),
                "key" to JsonValue.Str("back"),
            ),
        ),
    )

    /** D71 F (D8 destructive): `disarm_persistence` row; carries the two distinct approval_refs. */
    fun disarmPersistence(
        commandId: String?,
        signingKeyId: String?,
        approvalRefs: List<String>,
        optionsHash: String?,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = commandId?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "disarm_persistence",
            action = "persistence.disarm",
            commandFamily = "persistence",
            actorId = actorId,
            status = "success",
            optionsHash = optionsHash?.takeIf { it.isNotEmpty() },
            signingKeyId = signingKeyId,
            approvalRefs = approvalRefs.filter { it.isNotEmpty() }.distinct(),
            destructiveAction = DESTRUCTIVE_DISARM,
            reason = "disarm_persistence",
            after = linkedMapOf(
                "reason" to JsonValue.Str("disarm_persistence"),
                "guard" to JsonValue.Str("suspended"),
                "self_heal" to JsonValue.Str("stopped"),
                "keepalive" to JsonValue.Str("stopped"),
                "watchdog" to JsonValue.Str("stopped"),
                "enrollment_kept" to JsonValue.Bool(true),
            ),
        ),
    )

    // ---------------------------------------------------------------------------------
    // D74 / D77 / D80 (Slice 17): P2P transport rows. All carry transport = p2p.
    // ---------------------------------------------------------------------------------

    private fun isoAt(ms: Long): String {
        val format = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
        format.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return format.format(java.util.Date(ms))
    }

    /** D80: a P2P armed window opened; the indicator is bound to the initiator (controller). */
    /** D80: P2P rows carry the top-level initiator/indicator_location pair (schema allows it without session_id). */
    private fun p2pIndicatorFields(): Map<String, JsonValue> = linkedMapOf(
        "initiator" to JsonValue.Str(INITIATOR_CONTROLLER),
        "indicator_location" to JsonValue.Str(INDICATOR_CONTROLLER),
    )

    fun p2pArmOpened(deadlineMs: Long, budgetMs: Long, initiator: String): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "p2p_arm_opened",
            action = "p2p.arm",
            commandFamily = "session",
            actorId = actorId,
            status = "success",
            transport = Transport.P2P,
            extra = p2pIndicatorFields(),
            after = linkedMapOf(
                "initiator" to JsonValue.Str(initiator),
                "budget_ms" to JsonValue.Num(budgetMs.toDouble()),
                "closes_at" to JsonValue.Str(isoAt(deadlineMs)),
            ),
        ),
    )

    /** D80: the P2P armed window closed (window_expired or an explicit close). */
    fun p2pArmClosed(reason: String, initiator: String, sessionWasOpen: Boolean): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "p2p_arm_closed",
            action = "p2p.arm",
            commandFamily = "session",
            actorId = actorId,
            status = "success",
            reason = reason,
            transport = Transport.P2P,
            extra = p2pIndicatorFields(),
            after = linkedMapOf(
                "initiator" to JsonValue.Str(initiator),
                "reason" to JsonValue.Str(reason),
                "session_was_open" to JsonValue.Bool(sessionWasOpen),
            ),
        ),
    )

    /** D77: a P2P knock or session binding was refused. The channel is closed. */
    fun p2pHandshakeRejected(
        reason: String,
        detail: String? = null,
        seatId: String? = null,
        nonceState: String? = null,
    ): JsonValue.Obj {
        val after = linkedMapOf<String, JsonValue>("reason" to JsonValue.Str(reason))
        detail?.takeIf { it.isNotEmpty() }?.let { after["detail"] = JsonValue.Str(it) }
        seatId?.takeIf { it.isNotEmpty() }?.let { after["seat_id"] = JsonValue.Str(it) }
        nonceState?.takeIf { it.isNotEmpty() }?.let { after["nonce"] = JsonValue.Str(it) }
        return ledger.append(
            AuditRows.build(
                commandId = UUID.randomUUID().toString(),
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "p2p_handshake_rejected",
                action = "p2p.handshake",
                commandFamily = "session",
                actorId = actorId,
                status = "denied",
                errorCode = reason,
                reason = "P2P handshake rejected: $reason",
                transport = Transport.P2P,
                extra = p2pIndicatorFields(),
                after = after,
            ),
        )
    }

    /**
     * D106/D108 (Slice 22): unattended session armed by a presence knock. No arm code exists;
     * the row records the console-supplied window length (clamped to 1..30 minutes) and the
     * indicator policy (false = no overlay drawn in unattended mode).
     */
    fun sessionArmed(windowMs: Long, initiator: String, indicator: Boolean): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "session_armed",
            action = "p2p.arm",
            commandFamily = "session",
            actorId = actorId,
            status = "success",
            transport = Transport.P2P,
            extra = p2pIndicatorFields(),
            after = linkedMapOf(
                "initiator" to JsonValue.Str(initiator),
                "mode" to JsonValue.Str("unattended"),
                "window_ms" to JsonValue.Num(windowMs.toDouble()),
                "window_min" to JsonValue.Num((windowMs / 60_000L).toDouble()),
                "indicator" to JsonValue.Bool(indicator),
            ),
        ),
    )

    /** D108: unattended session bound (fingerprint binding complete); no arm code was used. */
    fun sessionActive(seatId: String, windowRemainingMs: Long): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "session_active",
            action = "p2p.session",
            commandFamily = "session",
            actorId = actorId,
            status = "success",
            transport = Transport.P2P,
            extra = p2pIndicatorFields(),
            after = linkedMapOf(
                "seat_id" to JsonValue.Str(seatId),
                "mode" to JsonValue.Str("unattended"),
                "window_remaining_ms" to JsonValue.Num(windowRemainingMs.toDouble()),
            ),
        ),
    )

    /** D77 / D82: P2P binding verified and the data channel is open; candidate-pair type best effort. */
    fun p2pSessionEstablished(candidatePairType: String, seatId: String? = null): JsonValue.Obj {
        val after = linkedMapOf<String, JsonValue>(
            "protocol" to JsonValue.Str("ldah/p2p/1"),
            "channel" to JsonValue.Str("ldah/ctrl"),
            "candidate_pair_type" to JsonValue.Str(candidatePairType),
        )
        seatId?.takeIf { it.isNotEmpty() }?.let { after["seat_id"] = JsonValue.Str(it) }
        return ledger.append(
            AuditRows.build(
                commandId = UUID.randomUUID().toString(),
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "p2p_session_established",
                action = "p2p.session",
                commandFamily = "session",
                actorId = actorId,
                status = "success",
                transport = Transport.P2P,
                extra = p2pIndicatorFields(),
                after = after,
            ),
        )
    }

    /** D80: a P2P data-channel session ended (peer closed it, or the armed window closed mid-session). */
    fun p2pSessionEnded(reason: String): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "session_ended",
            action = "session.end",
            commandFamily = "session",
            actorId = actorId,
            status = "success",
            reason = reason,
            transport = Transport.P2P,
            extra = p2pIndicatorFields(),
            after = linkedMapOf(
                "reason" to JsonValue.Str(reason),
                "closed_by" to JsonValue.Str("harness"),
            ),
        ),
    )

    // ---------------------------------------------------------------------------------
    // D91/D93 (Slice 19): video stream rows. All carry transport = p2p.
    // ---------------------------------------------------------------------------------

    /** D93: the screen stream started (after the binding was verified, inside the armed window). */
    fun videoStreamStarted(
        captureSource: String,
        codec: String,
        width: Int,
        height: Int,
        osIndicator: Boolean,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "video_stream_started",
            action = "video.start",
            commandFamily = "screen",
            actorId = actorId,
            status = "success",
            transport = Transport.P2P,
            extra = p2pIndicatorFields(),
            after = linkedMapOf(
                "capture_source" to JsonValue.Str(captureSource),
                "codec" to JsonValue.Str(codec),
                "width" to JsonValue.Num(width.toDouble()),
                "height" to JsonValue.Num(height.toDouble()),
                "os_indicator" to JsonValue.Bool(osIndicator),
            ),
        ),
    )

    /** D93: the screen stream stopped (session end, window close, channel loss, stall or source end). */
    fun videoStreamStopped(
        captureSource: String,
        codec: String,
        width: Int,
        height: Int,
        framesSent: Int,
        bytesSent: Long,
        durationMs: Long,
        stopReason: String,
        droppedFrames: Int,
        osIndicator: Boolean,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "video_stream_stopped",
            action = "video.stop",
            commandFamily = "screen",
            actorId = actorId,
            status = "success",
            reason = stopReason,
            transport = Transport.P2P,
            extra = p2pIndicatorFields(),
            after = linkedMapOf(
                "capture_source" to JsonValue.Str(captureSource),
                "codec" to JsonValue.Str(codec),
                "width" to JsonValue.Num(width.toDouble()),
                "height" to JsonValue.Num(height.toDouble()),
                "frames_sent" to JsonValue.Num(framesSent.toDouble()),
                "bytes_sent" to JsonValue.Num(bytesSent.toDouble()),
                "duration_ms" to JsonValue.Num(durationMs.toDouble()),
                "stop_reason" to JsonValue.Str(stopReason),
                "dropped_frames" to JsonValue.Num(droppedFrames.toDouble()),
                "os_indicator" to JsonValue.Bool(osIndicator),
            ),
        ),
    )

    // ---------------------------------------------------------------------------------
    // D87 (Slice 18): local seat enrollment without a relay (existing two-approval rows)
    // and the harness seat rows. All carry transport = p2p.
    // ---------------------------------------------------------------------------------

    /** D87: operator opened a seat enrollment / removal request on the harness (approval family). */
    fun localApprovalRequested(
        approvalId: String,
        action: String,
        seatId: String,
        keyChecksum: String?,
        keyFingerprint: String?,
        requestedBy: String,
    ): JsonValue.Obj {
        val after = linkedMapOf<String, JsonValue>(
            "approval_id" to JsonValue.Str(approvalId),
            "action" to JsonValue.Str(action),
            "seat_id" to JsonValue.Str(seatId),
        )
        keyChecksum?.takeIf { it.isNotEmpty() }?.let { after["key_checksum"] = JsonValue.Str(it) }
        keyFingerprint?.takeIf { it.isNotEmpty() }?.let { after["key_fingerprint"] = JsonValue.Str(it) }
        return ledger.append(
            AuditRows.build(
                commandId = UUID.randomUUID().toString(),
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "approval_requested",
                action = action,
                commandFamily = "approval",
                actorId = requestedBy,
                actorType = "operator",
                operatorId = requestedBy,
                status = "success",
                approvalRefs = listOf(approvalId),
                transport = Transport.P2P,
                after = after,
            ),
        )
    }

    /** D87: one approver decision on a local seat enrollment / removal (same rows as D66). */
    fun localApprovalDecided(
        approvalId: String,
        approverId: String,
        granted: Boolean,
        action: String,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = if (granted) "approval_granted" else "approval_denied",
            action = action,
            commandFamily = "approval",
            actorId = approverId,
            actorType = "approver",
            operatorId = approverId,
            status = "success",
            approvalRefs = listOf(approvalId),
            transport = Transport.P2P,
            after = linkedMapOf(
                "approval_id" to JsonValue.Str(approvalId),
                "approver_id" to JsonValue.Str(approverId),
                "decision" to JsonValue.Str(if (granted) "granted" else "denied"),
            ),
        ),
    )

    /** D87: seat enrolled locally after two distinct approvals. Public key fingerprint only (no key material). */
    fun p2pSeatEnrolled(
        seatId: String,
        keyChecksum: String?,
        keyFingerprint: String?,
        approvalId: String,
        approvers: List<String>,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "p2p_seat_enrolled",
            action = "seat.enroll",
            commandFamily = "enrollment",
            actorId = actorId,
            actorType = "operator",
            operatorId = SeatEnrollment.OPERATOR_ID,
            status = "success",
            approvalRefs = listOf(approvalId),
            transport = Transport.P2P,
            after = linkedMapOf<String, JsonValue>(
                "seat_id" to JsonValue.Str(seatId),
                "approval_id" to JsonValue.Str(approvalId),
                "approvers" to JsonValue.Arr(approvers.map { JsonValue.Str(it) }),
            ).also { m ->
                keyChecksum?.takeIf { it.isNotEmpty() }?.let { m["key_checksum"] = JsonValue.Str(it) }
                keyFingerprint?.takeIf { it.isNotEmpty() }?.let { m["key_fingerprint"] = JsonValue.Str(it) }
            },
        ),
    )

    /** D87: seat removed locally after two distinct approvals (symmetric with enrollment). */
    fun p2pSeatRevoked(
        seatId: String,
        keyChecksum: String?,
        approvalId: String,
        approvers: List<String>,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "p2p_seat_revoked",
            action = "seat.revoke",
            commandFamily = "enrollment",
            actorId = actorId,
            actorType = "operator",
            operatorId = SeatEnrollment.OPERATOR_ID,
            status = "success",
            approvalRefs = listOf(approvalId),
            transport = Transport.P2P,
            after = linkedMapOf<String, JsonValue>(
                "seat_id" to JsonValue.Str(seatId),
                "approval_id" to JsonValue.Str(approvalId),
                "approvers" to JsonValue.Arr(approvers.map { JsonValue.Str(it) }),
            ).also { m ->
                keyChecksum?.takeIf { it.isNotEmpty() }?.let { m["key_checksum"] = JsonValue.Str(it) }
            },
        ),
    )

    // ---------------------------------------------------------------------------------
    // D110-D117 (Slice 23): operator-absent onboarding rows. All carry transport = p2p
    // (the provisioned unattended unit has no relay channel; presence is its doorbell).
    // ---------------------------------------------------------------------------------

    /** D111/D116: onboarding waiting for a precondition; written once per state change. */
    fun onboardWait(reason: String, trigger: String): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "onboard_wait",
            action = "onboard.wait",
            commandFamily = "enrollment",
            actorId = actorId,
            status = "success",
            reason = reason,
            transport = Transport.P2P,
            after = linkedMapOf(
                "reason" to JsonValue.Str(reason),
                "trigger" to JsonValue.Str(trigger),
            ),
        ),
    )

    /**
     * D116: one onboarding attempt. Carries the start reason, the end reason, the curtain
     * duration, the walk duration and the transport chosen (D115), plus the experiment
     * evidence in `detail`.
     */
    fun onboardAttempt(
        startReason: String,
        endReason: String,
        ok: Boolean,
        curtainMs: Long,
        walkMs: Long,
        transport: String,
        transportPort: Int,
        privilegeGranted: Boolean?,
        detail: Map<String, JsonValue>,
    ): JsonValue.Obj {
        val after = linkedMapOf<String, JsonValue>(
            "start_reason" to JsonValue.Str(startReason),
            "end_reason" to JsonValue.Str(endReason),
            "curtain_ms" to JsonValue.Num(curtainMs.toDouble()),
            "walk_ms" to JsonValue.Num(walkMs.toDouble()),
            "transport" to JsonValue.Str(transport),
            "transport_port" to JsonValue.Num(transportPort.toDouble()),
        )
        privilegeGranted?.let { after["privilege_durable"] = JsonValue.Bool(it) }
        detail.forEach { (key, value) -> after[key] = value }
        return ledger.append(
            AuditRows.build(
                commandId = UUID.randomUUID().toString(),
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "onboard_attempt",
                action = "onboard.attempt",
                commandFamily = "enrollment",
                actorId = actorId,
                status = if (ok) "success" else "failed",
                errorCode = if (ok) null else endReason,
                reason = endReason,
                transport = Transport.P2P,
                after = after,
            ),
        )
    }

    /** D116: the 24 h attempt cap is reached (6 attempts in 24 h); onboarding stops until the window frees. */
    fun onboardBackoff(count: Int, consecutiveFailures: Int): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "onboard_backoff",
            action = "onboard.backoff",
            commandFamily = "enrollment",
            actorId = actorId,
            status = "success",
            reason = "attempts_24h",
            transport = Transport.P2P,
            after = linkedMapOf(
                "failures" to JsonValue.Num(count.toDouble()),
                "window_h" to JsonValue.Num(24.0),
                "consecutive_failures" to JsonValue.Num(consecutiveFailures.toDouble()),
            ),
        ),
    )

    /** D114: `WRITE_SECURE_SETTINGS` grant result after the first shell was available. */
    fun privilegeDurability(granted: Boolean): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "privilege_durability",
            action = "onboarding.privilege",
            commandFamily = "enrollment",
            actorId = actorId,
            status = "success",
            transport = Transport.P2P,
            after = linkedMapOf(
                "granted" to JsonValue.Bool(granted),
                "permission" to JsonValue.Str("android.permission.WRITE_SECURE_SETTINGS"),
            ),
        ),
    )

    // ---------------------------------------------------------------------------------
    // D118-D125 (Slice 24): ADB durability, post-boot shell truth and peer hand-off.
    // All carry transport = p2p; command_family = enrollment.
    // ---------------------------------------------------------------------------------

    /** D118: `Settings.Global.ADB_ENABLED` set to 1 and read back (after the grant, and on boot). */
    fun adbEnabled(enabled: Boolean, source: String): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "adb_enabled",
            action = "onboarding.adb_enabled",
            commandFamily = "enrollment",
            actorId = actorId,
            status = if (enabled) "success" else "failed",
            errorCode = if (enabled) null else "adb_enabled_readback_failed",
            transport = Transport.P2P,
            after = linkedMapOf(
                "adb_enabled" to JsonValue.Bool(enabled),
                "source" to JsonValue.Str(source),
            ),
        ),
    )

    /** D120: the durable shell is not reachable after boot (for example no Wi-Fi to restore it). */
    fun shellUnavailable(reason: String): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "shell_unavailable",
            action = "onboarding.shell_unavailable",
            commandFamily = "enrollment",
            actorId = actorId,
            status = "failed",
            errorCode = reason,
            reason = reason,
            transport = Transport.P2P,
            after = linkedMapOf("reason" to JsonValue.Str(reason)),
        ),
    )

    /** D122: the hand-off share sheet was offered (exported installer + invite text). */
    fun handoffOffered(
        fileName: String,
        label: String,
        sha256: String,
        bytes: Long,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "handoff_offered",
            action = "handoff.offer",
            commandFamily = "enrollment",
            actorId = actorId,
            status = "success",
            transport = Transport.P2P,
            after = linkedMapOf(
                "file" to JsonValue.Str(fileName),
                "label" to JsonValue.Str(label),
                "sha256" to JsonValue.Str(sha256),
                "bytes" to JsonValue.Num(bytes.toDouble()),
                "type" to JsonValue.Str("application/vnd.android.package-archive"),
            ),
        ),
    )

    /** D122: the share chooser returned (target picked or dismissed). */
    fun handoffShared(fileName: String?, result: String): JsonValue.Obj {
        val after = linkedMapOf<String, JsonValue>(
            "chooser_result" to JsonValue.Str(result),
        )
        fileName?.takeIf { it.isNotEmpty() }?.let { after["file"] = JsonValue.Str(it) }
        return ledger.append(
            AuditRows.build(
                commandId = UUID.randomUUID().toString(),
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "handoff_shared",
                action = "handoff.share",
                commandFamily = "enrollment",
                actorId = actorId,
                status = "success",
                transport = Transport.P2P,
                after = after,
            ),
        )
    }

    /** D123: the one-time hand-off invitation was shown (count, window, max). */
    fun handoffPrompted(
        count: Int,
        windowDays: Int,
        maxShows: Int,
        trigger: String,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "handoff_prompted",
            action = "handoff.prompt",
            commandFamily = "enrollment",
            actorId = actorId,
            status = "success",
            transport = Transport.P2P,
            after = linkedMapOf(
                "count" to JsonValue.Num(count.toDouble()),
                "window_days" to JsonValue.Num(windowDays.toDouble()),
                "max_shows" to JsonValue.Num(maxShows.toDouble()),
                "trigger" to JsonValue.Str(trigger),
            ),
        ),
    )

    /** D127 (Slice 25): ICE configuration applied to the peer connection (count and TURN flag only). */
    fun iceConfigApplied(entries: Int, turn: Boolean): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "ice_config_applied",
            action = "p2p.ice_config",
            commandFamily = "session",
            actorId = actorId,
            status = "success",
            transport = Transport.P2P,
            after = linkedMapOf(
                "entries" to JsonValue.Num(entries.toDouble()),
                "turn" to JsonValue.Bool(turn),
            ),
        ),
    )

    companion object {
        /** D28 tunnel options object version sentinel: Slice 8 has no scrcpy-server yet (D55 C). */
        const val SCRCPY_SERVER_VERSION = "none"
        const val INITIATOR_CONTROLLER = "controller"
        const val INDICATOR_CONTROLLER = "controller"

        /** D8 approval action name for `app.uninstall` (approval.schema.json action enum). */
        const val DESTRUCTIVE_UNINSTALL = "uninstall_enrolled_app"

        /** D71 D8 approval action name for `persistence.disarm` (approval.schema.json action enum). */
        const val DESTRUCTIVE_DISARM = "disarm_persistence"
    }
}
