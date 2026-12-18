package com.typefree.ime.ime

import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.Flypy14SpaceGesture.Effect
import com.typefree.ime.ime.Flypy14VoiceGuard.CommitDecision
import com.typefree.ime.ime.candidates.*
import com.typefree.ime.ime.engine.Flypy14GrammarMode
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.ime.ui.screens.*
import org.junit.Assert.*
import org.junit.Test

class Flypy14P53AcceptanceTest {
    private fun down(ms: Long = 240) = Flypy14SpaceGesture(ms, 36f, 30f, 54f, 120f).also {
        assertEquals(Effect.None, it.onDown(x = 100f, y = 300f, nowMs = 2000L))
    }

    @Test fun spaceShortTapBeforeEachThresholdIsSingle() {
        for (ms in listOf(240L, 360L)) {
            val g = down(ms)
            assertEquals(Effect.None, g.onTimeElapsed(1999 + ms))
            assertEquals(Effect.TapSpace, g.onUp())
            assertEquals(Effect.None, g.onLongPressTimeout())
            assertEquals(Effect.None, g.onUp())
        }
    }

    @Test fun holdAtAndBeyondBothThresholdsHasSingleStartAndStop() {
        for (ms in listOf(240L, 360L)) for (late in listOf(0L, 1L, 70L)) {
            val g = down(ms)
            assertEquals(Effect.StartVoice, g.onTimeElapsed(2000 + ms + late))
            assertEquals(Effect.None, g.onLongPressTimeout())
            assertEquals(Effect.StopVoice, g.onUp())
            assertEquals(Effect.None, g.onUp())
        }
    }

    @Test fun accumulatedSlideNeverEmitsVoiceOrSpace() {
        for (direction in listOf(-1, 1)) {
            val g = down()
            for (dx in 1..35) assertEquals(Effect.None, g.onMove(x = 100f + dx * direction, y = 299f))
            assertEquals(Effect.MoveCursor(direction), g.onMove(x = 100f + 36 * direction, y = 301f))
            assertEquals(Effect.MoveCursor(2 * direction), g.onMove(x = 100f + 96 * direction, y = 303f))
            assertEquals(Effect.None, g.onLongPressTimeout())
            assertEquals(Effect.None, g.onUp())
        }
    }

    @Test fun abortBeforeHoldOrDuringHoldNeverSendsSpace() {
        val cancel = listOf<(Flypy14SpaceGesture) -> Effect>(
            { it.onMultiTouch() }, { it.onSystemCancel() }, { it.onFocusLost() },
            { it.onMove(x = 100f, y = 280f, activePointerCount = 2) }
        )
        for (op in cancel) for (started in listOf(true, false)) {
            val g = down()
            if (started) g.onLongPressTimeout()
            assertEquals(if (started) Effect.CancelVoice else Effect.None, op(g))
            assertEquals(Effect.None, g.onLongPressTimeout())
            assertEquals(Effect.None, g.onUp())
        }
        val away = down()
        away.onMove(x = 102f, y = 200f)
        assertEquals(Effect.None, away.onLongPressTimeout())
        assertEquals(Effect.None, away.onUp())
    }

    @Test fun upwardSlideCanCancelOrReturnWithoutPrematureCommit() {
        for (back in listOf(true, false)) {
            val g = down()
            g.onLongPressTimeout()
            assertEquals(Effect.None, g.onMove(x = 96f, y = 150f))
            assertTrue(g.isVoiceCancelArmed)
            if (back) g.onMove(x = 92f, y = 295f)
            assertEquals(if (back) Effect.StopVoice else Effect.CancelVoice, g.onUp())
            assertEquals(Effect.None, g.onUp())
        }
    }

    private val comp = Flypy14VoiceGuard.ComposingState(true, true, 12L, "BUGC", listOf("ni"), "hao")
    private val ctx = Flypy14VoiceGuard.CommitCheckContext(12, 45, comp, true)
    private fun processing(guard: Flypy14VoiceGuard, protect: Boolean = true): Long {
        val id = guard.beginPress(12, 45, if (protect) comp else comp.copy(isComposing = false, rawCode = "")).turnId
        assertNotNull(guard.markRecordingStarted(id))
        assertNotNull(guard.consumeRecordingForStop())
        assertNull(guard.consumeRecordingForStop())
        return id
    }

