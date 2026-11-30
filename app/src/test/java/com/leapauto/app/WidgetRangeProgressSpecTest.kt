package com.leapauto.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class WidgetRangeProgressSpecTest {

    @Test
    fun `widget range bars use three dp height and confirmed action row spacing`() {
        val workingDirectory = requireNotNull(System.getProperty("user.dir"))
        val projectDir = generateSequence(File(workingDirectory)) { it.parentFile ?: return@generateSequence null }
            .first { File(it, "app").isDirectory }
        val layout = File(projectDir, "app/src/main/res/layout/widget_layout.xml").readText()
        val layoutDocument = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(projectDir, "app/src/main/res/layout/widget_layout.xml"))
        val rows = layoutDocument.getElementsByTagName("LinearLayout")
        val actionRow = (0 until rows.length).map { rows.item(it) as org.w3c.dom.Element }
            .single { it.getAttribute("android:id") == "@+id/widgetActionRow" }
        val drawable = File(projectDir, "app/src/main/res/drawable/widget_charge_progress.xml").readText()
        val pureGoodDrawable = File(projectDir, "app/src/main/res/drawable/widget_pure_range_progress.xml").readText()
        val pureWarningDrawable = File(projectDir, "app/src/main/res/drawable/widget_pure_range_warning_progress.xml").readText()
        val pureCriticalDrawable = File(projectDir, "app/src/main/res/drawable/widget_pure_range_critical_progress.xml").readText()

        assertTrue(layout.contains("android:id=\"@+id/progressWCharge\""))
        assertTrue(layout.contains("android:id=\"@+id/progressWChargeWarning\""))
        assertTrue(layout.contains("android:id=\"@+id/progressWChargeCritical\""))
        assertTrue(layout.contains("android:id=\"@+id/widgetHybridRange\""))
        assertTrue(layout.contains("android:id=\"@+id/imgWElectricRangeIcon\""))
        assertTrue(layout.contains("android:id=\"@+id/imgWFuelRangeIcon\""))
        assertTrue(layout.contains("android:src=\"@drawable/ic_hybrid_electric\""))
        assertTrue(layout.contains("android:src=\"@drawable/ic_hybrid_fuel\""))
        assertTrue(layout.split("android:layout_width=\"16dp\"").size - 1 >= 2)
        assertTrue(layout.split("android:layout_height=\"16dp\"").size - 1 >= 2)
        assertTrue(layout.contains("android:id=\"@+id/progressWElectric\""))
        assertTrue(layout.contains("android:id=\"@+id/progressWFuel\""))
        assertTrue(layout.contains("android:layout_height=\"4.5dp\""))
        assertTrue(layout.split("android:layout_height=\"3dp\"").size - 1 == 2)
        assertTrue(!layout.contains("android:layout_height=\"2dp\""))
        assertTrue(!layout.contains("android:layout_height=\"4dp\""))
        assertTrue(layout.contains("android:paddingTop=\"4dp\""))
        assertTrue(layout.contains("android:paddingBottom=\"4dp\""))
        assertEquals("42dp", actionRow.getAttribute("android:layout_height"))
        assertEquals("0dp", actionRow.getAttribute("android:layout_marginTop"))
        assertEquals("1dp", actionRow.getAttribute("android:layout_marginBottom"))
        assertTrue(layout.contains("android:id=\"@+id/widgetStatusContainer\""))
        assertTrue(layout.contains("android:id=\"@+id/imgWChargingStatus\""))
        assertTrue(layout.contains("android:src=\"@drawable/ic_widget_charging_bolt\""))
        assertTrue(layout.contains("android:id=\"@+id/slotW1\""))
        assertTrue(layout.contains("android:id=\"@+id/slotW2\""))
        assertTrue(layout.contains("android:id=\"@+id/slotW3\""))
        assertTrue(layout.contains("android:id=\"@+id/slotW4\""))
        assertTrue(layout.contains("android:id=\"@+id/slotW5\""))
        assertTrue(layout.split("android:padding=\"0dp\"").size - 1 >= 5)
        assertTrue(drawable.split("android:radius=\"2dp\"").size - 1 == 2)
        assertTrue(drawable.contains("@color/widget_range_track"))
        assertTrue(drawable.contains("@color/energy_green"))
        assertTrue(!pureGoodDrawable.contains("<level-list"))
        assertTrue(pureGoodDrawable.contains("@color/widget_range_good"))
        assertTrue(pureWarningDrawable.contains("@color/widget_range_warning"))
        assertTrue(pureCriticalDrawable.contains("@color/widget_range_critical"))
        assertTrue(pureGoodDrawable.contains("@color/widget_range_track"))
        assertTrue(pureWarningDrawable.contains("@color/widget_range_track"))
        assertTrue(pureCriticalDrawable.contains("@color/widget_range_track"))
    }

    @Test
    fun `4x2 status line uses compact translucent microcrystal pill with light and dark drawables`() {
        val workingDirectory = requireNotNull(System.getProperty("user.dir"))
        val projectDir = generateSequence(File(workingDirectory)) { it.parentFile ?: return@generateSequence null }
            .first { File(it, "app").isDirectory }
        val layoutDocument = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(projectDir, "app/src/main/res/layout/widget_layout.xml"))
        val rows = layoutDocument.getElementsByTagName("LinearLayout")
        val statusContainer = (0 until rows.length).map { rows.item(it) as org.w3c.dom.Element }
            .single { it.getAttribute("android:id") == "@+id/widgetStatusContainer" }
        val textViews = layoutDocument.getElementsByTagName("TextView")
        val statusText = (0 until textViews.length).map { textViews.item(it) as org.w3c.dom.Element }
            .single { it.getAttribute("android:id") == "@+id/txtWGeneralStatus" }

        assertEquals("wrap_content", statusContainer.getAttribute("android:layout_height"))
        assertEquals("4dp", statusContainer.getAttribute("android:paddingStart"))
        assertEquals("4dp", statusContainer.getAttribute("android:paddingEnd"))
        assertEquals("1.5dp", statusContainer.getAttribute("android:paddingTop"))
        assertEquals("1.5dp", statusContainer.getAttribute("android:paddingBottom"))
        assertEquals("@drawable/widget_status_pill_dark", statusContainer.getAttribute("android:background"))
        assertEquals("11sp", statusText.getAttribute("android:textSize"))
        assertEquals("end", statusText.getAttribute("android:ellipsize"))

        val allPillFiles = listOf(
            "widget_status_pill_light.xml",
            "widget_status_pill_dark.xml",
            "widget_status_pill_75_light.xml",
            "widget_status_pill_75_dark.xml",
            "widget_status_pill_50_light.xml",
            "widget_status_pill_50_dark.xml",
            "widget_status_pill_25_light.xml",
            "widget_status_pill_25_dark.xml",
            "widget_status_pill_snow.xml",
            "widget_status_pill_stone.xml",
            "widget_status_pill_sky.xml"
        )
        for (fileName in allPillFiles) {
            val pill = File(projectDir, "app/src/main/res/drawable/$fileName").readText()
            assertTrue("$fileName must have 999dp pill corners", pill.contains("android:radius=\"999dp\""))
            assertTrue("$fileName must have 0.5dp crystal border", pill.contains("android:width=\"0.5dp\""))
            assertTrue("$fileName must embed 4dp left padding", pill.contains("android:left=\"4dp\""))
            assertTrue("$fileName must embed 4dp right padding", pill.contains("android:right=\"4dp\""))
            assertTrue("$fileName must embed 1.5dp top padding", pill.contains("android:top=\"1.5dp\""))
            assertTrue("$fileName must embed 1.5dp bottom padding", pill.contains("android:bottom=\"1.5dp\""))
        }

        // Theme-specific real-scene backgrounds pick matching temperature/alpha pills
        assertEquals(
            R.drawable.widget_status_pill_snow,
            ControlWidget.widgetStatusPillBackgroundResource(
                darkTheme = false,
                effectiveThemeId = "7",
                hasThemeBackground = true
            )
        )
        assertEquals(
            R.drawable.widget_status_pill_stone,
            ControlWidget.widgetStatusPillBackgroundResource(
                darkTheme = false,
                effectiveThemeId = "5",
                hasThemeBackground = true
            )
        )
        assertEquals(
            R.drawable.widget_status_pill_sky,
            ControlWidget.widgetStatusPillBackgroundResource(
                darkTheme = false,
                effectiveThemeId = "8",
                hasThemeBackground = true
            )
        )
        assertEquals(
            R.drawable.widget_status_pill_dark,
            ControlWidget.widgetStatusPillBackgroundResource(
                darkTheme = true,
                effectiveThemeId = "99",
                hasThemeBackground = true
            )
        )

        // Landscape background keeps full light/dark pills regardless of microcrystal opacity
        assertEquals(
            R.drawable.widget_status_pill_light,
            ControlWidget.widgetStatusPillBackgroundResource(
                darkTheme = false,
                opacity = 25,
                bgStyle = SessionStore.WIDGET_BG_STYLE_LANDSCAPE,
                hasThemeBackground = false
            )
        )
        assertEquals(
            R.drawable.widget_status_pill_dark,
            ControlWidget.widgetStatusPillBackgroundResource(
                darkTheme = true,
                opacity = 25,
                bgStyle = SessionStore.WIDGET_BG_STYLE_LANDSCAPE,
                hasThemeBackground = false
            )
        )

        // Microcrystal background tracks all 4 opacity tiers for light and dark
        assertEquals(
            R.drawable.widget_status_pill_light,
            ControlWidget.widgetStatusPillBackgroundResource(false, 100, SessionStore.WIDGET_BG_STYLE_MICROCRYSTAL)
        )
        assertEquals(
            R.drawable.widget_status_pill_75_light,
            ControlWidget.widgetStatusPillBackgroundResource(false, 75, SessionStore.WIDGET_BG_STYLE_MICROCRYSTAL)
        )
        assertEquals(
            R.drawable.widget_status_pill_50_light,
            ControlWidget.widgetStatusPillBackgroundResource(false, 50, SessionStore.WIDGET_BG_STYLE_MICROCRYSTAL)
        )
        assertEquals(
            R.drawable.widget_status_pill_25_light,
            ControlWidget.widgetStatusPillBackgroundResource(false, 25, SessionStore.WIDGET_BG_STYLE_MICROCRYSTAL)
        )
        assertEquals(
            R.drawable.widget_status_pill_dark,
            ControlWidget.widgetStatusPillBackgroundResource(true, 100, SessionStore.WIDGET_BG_STYLE_MICROCRYSTAL)
        )
        assertEquals(
            R.drawable.widget_status_pill_75_dark,
            ControlWidget.widgetStatusPillBackgroundResource(true, 75, SessionStore.WIDGET_BG_STYLE_MICROCRYSTAL)
        )
        assertEquals(
            R.drawable.widget_status_pill_50_dark,
            ControlWidget.widgetStatusPillBackgroundResource(true, 50, SessionStore.WIDGET_BG_STYLE_MICROCRYSTAL)
        )
        assertEquals(
            R.drawable.widget_status_pill_25_dark,
            ControlWidget.widgetStatusPillBackgroundResource(true, 25, SessionStore.WIDGET_BG_STYLE_MICROCRYSTAL)
        )
    }
}
