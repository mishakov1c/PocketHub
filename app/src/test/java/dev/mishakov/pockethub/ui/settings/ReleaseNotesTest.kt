package dev.mishakov.pockethub.ui.settings

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseNotesTest {
    @Test
    fun formatsMixedLinesAndPreservesOrderedListNumbers() {
        val lines = releaseNoteLines("## Новое\r\n\r\n- **Архив** и *таймеры*\r\n12. Файл `notes.txt`")
        assertEquals(listOf("Новое", "• Архив и таймеры", "12. Файл notes.txt"), lines.map { it.text.text })
        assertEquals(2, lines.first().level)
        assertFalse(lines.first().listItem)
        assertTrue(lines.drop(1).all { it.listItem })
        val spans = lines[1].text.spanStyles
        assertEquals(FontWeight.Bold, spans[0].item.fontWeight)
        assertEquals(FontStyle.Italic, spans[1].item.fontStyle)
        assertEquals(FontFamily.Monospace, lines[2].text.spanStyles.single().item.fontFamily)
    }

    @Test
    fun punctuationMalformedMarkersAndRemoteMarkupRemainText() {
        for (raw in listOf("0.50.0-beta.8", "#123", "C# и **незакрыто", "<img src='https://example.org'>",
                "![иконка](https://example.org/image)", "[сайт](https://example.org)")) {
            val line = releaseNoteLines(raw).single()
            assertEquals(raw, line.text.text)
            assertFalse(line.listItem)
            assertEquals(0, line.level)
            assertTrue(line.text.spanStyles.isEmpty())
        }
    }

    @Test
    fun choosesOnlyExplicitLanguageAndPreservesItsMarkdownWithCrLf() {
        val notes = listOf(
            "# Unlocalized preamble",
            "## ENGLISH ###",
            "- English change",
            "### Русский:",
            "#### Что изменилось",
            "- **Русский пункт**",
            "3. Текст с #42 и English",
            "## **English**",
            "- More English"
        ).joinToString("\r\n")
        assertEquals(
            "#### Что изменилось\n- **Русский пункт**\n3. Текст с #42 и English",
            releaseNotesForLanguage(notes, "ru-RU")
        )
        assertEquals("- English change\n\n- More English", releaseNotesForLanguage(notes, "en_US"))
    }

    @Test
    fun translatedSingleLanguageNeverSubstitutesForTheRequestedLanguage() {
        assertEquals("- Русские заметки", releaseNotesForLanguage("## Русский\n- Русские заметки", "ru"))
        assertNull(releaseNotesForLanguage("### English\n- English only", "ru"))
        assertNull(releaseNotesForLanguage("### Русский\n\n### English\n- English only", "ru"))
        assertNull(releaseNotesForLanguage("## Русский\n- Русские заметки\n## English\n- English", "fr"))
    }

    @Test
    fun preservesLegacyTextExactlyIncludingHeadingsLineEndingsAndTrailingSpace() {
        val original = "# PocketHub 0.50.0-beta.8\r\n## Что изменилось\r\n- **Список**\r\n  "
        assertEquals(original, releaseNotesForLanguage(original, "ru"))
    }

    @Test
    fun ignoresFakeLanguageHeadingsInFencedCodeAndQuotedContent() {
        val legacy = "Документация\n~~~markdown\n### English\n~~~\n> ## English\n    ## English\n- Русский"
        assertEquals(legacy, releaseNotesForLanguage(legacy, "ru"))
        val ru = "- Пример:\n```markdown\n### English\n```\n- Последняя строка"
        val bilingual = "## Русский\n$ru\n## English\n- Hidden"
        assertEquals(ru, releaseNotesForLanguage(bilingual, "ru"))
    }

    @Test
    fun extremelyLongUnmarkedHeadingIsPreservedWithoutImplyingALanguage() {
        val notes = "### " + " ".repeat(70_000) + "не язык"
        assertEquals(notes, releaseNotesForLanguage(notes, "ru"))
    }

    @Test
    fun oversizedFeedBodyStaysIntactWithoutCreatingThousandsOfRows() {
        val source = "- Строка\n".repeat(1_000)
        assertEquals(source, releaseNoteLines(source).single().text.text)
    }
}