    @Test fun successfulNonBlankResultFlushesOnlyProtectedCompositionOnce() {
        for (protect in listOf(true, false)) {
            val g = Flypy14VoiceGuard()
            val id = processing(g, protect)
            val current = ctx.copy(composing = g.currentTurn()!!.snapshot.composing)
            val r = g.evaluateCommit(id, current, "测试")
            assertEquals(protect, (r as CommitDecision.Commit).flushComposingFirst)
            assertTrue(g.evaluateCommit(id, current, "测试") is CommitDecision.Abort)
        }
    }

    @Test fun denyResultsForUnrelatedEditorOrChangedComposition() {
        val variants = listOf(
            ctx.copy(sessionToken = 13), ctx.copy(editorFieldId = 90), ctx.copy(hasInputConnection = false),
            ctx.copy(composing = comp.copy(inputRevision = 13)),
            ctx.copy(composing = comp.copy(isFlypy14Active = false)),
            ctx.copy(composing = comp.copy(isComposing = false)),
            ctx.copy(composing = comp.copy(rawCode = "BU")),
            ctx.copy(composing = comp.copy(lockedSyllables = listOf("bi"))),
            ctx.copy(composing = comp.copy(activeSyllable = "gao"))
        )
        for (v in variants) {
            val g = Flypy14VoiceGuard()
            val id = processing(g)
            assertTrue(g.evaluateCommit(id, v, "测试") is CommitDecision.Abort)
            assertTrue(g.evaluateCommit(id, ctx, "迟到") is CommitDecision.Abort)
        }
    }

    @Test fun cancellationFailureAndBlankAsrRemainTerminal() {
        for (mode in 0..3) {
            val g = Flypy14VoiceGuard()
            val id = processing(g)
            when (mode) {
                0 -> g.cancelActiveTurn()
                1 -> g.markFailed(id)
                2 -> g.invalidateAll()
                else -> assertTrue(g.evaluateCommit(id, ctx, " \n\t") is CommitDecision.Abort)
            }
            assertTrue(g.evaluateCommit(id, ctx, "迟到") is CommitDecision.Abort)
        }
    }

    @Test fun cancelledLateResultCannotConsumeNewTurn() {
        val g = Flypy14VoiceGuard()
        val old = processing(g)
        g.cancelActiveTurn()
        val next = processing(g)
        assertTrue(g.evaluateCommit(old, ctx, "前一轮") is CommitDecision.Abort)
        assertFalse(g.markFailed(old))
        assertTrue(g.evaluateCommit(next, ctx, "新一轮") is CommitDecision.Commit)
    }

    private val key = Flypy14EmptyPageKey(1, "BU", "BU", "bi", CandidateFilter.STROKE, "5555")
    private val filter = Flypy14FilterPolicy

    @Test fun emptyStrokeKeepsInputAndOffersUndoFirst() {
        val original = Flypy14FilterState(key.filter, key.strokePrefix)
        assertEquals(original, filter.onEmptyResult(original))
        val spec = filter.resolveEmptyState(key.filter, key.strokePrefix, false, Flypy14EmptyLoadState(key))
        assertEquals(listOf(Flypy14EmptyActionType.UNDO_STROKE, Flypy14EmptyActionType.SHOW_ALL), spec.actions.map { it.type })
        assertTrue(spec.actions.first().isPrimary)
        assertEquals(original.copy(strokePrefix = "555"), filter.undoLastStroke(original))
        assertEquals(Flypy14FilterState(), filter.showAll(original))
    }

    @Test fun noWordOrCharacterReturnsToAllWithoutPromotingFilteredHead() {
        for (kind in listOf(CandidateFilter.WORD, CandidateFilter.CHAR)) {
            val spec = filter.resolveEmptyState(kind, "", false, Flypy14EmptyLoadState(key))
            assertEquals(Flypy14EmptyActionType.SHOW_ALL, spec.actions.single().type)
        }
        assertFalse(filter.isPrimaryCandidate(7))
        assertTrue(filter.isPrimaryCandidate(0))
    }

    @Test fun stalledPaginationAllowsOnlyOneManualRetryAndIgnoresStaleTimeouts() {
        val waiting = filter.syncEmptyLoadState(Flypy14EmptyLoadState(key), key, 0, 50, true)
        assertEquals(Flypy14EmptyLoadPhase.LOADING, waiting.phase)
        assertEquals(waiting, filter.syncEmptyLoadState(waiting, key, 0, 50, true))
        val timed = filter.onLoadTimeout(waiting, key, waiting.requestToken)
        assertTrue(timed.canManualRetry)
        val again = filter.requestManualRetry(timed, key, 0, 50, true)
        assertEquals(again, filter.onLoadTimeout(again, key, waiting.requestToken))
        val done = filter.onLoadTimeout(again, key, again.requestToken)
        assertFalse(done.canManualRetry)
        assertEquals(done, filter.requestManualRetry(done, key, 0, 50, true))
        val moved = filter.syncEmptyLoadState(done, key.copy(activeSyllable = "ni"), 0, 20, true)
        assertEquals(moved, filter.onLoadTimeout(moved, key, moved.requestToken))
        assertEquals(Flypy14EmptyLoadPhase.IDLE, filter.syncEmptyLoadState(moved, moved.pageKey, 4, 30, true).phase)
    }

