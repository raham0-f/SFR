package com.apexpad.client.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.apexpad.client.network.ApexPadRuntime
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.theme.ApexPalette
import com.apexpad.client.theme.ApexTheme

/**
 * Reference-Image-1-Inspired Elevated Rounded Connected Devices & Authority Sheet (SFR v2.8 Part 4).
 *
 * - Visible to EVERY connected device (read-only status for non-reference peers).
 * - Strictly unlocks exclusive peer controls (`Transfer`, `Drop`, `Roll Dice`, `Rock-Paper-Scissors`)
 *   ONLY when this device currently holds **Reference Authority** (`roster.amIAuthority`).
 * - Clearly renders BOTH decoupled roles: prominent theme-accent `Reference` pill (Turquoise in Light,
 *   Bright Red in Dark) and subtle monochrome `Hotspot` badge on `networkHostId`.
 */
class ConnectedRosterSheet(
    context: Context,
    private val callbacks: Callbacks
) : LinearLayout(context) {

    interface Callbacks {
        fun onTransferAuthorityDirect(targetDeviceId: Int, targetName: String)
        fun onDisconnectPeer(targetDeviceId: Int, targetName: String)
        fun onStartDiceChallenge(targetMask: Int)
        fun onStartRpsChallenge(targetMask: Int)
        fun onLeaveOwnSession()
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private val headerTitle: TextView
    private val countPill: TextView
    private val rowsContainer: LinearLayout
    private val emptyHint: TextView
    private val authorityActionsBar: LinearLayout
    private val btnDiceAll: TextView
    private val btnRpsAll: TextView

    private var lastSnapshot: ApexPadRuntime.RosterSnapshot = ApexPadRuntime.RosterSnapshot()

    init {
        orientation = VERTICAL
        setPadding(dp(18), dp(18), dp(18), dp(18))

        val headerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        headerTitle = TextView(context).apply {
            text = "Connected Devices"
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        countPill = TextView(context).apply {
            text = "0 Online"
            textSize = 11f
            fontFeatureSettings = "tnum"
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        headerRow.addView(headerTitle)
        headerRow.addView(countPill)
        addView(headerRow)

        rowsContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        addView(rowsContainer)

        emptyHint = TextView(context).apply {
            text = "Connect to your Windows PC or join a Local Room to see shared devices & Reference authority."
            textSize = 12f
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        addView(emptyHint)

        // Authority-only mini-game launch bar (strictly hidden for non-reference peers!)
        authorityActionsBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
            }
        }
        btnDiceAll = SoftTactileUi.createTactileButton(context, "Roll Dice", primaryAccent = false, capsule = true, textSizeSp = 12f) {
            confirmStartChallenge(isDice = true)
        }.apply {
            layoutParams = LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) }
        }
        btnRpsAll = SoftTactileUi.createTactileButton(context, "Rock · Paper · Scissors", primaryAccent = true, capsule = true, textSizeSp = 12f) {
            confirmStartChallenge(isDice = false)
        }.apply {
            layoutParams = LayoutParams(0, dp(40), 1.3f)
        }
        authorityActionsBar.addView(btnDiceAll)
        authorityActionsBar.addView(btnRpsAll)
        addView(authorityActionsBar)

        applyTheme()
    }

    fun updateRoster(snapshot: ApexPadRuntime.RosterSnapshot) {
        lastSnapshot = snapshot
        rebuildRows()
    }

    fun applyTheme() {
        val pal = ApexTheme.current
        background = SoftTactileUi.dockedSheetDrawable(context, pal)
        SoftTactileUi.applySoftFloatingShadow(this, if (pal.isLight) 4f else 2f, pal)
        headerTitle.setTextColor(pal.textPrimary)
        emptyHint.setTextColor(pal.textSecondary)
        countPill.setTextColor(pal.accent)
        countPill.background = SoftTactileUi.surfaceDrawable(context, pal.accentTint, Color.TRANSPARENT, 999f)
        SoftTactileUi.applyTactileButtonStyle(btnDiceAll, pal, primaryAccent = false, capsule = true)
        SoftTactileUi.applyTactileButtonStyle(btnRpsAll, pal, primaryAccent = true, capsule = true)
        rebuildRows()
    }

    private fun rebuildRows() {
        val pal = ApexTheme.current
        val entries = lastSnapshot.entries
        countPill.text = "${entries.size} Online"
        rowsContainer.removeAllViews()

        if (entries.isEmpty()) {
            emptyHint.visibility = View.VISIBLE
            authorityActionsBar.visibility = View.GONE
            return
        }
        emptyHint.visibility = View.GONE
        val canManage = lastSnapshot.amIAuthority
        // Both Reference & peers may REQUEST a Dice/RPS challenge; server strictly enforces
        // explicit Reference + peer consent (AWAITING_CONSENT) before any roll or transfer!
        authorityActionsBar.visibility = if (entries.size >= 2) View.VISIBLE else View.GONE
        btnDiceAll.text = if (canManage) "Roll Dice" else "Challenge: Dice"
        btnRpsAll.text = if (canManage) "Rock · Paper · Scissors" else "Challenge: RPS"

        for ((idx, entry) in entries.withIndex()) {
            rowsContainer.addView(buildDeviceRow(entry, canManage, pal, showTopDivider = idx > 0))
        }
    }

    private fun buildDeviceRow(
        entry: Protocol.RosterEntry,
        canManage: Boolean,
        pal: ApexPalette,
        showTopDivider: Boolean
    ): LinearLayout {
        val rowOuter = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        if (showTopDivider) {
            rowOuter.addView(View(context).apply {
                setBackgroundColor(pal.border)
                layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                    topMargin = dp(8)
                    bottomMargin = dp(8)
                }
            })
        }

        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(4))
        }

        // Circular device avatar icon (Reference Image 1 left avatar style — zero hardware elevation shadow!)
        val iconCircle = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            SoftTactileUi.clearElevationShadow(this)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (entry.isAuthority) pal.accentTint else pal.cardSub)
                setStroke(1, if (entry.isAuthority) pal.accent else pal.border)
            }
            layoutParams = LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(12) }
            addView(VectorIconView(
                context,
                if (entry.deviceType == Protocol.ROSTER_DEVICE_WINDOWS_PC) VectorIconType.LAPTOP else VectorIconType.PHONE
            ).apply {
                SoftTactileUi.clearElevationShadow(this)
                iconColor = if (entry.isAuthority) pal.accent else pal.textPrimary
                layoutParams = LayoutParams(dp(20), dp(20))
            })
        }
        row.addView(iconCircle)

        // Device name + subtle transport subtitle + role badges
        val infoCol = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val nameLine = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val isSelf = (entry.deviceId == lastSnapshot.myDeviceId)
        val nameTv = TextView(context).apply {
            text = if (isSelf) "${entry.name.ifBlank { "This Device" }} (You)" else entry.name.ifBlank { "Device ${entry.deviceId}" }
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(pal.textPrimary)
            maxLines = 1
        }
        nameLine.addView(nameTv)

        if (entry.isAuthority) {
            val badge = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(7), dp(2), dp(8), dp(2))
                background = SoftTactileUi.surfaceDrawable(context, pal.accent, Color.TRANSPARENT, 999f)
                layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(6)
                }
                addView(VectorIconView(context, VectorIconType.CROWN_AUTHORITY).apply {
                    iconColor = pal.onAccent
                    layoutParams = LayoutParams(dp(11), dp(11)).apply { marginEnd = dp(3) }
                })
                addView(TextView(context).apply {
                    text = "Reference"
                    textSize = 9.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(pal.onAccent)
                })
            }
            nameLine.addView(badge)
        }
        if (entry.isNetworkHost && !entry.isAuthority) {
            val hostTag = TextView(context).apply {
                text = "Hotspot"
                textSize = 9.5f
                setTextColor(pal.textSecondary)
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = SoftTactileUi.surfaceDrawable(context, pal.cardSub, pal.border, 999f)
                layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(6)
                }
            }
            nameLine.addView(hostTag)
        }
        infoCol.addView(nameLine)

        val transportStr = when (entry.transportKind) {
            Protocol.ROSTER_TRANSPORT_LOCAL -> "Host Device"
            Protocol.ROSTER_TRANSPORT_USB -> "USB Wired"
            Protocol.ROSTER_TRANSPORT_HOTSPOT_LOCAL -> "Local Hotspot (No Data)"
            Protocol.ROSTER_TRANSPORT_HOTSPOT_SHARED -> "Shared Hotspot"
            else -> "Wi-Fi LAN"
        }
        val extraAudio = if (entry.isAudioSource) " • Audio Source" else if (entry.isAudioAccepted) " • Listening" else ""
        val rttText = if (entry.rttMsX10 > 0) String.format(" • %.1f ms", entry.rttMsX10 / 10f) else ""
        infoCol.addView(TextView(context).apply {
            text = "$transportStr$rttText$extraAudio"
            textSize = 11f
            fontFeatureSettings = "tnum"
            setTextColor(pal.textSecondary)
        })
        row.addView(infoCol)

        // Exclusive Authority actions on peer rows (strictly invisible to non-reference devices!)
        if (canManage && !isSelf) {
            val transferBtn = SoftTactileUi.createTactileButton(context, "Transfer", primaryAccent = false, capsule = true, textSizeSp = 10.5f) {
                confirmDirectTransfer(entry)
            }.apply {
                setPadding(dp(10), dp(6), dp(10), dp(6))
                SoftTactileUi.applyTactileButtonStyle(this, pal, accentTintStyle = true, capsule = true)
            }
            row.addView(transferBtn)

            if (!entry.isNetworkHost) {
                val dropBtn = SoftTactileUi.createTactileButton(context, "Drop", primaryAccent = false, capsule = true, textSizeSp = 10.5f) {
                    callbacks.onDisconnectPeer(entry.deviceId, entry.name)
                }.apply {
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(6)
                    }
                }
                row.addView(dropBtn)
            }
        } else if (isSelf && !entry.isNetworkHost) {
            val leaveBtn = SoftTactileUi.createTactileButton(context, "Leave", primaryAccent = false, capsule = true, textSizeSp = 10.5f) {
                callbacks.onLeaveOwnSession()
            }.apply {
                setPadding(dp(10), dp(6), dp(10), dp(6))
            }
            row.addView(leaveBtn)
        }

        rowOuter.addView(row)
        return rowOuter
    }

    private fun confirmStartChallenge(isDice: Boolean) {
        val gameTitle = if (isDice) "Dice Roll" else "Rock · Paper · Scissors"
        val msg = if (lastSnapshot.amIAuthority) {
            "Send a $gameTitle invite to connected peers? No roll starts until a peer accepts."
        } else {
            "Request a $gameTitle challenge for Reference authority? The current Reference must explicitly accept first."
        }
        AlertDialog.Builder(context)
            .setTitle("Authority Challenge ($gameTitle)")
            .setMessage(msg)
            .setPositiveButton("Send Invite") { _, _ ->
                val mask = buildAllConnectedMask(lastSnapshot)
                if (isDice) callbacks.onStartDiceChallenge(mask)
                else callbacks.onStartRpsChallenge(mask)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDirectTransfer(entry: Protocol.RosterEntry) {
        AlertDialog.Builder(context)
            .setTitle("Transfer Reference Authority")
            .setMessage("Hand Reference control (audio source, peer management & games) to '${entry.name}'?")
            .setPositiveButton("Transfer") { _, _ ->
                callbacks.onTransferAuthorityDirect(entry.deviceId, entry.name)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun buildAllConnectedMask(snap: ApexPadRuntime.RosterSnapshot): Int {
        var mask = 0
        for (e in snap.entries) {
            if (e.deviceId in 0..4) mask = mask or (1 shl e.deviceId)
        }
        return mask
    }
}
