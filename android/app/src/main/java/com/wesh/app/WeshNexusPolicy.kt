package com.wesh.app

internal enum class WeshRouteKind { DIRECT, LAN }

internal object WeshNexusPolicy {
    fun choose(
        direct: Boolean, lan: Boolean, current: WeshRouteKind?,
        authenticated: Boolean, directCoolingDown: Boolean
    ): WeshRouteKind? {
        if (authenticated) {
            if (current == WeshRouteKind.DIRECT && direct) return current
            if (current == WeshRouteKind.LAN && lan) return current
        }
        return when {
            direct && (!directCoolingDown || !lan) -> WeshRouteKind.DIRECT
            lan -> WeshRouteKind.LAN
            else -> null
        }
    }
}
