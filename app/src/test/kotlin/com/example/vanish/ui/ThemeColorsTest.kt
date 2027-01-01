package com.example.vanish.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.pow

/** Reads the real themes and checks that everything stays readable in each of them. */
class ThemeColorsTest {
    private val themes: Map<String, Map<String, Int>> by lazy {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/values/themes.xml"))
        fun Element.all(tag: String) = getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as Element } }
        document.documentElement.all("style").associate { style ->
            style.getAttribute("name") to style.all("item")
                .filter { it.getAttribute("name").startsWith("vanish") }
                .associate { it.getAttribute("name").removeSurrounding("vanish", "Color") to it.textContent.removePrefix("#").toInt(16) }
        }.filterValues { it.isNotEmpty() }
    }

    private fun light(color: Int): Double {
        fun part(shift: Int): Double {
            val c = (color shr shift and 0xFF) / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * part(16) + 0.7152 * part(8) + 0.0722 * part(0)
    }

    private fun contrast(a: Int, b: Int) = (maxOf(light(a), light(b)) + 0.05) / (minOf(light(a), light(b)) + 0.05)

    @Test
    fun `all seven themes set every colour`() {
        assertEquals(7, themes.size)
        val all = themes.getValue("Theme.Vanish").keys
        assertEquals(13, all.size)
        for ((name, colors) in themes) assertEquals(name, all, colors.keys)
    }

    @Test
    fun `text is easy to read on every background`() {
        for ((name, colors) in themes) for (back in listOf("Surface", "Island", "Card", "Raised", "Panel", "Segment", "Inset", "Mine")) {
            for (text in listOf(colors.getValue("OnSurface"), 0xFFFFFF)) {
                val c = contrast(text, colors.getValue(back))
                assertTrue("$name on $back: $c", c >= 4.5)
            }
        }
    }

    @Test
    fun `the keys of the keyboard stand out from it`() {
        for ((name, colors) in themes) {
            val c = contrast(colors.getValue("Raised"), colors.getValue("Island"))
            assertTrue("$name: $c", c >= 1.15)
            assertTrue(name, setOf("Raised", "Card", "Mine", "Island").map(colors::getValue).toSet().size == 4)
        }
    }

    @Test
    fun `a switch that is on and your own messages stand out`() {
        for ((name, colors) in themes) {
            assertTrue(name, contrast(colors.getValue("Accent"), colors.getValue("Card")) >= 3.0)
            assertTrue(name, colors.getValue("Mine") != colors.getValue("Raised"))
        }
    }

    @Test
    fun `the server bars are easy to see and never look like the red offline bar`() {
        for ((name, colors) in themes) {
            val track = colors.getValue("BarsTrack")
            assertTrue(name, contrast(track, colors.getValue("Bars")) >= 1.6)
            assertTrue(name, contrast(track, colors.getValue("Island")) >= 1.5)
            val red = track shr 16 and 0xFF
            val others = maxOf(track shr 8 and 0xFF, track and 0xFF)
            assertTrue(name, red < others * 1.5)
        }
    }

    @Test
    fun `with Force Read the text barely stands out and the pattern is just as bright`() {
        for ((name, colors) in themes) for (bubble in listOf("Raised", "Mine")) {
            val back = colors.getValue(bubble)
            val text = ForceReadColors.towards(back, colors.getValue("ForceRead"), ForceReadColors.TEXT)
            val pattern = ForceReadColors.towards(back, 0xFFFFFF, ForceReadColors.PATTERN)
            assertTrue("$name $bubble", contrast(text, back) in 1.75..1.85)
            assertTrue("$name $bubble", contrast(text, pattern) <= 1.15)
            assertTrue("$name $bubble", text != pattern)
        }
    }

    @Test
    fun `no two themes look the same`() {
        assertEquals(themes.size, themes.values.toSet().size)
    }
}
