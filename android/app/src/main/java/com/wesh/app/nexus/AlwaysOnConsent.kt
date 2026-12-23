package com.wesh.app.nexus

/**
 * Who Always On 2.0 keeps reachable. After the one initial consent every trusted contact is in,
 * new contacts included, without enabling anyone one by one; the person can leave single
 * contacts out. Blocked contacts never appear in [trusted].
 */
object AlwaysOnConsent {
    fun reachable(enabled: Boolean, trusted: Collection<String>, excluded: Set<String>): Set<String> =
        if (!enabled) emptySet() else trusted.filterTo(LinkedHashSet()) { it !in excluded }
}
