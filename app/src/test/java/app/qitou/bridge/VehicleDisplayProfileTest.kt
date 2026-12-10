package app.qitou.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleDisplayProfileTest {
    @Test
    fun defaultsToReportedOutputSize() {
        val profile = VehicleDisplayProfile()

        assertEquals(800 to 386, profile.resolveOutput(800, 386))
        assertFalse(profile.usesCustomOutput)
        assertTrue(profile.sourceFollowsReported)
    }

    @Test
    fun preservesManualCarLifeSourceOverride() {
        val profile = VehicleDisplayProfile(
            sourceWidth = 1280,
            sourceHeight = 720,
            sourceFollowsReported = false,
        )

        assertFalse(profile.copy(mode = DisplayScaleMode.STRETCH).sourceFollowsReported)
        assertEquals("1280×720", profile.sourceRequest.label)
    }

    @Test
    fun resolvesAndAlignsCustomOutputSize() {
        val profile = VehicleDisplayProfile(customWidth = 1001, customHeight = 515)

        assertEquals(1000 to 516, profile.resolveOutput(800, 386))
        assertTrue(profile.usesCustomOutput)
    }

    @Test
    fun ignoresIncompleteCustomOutput() {
        val profile = VehicleDisplayProfile(customWidth = 1024, customHeight = 0)

        assertEquals(1280 to 720, profile.resolveOutput(1280, 720))
    }

    @Test
    fun preservesCustomSourceRequestAndAlignsOddDimensions() {
        val valid = VehicleDisplayProfile(sourceWidth = 1024, sourceHeight = 480)
        val custom = VehicleDisplayProfile(sourceWidth = 800, sourceHeight = 386)
        val odd = VehicleDisplayProfile(sourceWidth = 1001, sourceHeight = 515)

        assertEquals("1024×480", valid.sourceRequest.label)
        assertEquals("800×386", custom.sourceRequest.label)
        assertEquals("1000×516", odd.sourceRequest.label)
    }

    @Test
    fun fallsBackForUnsupportedSourceRequestBounds() {
        val invalid = VehicleDisplayProfile(sourceWidth = 100, sourceHeight = 500)

        assertEquals("1280×480", invalid.sourceRequest.label)
    }

    @Test
    fun localCarLifeUsesLandscapePhoneScreenResolution() {
        assertEquals("3168×1440", LocalCarLifeDisplay.sourceForScreen(1440, 3168).label)
        assertEquals("2400×1080", LocalCarLifeDisplay.sourceForScreen(1080, 2400).label)
    }

    @Test
    fun legacyModelPresetDoesNotPinGenericPxcToTheWrongSource() {
        val scope = VehicleDisplayScope(InstrumentSelection.GENERIC_PXC, MotoVehicle.manual("bike", ""))
        val polluted = VehicleDisplayProfile(
            mode = DisplayScaleMode.FILL,
            sourceWidth = 1024,
            sourceHeight = 600,
            sourceFollowsReported = false,
        )

        val recovered = checkNotNull(scope.migrateLegacy(
            polluted, 640 to 352, InstrumentSelection.NINEBOT_SEVEN, InstrumentSelection.GENERIC_PXC,
        ))
        assertTrue(recovered.profile.sourceFollowsReported)
        assertEquals(DisplayScaleMode.FILL, recovered.profile.mode)
        assertNull(recovered.reported)
        assertEquals("1280×480", scope.resolveSource(recovered.profile, recovered.reported).sourceRequest.label)
        assertEquals("592×720", scope.resolveSource(recovered.profile, 592 to 720).sourceRequest.label)
        val explicit = checkNotNull(scope.migrateLegacy(polluted, null, null, null))
        assertEquals("1024×600", explicit.profile.sourceRequest.label)
        assertFalse(explicit.profile.sourceFollowsReported)
    }

    @Test
    fun automaticDefaultsAndManualOverridesAreScopedToTheSelectedModel() {
        val scope = VehicleDisplayScope(InstrumentSelection.NINEBOT_SEVEN, null)
        val profile = VehicleDisplayProfile()
        assertEquals("1024×600", scope.resolveSource(profile, null).sourceRequest.label)
        assertEquals("848×480", scope.copy(selection = InstrumentSelection.NINEBOT_FIVE)
            .resolveSource(profile, null).sourceRequest.label)
        assertEquals("1280×640", scope.copy(selection = InstrumentSelection.KOVE_450RR_EC)
            .resolveSource(profile, 640 to 352).sourceRequest.label)
        val manual = profile.copy(sourceWidth = 800, sourceHeight = 480, sourceFollowsReported = false)
        assertEquals("800×480", scope.resolveSource(manual, 848 to 480).sourceRequest.label)
    }

    @Test
    fun sameNamedWifiDirectPeersHaveSeparateProfilesWhenAddressesAreAvailable() {
        val first = checkNotNull(MotoVehicle.wifiDirect("DIRECT-bike", "Bike", "12:34:56:78:9A:BC"))
        val other = checkNotNull(MotoVehicle.wifiDirect("DIRECT-bike", "Bike", "56:34:12:78:9A:BC"))
        val scope = VehicleDisplayScope(InstrumentSelection.GENERIC_PXC, first)
        assertNotEquals(scope.key, scope.copy(vehicle = other).key)
        assertEquals(VehicleConnectionMode.WIFI_AP, other.connectionMode)
        assertNull(MotoVehicle.wifiDirect("", "DIRECT-bike", "02:00:00:00:00:00")?.p2pAddress)
        assertNull(first.mac)
    }

    @Test
    fun knownAddressRejectsAnExistingSameNamedGroupAndAHiddenOwner() {
        val chosen = "12:34:56:78:9a:bc"
        assertFalse(P2pPeerIdentity.matches(chosen, "aa:bb:cc:dd:ee:ff", nameMatches = true))
        assertFalse(P2pPeerIdentity.matches(chosen, "02:00:00:00:00:00", nameMatches = true))
        assertTrue(P2pPeerIdentity.matches(chosen, chosen.uppercase(), nameMatches = false))
        assertTrue(P2pPeerIdentity.matches(null, chosen, nameMatches = true))
        assertFalse(P2pPeerIdentity.matches(null, chosen, nameMatches = false))
    }

    @Test
    fun migrationKeepsConfirmedPxcReportForTheFirstConnectionAfterUpgrade() {
        val scope = VehicleDisplayScope(InstrumentSelection.GENERIC_PXC, null)
        val profile = VehicleDisplayProfile(sourceWidth = 592, sourceHeight = 720)
        val migrated = checkNotNull(scope.migrateLegacy(
            profile, 592 to 720, InstrumentSelection.NINEBOT_SEVEN, InstrumentSelection.GENERIC_PXC,
        ))
        assertEquals(592 to 720, migrated.reported)
        assertEquals("592×720", scope.resolveSource(migrated.profile, migrated.reported).sourceRequest.label)
        assertNull(scope.copy(selection = InstrumentSelection.NINEBOT_SEVEN).migrateLegacy(
            profile, 592 to 720, InstrumentSelection.NINEBOT_SEVEN, InstrumentSelection.GENERIC_PXC,
        ))
    }

    @Test
    fun knownKoveAndPreviouslySelectedNinebotRetainTheirOwnManualSettings() {
        val manual = VehicleDisplayProfile(
            mode = DisplayScaleMode.FILL,
            insets = CanvasInsets(bottom = 24),
            sourceWidth = 800, sourceHeight = 480, sourceFollowsReported = false,
        )
        val kove = VehicleDisplayScope(InstrumentSelection.KOVE_450RR_EC, MotoVehicle(
            ssid = "kove", password = "", mac = null, modelId = "21318",
            connectionMode = VehicleConnectionMode.BLE_PROVISIONED,
        ))
        assertEquals(manual, kove.migrateLegacy(manual, 640 to 352, null, null)?.profile)
        val ninebot = VehicleDisplayScope(InstrumentSelection.NINEBOT_SEVEN, null)
        assertEquals(manual, ninebot.migrateLegacy(manual, null, ninebot.selection, ninebot.selection)?.profile)
        assertNull(ninebot.copy(selection = InstrumentSelection.NINEBOT_FIVE)
            .migrateLegacy(manual, null, ninebot.selection, ninebot.selection))
    }
}
