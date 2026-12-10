package app.qitou.bridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VehicleDisplayProfileStoreTest {
    @Test
    fun wrongModelDoesNotPoisonReportsOrRequestsAfterSwitchAndReconnect() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val vehicle = MotoVehicle.manual("regression-${UUID.randomUUID()}", "")
        val generic = VehicleDisplayScope(InstrumentSelection.GENERIC_PXC, vehicle)
        val wrong = generic.copy(selection = InstrumentSelection.NINEBOT_SEVEN)
        val otherVehicle = generic.copy(vehicle = MotoVehicle.manual("regression-${UUID.randomUUID()}", ""))
        val store = VehicleDisplayProfileStore

        try {
            assertEquals("1024×600", store.load(context, wrong).sourceRequest.label)
            store.save(
                context,
                VehicleDisplayProfile(sourceWidth = 800, sourceHeight = 480, sourceFollowsReported = false),
                wrong,
            )
            store.recordReportedCanvas(context, wrong, 1024, 600)
            assertNull(store.loadReportedCanvas(context, generic))
            assertEquals("1280×480", store.load(context, generic).sourceRequest.label)

            assertEquals(CarlifeSourceResolution(592, 720),
                store.recordReportedCanvas(context, generic, 592, 720))
            assertEquals("592×720", store.load(context, generic.copy()).sourceRequest.label)
            assertEquals("800×480", store.load(context, wrong).sourceRequest.label)
            assertNull(store.loadReportedCanvas(context, otherVehicle))
            assertEquals("1280×480", store.load(context, otherVehicle).sourceRequest.label)
        } finally {
            val prefs = context.getSharedPreferences("qitou_display_profiles", Context.MODE_PRIVATE)
            val editor = prefs.edit()
            prefs.all.keys.filter { key ->
                listOf(generic, wrong, otherVehicle).any { key.startsWith("${it.key}_") }
            }.forEach(editor::remove)
            editor.commit()
        }
    }
}
