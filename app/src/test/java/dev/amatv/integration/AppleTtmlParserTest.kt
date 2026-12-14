package dev.amatv.integration

import dev.amatv.model.LyricTiming
import dev.amatv.model.LyricTimeline
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class AppleTtmlParserTest {
    @Test
    fun overlappingTtmlParagraphsRemainSeparateConcurrentVocalLines() {
        val lines = AppleTtmlParser.parse(
            """<tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <head><metadata>
                <ttm:agent xml:id="lead" type="person"/>
                <ttm:agent xml:id="duet" type="person"/>
              </metadata></head>
              <body><div>
                <p begin="10.000" end="16.000" ttm:agent="lead">Lead</p>
                <p begin="12.000" end="17.000" ttm:agent="duet">Harmony</p>
                <p begin="18.500" end="22.000" ttm:agent="lead">Next</p>
              </div></body>
            </tt>""",
        )

        assertEquals(listOf("Lead", "Harmony", "Next"), lines.map { it.text })
        assertEquals(listOf(0, 1), LyricTimeline.Schedule(lines).snapshotAt(13_000).activeLineIndices)
        assertEquals(listOf(1), LyricTimeline.Schedule(lines).snapshotAt(16_500).activeLineIndices)
        assertEquals(0, LyricTimeline.activeLineAt(lines, 17_000, true))
        assertEquals(2, LyricTimeline.activeLineAt(lines, 18_320, true))
    }

    @Test
    fun parsesAppleWordTimingTranslationAndNestedEmphasisGroup() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal"
                itunes:timing="Word">
              <body><div>
                <p begin="10.000" end="12.500" itunes:key="L1">
                  <span begin="10.000" end="10.500">More</span>
                  <span begin="10.500" end="12.000">
                    <span begin="10.500" end="11.100">than</span>
                    <span begin="11.100" end="12.000">perfect</span>
                  </span>
                </p>
                <p begin="00:13.000" end="00:14.250">獨<span begin="13s" end="13.5s">一</span><span begin="13.5s" end="14.25s">無二</span></p>
              </div></body>
              <itunes:iTunesMetadata>
                <itunes:translations><itunes:translation>
                  <itunes:text for="L1">無比完美</itunes:text>
                </itunes:translation></itunes:translations>
              </itunes:iTunesMetadata>
            </tt>
        """.trimIndent()

        val lines = AppleTtmlParser.parse(ttml, includeTranslations = true)

        assertEquals(2, lines.size)
        assertEquals(listOf("More", "than", "perfect"), lines[0].words.map { it.text })
        assertEquals(10_000L, lines[0].words[0].startMs)
        assertEquals(12_000L, lines[0].words[2].endMs)
        assertEquals("無比完美", lines[0].translation)
        assertTrue(lines[0].joinWithSpaces)
        assertEquals(lines[0].words[1].emphasisGroupId, lines[0].words[2].emphasisGroupId)
        assertFalse(lines[1].joinWithSpaces)

        val linesWithoutTranslation = AppleTtmlParser.parse(ttml, includeTranslations = false)
        assertEquals(null, linesWithoutTranslation[0].translation)
    }

    @Test
    fun groupsAdjacentNonWhitespaceSyllablesAndParsesBackgroundVocalsAgentsAndSongwriters() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal"
                itunes:timing="Word">
              <head>
                <metadata>
                  <ttm:agent xml:id="v1" type="person"/>
                  <ttm:agent xml:id="v2" type="person"/>
                  <itunes:iTunesMetadata>
                    <itunes:songwriters>
                      <itunes:songwriter>Max Martin</itunes:songwriter>
                      <itunes:songwriter>Shellback</itunes:songwriter>
                    </itunes:songwriters>
                    <itunes:transliterations>
                      <itunes:transliteration xml:lang="ja-Latn">
                        <itunes:text for="L1"><span begin="1.000" end="1.500">kimi</span></itunes:text>
                      </itunes:transliteration>
                    </itunes:transliterations>
                  </itunes:iTunesMetadata>
                </metadata>
              </head>
              <body><div>
                <p begin="1.000" end="3.500" itunes:key="L1" ttm:agent="v2">
                  <span begin="1.000" end="1.500">per</span><span begin="1.500" end="2.600">fect</span> <span begin="2.600" end="3.000">world</span>
                  <span ttm:role="x-bg" begin="2.800" end="3.500">
                    <span begin="2.800" end="3.100">(yeah</span> <span begin="3.100" end="3.500">now)</span>
                  </span>
                </p>
              </div></body>
            </tt>
        """.trimIndent()

        val line = AppleTtmlParser.parse(ttml).single()

        assertEquals(LyricTiming.Word, line.timing)
        assertTrue(line.isMultiAgentSong)
        assertTrue(line.isOppositeAgent)
        assertEquals(listOf("Max Martin", "Shellback"), line.songwriters)
        assertEquals(listOf("per", "fect", "world"), line.words.map { it.text })
        assertNotNull(line.words[0].emphasisGroupId)
        assertEquals(line.words[0].emphasisGroupId, line.words[1].emphasisGroupId)
        assertEquals(1_600L, line.words[0].groupDurationMs)
        assertEquals(7, line.words[0].groupCharCount)
        assertEquals("kimi", line.words[0].pronunciationText)
        assertEquals(listOf("yeah", "now"), line.backgroundWords.map { it.text })
        assertTrue(line.backgroundWords.all { it.isBackgroundVocal })
    }

    @Test
    fun identicalLatinPronunciationIsNotRenderedTwice() {
        val line = AppleTtmlParser.parse(
            """<tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal"
                itunes:timing="Word">
              <head><metadata><itunes:iTunesMetadata>
                <itunes:transliterations>
                  <itunes:transliteration xml:lang="en-Latn">
                    <itunes:text for="L1">
                      <span begin="1.000" end="1.500">Kind</span>
                      <span begin="1.500" end="2.000">ness</span>
                    </itunes:text>
                  </itunes:transliteration>
                </itunes:transliterations>
              </itunes:iTunesMetadata></metadata></head>
              <body><div><p begin="1.000" end="2.000" itunes:key="L1">
                <span begin="1.000" end="1.500">Kind</span><span begin="1.500" end="2.000">ness</span>
              </p></div></body>
            </tt>""",
        ).single()

        assertEquals(listOf(null, null), line.words.map { it.pronunciationText })
    }

    @Test
    fun parsesLineTimingWithoutInventingWordIntervals() {
        val lines = AppleTtmlParser.parse(
            """<tt xmlns="http://www.w3.org/ns/ttml"><body><div>
                <p begin="1.25s" end="3.75s">A whole line</p>
            </div></body></tt>""",
        )

        assertEquals(1, lines.size)
        assertEquals(1, lines.single().words.size)
        assertEquals("A whole line", lines.single().words.single().text)
        assertEquals(1_250L, lines.single().startMs)
        assertEquals(3_750L, lines.single().endMs)
    }

    @Test
    fun localeUtilAndCanonicalTtmlSelectionUseAppLanguageWithoutReplacingBase() {
        assertEquals("zh-Hant", AppleLocaleUtil.getSystemLyricsLanguage(Locale.TAIWAN))
        assertEquals("zh-Hans", AppleLocaleUtil.getSystemLyricsLanguage(Locale.SIMPLIFIED_CHINESE))
        assertEquals("en-US", AppleLocaleUtil.getSystemLyricsLanguage(Locale.US))

        val client = AppleMusicLyricsClient(
            storefrontProvider = { "tw" },
            userToken = { "token" },
        )
        val documents = client.extractTtmlDocuments(JSONObject(
            """{"data":[{"attributes":{"ttml":"<tt>base</tt>","ttmlLocalizations":"<tt>localized</tt>"}}]}""",
        ))
        assertEquals("<tt>base</tt>", documents.canonical)
        assertEquals("<tt>localized</tt>", documents.localizations)

        val fallback = client.extractTtmlDocuments(JSONObject(
            """{"data":[{"attributes":{"ttmlLocalizations":"<tt>localized</tt>"}}]}""",
        ))
        assertEquals("<tt>localized</tt>", fallback.canonical)
        assertEquals(null, fallback.localizations)

        val unavailable = assertThrows(LyricsRequestException::class.java) {
            client.extractTtmlDocuments(JSONObject(
                """{"data":[{"attributes":{"ttml":null,"ttmlLocalizations":null}}]}""",
            ))
        }
        assertEquals(LyricsFailureReason.Unavailable, unavailable.reason)
    }

    @Test
    fun localizationRequestUsesAppleCoupledLocalizationParametersWhileDisplayFlagsStayIndependent() {
        assertTrue(LyricsLocalizationRequest.Disabled.queryParameters().isEmpty())

        val translation = LyricsLocalizationRequest(
            languageTag = "zh-TW",
            includeTranslations = true,
            includePronunciations = false,
        ).queryParameters()
        assertEquals("zh-Hant", translation["l[lyrics]"])
        assertEquals("ttmlLocalizations", translation["extend"])
        assertTrue(translation["l[script]"].orEmpty().startsWith("en-"))

        val pronunciation = LyricsLocalizationRequest(
            languageTag = "en-US",
            includeTranslations = false,
            includePronunciations = true,
        ).queryParameters()
        assertEquals("en-US", pronunciation["l[lyrics]"])
        assertEquals("ttmlLocalizations", pronunciation["extend"])
        assertTrue(pronunciation["l[script]"].orEmpty().startsWith("en-"))
    }

    @Test
    fun localizedOverlayPreservesCanonicalDuetTimingAndBackgroundVocals() {
        val canonical = """
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal"
                itunes:timing="Word">
              <head><metadata>
                <ttm:agent xml:id="lead" type="person"/>
                <ttm:agent xml:id="duet" type="person"/>
              </metadata></head>
              <body><div>
                <p begin="10.000" end="13.000" itunes:key="L1" ttm:agent="lead">
                  <span begin="10.000" end="11.000">君</span>
                  <span ttm:role="x-bg"><span begin="11.000" end="12.000">yeah</span></span>
                </p>
                <p begin="11.500" end="14.000" itunes:key="L2" ttm:agent="duet">
                  <span begin="11.500" end="13.500">Harmony</span>
                </p>
              </div></body>
            </tt>
        """.trimIndent()
        val localizations = """
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal">
              <head><metadata><itunes:iTunesMetadata>
                <itunes:translations>
                  <itunes:translation xml:lang="zh-Hans">
                    <itunes:text for="L1">简体翻译</itunes:text>
                  </itunes:translation>
                  <itunes:translation xml:lang="zh-Hant">
                    <itunes:text for="L1">繁體翻譯<span role="x-bg">背景翻譯</span></itunes:text>
                  </itunes:translation>
                </itunes:translations>
                <itunes:transliterations>
                  <itunes:transliteration xml:lang="ja-Latn">
                    <itunes:text for="L1"><span begin="10.000" end="11.000">kimi</span></itunes:text>
                  </itunes:transliteration>
                </itunes:transliterations>
              </itunes:iTunesMetadata></metadata></head>
              <body><div xml:lang="zh-Hant">
                <p begin="1.000" end="2.000" itunes:key="EXTRA">絕不能成為歌詞行</p>
              </div></body>
            </tt>
        """.trimIndent()

        val baseLines = AppleTtmlParser.parse(canonical)
        val merged = AppleTtmlParser.parse(
            canonicalTtml = canonical,
            localizationTtml = localizations,
            translationLocale = Locale.TAIWAN,
            pronunciationLocale = Locale.US,
            includeTranslations = true,
            includePronunciations = true,
        )

        assertEquals(2, merged.size)
        assertEquals(baseLines.map { it.text }, merged.map { it.text })
        assertEquals(baseLines.map { it.startMs to it.endMs }, merged.map { it.startMs to it.endMs })
        assertEquals(baseLines.map { it.agentId }, merged.map { it.agentId })
        assertTrue(merged.all { it.isMultiAgentSong })
        assertTrue(merged[1].isOppositeAgent)
        assertEquals(listOf("yeah"), merged[0].backgroundWords.map { it.text })
        assertEquals("繁體翻譯", merged[0].translation)
        assertEquals("背景翻譯", merged[0].backgroundTranslation)
        assertEquals("kimi", merged[0].words.single().pronunciationText)
        assertEquals(null, merged[1].translation)
    }

    @Test
    fun incompatibleTaggedTranslationsDoNotFallBackToAnotherScriptOrAnUntaggedWildcard() {
        val localizations = """
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal">
              <head><metadata><itunes:iTunesMetadata><itunes:translations>
                <itunes:translation xml:lang="zh-Hans"><itunes:text for="L1">简体</itunes:text></itunes:translation>
                <itunes:translation xml:lang="fr"><itunes:text for="L1">Toi</itunes:text></itunes:translation>
                <itunes:translation><itunes:text for="L1">Unknown language</itunes:text></itunes:translation>
              </itunes:translations></itunes:iTunesMetadata></metadata></head>
              <body><div xml:lang="zh-Hans"><p itunes:key="L1">段落简体</p></div></body>
            </tt>
        """.trimIndent()
        val line = parseLocalizedFixture(localizations, translationLocale = Locale.TAIWAN)
        assertEquals(null, line.translation)
        assertEquals("君", line.text)
    }

    @Test
    fun bareTextAndParagraphTranslationFallbacksStillRequireTheRequestedLanguage() {
        val localizations = """
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal">
              <head><metadata><itunes:text for="L1" xml:lang="fr">Toi</itunes:text></metadata></head>
              <body><div xml:lang="zh-Hans"><p itunes:key="L1">你</p></div></body>
            </tt>
        """.trimIndent()
        assertEquals(null, parseLocalizedFixture(localizations, translationLocale = Locale.US).translation)
    }

    @Test
    fun latinPronunciationUsesTheSourceLanguageScriptAndNeverBecomesTranslation() {
        val localizations = """
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal">
              <head><metadata><itunes:iTunesMetadata><itunes:transliterations>
                <itunes:transliteration xml:lang="ja-Hira"><itunes:text for="L1">きみ</itunes:text></itunes:transliteration>
                <itunes:transliteration xml:lang="ja-Latn"><itunes:text for="L1">kimi</itunes:text></itunes:transliteration>
              </itunes:transliterations></itunes:iTunesMetadata></metadata></head>
            </tt>
        """.trimIndent()
        val latin = parseLocalizedFixture(localizations, pronunciationLocale = Locale.US)
        assertEquals("kimi", latin.pronunciationText)
        assertEquals(null, latin.translation)
        val hiragana = parseLocalizedFixture(localizations, pronunciationLocale = Locale.forLanguageTag("ja-Hira"))
        assertEquals("きみ", hiragana.pronunciationText)
    }

    @Test
    fun pronunciationParagraphFallbackCannotSatisfyADifferentScriptOrTranslation() {
        val localizations = """
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal">
              <body><itunes:transliteration xml:lang="ja-Latn"><p itunes:key="L1">kimi</p></itunes:transliteration></body>
            </tt>
        """.trimIndent()
        val latin = parseLocalizedFixture(localizations, pronunciationLocale = Locale.US)
        assertEquals("kimi", latin.pronunciationText)
        assertEquals(null, latin.translation)
        val hiragana = parseLocalizedFixture(localizations, pronunciationLocale = Locale.forLanguageTag("ja-Hira"))
        assertEquals(null, hiragana.pronunciationText)
        assertEquals(null, hiragana.translation)
    }

    @Test
    fun inlineOverlaysRespectLocaleAndPronunciationDisabledPreference() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal">
              <body><div><p begin="1s" end="2s" itunes:key="L1">君
                <span ttm:role="x-translation" xml:lang="fr">Toi</span>
                <span ttm:role="x-roman" xml:lang="ja-Latn">kimi</span>
              </p></div></body>
            </tt>
        """.trimIndent()
        val line = AppleTtmlParser.parse(ttml, null, Locale.TAIWAN, Locale.US,
            includeTranslations = true, includePronunciations = false).single()
        assertEquals(null, line.translation)
        assertEquals(null, line.pronunciationText)
    }

    @Test
    fun untaggedInlineRomanizationDoesNotInheritTheCanonicalSongScript() {
        val ttml = """<tt xmlns="http://www.w3.org/ns/ttml" xml:lang="ja"
            xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
            <body><div><p begin="1s" end="2s">君<span ttm:role="x-roman">kimi</span></p></div></body></tt>"""
        val line = AppleTtmlParser.parse(ttml, null, Locale.US, Locale.US,
            includeTranslations = false, includePronunciations = true).single()
        assertEquals("kimi", line.pronunciationText)
    }

    private fun parseLocalizedFixture(
        localizations: String,
        translationLocale: Locale = Locale.US,
        pronunciationLocale: Locale = Locale.US,
    ) = AppleTtmlParser.parse(
        canonicalTtml = """<tt xmlns="http://www.w3.org/ns/ttml"
            xmlns:itunes="http://music.apple.com/lyric-ttml-internal">
            <body><div><p begin="1s" end="2s" itunes:key="L1">君</p></div></body></tt>""",
        localizationTtml = localizations,
        translationLocale = translationLocale,
        pronunciationLocale = pronunciationLocale,
        includeTranslations = true,
        includePronunciations = true,
    ).single()

    @Test
    fun parsesSupportedAppleTimeExpressions() {
        assertEquals(62_500L, AppleTtmlParser.parseTimeMs("01:02.500"))
        assertEquals(3_250L, AppleTtmlParser.parseTimeMs("3.25s"))
        assertEquals(725L, AppleTtmlParser.parseTimeMs("725ms"))
    }

    // Trimmed from Apple's live syllable-lyrics response for a Traditional
    // Chinese song requested with `l[lyrics]=zh-Hans&extend=ttmlLocalizations`.
    private val traditionalSongWithSimplifiedReplacement = """
        <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal"
            xmlns:ttm="http://www.w3.org/ns/ttml#metadata" itunes:timing="Word" xml:lang="zh-Hant">
          <head><metadata><ttm:agent type="person" xml:id="v1"/>
            <iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal"><translations>
              <translation type="replacement" xml:lang="zh-Hans">
                <text for="L2"><span xmlns="http://www.w3.org/ns/ttml" begin="20.095" end="20.623">依</span><span xmlns="http://www.w3.org/ns/ttml" begin="20.623" end="21.122">旧</span></text>
                <text for="L3"><span xmlns="http://www.w3.org/ns/ttml" begin="25.474" end="26.487">过</span> <span xmlns="http://www.w3.org/ns/ttml" begin="26.784" end="27.357">却</span><span xmlns="http://www.w3.org/ns/ttml" begin="27.357" end="28.355">无法</span></text>
              </translation>
            </translations></iTunesMetadata>
          </metadata></head>
          <body><div>
            <p begin="20.095" end="21.122" itunes:key="L2" ttm:agent="v1"><span begin="20.095" end="20.623">依</span><span begin="20.623" end="21.122">舊</span></p>
            <p begin="25.474" end="28.355" itunes:key="L3" ttm:agent="v1"><span begin="25.474" end="26.487">過</span> <span begin="26.784" end="27.357">卻</span><span begin="27.357" end="28.355">無法</span></p>
          </div></body>
        </tt>
    """.trimIndent()

    @Test
    fun simplifiedListenersSeeApplesScriptReplacementInPlaceOfTraditionalLyrics() {
        for (translations in listOf(false, true)) {
            val lines = AppleTtmlParser.parse(
                canonicalTtml = traditionalSongWithSimplifiedReplacement,
                localizationTtml = null,
                translationLocale = Locale.forLanguageTag("zh-CN"),
                includeTranslations = translations,
                includePronunciations = false,
                replaceScript = true,
            )
            assertEquals(listOf("依旧", "过却无法"), lines.map { line -> line.words.joinToString("") { it.text } })
            assertEquals("过 却无法", lines[1].words.joinToString("") { it.displayText })
            assertEquals(listOf(25_474L, 26_784L, 27_357L), lines[1].words.map { it.startMs })
            // The replacement is the lyric itself, never a translation line beneath it.
            assertTrue(lines.all { it.translation == null })
        }
    }

    @Test
    fun traditionalListenersKeepTraditionalLyricsWhenOnlyASimplifiedReplacementExists() {
        val lines = AppleTtmlParser.parse(
            canonicalTtml = traditionalSongWithSimplifiedReplacement,
            localizationTtml = null,
            translationLocale = Locale.forLanguageTag("zh-TW"),
            includeTranslations = true,
            includePronunciations = false,
            replaceScript = true,
        )
        assertEquals(listOf("依舊", "過卻無法"), lines.map { line -> line.words.joinToString("") { it.text } })
        assertTrue(lines.all { it.translation == null })
    }

    @Test
    fun aReplacementThatDoesNotLineUpLeavesTheWholeLineInItsOriginalScript() {
        val misaligned = traditionalSongWithSimplifiedReplacement.replace(
            """<span xmlns="http://www.w3.org/ns/ttml" begin="26.784" end="27.357">却</span>""",
            "",
        )
        val lines = AppleTtmlParser.parse(
            canonicalTtml = misaligned,
            localizationTtml = null,
            translationLocale = Locale.forLanguageTag("zh-CN"),
            includeTranslations = false,
            includePronunciations = false,
            replaceScript = true,
        )
        assertEquals(listOf("依旧", "過卻無法"), lines.map { line -> line.words.joinToString("") { it.text } })
    }

    @Test
    fun chineseListenersRequestTheScriptReplacementEvenWithOverlaysOff() {
        val simplified = LyricsLocalizationRequest("zh-CN", "zh-CN", false, false)
        assertTrue(simplified.enabled)
        val query = simplified.queryParameters()
        assertEquals("zh-Hans", query["l[lyrics]"])
        assertEquals("ttmlLocalizations", query["extend"])
        assertFalse(LyricsLocalizationRequest("en-US", "en-US", false, false).enabled)
    }
}

