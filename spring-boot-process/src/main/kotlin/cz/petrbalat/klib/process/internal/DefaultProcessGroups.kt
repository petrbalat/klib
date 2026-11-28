package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.process.GiveUp
import cz.petrbalat.klib.process.ProcessGroup
import cz.petrbalat.klib.process.ProcessGroups
import cz.petrbalat.klib.process.ProcessState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Háčky registru — restart a vzdání se watchdogu procesu některé skupiny. Doručují se sekvenčně mimo watchdog
 * a po [ProcessGroup.stop] už ne. Callback smí skupinu zastavit (i synchronně přes `runBlocking`).
 */
internal interface ProcessGroupsListener {
    fun restarting(group: ProcessGroup, name: String, restarting: ProcessState.Restarting) {}
    fun gaveUp(group: ProcessGroup, giveUp: GiveUp) {}
}

/**
 * Továrna + registr skupin procesů; bez Springu přes `processGroups { }`, ve Spring Bootu bean z autokonfigurace (`klib.process.*`).
 * [close] je pojistka pro skupiny, které aplikace nezastavila — zastaví je souběžně, nejvýš [shutdownTimeout].
 */
internal class DefaultProcessGroups(
    private val defaults: ProcessDefaults = ProcessDefaults(),
    private val listener: ProcessGroupsListener = object : ProcessGroupsListener {},
    private val shutdownTimeout: Duration = 8.seconds,
) : ProcessGroups {

    private val logger = LoggerFactory.getLogger(javaClass)

    private val _groups = MutableStateFlow<Map<String, DefaultProcessGroup>>(emptyMap())

    /** živé skupiny — po `stop()` se z registru odeberou */
    override val groups: StateFlow<Map<String, ProcessGroup>> = _groups.asStateFlow()

    private val groupListener = object : ProcessGroupListener {
        override fun restarted(group: ProcessGroup, name: String, restarting: ProcessState.Restarting) =
            listener.restarting(group, name, restarting)

        override fun gaveUp(group: ProcessGroup, giveUp: GiveUp) = listener.gaveUp(group, giveUp)

        override fun stopped(group: ProcessGroup) {
            _groups.update { if (it[group.id] === group) it - group.id else it }
        }
    }

    /**
     * Nová skupina; watchdogy procesů běží ve [scope]. Id musí být mezi živými skupinami unikátní — i vůči skupině,
     * která se ještě zastavuje. Skončí-li [scope] bez [ProcessGroup.stop], skupina se zastaví a z registru zmizí sama.
     */
    fun register(id: String, scope: CoroutineScope): DefaultProcessGroup {
        val group = DefaultProcessGroup(id, scope, defaults, groupListener)
        _groups.update {
            val existing = it[id]
            require(existing == null) {
                if (existing?.isStopped == true) "Process group $id is still stopping" else "Process group $id already exists"
            }
            it + (id to group)
        }
        group.stopOnScopeCompletion()
        return group
    }

    override fun find(id: String): ProcessGroup? = _groups.value[id]

    override fun group(id: String, scope: CoroutineScope, block: ProcessGroup.() -> Unit): ProcessGroup {
        val group = register(id, scope)
        try {
            group.block()
        } catch (e: Throwable) {
            runBlocking { group.stop() }
            throw e
        }
        return group
    }

    override suspend fun replaceGroup(id: String, scope: CoroutineScope, block: ProcessGroup.() -> Unit): ProcessGroup {
        find(id)?.stop()
        groups.first { it[id]?.isStopped != true }
        val group = register(id, scope)
        try {
            group.block()
        } catch (e: Throwable) {
            group.stop()
            throw e
        }
        return group
    }

    override suspend fun <T> withGroup(id: String, block: suspend ProcessGroup.() -> T): T {
        groups.first { it[id]?.isStopped != true }
        return coroutineScope {
            val group = register(id, this)
            try {
                group.block()
            } finally {
                group.stop() // NonCancellable uvnitř; watchdogy skončí → coroutineScope se dokončí
            }
        }
    }

    /** Zastaví skupiny, které aplikace nezastavila — souběžně, nejvýš [shutdownTimeout]. */
    override fun close() {
        val remaining: Collection<DefaultProcessGroup> = _groups.value.values
        if (remaining.isEmpty()) return
        logger.info("Stopping {} process groups left running: {}", remaining.size, remaining.map { it.id })
        runBlocking {
            // stopy jako sourozenci, ne děti timeoutu — po limitu jen přestaneme čekat (zbytek dorazí SIGKILL kontejneru)
            val stops = remaining.map { group -> CoroutineScope(Dispatchers.IO).async { group.stop() } }
            withTimeoutOrNull(shutdownTimeout) { stops.awaitAll() }
                ?: logger.warn("Process groups did not stop within {}", shutdownTimeout)
        }
    }
}
