package dev.pocketagent.free

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackendAdvisorTest {
    private val pixel = DeviceProfile(totalRamGb = 16, freeStorageGb = 100)

    private fun prefs(
        privacy: PrivacyPreference = PrivacyPreference.PROVIDER_OK,
        budget: Budget = Budget.FREE,
        offline: Boolean = false,
        priority: Priority = Priority.BALANCED,
        server: Boolean = false,
        serverGb: Int? = null,
        osiOnly: Boolean = false,
    ) = Preferences(privacy, budget, offline, priority, server, serverGb, osiOnly)

    private fun eligibleBackends(p: Preferences, device: DeviceProfile = pixel) =
        BackendAdvisor.rank(p, device).filter { it.eligible }.map { it.backend }.toSet()

    @Test
    fun catalogKeysAreUnique() = assertEquals(ModelCatalog.all.size, ModelCatalog.all.map { it.key }.toSet().size)

    @Test
    fun everyCatalogModelAppearsInTheRanking() {
        val ranked = BackendAdvisor.rank(prefs(), pixel).map { it.model.key }.toSet()
        assertEquals(ModelCatalog.all.map { it.key }.toSet(), ranked)
    }

    @Test
    fun offlineAllowsOnlyOnDevice() =
        assertEquals(setOf(Backend.ON_DEVICE), eligibleBackends(prefs(offline = true, budget = Budget.CHEAP, server = true, serverGb = 2000)))

    @Test
    fun phoneOnlyPrivacyAllowsOnlyOnDevice() =
        assertEquals(setOf(Backend.ON_DEVICE), eligibleBackends(prefs(privacy = PrivacyPreference.PHONE_ONLY, budget = Budget.CHEAP, server = true)))

    @Test
    fun myDevicesExcludesCloudProviders() =
        assertEquals(
            setOf(Backend.ON_DEVICE, Backend.OWN_SERVER),
            eligibleBackends(prefs(privacy = PrivacyPreference.MY_DEVICES, budget = Budget.CHEAP, server = true)),
        )

    @Test
    fun freeBudgetExcludesDeepSeekApi() = assertFalse(Backend.DEEPSEEK in eligibleBackends(prefs(budget = Budget.FREE)))

    @Test
    fun ownServerNeedsAServer() = assertFalse(Backend.OWN_SERVER in eligibleBackends(prefs(server = false)))

    @Test
    fun serverMemoryLimitsWhichModelsFit() {
        val eligible = BackendAdvisor.rank(prefs(privacy = PrivacyPreference.MY_DEVICES, server = true, serverGb = 32), pixel)
            .filter { it.eligible && it.backend == Backend.OWN_SERVER }.map { it.model.key }.toSet()
        assertTrue("qwen3.8-27b" in eligible)
        assertFalse("glm-5.3-flash" in eligible)
        assertFalse("kimi-k3" in eligible)
    }

    @Test
    fun bigServerWithQualityPriorityPicksAFrontierClassModel() {
        val best = BackendAdvisor.best(
            prefs(privacy = PrivacyPreference.MY_DEVICES, priority = Priority.QUALITY, server = true, serverGb = 256), pixel,
        )
        assertNotNull(best)
        assertEquals(Backend.OWN_SERVER, best!!.backend)
        assertEquals("glm-5.3-flash", best.model.key)
    }

    @Test
    fun osiOnlyExcludesConditionalLicenses() {
        val keys = BackendAdvisor.rank(prefs(server = true, serverGb = 4000, osiOnly = true), pixel)
            .filter { it.eligible }.map { it.model.key }.toSet()
        assertFalse("kimi-k3" in keys)
        assertFalse("minimax-m3" in keys)
        assertTrue("deepseek-v4-pro" in keys)
    }

    @Test
    fun phoneQualityPriorityPicksTheStrongestLocalToolCaller() {
        val best = BackendAdvisor.best(prefs(privacy = PrivacyPreference.PHONE_ONLY, priority = Priority.QUALITY), pixel)
        assertEquals("qwen3.5-9b", best!!.model.key)
    }

    @Test
    fun phoneSpeedPriorityPicksASmallFastModel() {
        val best = BackendAdvisor.best(prefs(privacy = PrivacyPreference.PHONE_ONLY, priority = Priority.SPEED), pixel)
        assertTrue(best!!.model.speedScore >= 60)
        assertEquals(SizeClass.PHONE, best.model.sizeClass)
    }

    @Test
    fun lowStorageBlocksBigOnDeviceModelsOnly() {
        val tight = DeviceProfile(totalRamGb = 16, freeStorageGb = 5)
        val onDevice = BackendAdvisor.rank(prefs(privacy = PrivacyPreference.PHONE_ONLY), tight).filter { it.backend == Backend.ON_DEVICE }
        assertFalse(onDevice.first { it.model.key == "gemma-4-12b" }.eligible)
        assertTrue(onDevice.first { it.model.key == "qwen3.5-4b" }.eligible)
    }

    @Test
    fun smallPhoneCantRunTwelveB() {
        val small = DeviceProfile(totalRamGb = 8, freeStorageGb = 100)
        val gemma12 = BackendAdvisor.rank(prefs(), small).first { it.backend == Backend.ON_DEVICE && it.model.key == "gemma-4-12b" }
        assertFalse(gemma12.eligible)
        assertTrue(gemma12.reasons.single().contains("RAM"))
    }

    @Test
    fun cheapCloudQualityRecommendsDeepSeek() {
        val best = BackendAdvisor.best(prefs(budget = Budget.CHEAP, priority = Priority.QUALITY), pixel)
        assertEquals(Backend.DEEPSEEK, best!!.backend)
    }

    @Test
    fun geminiOptionsWarnAboutPersonalData() {
        val gemini = BackendAdvisor.rank(prefs(), pixel).filter { it.backend == Backend.GEMINI_FREE }
        assertTrue(gemini.isNotEmpty())
        assertTrue(gemini.all { rec -> rec.caveats.any { it.contains("SMS") } })
    }

    @Test
    fun deepSeekApiOffersOnlyModelsItServes() {
        val keys = BackendAdvisor.rank(prefs(budget = Budget.CHEAP), pixel).filter { it.backend == Backend.DEEPSEEK }.map { it.model.key }.toSet()
        assertEquals(setOf("deepseek-v4.1-flash", "deepseek-v4-pro"), keys)
    }

    @Test
    fun geminiFreeCannotUsePersonalDataTools() {
        val blocked = BackendPolicy.blockedToolGroups(Backend.GEMINI_FREE)
        assertTrue(dev.pocketagent.agent.ToolGroup.PERSONAL in blocked)
        assertTrue(dev.pocketagent.agent.ToolGroup.SCREEN in blocked)
        assertTrue(dev.pocketagent.agent.ToolGroup.MEMORY in blocked)
        assertTrue(BackendPolicy.blockedToolGroups(Backend.ON_DEVICE).isEmpty())
    }

    @Test
    fun impossiblePreferencesYieldNoRecommendation() {
        val none = DeviceProfile(totalRamGb = 2, freeStorageGb = 1)
        assertNull(BackendAdvisor.best(prefs(privacy = PrivacyPreference.PHONE_ONLY), none))
    }
}
