package app.qitou.bridge

import android.content.Context
import android.content.SharedPreferences

enum class DisplayScaleMode(
    val storageValue: String,
    val label: String,
) {
    FIT("fit", "完整显示"),
    FILL("fill", "铺满裁切"),
    STRETCH("stretch", "拉伸铺满");

    fun screenFit(): ScreenFit = when (this) {
        FIT -> ScreenFit.FIT
        FILL -> ScreenFit.FILL
        STRETCH -> ScreenFit.STRETCH
    }

    companion object {
        fun fromStorage(value: String?): DisplayScaleMode =
            entries.firstOrNull { it.storageValue == value } ?: FIT
    }
}

data class CanvasInsets(
    val top: Int = 0,
    val bottom: Int = 0,
    val left: Int = 0,
    val right: Int = 0,
) {
    val isEmpty: Boolean get() = top == 0 && bottom == 0 && left == 0 && right == 0

    fun summary(): String =
        if (isEmpty) "无" else "上$top 下$bottom 左$left 右$right"
}

data class CarlifeSourceResolution(
    val width: Int,
    val height: Int,
) {
    val label: String get() = "${width}×$height"
}

object CarlifeSourceResolutions {
    val presets = listOf(
        CarlifeSourceResolution(848, 480),
        CarlifeSourceResolution(1024, 480),
        CarlifeSourceResolution(1280, 480),
        CarlifeSourceResolution(1280, 720),
        CarlifeSourceResolution(1920, 720),
        CarlifeSourceResolution(1920, 1080),
    )
    val default = presets.first { it.width == 1280 && it.height == 480 }

    fun normalize(width: Int, height: Int): CarlifeSourceResolution {
        if (width !in 240..1920 || height !in 240..1080) return default
        return CarlifeSourceResolution(
            width = width and -2,
            height = if (height % 2 == 0) height else height + 1,
        )
    }
}

object LocalCarLifeDisplay {
    private const val MAX_SIDE = 4096

    fun sourceForScreen(width: Int, height: Int): CarlifeSourceResolution {
        val landscapeWidth = maxOf(width, height).coerceIn(240, MAX_SIDE)
        val landscapeHeight = minOf(width, height).coerceIn(240, MAX_SIDE)
        return CarlifeSourceResolution(
            width = landscapeWidth and -2,
            height = if (landscapeHeight % 2 == 0) landscapeHeight else landscapeHeight + 1,
        )
    }
}

data class VehicleDisplayProfile(
    val mode: DisplayScaleMode = DisplayScaleMode.FIT,
    val insets: CanvasInsets = CanvasInsets(),
    val customWidth: Int = 0,
    val customHeight: Int = 0,
    val sourceWidth: Int = CarlifeSourceResolutions.default.width,
    val sourceHeight: Int = CarlifeSourceResolutions.default.height,
    val sourceFollowsReported: Boolean = true,
) {
    val outputWidth: Int get() = customWidth.coerceIn(240, 1920) and -2
    val outputHeight: Int
        get() = customHeight.coerceIn(240, 1080).let { if (it % 2 == 0) it else it + 1 }
    val usesCustomOutput: Boolean get() = customWidth > 0 && customHeight > 0
    val sourceRequest: CarlifeSourceResolution
        get() = CarlifeSourceResolutions.normalize(sourceWidth, sourceHeight)

    fun resolveOutput(reportedWidth: Int, reportedHeight: Int): Pair<Int, Int> =
        if (usesCustomOutput) outputWidth to outputHeight else reportedWidth to reportedHeight

    fun summary(): String = buildString {
        append(mode.label)
        append(" · 源 ${sourceRequest.label}")
        if (usesCustomOutput) append(" · 输出 ${outputWidth}×${outputHeight}")
        append(" · 安全区 ${insets.summary()}")
    }
}

