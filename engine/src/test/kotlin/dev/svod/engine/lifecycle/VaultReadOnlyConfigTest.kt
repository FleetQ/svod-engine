package dev.svod.engine.lifecycle

import dev.svod.engine.api.VaultReadOnlySwitch
import dev.svod.engine.events.EventBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `vaults[].readOnly` in the config, how an opened vault picks it up, and the persisted live switch. */
class VaultReadOnlyConfigTest {

    @Test
    fun `readOnly defaults to false and parses from config JSON`() {
        assertFalse(SvodConfig.VaultSettings(id = "a", path = "/tmp/a").readOnly)
        val file = Files.createTempFile("svod-ro-config", ".json")
        Files.writeString(file, """{"vaults":[{"id":"a","path":"/tmp/a"},{"id":"b","path":"/tmp/b","readOnly":true}]}""")
        val cfg = SvodConfig.load(file)
        assertFalse(cfg.resolvedVaults().single { it.id == "a" }.readOnly)
        assertTrue(cfg.resolvedVaults().single { it.id == "b" }.readOnly)
    }

    @Test
    fun `an opened read-only vault sets the engine flag and the switch flips and persists it`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("svod-ro-vault-")
        val configFile = Files.createTempFile("svod-ro-config", ".json")
        val vs = SvodConfig.VaultSettings(id = "team", path = dir.toString(), readOnly = true)
        val config = SvodConfig(
            vaults = listOf(vs),
            embedder = SvodConfig.EmbedderSettings(provider = "none"),
        )
        Files.writeString(configFile, SvodConfig.toJson(config))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val eventBus = EventBus()
        val vc = VaultContext.open(vs, config, scope, eventBus, "local")
        val vaults = VaultManager(mapOf("team" to vc), "team")
        try {
            assertTrue(vc.engine.readOnly, "the engine starts read-only from the config")

            val store = ConfigStore(config, configFile)
            val switch: VaultReadOnlySwitch = VaultController(vaults, store, scope, eventBus, "local")

            assertFalse(switch.setReadOnly("team", false))
            assertFalse(vc.engine.readOnly, "live flag flipped")
            assertFalse(SvodConfig.load(configFile).resolvedVaults().single().readOnly, "persisted off")
            assertEquals(dir.toString(), SvodConfig.load(configFile).resolvedVaults().single().path, "entry otherwise unchanged")

            assertTrue(switch.setReadOnly("team", true))
            assertTrue(vc.engine.readOnly)
            assertTrue(SvodConfig.load(configFile).resolvedVaults().single().readOnly, "persisted on")

            assertFailsWith<VaultReadOnlySwitch.UnknownVault> { switch.setReadOnly("nope", true) }
        } finally {
            vaults.close()
        }
    }

    @Test
    fun `doctor warns about a read-only vault`() {
        val dir = Files.createTempDirectory("svod-ro-doctor-")
        val config = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "team", path = dir.toString(), readOnly = true)))
        val warn = Doctor.vaults(config).single { it.status == Doctor.Status.WARN && "read-only" in it.message }
        assertEquals("vault 'team'", warn.name)
        assertTrue(warn.fix!!.contains("/api/v1/vaults/team/read-only"), warn.toString())
    }
}
