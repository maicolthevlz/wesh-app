package com.wesh.app.nexus

/**
 * WESH Pulse (WESH NEXT Block F): what the Quick Settings tile and the home screen widget say.
 *
 * Only states and counts: never a contact's name or a message, because both surfaces can be seen
 * without unlocking the phone.
 */
object PulseModel {
    enum class Tile { ACTIVE, INACTIVE, UNAVAILABLE }

    data class Status(val enabled: Boolean, val decided: Boolean, val running: Boolean, val reachable: Int, val pending: Int)
    data class View(val title: String, val detail: String, val tile: Tile, val tileSubtitle: String)

    /** What tapping the tile does: pause, turn back on, or open WESH so the person can decide first. */
    enum class Tap { PAUSE, RESUME, OPEN_APP }

    fun view(status: Status): View {
        val waiting = when (status.pending) {
            0 -> "Nada por enviar"
            1 -> "1 mensaje por enviar"
            else -> "${status.pending} mensajes por enviar"
        }
        return when {
            !status.decided -> View("WESH", "Abre WESH para elegir si sigue conectada con la app cerrada.", Tile.INACTIVE, "Sin configurar")
            !status.enabled -> View("Siempre conectado en pausa", waiting, Tile.INACTIVE, "En pausa")
            status.reachable == 0 -> View("Siempre conectado sin contactos", "Agrega a alguien desde el Radar.", Tile.INACTIVE, "Sin contactos")
            !status.running -> View("Siempre conectado, por activar", "Abre WESH para que vuelva a funcionar. $waiting.", Tile.INACTIVE, "Por activar")
            else -> View("Siempre conectado",
                "${if (status.reachable == 1) "1 contacto" else "${status.reachable} contactos"} · $waiting", Tile.ACTIVE,
                if (status.reachable == 1) "1 contacto" else "${status.reachable} contactos")
        }
    }

    fun tap(status: Status): Tap = when {
        !status.decided -> Tap.OPEN_APP
        status.enabled -> Tap.PAUSE
        else -> Tap.RESUME
    }
}
