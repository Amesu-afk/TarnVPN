package io.nekohasekai.sfa.bg

import android.os.Process

/** Marker for a TUN flow Android cannot attribute to an installed package. */
const val UNKNOWN_OWNER_USER = "__unknown_app__"

/** Marker for a flow owned by a package outside the active per-app VPN selection. */
const val EXCLUDED_OWNER_USER = "__excluded_app__"

/**
 * Runtime mirror of the exact VpnService per-app selection.
 *
 * The generated route rules only match the two markers above. Keeping the allow/exclude
 * decision here, instead of baking a snapshot of installed package names into every profile,
 * means a newly installed app is outside an Include-mode tunnel immediately and a browser
 * added by the one-time migration cannot be rejected by a stale config rule.
 */
internal object SplitTunnelPolicy {
    data class State(
        val allowedPackages: Set<String>?,
        val excludedPackages: Set<String>,
    )

    // Fail closed until BoxService publishes the selection for the connection being started.
    @Volatile
    private var state = State(allowedPackages = emptySet(), excludedPackages = emptySet())

    fun updateInclude(allowedPackages: Set<String>) {
        update(State(allowedPackages = allowedPackages, excludedPackages = emptySet()))
    }

    fun updateExclude(excludedPackages: Set<String>) {
        update(State(allowedPackages = null, excludedPackages = excludedPackages))
    }

    fun update(next: State) {
        state = State(
            allowedPackages = next.allowedPackages?.toSet(),
            excludedPackages = next.excludedPackages.toSet(),
        )
    }

    /**
     * Installs a policy that is safe for both the old and the new VpnService selection while
     * Android replaces tun0. A package must be allowed by both selections; otherwise the old
     * interface could run with a newly expanded allow-list and leak the proxy exit IP.
     */
    fun updateTransitional(next: State) {
        val previous = state
        val allowed = when {
            previous.allowedPackages != null && next.allowedPackages != null ->
                previous.allowedPackages intersect next.allowedPackages
            previous.allowedPackages != null -> previous.allowedPackages - next.excludedPackages
            next.allowedPackages != null -> next.allowedPackages - previous.excludedPackages
            else -> null
        }
        state = State(
            allowedPackages = allowed,
            excludedPackages = previous.excludedPackages + next.excludedPackages,
        )
    }

    /**
     * Returns an empty string for an owner that is allowed through the tunnel, or the marker
     * the route table must apply. A shared UID follows Android's package-level selection: any
     * allowed package admits it in Include mode, and any excluded package excludes it in
     * Exclude mode.
     */
    fun markerFor(uid: Int, packages: List<String>?): String {
        if (uid == Process.INVALID_UID || packages.isNullOrEmpty()) return UNKNOWN_OWNER_USER
        val names = packages.filterTo(mutableSetOf()) { it.isNotBlank() }
        if (names.isEmpty()) return UNKNOWN_OWNER_USER
        val snapshot = state
        val allowed = snapshot.allowedPackages?.let { names.any { packageName -> packageName in it } } ?: true
        val excluded = names.any { it in snapshot.excludedPackages }
        return if (!allowed || excluded) EXCLUDED_OWNER_USER else ""
    }
}
