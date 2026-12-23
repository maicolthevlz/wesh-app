package com.wesh.app.nexus

import com.wesh.app.nexus.MeshRouter.Action
import com.wesh.app.nexus.MeshRouter.Item
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * WESH Lab 2.0: deterministic HyperMesh 2.0 simulation on the JVM. This is a simulation, not a
 * physical test: phones meet in random pairs, mostly inside their own group of ten, and one
 * message crosses from the first group to the last. It compares HyperMesh 2.0 routing with
 * flooding (every carrier copies to everyone it meets).
 */
class MeshSimulationTest {
    private data class Run(val delivered: Boolean, val encounters: Int, val transmissions: Int, val maxCarriers: Int)

    private fun fp(node: Int) = "%064x".format(node + 1)

    private fun simulate(seed: Int, nodes: Int, flooding: Boolean, limit: Int = 6_000): Run {
        val random = Random(seed)
        var now = 0L
        val routers = List(nodes) { MeshRouter({ now }) }
        val source = 0
        val target = nodes - 1
        val copies = IntArray(nodes)
        copies[source] = routers[source].initialCopies
        var transmissions = 0
        var maxCarriers = 1
        val group = { node: Int -> node / 10 }
        repeat(limit) { step ->
            now += 60_000
            val a = random.nextInt(nodes)
            var b = random.nextInt(nodes - 1).let { if (it >= a) it + 1 else it }
            if (random.nextDouble() < 0.8) {
                val start = group(a) * 10
                val size = minOf(10, nodes - start)
                if (size > 1) b = start + (a - start + 1 + random.nextInt(size - 1)) % size
            }
            routers[a].encountered(fp(b))
            routers[b].encountered(fp(a))
            for ((from, to) in listOf(a to b, b to a)) {
                if (copies[from] == 0) continue
                if (to == target) return Run(true, step + 1, transmissions + 1, maxCarriers)
                if (flooding) {
                    if (copies[to] == 0) { copies[to] = 1; transmissions++ }
                } else {
                    val message = Item("m", fp(source), fp(target), copies[from], false, Long.MAX_VALUE)
                    val asked = routers[from].questions(listOf(message), fp(to))
                    val vector = routers[to].vector(asked)
                    routers[from].learn(fp(to), fp(from), vector)
                    when (val action = routers[from].decide(message, fp(to), vector[fp(target)] ?: 0.0)) {
                        is Action.Spray -> { copies[from] -= action.copies; copies[to] += action.copies; transmissions++ }
                        Action.Handoff -> { copies[from] = 0; copies[to] += 1; transmissions++ }
                        else -> Unit
                    }
                }
            }
            maxCarriers = maxOf(maxCarriers, copies.count { it > 0 })
        }
        return Run(false, limit, transmissions, maxCarriers)
    }

    @Test fun hyperMeshDeliversAcrossGroupsWithBoundedCarriers() {
        val runs = (1..20).map { simulate(it, nodes = 50, flooding = false) }
        val delivered = runs.count { it.delivered }
        assertTrue("delivered $delivered of 20", delivered >= 18)
        assertTrue(runs.all { it.maxCarriers <= 6 })
    }

    @Test fun hyperMeshUsesFarFewerCarriersThanFlooding() {
        val mesh = (1..20).map { simulate(it, nodes = 50, flooding = false) }
        val flood = (1..20).map { simulate(it, nodes = 50, flooding = true) }
        val meshCarriers = mesh.sumOf { it.maxCarriers }
        val floodCarriers = flood.sumOf { it.maxCarriers }
        assertTrue("mesh $meshCarriers vs flooding $floodCarriers", meshCarriers * 3 <= floodCarriers)
        // Flooding is faster; HyperMesh trades some delay for storage and radio time.
        assertTrue(flood.all { it.delivered })
    }

    @Test fun simulationIsDeterministic() {
        assertEquals(simulate(7, 100, false), simulate(7, 100, false))
    }

    @Test fun scalesTo500PhonesWithoutUnboundedCopies() {
        val run = simulate(3, nodes = 500, flooding = false, limit = 60_000)
        assertTrue(run.maxCarriers <= 6)
    }
}
