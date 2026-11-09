package com.lightboat.app

import org.junit.Assert.*
import org.junit.Test

class ScriptAssociationTest {
    private val library = listOf("a", "b", "c").map { SharedScript(it, it, "https://scripts.example/$it.js") }
    private val config = AppConfig("one", listOf(
        Profile("one", "一", "https://one.example", listOf(ProfileScript("b"), ProfileScript("a", false, true), ProfileScript("c")), favorite = true, note = "保留"),
        Profile("two", "二", "https://two.example", listOf(ProfileScript("b", false))),
        Profile("three", "三", "https://three.example", listOf(ProfileScript("a"), ProfileScript("c")))
    ), scriptLibrary = library)

    @Test fun batchRetainsExistingStateAndOrderAppendsNewReferencesAndRemovesOnlyTheTarget() {
        val changed = config.associateScript("a", setOf("one", "two"))
        assertEquals(config.copy(profiles = listOf(
            config.profiles[0],
            config.profiles[1].copy(scripts = listOf(ProfileScript("b", false), ProfileScript("a"))),
            config.profiles[2].copy(scripts = listOf(ProfileScript("c")))
        )), changed)
        assertEquals(changed, ConfigCodec.decode(ConfigCodec.encode(changed)))
    }

    @Test fun selectingNoProfilesOnlyRemovesThisScriptsReferences() {
        val changed = config.associateScript("a", emptySet())
        assertEquals(config.scriptLibrary, changed.scriptLibrary)
        assertEquals(config.profiles.map { it.copy(scripts = it.scripts.filterNot { ref -> ref.scriptId == "a" }) }, changed.profiles)
        assertEquals(config.defaultProfileId, changed.defaultProfileId)
    }

    @Test fun reapplyingCurrentAssociationsDoesNotMoveOrEnableRetainedReferences() {
        assertEquals(config, config.associateScript("a", setOf("one", "three")))
    }

    @Test fun aFullProfileRejectsTheWholeBatchWithoutPartiallyChangingOtherProfiles() {
        val scripts = (0 until 16).map { SharedScript("full-$it", "Full $it", "https://scripts.example/$it.js") }
        val full = config.copy(scriptLibrary = library + scripts, profiles = config.profiles +
            Profile("full", "已满", "https://full.example", scripts.map { ProfileScript(it.id) }))
        val before = ConfigCodec.encode(full)
        assertThrows(IllegalArgumentException::class.java) { full.associateScript("a", setOf("two", "full")) }
        assertEquals(before, ConfigCodec.encode(full))
        // An already-associated script remains selectable at the limit.
        val retained = full.copy(defaultProfileId = "full", profiles = listOf(full.profiles.last().copy(scripts = scripts.take(15).map { ProfileScript(it.id) } + ProfileScript("a", false))))
        assertEquals(retained, retained.associateScript("a", setOf("full")))
    }

    @Test fun missingScriptsAndProfilesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { config.associateScript("missing", setOf("one")) }
        assertThrows(IllegalArgumentException::class.java) { config.associateScript("a", setOf("missing")) }
    }
}