    @Test fun emptyPaginationIsBoundedEvenWithProgress() {
        var state = Flypy14EmptyLoadState(key)
        repeat(120) { state = filter.syncEmptyLoadState(state, key, 0, it * 40, true) }
        assertEquals(Flypy14EmptyLoadPhase.STALLED, state.phase)
        assertEquals(12, state.autoRequestCount)
    }

    private val scheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
    private val ready = RimeDeploymentState.Ready(
        934369, true, scheme.rimeSchemaId, hasExtRimeIce = true,
        activeGrammarModelId = "compact", activeNeuralModelId = "rerank-8x448"
    )
    private val valid = KeyboardStatusSummaryInput(
        scheme, false, false, false, true, ready, Flypy14GrammarMode.STANDARD, true, true
    )

    @Test fun statusDistinguishesDisabledGrammarFromActiveNeural() {
        val summary = buildKeyboardStatusSummary(valid.copy(flypy14GrammarMode = Flypy14GrammarMode.OFF))
        assertEquals(EffectiveGrammarStatusKind.INSTALLED_DISABLED_FOR_SCHEME, summary.grammar.kind)
        assertEquals(EffectiveNeuralStatusKind.ACTIVE, summary.neural.kind)
        assertEquals(PersonalizationStatusKind.ACTIVE, summary.personalizationStatus)
        assertEquals(DictionaryTier.FULL_WITH_EXT, summary.dictionary.tier)
        assertNull(summary.contacts)
        assertNull(summary.gboard)
    }

    @Test fun diskModelAndDifferentActiveSchemaCannotClaimRunning() {
        for (source in listOf(valid.copy(deploymentState = ready.copy(activeSchemaId = "rime_ice")),
            valid.copy(deploymentState = RimeDeploymentState.Idle, diskSnapshot = KeyboardStatusDiskSnapshot(
                installedGrammarModelId = "compact", installedNeuralModelId = "rerank-8x448"
            )))) {
            val summary = buildKeyboardStatusSummary(source)
            assertNotEquals(EffectiveGrammarStatusKind.ACTIVE, summary.grammar.kind)
            assertNotEquals(EffectiveNeuralStatusKind.ACTIVE, summary.neural.kind)
        }
        assertEquals(EffectiveGrammarStatusKind.ACTIVE, buildKeyboardStatusSummary(valid).grammar.kind)
    }

    @Test fun neuralNeedsRuntimeAndSlotIndexAndUnfixedOrder() {
        for (source in listOf(valid.copy(isSlotCharIndexLoaded = null), valid.copy(isSlotCharIndexLoaded = false),
            valid.copy(isNeuralRuntimeLoaded = false), valid.copy(isNeuralRuntimeLoaded = null),
            valid.copy(fixedCandidateOrder = true))) {
            assertNotEquals(EffectiveNeuralStatusKind.ACTIVE, buildKeyboardStatusSummary(source).neural.kind)
        }
    }

    @Test fun personalizationIndicatorsRespectBothPrivacyModesAndFixedOrder() {
        for (source in listOf(valid.copy(manualIncognitoMode = true), valid.copy(engineIncognitoMode = true))) {
            assertEquals(PersonalizationStatusKind.PAUSED_INCOGNITO, buildKeyboardStatusSummary(source).personalizationStatus)
        }
        assertEquals(PersonalizationStatusKind.DISABLED_FIXED_ORDER,
            buildKeyboardStatusSummary(valid.copy(fixedCandidateOrder = true)).personalizationStatus)
        assertNotEquals(PersonalizationStatusKind.ACTIVE,
            buildKeyboardStatusSummary(valid.copy(selectionHistoryInitialized = null)).personalizationStatus)
    }

    @Test fun finalPointerPositionStillControlsOutcomeWhenMovesWereCoalesced() {
        assertEquals(Effect.MoveCursor(-2), down().onUp(x = 37f, y = 300f, nowMs = 2080L))
        assertEquals(Effect.None, down().onUp(x = 103f, y = 150f, nowMs = 2140L))
        assertEquals(Effect.None, down().onUp(x = 103f, y = 300f, nowMs = 2290L))
        val voice = down()
        voice.onLongPressTimeout()
        assertEquals(Effect.CancelVoice, voice.onUp(x = 103f, y = 160f, nowMs = 2600L))
    }

