package com.wesh.app.nexus

/**
 * WESH Groups 1 (WESH NEXT Block C). A channel is the same thing with one voice: only the admin
 * posts, and each subscriber is only told about the admin and themselves, never about the others.
 *
 * Groups: small groups carried over the pairwise sessions people
 * already trust. Nothing new is trusted: the admin sends the membership to each member over their
 * own authenticated session, and every member sends each message to every other member that is
 * also their verified contact. A member who is not a contact of the sender simply does not get
 * that person's messages, and the sender sees it.
 */
data class GroupState(
    val id: String,
    val version: Long,
    val name: String,
    val admin: String,
    val members: Set<String>,
    val channel: Boolean = false,
    /** A zone (Block E) is a group that also carries a signed shared log; it may start with only its creator. */
    val zone: Boolean = false
)

object GroupRules {
    const val MAX_MEMBERS = 32
    const val MAX_SUBSCRIBERS = 256
    const val MAX_NAME = 40
    private val fingerprint = Regex("[0-9a-f]{64}")
    private val uuid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    enum class Decision { APPLY, IGNORE, REJECT }

    fun valid(state: GroupState): Boolean =
        uuid.matches(state.id) && state.version >= 1 &&
            state.name.trim().length in 1..MAX_NAME && state.name.none { it.isISOControl() } &&
            fingerprint.matches(state.admin) && state.admin in state.members &&
            !(state.channel && state.zone) &&
            state.members.size in (if (state.zone) 1 else 2)..(if (state.channel) MAX_SUBSCRIBERS + 1 else MAX_MEMBERS) &&
            state.members.all(fingerprint::matches)

    fun create(id: String, name: String, admin: String, members: Set<String>, channel: Boolean = false, zone: Boolean = false): GroupState =
        GroupState(id, 1, name.trim(), admin, members + admin, channel, zone).also { require(valid(it)) }

    /** Only the admin changes the group, one version at a time. */
    fun change(current: GroupState, self: String, name: String = current.name, members: Set<String> = current.members): GroupState {
        require(self == current.admin)
        return GroupState(current.id, current.version + 1, name.trim(), current.admin, members + current.admin, current.channel, current.zone)
            .also { require(valid(it)) }
    }

    /**
     * A membership update counts only when it comes from the group's admin over the admin's own
     * session, is newer than what this phone has, and the admin is a verified contact.
     */
    fun accept(current: GroupState?, incoming: GroupState, from: String, self: String, contact: (String) -> Boolean): Decision {
        if (!valid(incoming) || from != incoming.admin || !contact(from)) return Decision.REJECT
        if (current != null && (current.admin != incoming.admin || current.id != incoming.id ||
                current.channel != incoming.channel || current.zone != incoming.zone)) return Decision.REJECT
        if (current != null && incoming.version <= current.version) return Decision.IGNORE
        if (current == null && self !in incoming.members) return Decision.IGNORE
        return Decision.APPLY
    }

    /** A group message is taken only from a current member, by a phone that is still a member. */
    fun acceptMessage(state: GroupState?, from: String, self: String): Boolean =
        state != null && from in state.members && self in state.members && from != self &&
            (!state.channel || from == state.admin)

    /** In a channel only the admin posts. */
    fun canPost(state: GroupState, self: String): Boolean = self in state.members && (!state.channel || self == state.admin)

    /** What a member is told: the whole group, or for a channel just the admin and themselves. */
    fun viewFor(state: GroupState, member: String): GroupState =
        if (state.channel) state.copy(members = setOf(state.admin, member)) else state

    /** Who this phone can send to directly, and who it cannot reach because they are not its contacts. */
    fun recipients(state: GroupState, self: String, contact: (String) -> Boolean): Pair<List<String>, List<String>> =
        state.members.filter { it != self }.sorted().partition(contact)
}