data class VehicleDisplayScope(
    val selection: InstrumentSelection,
    val vehicle: MotoVehicle?,
) {
    private val mac = vehicle?.mac?.takeIf(String::isNotBlank)
    private val serial = vehicle?.sn?.takeIf(String::isNotBlank)
    private val p2pAddress = P2pPeerIdentity.address(vehicle?.p2pAddress)
    private val ssid = vehicle?.ssid
    internal val legacyKey: String get() = mac ?: serial ?: ssid ?: "__local__"
    internal val key: String get() {
        val identity = when {
            p2pAddress != null -> "p2p:$p2pAddress"
            mac != null -> "mac:$mac"
            serial != null -> "sn:$serial"
            ssid != null -> "wifi:$ssid"
            else -> "local"
        }
        return "v2_${selection.storageValue}_$identity"
    }

    internal val modelSourceDefault: CarlifeSourceResolution?
        get() = if (selection == InstrumentSelection.GENERIC_PXC) null else
            InstrumentProjectionProfiles.forSelection(selection).let {
                CarlifeSourceResolutions.normalize(it.width, it.height)
            }

    internal fun defaultSource(reported: Pair<Int, Int>?): CarlifeSourceResolution =
        modelSourceDefault ?: reported?.let { CarlifeSourceResolutions.normalize(it.first, it.second) }
        ?: CarlifeSourceResolutions.default

    internal fun resolveSource(profile: VehicleDisplayProfile, reported: Pair<Int, Int>?): VehicleDisplayProfile {
        if (!profile.sourceFollowsReported) return profile
        val source = defaultSource(reported)
        return profile.copy(sourceWidth = source.width, sourceHeight = source.height)
    }

    internal fun migrateLegacy(
        profile: VehicleDisplayProfile,
        reported: Pair<Int, Int>?,
        legacyFixedSelection: InstrumentSelection?,
        originalSelection: InstrumentSelection?,
    ): LegacyDisplaySettings? {
        // A legacy SSID alone cannot prove that its settings belong to this newly identified peer.
        if (p2pAddress != null) return null
        val preset = InstrumentSelection.entries.firstOrNull {
            copy(selection = it).modelSourceDefault == profile.sourceRequest
        }
        val followsValidReport = profile.sourceFollowsReported && reported != null &&
            profile.sourceRequest == CarlifeSourceResolutions.normalize(reported.first, reported.second)
        val knownKove = vehicle?.connectionMode == VehicleConnectionMode.BLE_PROVISIONED &&
            vehicle.modelId == "21318"
        val owner = when {
            knownKove -> InstrumentSelection.KOVE_450RR_EC
            followsValidReport || reported != null -> InstrumentSelection.GENERIC_PXC
            !profile.sourceFollowsReported && preset == legacyFixedSelection && preset != null -> preset
            // Custom source dimensions don't identify an instrument. Migrate to the original
            // fixed selection only when it agrees with the old initialization marker.
            originalSelection != null && legacyFixedSelection == originalSelection -> originalSelection
            else -> InstrumentSelection.GENERIC_PXC
        }
        if (owner != selection) return null
        val previouslyWrittenPreset = !profile.sourceFollowsReported &&
            legacyFixedSelection != null && preset != null &&
            (selection == InstrumentSelection.GENERIC_PXC || preset == selection)
        val reusableReport = reported?.takeIf {
            knownKove || followsValidReport || legacyFixedSelection == null
        }
        return LegacyDisplaySettings(
            profile = if (previouslyWrittenPreset) profile.copy(sourceFollowsReported = true) else profile,
            reported = reusableReport,
        )
    }
}

internal data class LegacyDisplaySettings(val profile: VehicleDisplayProfile, val reported: Pair<Int, Int>?)

object VehicleDisplayProfileStore {
    private const val PREFS = "qitou_display_profiles"
    private const val LEGACY_SELECTION = "v2_legacy_original_selection"
    private const val LEGACY_VEHICLE = "v2_legacy_original_vehicle"

    fun scope(context: Context): VehicleDisplayScope =
        VehicleDisplayScope(InstrumentSelectionStore.load(context), MotoVehiclePrefs.load(context))

    fun load(context: Context, scope: VehicleDisplayScope = scope(context)): VehicleDisplayProfile {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = scope.key
        val legacy = legacySettings(context, prefs, scope)
        val profile = if (prefs.contains("${key}_mode")) readProfile(prefs, key)
            else legacy?.profile ?: VehicleDisplayProfile()
        return scope.resolveSource(profile, readReportedCanvas(prefs, key) ?: legacy?.reported)
    }

