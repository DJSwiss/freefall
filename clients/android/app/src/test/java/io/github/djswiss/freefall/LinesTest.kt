package io.github.djswiss.freefall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same cases as clients/core/src/lines.rs: one grammar for every client. */
class LinesTest {
    @Test
    fun parsesTheDemoScriptAndElements() {
        assertEquals(Line.Move(640, 360), Line.parse("move 640 360"))
        assertEquals(Line.Click(640, 360, "right", 2), Line.parse("click 640 360 right x2"))
        assertEquals(Line.Type("hello \"you\"\n"), Line.parse("type \"hello \\\"you\\\"\\n\""))
        assertEquals(Line.Press(listOf("cmd", "space")), Line.parse("press cmd+Space"))
        assertEquals(Line.PressElement(3), Line.parse("press #3"))
        assertEquals(Line.PressElement(3), Line.parse("click #3"))
        assertEquals(Line.TypeElement(2, "Jev"), Line.parse("type #2 \"Jev\""))
        assertEquals(Line.FocusElement(7), Line.parse("focus #7"))
        assertEquals(Line.Open("Chrome"), Line.parse("open \"Chrome\""))
        assertEquals(Line.Wait(500), Line.parse("wait 500"))
        assertEquals(Line.NoInput("done"), Line.parse("done \"ok\""))
    }

    @Test
    fun acceptsTheFormsTheBrainPassesOn() {
        assertEquals(Line.Press(listOf("back")), Line.parse("hotkey back"))
        assertEquals(Line.Click(10, 20, "left", 1), Line.parse("click 10, 20"))
        assertEquals(Line.Type("hello"), Line.parse("type hello"))
        assertEquals(Line.Click(10, 20, "right", 1), Line.parse("rightclick 10 20"))
        assertEquals(Line.Double(5, 6), Line.parse("doubleclick 5 6"))
        assertEquals(Line.Click(2, 2, "left", 1), Line.parse("click 2.5 1.5"))
        assertEquals(Line.Press(listOf("cmd", "+")), Line.parse("press cmd++"))
        assertEquals(Line.Hold("mouse_left"), Line.parse("hold mouse"))
        assertEquals(Line.Release("mouse_left"), Line.parse("release mouse left"))
        assertEquals(Line.Scroll(100, 200, 0, -300), Line.parse("scroll 100 200 0 -300"))
    }

    @Test
    fun refusesWhatTheOtherParsersRefuse() {
        for (bad in listOf("clickity 1 2", "click 1e3 2", "type \"open", "wait 10001", "press #0", "type #2 Jev", "press #3 now", "open \"\"", "frobnicate", "")) {
            assertThrows(bad, Line.Companion.ParseError::class.java) { Line.parse(bad) }
        }
        assertTrue(Line.parse("say \"hi\"").let { !it.postsInput })
    }
}
