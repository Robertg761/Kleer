package app.kleer.playback

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class SubtitlePayloadTest {
    private val srt = "1\n00:00:01,000 --> 00:00:02,500\nHello\n\n2\n00:00:03,000 --> 00:00:04,000\nWorld\n"

    private fun decode(raw: ByteArray, path: String? = null, type: String? = null, language: String? = null) =
        decodeSubtitlePayload(raw, path, type, language)

    @Test fun extensionlessSubRipIsDetectedByContent() {
        val decoded = decode(srt.toByteArray(), "/en/download/file/1234567")
        assertEquals(SubtitleFormat.SUBRIP, decoded.format)
        assertTrue(String(decoded.bytes).contains("00:00:01,000 --> 00:00:02,500"))
    }

    @Test fun webVttAssAndTtmlAreDetectedByContentDespiteMisleadingHints() {
        assertEquals(SubtitleFormat.WEBVTT, decode("WEBVTT\n\n00:01.000 --> 00:02.000\nHi\n".toByteArray(), "/x.srt").format)
        val ass = "[Script Info]\nScriptType: v4.00+\n\n[Events]\nFormat: Layer, Start, End, Text\nDialogue: 0,0:00:01.00,0:00:02.00,Hi\n"
        assertEquals(SubtitleFormat.SSA, decode(ass.toByteArray(), "/x.vtt").format)
        val ttml = "<?xml version=\"1.0\" encoding=\"utf-8\"?><tt xmlns=\"http://www.w3.org/ns/ttml\"><body/></tt>"
        val decoded = decode(ttml.toByteArray())
        assertEquals(SubtitleFormat.TTML, decoded.format)
        assertArrayEquals(ttml.toByteArray(), decoded.bytes)
    }

    @Test fun gzipAndZipPayloadsAreUnwrapped() {
        val gz = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(srt.toByteArray()) } }.toByteArray()
        assertEquals(SubtitleFormat.SUBRIP, decode(gz).format)
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                z.putNextEntry(ZipEntry("readme.nfo")); z.write("ignore".toByteArray()); z.closeEntry()
                z.putNextEntry(ZipEntry("movie.srt")); z.write(srt.toByteArray()); z.closeEntry()
            }
        }.toByteArray()
        val decoded = decode(zip)
        assertEquals(SubtitleFormat.SUBRIP, decoded.format)
        assertTrue(String(decoded.bytes).contains("World"))
    }

    @Test fun zipWithoutSubtitleIsRejected() {
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z -> z.putNextEntry(ZipEntry("a.nfo")); z.write(1); z.closeEntry() }
        }.toByteArray()
        assertThrows(SubtitlePayloadException::class.java) { decode(zip) }
    }

    @Test fun legacyCodePagesAreDecodedByLanguage() {
        val russian = "1\n00:00:01,000 --> 00:00:02,000\nПривет мир\n"
        val cp1251 = russian.toByteArray(Charset.forName("windows-1251"))
        assertTrue(String(decode(cp1251, language = "rus").bytes, Charsets.UTF_8).contains("Привет мир"))
        val french = "1\n00:00:01,000 --> 00:00:02,000\nÇa été très bien\n"
        assertTrue(String(decode(french.toByteArray(Charsets.ISO_8859_1), language = "fre").bytes).contains("Ça été très bien"))
        val polish = "1\n00:00:01,000 --> 00:00:02,000\nZażółć gęślą jaźń\n"
        assertTrue(String(decode(polish.toByteArray(Charset.forName("windows-1250")), language = "pl").bytes).contains("Zażółć gęślą jaźń"))
    }

    @Test fun utf8AndBomsWinOverLanguageGuesses() {
        val text = "1\n00:00:01,000 --> 00:00:02,000\nПривет\n"
        assertTrue(String(decode(text.toByteArray(), language = "pl").bytes).contains("Привет"))
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + text.toByteArray()
        val decoded = String(decode(bom).bytes)
        assertFalse(decoded.startsWith("﻿"))
        assertTrue(decoded.contains("Привет"))
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        assertTrue(String(decode(utf16).bytes).contains("Привет"))
        assertTrue(String(decode(text.toByteArray(Charsets.UTF_16LE)).bytes).contains("Привет"))
    }

    @Test fun declaredCharsetIsUsedWhenContentIsNotUtf8() {
        val text = "1\n00:00:01,000 --> 00:00:02,000\nΓειά σου\n"
        val bytes = text.toByteArray(Charset.forName("ISO-8859-7"))
        assertTrue(String(decode(bytes, type = "text/plain; charset=ISO-8859-7").bytes).contains("Γειά σου"))
    }

    @Test fun subRipTimingIsNormalizedForMedia3() {
        val loose = "00:00:01.5 --> 00:00:02.25\nNo number\n\n3\n0:00:03,000 --> 0:00:04,000\nShort hour\n"
        val normalized = String(decode(loose.toByteArray()).bytes)
        assertTrue(normalized, normalized.contains("1\n00:00:01,500 --> 00:00:02,250\nNo number"))
        assertTrue(normalized, normalized.contains("3\n00:00:03,000 --> 00:00:04,000\nShort hour"))
    }

    @Test fun microDvdIsConvertedUsingTheDeclaredFrameRate() {
        val micro = "{1}{1}25\n{25}{50}First|line two\n{75}{100}{y:i}Second\n"
        val decoded = decode(micro.toByteArray())
        assertEquals(SubtitleFormat.SUBRIP, decoded.format)
        val text = String(decoded.bytes)
        assertTrue(text, text.contains("00:00:01,000 --> 00:00:02,000\nFirst\nline two"))
        assertTrue(text, text.contains("00:00:03,000 --> 00:00:04,000\nSecond"))
    }

    @Test fun unknownContentFallsBackToHintsOrFails() {
        assertEquals(SubtitleFormat.SUBRIP, decode("garbage".toByteArray(), "/a/b.srt").format)
        assertThrows(SubtitlePayloadException::class.java) { decode("<html><body>Rate limited</body></html>".toByteArray()) }
        assertThrows(SubtitlePayloadException::class.java) { decode("garbage".toByteArray(), "/download") }
    }

    @Test fun languageCodesAreCanonicalizedAndNamed() {
        assertEquals("eng", canonicalLanguage("en"))
        assertEquals("deu", canonicalLanguage("ger"))
        assertEquals("deu", canonicalLanguage("de-AT"))
        assertEquals("por", canonicalLanguage("pob"))
        assertNull(canonicalLanguage("und"))
        assertTrue(sameLanguage("en", "eng"))
        assertTrue(sameLanguage("fre", "fr-CA"))
        assertFalse(sameLanguage("en", "es"))
        assertFalse(sameLanguage(null, "en"))
        assertEquals("English", languageDisplayName("eng", Locale.ENGLISH))
        assertEquals("German", languageDisplayName("ger", Locale.ENGLISH))
        assertEquals("Portuguese (Brazil)", languageDisplayName("pob", Locale.ENGLISH))
        assertNull(languageDisplayName("und", Locale.ENGLISH))
        // The public wrapper the player's subtitle grouping uses.
        assertTrue(samePlaybackLanguage("en-US", "eng"))
        assertTrue(samePlaybackLanguage("pob", "pt-BR"))
        assertTrue(samePlaybackLanguage("ger", "de-AT"))
        assertFalse(samePlaybackLanguage("und", "und"))
        assertFalse(samePlaybackLanguage(null, "en"))
        assertFalse(samePlaybackLanguage("en", null))
    }
}

class SubtitleArchiveNameTest {
    @Test fun zipEntriesNamedInAnOemCodePageAreRead() {
        val srt = "1\n00:00:01,000 --> 00:00:02,000\nПривет\n"
        val zip = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out, java.nio.charset.Charset.forName("IBM866")).use { z ->
                z.putNextEntry(java.util.zip.ZipEntry("Фильм.srt")); z.write(srt.toByteArray()); z.closeEntry()
            }
        }.toByteArray()
        val decoded = decodeSubtitlePayload(zip)
        org.junit.Assert.assertEquals(SubtitleFormat.SUBRIP, decoded.format)
        org.junit.Assert.assertTrue(String(decoded.bytes).contains("Привет"))
    }
}
