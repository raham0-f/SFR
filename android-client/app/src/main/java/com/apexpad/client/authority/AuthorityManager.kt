package com.apexpad.client.authority

import com.apexpad.client.protocol.Protocol
import java.security.SecureRandom

/**
 * Pure JVM-testable Decoupled Authority & Graphical Mini-Game Engine (SFR v2.8 Part 4 + Addendum 1).
 *
 * Strictly decouples:
 *  - `networkHostId` (Physical Transport / Hotspot Owner — fixed for session stability!)
 *  - `authorityDeviceId` (Logical Reference Control Holder — freely transferable via Direct Transfer
 *    or winning Dice Roll / Rock-Paper-Scissors without ever restarting the Hotspot!)
 */
class AuthorityManager(
    var hostDisplayName: String = "Host Phone",
    private val customRng: ((minVal: Int, maxVal: Int) -> Int)? = null
) {
    data class PeerSlot(
        val deviceId: Int,
        var name: String,
        var deviceType: Int = Protocol.ROSTER_DEVICE_ANDROID_PHONE,
        var transportKind: Int = Protocol.ROSTER_TRANSPORT_HOTSPOT_LOCAL,
        var connected: Boolean = true,
        var audioAccepted: Boolean = false,
        var isAudioSource: Boolean = false,
        var batteryPct: Int = Protocol.BATTERY_UNKNOWN,
        var rttMsX10: Int = 0
    )

    data class GamePacketEvent(
        val command: Byte,
        val gameType: Int = Protocol.AUTH_GAME_NONE,
        val targetDeviceId: Int = 0xFF,
        val targetMask: Int = 0,
        val roundId: Int = 0,
        val moveValue: Int = 0,
        val winnerDeviceId: Int = 0xFF,
        val flags: Int = 0,
        val newAuthorityId: Int = 0,
        val results: IntArray = IntArray(5),
        val label: String = ""
    )

    data class ActionOutcome(
        val accepted: Boolean = false,
        val rosterChanged: Boolean = false,
        val disconnectPeerId: Int = -1,
        val broadcastEvents: List<GamePacketEvent> = emptyList(),
        val rejectedEvent: GamePacketEvent? = null,
        val alertMessage: String = ""
    )

    private val rng = SecureRandom()

    var networkHostId: Int = 0
        private set
    var authorityDeviceId: Int = 0
        private set
    var roomModeFlags: Int = Protocol.ROOM_MODE_LOCAL_ONLY
    var activeAudioSourceId: Int = 0

    private val peers = LinkedHashMap<Int, PeerSlot>() // deviceId 1..4
    private var nextRoundId: Int = 1

    var rpsActive: Boolean = false
        private set
    var rpsRoundId: Int = 0
        private set
    var rpsMask: Int = 0
        private set
    var rpsDeadlineMs: Long = 0L
        private set
    private val rpsPendingMoves = IntArray(5)

    // SFR v2.8.1 Fix 5: Mandatory AWAITING_CONSENT handshake state
    var consentPending: Boolean = false
        private set
    var consentRequesterId: Int = 0xFF
        private set
    var consentAcceptedMask: Int = 0
        private set
    var consentDeadlineMs: Long = 0L
        private set
    var activeGameType: Int = Protocol.AUTH_GAME_NONE
        private set
    var activeRoundId: Int = 0
        private set
    var activeMask: Int = 0
        private set

    fun isAuthority(deviceId: Int): Boolean = authorityDeviceId == deviceId

    fun canControlAudioSource(senderId: Int): Boolean = senderId == authorityDeviceId

    fun registerOrUpdatePeer(slot: PeerSlot) {
        if (slot.deviceId !in 1..4) return
        peers[slot.deviceId] = slot.copy()
    }

    fun removePeer(deviceId: Int): Boolean {
        val removed = peers.remove(deviceId) != null
        if (removed && authorityDeviceId == deviceId) {
            authorityDeviceId = networkHostId
        }
        return removed
    }

    fun isConnected(deviceId: Int): Boolean {
        if (deviceId == networkHostId) return true
        return peers[deviceId]?.connected == true
    }

    fun displayName(deviceId: Int): String {
        if (deviceId == networkHostId) return hostDisplayName
        return peers[deviceId]?.name?.ifBlank { "Phone $deviceId" } ?: "Phone $deviceId"
    }

    fun buildRosterEntries(): List<Protocol.RosterEntry> {
        val list = ArrayList<Protocol.RosterEntry>(5)
        var hostFlags = Protocol.ROSTER_FLAG_CONNECTED or Protocol.ROSTER_FLAG_IS_NETWORK_HOST
        if (authorityDeviceId == networkHostId) hostFlags = hostFlags or Protocol.ROSTER_FLAG_IS_AUTHORITY
        if (activeAudioSourceId == networkHostId) hostFlags = hostFlags or Protocol.ROSTER_FLAG_IS_AUDIO_SOURCE
        list.add(
            Protocol.RosterEntry(
                deviceId = networkHostId,
                deviceType = Protocol.ROSTER_DEVICE_ANDROID_PHONE,
                transportKind = if ((roomModeFlags and Protocol.ROOM_MODE_SHARED_HOTSPOT) != 0)
                    Protocol.ROSTER_TRANSPORT_HOTSPOT_SHARED else Protocol.ROSTER_TRANSPORT_HOTSPOT_LOCAL,
                flags = hostFlags,
                batteryPct = Protocol.BATTERY_UNKNOWN,
                rttMsX10 = 0,
                name = hostDisplayName
            )
        )
        for (p in peers.values) {
            if (!p.connected) continue
            var f = Protocol.ROSTER_FLAG_CONNECTED
            if (authorityDeviceId == p.deviceId) f = f or Protocol.ROSTER_FLAG_IS_AUTHORITY
            if (p.audioAccepted) f = f or Protocol.ROSTER_FLAG_AUDIO_ACCEPTED
            if (p.isAudioSource || activeAudioSourceId == p.deviceId) f = f or Protocol.ROSTER_FLAG_IS_AUDIO_SOURCE
            list.add(
                Protocol.RosterEntry(
                    deviceId = p.deviceId,
                    deviceType = p.deviceType,
                    transportKind = p.transportKind,
                    flags = f,
                    batteryPct = p.batteryPct,
                    rttMsX10 = p.rttMsX10,
                    name = p.name.ifBlank { "Phone ${p.deviceId}" }
                )
            )
        }
        return list
    }

    fun handleCommand(
        senderId: Int,
        command: Byte,
        gameType: Int = Protocol.AUTH_GAME_NONE,
        targetDeviceId: Int = 0xFF,
        targetMask: Int = 0,
        roundId: Int = 0,
        moveValue: Int = 0,
        nowMs: Long = 0L
    ): ActionOutcome {
        return when (command) {
            Protocol.AUTH_CMD_DISCONNECT_PEER -> {
                if (senderId != authorityDeviceId) {
                    return rejected("Only Reference can disconnect peers")
                }
                if (targetDeviceId == networkHostId || targetDeviceId == senderId || !isConnected(targetDeviceId)) {
                    return rejected("Cannot disconnect this device")
                }
                val name = displayName(targetDeviceId)
                peers.remove(targetDeviceId)
                val ev = GamePacketEvent(
                    command = Protocol.AUTH_CMD_DISCONNECT_PEER,
                    targetDeviceId = targetDeviceId,
                    flags = Protocol.AUTH_FLAG_PEER_DISCONNECTED,
                    newAuthorityId = authorityDeviceId,
                    label = name
                )
                ActionOutcome(
                    accepted = true,
                    rosterChanged = true,
                    disconnectPeerId = targetDeviceId,
                    broadcastEvents = listOf(ev),
                    alertMessage = "Disconnected $name"
                )
            }

            Protocol.AUTH_CMD_TRANSFER_DIRECT -> {
                if (senderId != authorityDeviceId) {
                    return rejected("Only Reference can transfer authority")
                }
                if (!isConnected(targetDeviceId)) {
                    return rejected("Target device is not connected")
                }
                authorityDeviceId = targetDeviceId
                rpsActive = false
                consentPending = false
                consentRequesterId = 0xFF
                consentAcceptedMask = 0
                val newName = displayName(targetDeviceId)
                val commit = GamePacketEvent(
                    command = Protocol.AUTH_CMD_AUTHORITY_COMMIT,
                    gameType = Protocol.AUTH_GAME_NONE,
                    targetDeviceId = targetDeviceId,
                    winnerDeviceId = targetDeviceId,
                    newAuthorityId = targetDeviceId,
                    label = newName
                )
                ActionOutcome(
                    accepted = true,
                    rosterChanged = true,
                    broadcastEvents = listOf(commit),
                    alertMessage = "$newName is now Reference"
                )
            }

            Protocol.AUTH_CMD_INVITE_GAME -> {
                // SFR v2.8.1 Fix 5: Mandatory Host-enforced AWAITING_CONSENT handshake!
                // Both Reference and connected peers may REQUEST a Dice/RPS challenge,
                // but NO roll or authority transfer EVER occurs until BOTH current Reference
                // AND >=1 participating peer explicitly send AUTH_CMD_ACCEPT_GAME!
                if (gameType != Protocol.AUTH_GAME_DICE && gameType != Protocol.AUTH_GAME_RPS) {
                    return ActionOutcome(accepted = false)
                }
                if (senderId !in 0..4 || !isConnected(senderId)) {
                    return rejected("Unknown sender")
                }
                if (consentPending || rpsActive) {
                    return rejected("Another challenge is already active")
                }

                var mask = targetMask or (1 shl senderId)
                if (authorityDeviceId in 0..4) {
                    mask = mask or (1 shl authorityDeviceId)
                }
                if (targetDeviceId in 0..4) {
                    mask = mask or (1 shl targetDeviceId)
                } else if (targetDeviceId == 0xFF && targetMask == 0) {
                    for (id in 0..4) if (isConnected(id)) mask = mask or (1 shl id)
                }
                var cleanMask = 0
                var count = 0
                for (id in 0..4) {
                    if ((mask and (1 shl id)) != 0 && isConnected(id)) {
                        cleanMask = cleanMask or (1 shl id)
                        count++
                    }
                }
                if (count < 2) return rejected("Need at least 2 connected devices")

                val rid = nextRoundId++
                activeGameType = gameType
                activeRoundId = rid
                activeMask = cleanMask
                consentPending = true
                rpsActive = false
                consentRequesterId = senderId
                consentAcceptedMask = (1 shl senderId)
                consentDeadlineMs = nowMs + CONSENT_TIMEOUT_MS
                rpsPendingMoves.fill(Protocol.RPS_MOVE_NONE)

                val reqName = displayName(senderId)
                val gameTitle = if (gameType == Protocol.AUTH_GAME_DICE) "Dice Roll" else "Rock-Paper-Scissors"
                val inv = GamePacketEvent(
                    command = Protocol.AUTH_CMD_INVITE_GAME,
                    gameType = gameType,
                    targetDeviceId = senderId, // Identifies who initiated the challenge
                    targetMask = cleanMask,
                    roundId = rid,
                    flags = Protocol.AUTH_FLAG_AWAITING_CONSENT,
                    newAuthorityId = authorityDeviceId,
                    label = reqName
                )
                ActionOutcome(
                    accepted = true,
                    broadcastEvents = listOf(inv),
                    alertMessage = "$reqName wants to play $gameTitle for Reference"
                )
            }

            Protocol.AUTH_CMD_ACCEPT_GAME -> {
                if (!consentPending) return ActionOutcome(accepted = false)
                if (senderId !in 0..4 || (activeMask and (1 shl senderId)) == 0) return ActionOutcome(accepted = false)
                if (roundId != 0 && roundId != activeRoundId) return ActionOutcome(accepted = false)

                consentAcceptedMask = consentAcceptedMask or (1 shl senderId)

                val referenceApproved = (authorityDeviceId in 0..4) &&
                    ((consentAcceptedMask and (1 shl authorityDeviceId)) != 0)
                var peerApprovals = 0
                for (id in 0..4) {
                    if (id != authorityDeviceId && (consentAcceptedMask and (1 shl id)) != 0) {
                        peerApprovals++
                    }
                }

                // Strictly hold in AWAITING_CONSENT until BOTH Reference AND >=1 peer explicitly approve!
                if (!referenceApproved || peerApprovals < 1) {
                    return ActionOutcome(accepted = true)
                }

                // Consent satisfied! Exit AWAITING_CONSENT and run game strictly for consenting peers.
                consentPending = false
                activeMask = consentAcceptedMask

                if (activeGameType == Protocol.AUTH_GAME_DICE) {
                    return resolveDice(activeRoundId, activeMask)
                }

                // Start synchronized 8-second RPS round now that consent is complete!
                rpsActive = true
                rpsRoundId = activeRoundId
                rpsMask = activeMask
                rpsDeadlineMs = nowMs + 8000L
                rpsPendingMoves.fill(Protocol.RPS_MOVE_NONE)
                val startRps = GamePacketEvent(
                    command = Protocol.AUTH_CMD_INVITE_GAME,
                    gameType = Protocol.AUTH_GAME_RPS,
                    targetMask = rpsMask,
                    roundId = rpsRoundId,
                    flags = 0, // Active round (NOT AWAITING_CONSENT!)
                    newAuthorityId = authorityDeviceId,
                    label = "Rock-Paper-Scissors"
                )
                ActionOutcome(accepted = true, broadcastEvents = listOf(startRps))
            }

            Protocol.AUTH_CMD_DECLINE_GAME -> {
                if (!consentPending) return ActionOutcome(accepted = false)
                if (senderId !in 0..4 || (activeMask and (1 shl senderId)) == 0) return ActionOutcome(accepted = false)
                if (roundId != 0 && roundId != activeRoundId) return ActionOutcome(accepted = false)

                val declinerName = displayName(senderId)
                activeMask = activeMask and (1 shl senderId).inv()
                consentAcceptedMask = consentAcceptedMask and (1 shl senderId).inv()

                var remaining = 0
                for (id in 0..4) {
                    if ((activeMask and (1 shl id)) != 0) remaining++
                }

                val refDeclined = (senderId == authorityDeviceId)
                val reqCancelled = (senderId == consentRequesterId)
                if (refDeclined || reqCancelled || remaining < 2) {
                    val gt = activeGameType
                    val rid = activeRoundId
                    consentPending = false
                    rpsActive = false
                    consentRequesterId = 0xFF
                    consentAcceptedMask = 0
                    val msg = if (reqCancelled) "$declinerName cancelled the challenge"
                        else "$declinerName declined the challenge"
                    val cancelEv = GamePacketEvent(
                        command = Protocol.AUTH_CMD_GAME_CANCELLED,
                        gameType = gt,
                        targetDeviceId = senderId,
                        targetMask = 0,
                        roundId = rid,
                        winnerDeviceId = 0xFF,
                        flags = Protocol.AUTH_FLAG_CONSENT_DECLINED,
                        newAuthorityId = authorityDeviceId,
                        label = msg
                    )
                    return ActionOutcome(
                        accepted = true,
                        broadcastEvents = listOf(cancelEv),
                        alertMessage = msg
                    )
                }
                ActionOutcome(accepted = true)
            }

            Protocol.AUTH_CMD_SUBMIT_MOVE -> {
                if (consentPending || !rpsActive) return ActionOutcome(accepted = false)
                if (senderId !in 0..4 || (rpsMask and (1 shl senderId)) == 0) return ActionOutcome(accepted = false)
                if (roundId != 0 && roundId != rpsRoundId) return ActionOutcome(accepted = false)
                if (moveValue !in Protocol.RPS_MOVE_ROCK..Protocol.RPS_MOVE_SCISSORS) return ActionOutcome(accepted = false)

                rpsPendingMoves[senderId] = moveValue
                tryResolveRps(nowMs, forceTimeout = false).copy(accepted = true)
            }

            else -> ActionOutcome(accepted = false)
        }
    }

    fun tick(nowMs: Long): ActionOutcome {
        if (consentPending && nowMs >= consentDeadlineMs) {
            val gt = activeGameType
            val rid = activeRoundId
            consentPending = false
            rpsActive = false
            consentRequesterId = 0xFF
            consentAcceptedMask = 0
            val timeoutEv = GamePacketEvent(
                command = Protocol.AUTH_CMD_GAME_TIMEOUT,
                gameType = gt,
                targetDeviceId = 0xFF,
                targetMask = 0,
                roundId = rid,
                winnerDeviceId = 0xFF,
                flags = Protocol.AUTH_FLAG_CONSENT_TIMEOUT,
                newAuthorityId = authorityDeviceId,
                label = "Challenge timed out"
            )
            return ActionOutcome(
                accepted = true,
                broadcastEvents = listOf(timeoutEv),
                alertMessage = "Challenge timed out"
            )
        }
        if (rpsActive && nowMs >= rpsDeadlineMs) {
            return tryResolveRps(nowMs, forceTimeout = true)
        }
        return ActionOutcome()
    }

    private fun rollDice(): Int {
        customRng?.let { return it(1, 6).coerceIn(1, 6) }
        return rng.nextInt(6) + 1
    }

    private fun resolveDice(initialRoundId: Int, initialMask: Int): ActionOutcome {
        val events = ArrayList<GamePacketEvent>()
        var runMask = initialMask
        var rid = initialRoundId

        for (attempt in 0 until 5) {
            val rolls = IntArray(5)
            var maxRoll = 0
            for (id in 0..4) {
                if ((runMask and (1 shl id)) != 0) {
                    rolls[id] = rollDice()
                    if (rolls[id] > maxRoll) maxRoll = rolls[id]
                }
            }
            var tiedMask = 0
            var winner = 0xFF
            var winnersCount = 0
            for (id in 0..4) {
                if ((runMask and (1 shl id)) != 0 && rolls[id] == maxRoll) {
                    tiedMask = tiedMask or (1 shl id)
                    winner = id
                    winnersCount++
                }
            }

            if (winnersCount == 1) {
                val wName = displayName(winner)
                val changed = (authorityDeviceId != winner)
                authorityDeviceId = winner
                events.add(
                    GamePacketEvent(
                        command = Protocol.AUTH_CMD_ROUND_RESULT,
                        gameType = Protocol.AUTH_GAME_DICE,
                        targetMask = runMask,
                        roundId = rid,
                        winnerDeviceId = winner,
                        newAuthorityId = winner,
                        results = rolls,
                        label = wName
                    )
                )
                events.add(
                    GamePacketEvent(
                        command = Protocol.AUTH_CMD_AUTHORITY_COMMIT,
                        gameType = Protocol.AUTH_GAME_DICE,
                        targetDeviceId = winner,
                        targetMask = runMask,
                        roundId = rid,
                        winnerDeviceId = winner,
                        newAuthorityId = winner,
                        results = rolls,
                        label = wName
                    )
                )
                return ActionOutcome(
                    accepted = true,
                    rosterChanged = changed,
                    broadcastEvents = events,
                    alertMessage = "$wName is now Reference"
                )
            }

            events.add(
                GamePacketEvent(
                    command = Protocol.AUTH_CMD_ROUND_RESULT,
                    gameType = Protocol.AUTH_GAME_DICE,
                    targetMask = runMask,
                    roundId = rid,
                    winnerDeviceId = 0xFF,
                    flags = Protocol.AUTH_FLAG_IS_TIE or Protocol.AUTH_FLAG_AUTO_REMATCH,
                    newAuthorityId = authorityDeviceId,
                    results = rolls,
                    label = "Tie! Sudden-death reroll"
                )
            )
            runMask = tiedMask
            rid = nextRoundId++
        }
        return ActionOutcome(accepted = true, broadcastEvents = events)
    }

    private fun tryResolveRps(nowMs: Long, forceTimeout: Boolean): ActionOutcome {
        for (id in 0..4) {
            if ((rpsMask and (1 shl id)) == 0) continue
            if (!isConnected(id)) {
                rpsMask = rpsMask and (1 shl id).inv()
                continue
            }
            if (rpsPendingMoves[id] !in Protocol.RPS_MOVE_ROCK..Protocol.RPS_MOVE_SCISSORS) {
                if (!forceTimeout) return ActionOutcome()
                rpsPendingMoves[id] = ((rollDice() - 1) % 3) + 1
            }
        }

        var hasRock = false
        var hasPaper = false
        var hasScissors = false
        var count = 0
        for (id in 0..4) {
            if ((rpsMask and (1 shl id)) == 0) continue
            count++
            when (rpsPendingMoves[id]) {
                Protocol.RPS_MOVE_ROCK -> hasRock = true
                Protocol.RPS_MOVE_PAPER -> hasPaper = true
                Protocol.RPS_MOVE_SCISSORS -> hasScissors = true
            }
        }
        if (count < 2) {
            rpsActive = false
            return ActionOutcome()
        }

        val distinct = (if (hasRock) 1 else 0) + (if (hasPaper) 1 else 0) + (if (hasScissors) 1 else 0)
        val winningMove = if (distinct == 2) {
            when {
                hasRock && hasScissors -> Protocol.RPS_MOVE_ROCK
                hasPaper && hasRock -> Protocol.RPS_MOVE_PAPER
                else -> Protocol.RPS_MOVE_SCISSORS
            }
        } else Protocol.RPS_MOVE_NONE

        var winnersMask = 0
        var singleWinner = 0xFF
        var winnerCount = 0
        if (winningMove != Protocol.RPS_MOVE_NONE) {
            for (id in 0..4) {
                if ((rpsMask and (1 shl id)) != 0 && rpsPendingMoves[id] == winningMove) {
                    winnersMask = winnersMask or (1 shl id)
                    singleWinner = id
                    winnerCount++
                }
            }
        }

        val snapshotMoves = rpsPendingMoves.copyOf()
        if (winnerCount == 1) {
            rpsActive = false
            val wName = displayName(singleWinner)
            val changed = (authorityDeviceId != singleWinner)
            authorityDeviceId = singleWinner
            val res = GamePacketEvent(
                command = Protocol.AUTH_CMD_ROUND_RESULT,
                gameType = Protocol.AUTH_GAME_RPS,
                targetMask = rpsMask,
                roundId = rpsRoundId,
                winnerDeviceId = singleWinner,
                newAuthorityId = singleWinner,
                results = snapshotMoves,
                label = wName
            )
            val commit = res.copy(command = Protocol.AUTH_CMD_AUTHORITY_COMMIT, targetDeviceId = singleWinner)
            return ActionOutcome(
                accepted = true,
                rosterChanged = changed,
                broadcastEvents = listOf(res, commit),
                alertMessage = "$wName is now Reference"
            )
        }

        val tieRes = GamePacketEvent(
            command = Protocol.AUTH_CMD_ROUND_RESULT,
            gameType = Protocol.AUTH_GAME_RPS,
            targetMask = rpsMask,
            roundId = rpsRoundId,
            winnerDeviceId = 0xFF,
            flags = Protocol.AUTH_FLAG_IS_TIE or Protocol.AUTH_FLAG_AUTO_REMATCH,
            newAuthorityId = authorityDeviceId,
            results = snapshotMoves,
            label = "Tie! Choose again"
        )
        rpsMask = if (winnerCount >= 2) winnersMask else rpsMask
        rpsRoundId = nextRoundId++
        rpsPendingMoves.fill(Protocol.RPS_MOVE_NONE)
        rpsDeadlineMs = nowMs + 8000L
        val rematch = GamePacketEvent(
            command = Protocol.AUTH_CMD_INVITE_GAME,
            gameType = Protocol.AUTH_GAME_RPS,
            targetMask = rpsMask,
            roundId = rpsRoundId,
            flags = Protocol.AUTH_FLAG_AUTO_REMATCH,
            newAuthorityId = authorityDeviceId,
            label = "Rematch Round"
        )
        return ActionOutcome(accepted = true, broadcastEvents = listOf(tieRes, rematch))
    }

    private fun rejected(reason: String): ActionOutcome {
        return ActionOutcome(
            accepted = false,
            rejectedEvent = GamePacketEvent(
                command = Protocol.AUTH_CMD_ACTION_REJECTED,
                flags = Protocol.AUTH_FLAG_REJECTED_NOT_AUTHORITY,
                newAuthorityId = authorityDeviceId,
                label = reason
            )
        )
    }

    companion object {
        const val CONSENT_TIMEOUT_MS: Long = 15_000L

        /** Returns +1 if moveA beats moveB, -1 if moveB beats moveA, 0 on tie. */
        fun evaluateRpsPair(moveA: Int, moveB: Int): Int {
            if (moveA == moveB) return 0
            return when {
                (moveA == Protocol.RPS_MOVE_ROCK && moveB == Protocol.RPS_MOVE_SCISSORS) ||
                    (moveA == Protocol.RPS_MOVE_PAPER && moveB == Protocol.RPS_MOVE_ROCK) ||
                    (moveA == Protocol.RPS_MOVE_SCISSORS && moveB == Protocol.RPS_MOVE_PAPER) -> +1
                (moveB == Protocol.RPS_MOVE_ROCK && moveA == Protocol.RPS_MOVE_SCISSORS) ||
                    (moveB == Protocol.RPS_MOVE_PAPER && moveA == Protocol.RPS_MOVE_ROCK) ||
                    (moveB == Protocol.RPS_MOVE_SCISSORS && moveA == Protocol.RPS_MOVE_PAPER) -> -1
                else -> 0
            }
        }
    }
}