    /** Capture the old active vehicle/selection before a user switches away on this build. */
    @Synchronized
    internal fun captureLegacySelection(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(LEGACY_SELECTION)) return
        prefs.edit()
            .putString(LEGACY_SELECTION, InstrumentSelectionStore.load(context).storageValue)
            .putString(LEGACY_VEHICLE, MotoVehiclePrefs.legacyDisplayIdentity(context))
            .apply()
    }

    private fun legacySettings(context: Context, prefs: SharedPreferences, scope: VehicleDisplayScope): LegacyDisplaySettings? {
        val key = scope.legacyKey
        if (!prefs.contains("${key}_mode") && !prefs.contains("${key}_reported_width")) return null
        captureLegacySelection(context)
        val originalSelection = prefs.getString(LEGACY_SELECTION, null)
            ?.takeIf { prefs.getString(LEGACY_VEHICLE, null) == key }
            ?.let(InstrumentSelection::fromStorage)
        return scope.migrateLegacy(
            readProfile(prefs, key),
            readReportedCanvas(prefs, key),
            InstrumentSelectionStore.legacySourcePreset(context),
            originalSelection,
        )
    }

    private fun readProfile(prefs: SharedPreferences, key: String): VehicleDisplayProfile {
        return VehicleDisplayProfile(
            mode = DisplayScaleMode.fromStorage(
                prefs.getString("${key}_mode", null),
            ),
            insets = CanvasInsets(
                top = prefs.getInt("${key}_top", 0).coerceAtLeast(0),
                bottom = prefs.getInt("${key}_bottom", 0).coerceAtLeast(0),
                left = prefs.getInt("${key}_left", 0).coerceAtLeast(0),
                right = prefs.getInt("${key}_right", 0).coerceAtLeast(0),
            ),
            customWidth = prefs.getInt("${key}_output_width", 0).coerceAtLeast(0),
            customHeight = prefs.getInt("${key}_output_height", 0).coerceAtLeast(0),
            sourceWidth = prefs.getInt(
                "${key}_source_width",
                CarlifeSourceResolutions.default.width,
            ),
            sourceHeight = prefs.getInt(
                "${key}_source_height",
                CarlifeSourceResolutions.default.height,
            ),
            sourceFollowsReported = prefs.getBoolean("${key}_source_follow_reported", true),
        )
    }

    fun save(
        context: Context,
        profile: VehicleDisplayProfile,
        scope: VehicleDisplayScope = scope(context),
    ) {
        val key = scope.key
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("${key}_mode", profile.mode.storageValue)
            .putInt("${key}_top", profile.insets.top.coerceAtLeast(0))
            .putInt("${key}_bottom", profile.insets.bottom.coerceAtLeast(0))
            .putInt("${key}_left", profile.insets.left.coerceAtLeast(0))
            .putInt("${key}_right", profile.insets.right.coerceAtLeast(0))
            .putInt("${key}_output_width", profile.customWidth.coerceAtLeast(0))
            .putInt("${key}_output_height", profile.customHeight.coerceAtLeast(0))
            .putInt("${key}_source_width", profile.sourceRequest.width)
            .putInt("${key}_source_height", profile.sourceRequest.height)
            .putBoolean("${key}_source_follow_reported", profile.sourceFollowsReported)
            .apply()
    }

    fun loadReportedCanvas(context: Context, scope: VehicleDisplayScope = scope(context)): Pair<Int, Int>? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return readReportedCanvas(prefs, scope.key) ?: legacySettings(context, prefs, scope)?.reported
    }

    private fun readReportedCanvas(prefs: SharedPreferences, key: String): Pair<Int, Int>? {
        val width = prefs.getInt("${key}_reported_width", 0)
        val height = prefs.getInt("${key}_reported_height", 0)
        return (width to height).takeIf {
            width in 240..1920 && height in 240..1080
        }
    }

    fun recordReportedCanvas(
        context: Context,
        scope: VehicleDisplayScope,
        width: Int,
        height: Int,
    ): CarlifeSourceResolution? {
        if (width !in 240..1920 || height !in 240..1080) return null
        val previous = load(context, scope)
        val key = scope.key
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt("${key}_reported_width", width)
            .putInt("${key}_reported_height", height)
            .apply()
        return scope.resolveSource(previous, width to height).sourceRequest
            .takeIf { it != previous.sourceRequest }
    }
}