    @Test fun earlyAsrCallbackCannotSubmitUntilUserReleasesSpace() {
        val g = Flypy14VoiceGuard()
        val id = g.beginPress(12, 45, comp).turnId
        assertTrue(g.evaluateCommit(id, ctx, "开始") is CommitDecision.Abort)
        assertNotNull(g.markRecordingStarted(id))
        assertTrue(g.evaluateCommit(id, ctx, "中间") is CommitDecision.Abort)
        assertNotNull(g.consumeRecordingForStop())
        assertTrue(g.evaluateCommit(id, ctx, "结束") is CommitDecision.Commit)
    }

    @Test fun staleCallbacksMustNotCancelAnotherRecorder() {
        val guard = Flypy14VoiceGuard()
        val old = processing(guard)
        guard.cancelActiveTurn()
        val absent = guard.evaluateCommit(old, ctx, "迟到") as CommitDecision.Abort
        assertFalse(absent.reason.isOwnedCurrentTurnFailure)
        val next = processing(guard)
        val stale = guard.evaluateCommit(old, ctx, "迟到") as CommitDecision.Abort
        assertFalse(stale.reason.isOwnedCurrentTurnFailure)
        val own = guard.evaluateCommit(next, ctx, " ") as CommitDecision.Abort
        assertTrue(own.reason.isOwnedCurrentTurnFailure)
    }

    @Test fun importedStatusUsesEnabledWordCountsAndDistinguishesEmptyFromUnknown() {
        val lang = com.typefree.ime.i18n.AppLang.EN
        val none = LexiconSourceAggregate()
        val disabledAndEnabled = LexiconSourceAggregate(2, 1, 961, 805)
        assertNotEquals(formatImportedSourcesSummary(null, null, lang),
            formatImportedSourcesSummary(none, none, lang))
        val label = formatImportedSourcesSummary(LexiconSourceAggregate(1, 1, 57, 57), disabledAndEnabled, lang)
        assertTrue(label.contains("57"))
        assertTrue(label.contains("805"))
        assertFalse(label.contains("961"))
    }

    @Test fun compactDictionaryDoesNotAdvertiseAnInternalBuildNumber() {
        val source = DictionaryStatusSummary(DictionaryTier.BUILTIN_COMPACT, false, "internal-build", 11111L, 23)
        assertFalse(formatDictionarySummary(source, com.typefree.ime.i18n.AppLang.EN).contains("internal-build"))
        val full = source.copy(tier = DictionaryTier.FULL_WITH_EXT, versionTag = "2026.12.04")
        assertTrue(formatDictionarySummary(full, com.typefree.ime.i18n.AppLang.EN).contains("2026.12.04"))
    }

    @Test fun deploymentMarkersNeverMoveTheDictionaryDate() {
        val dir = java.nio.file.Files.createTempDirectory("typeneo-p53-dictionary").toFile()
        try {
            val marker = java.io.File(dir, ".builtin_assets_version")
            marker.writeText("test")
            java.io.File(dir, ".full_rime_ice_sha256").writeText("checksum")
            assertNull(dictionaryContentUpdatedAtMs(dir))
            val base = java.io.File(dir, "cn_dicts/base.dict.yaml")
            assertTrue(base.parentFile!!.mkdirs())
            base.writeText("mock")
            assertTrue(base.setLastModified(1700000000000L))
            assertEquals(base.lastModified(), dictionaryContentUpdatedAtMs(dir))
            val ext = java.io.File(dir, "cn_dicts/ext.dict.yaml")
            ext.writeText("mock")
            assertTrue(ext.setLastModified(1700086400000L))
            marker.writeText("restart")
            assertEquals(ext.lastModified(), dictionaryContentUpdatedAtMs(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun dictionaryReleaseTagNeedsMatchingInstalledMarker() {
        val source = valid.copy(expectedFullRimeIceSha256 = "abc", rimeIceReleaseTag = "2026.12.04")
        for (hash in listOf(null, "", "def", "ABC")) {
            val summary = buildKeyboardStatusSummary(source.copy(
                diskSnapshot = KeyboardStatusDiskSnapshot(fullRimeIceMarkerSha256 = hash)
            ))
            assertEquals(if (hash == "ABC") "2026.12.04" else null, summary.dictionary.versionTag)
        }
    }
}
