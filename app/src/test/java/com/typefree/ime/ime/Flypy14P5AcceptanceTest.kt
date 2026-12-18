package com.typefree.ime.ime

import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.*
import com.typefree.ime.ime.engine.CandidateContextReranker.IndexedCandidate
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.*
import org.junit.Assert.*
import org.junit.Test

import com.typefree.ime.ime.candidates.*


/** Independent P5 composition and user interaction contracts. */
class Flypy14P5AcceptanceTest {
    private val nativeWords = "不步布部补捕卜怖簿埠哺埔".map {
        RimeCandidate(it.toString(), "bu", isFullCoverage = true)
    }
    private fun engine(history: SelectionHistory, fake: FakeRimeClient, context: String = "我也") =
        RimeInputEngine(
            rimeBridge = fake, initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralSentenceScorer = null, neuralBeamDecoder = null
        ).apply {
            selectionHistory = history
            surroundingContextProvider = { context }
        }
    private fun fake() = FakeRimeClient {
        RimeContextSnapshot(preedit = "BU", rawInput = "BU", candidates = nativeWords)
    }
    private fun typeCode(engine: RimeInputEngine, code: String = "BU"): List<String> {
        engine.clear()
        code.forEach { engine.onKey(KeyInput.CharKey(it)) }
        return engine.state.value.candidates.map { it.text }
    }

    private class FakeRimeClient(
        private var snapshotProvider: () -> RimeContextSnapshot = { RimeContextSnapshot() }
    ) : RimeSessionClient {
        var lastSelectedIndex: Int = -1
        override var activeSchemaId: String = "double_pinyin_flypy_14"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = false
        override var isDeployed: Boolean = true
        override var wordCount: Int = 45_000
        override fun initialize(sharedDir: String, userDir: String): Boolean = true
        override fun deploy(schemaId: String): Boolean = true
        override fun selectSchema(schemaId: String): Boolean {
            activeSchemaId = schemaId
            return true
        }
        override fun processKey(keyCode: Int, mask: Int): Boolean = true
        override fun processKeyText(keys: String): RimeContextSnapshot = snapshotProvider()
        val reads=mutableListOf<Int>()
        override fun getContext(maxCandidates: Int): RimeContextSnapshot {
            reads.add(maxCandidates)
            val snapshot = snapshotProvider()
            return snapshot.copy(candidates=snapshot.candidates.take(maxCandidates), hasMore=snapshot.candidates.size>maxCandidates)
        }
        override fun selectCandidate(index: Int): String? {
            lastSelectedIndex = index
            return snapshotProvider().candidates.getOrNull(index)?.text
        }
        override fun commitComposition(): String? = null
        override fun getCommit(): String? = null
        override fun clearComposition() {}
        override fun setOption(option: String, value: Boolean) {}
        override fun getOption(option: String): Boolean = false
        override fun syncUserData(): Boolean = true
        override fun getVersion(): String = "1.17.0-fake"
    }

    private fun prepare(code:String="BU", history:SelectionHistory=SelectionHistory()): RimeInputEngine =
        engine(history,fake()).also { typeCode(it,code) }

    @Test fun revisionDistinguishesRetypingIdenticalCodesAndNotPaging() {
        var afterBackspace = false
        val bridge = FakeRimeClient {
            val raw = if (afterBackspace) "B" else "BU"
            RimeContextSnapshot(preedit = raw,rawInput = raw,candidates = nativeWords)
        }
        val r = engine(SelectionHistory(),bridge)
        typeCode(r)
        val first = r.flypy14InputRevision
        r.freezeCandidates()
        r.requestMoreCandidates(60)
        assertEquals(first,r.flypy14InputRevision)
        afterBackspace = true
        r.onKey(KeyInput.Backspace())
        afterBackspace = false
        val shorter = r.flypy14InputRevision
        assertNotEquals(first,shorter)
        r.onKey(KeyInput.CharKey('U'))
        assertEquals("BU",r.state.value.rawCode)
        assertNotEquals(first,r.flypy14InputRevision)
        val next = r.flypy14InputRevision
        r.clear()
        assertNotEquals(next,r.flypy14InputRevision)
        typeCode(r)
        assertNotEquals(first,r.flypy14InputRevision)
    }

    @Test fun undoRestoresCodeWithoutCommittingOrTraining() {
        val history = SelectionHistory()
        val bridge = fake()
        val r = engine(history,bridge)
        val order=typeCode(r)
        val rev = r.flypy14InputRevision
        val snapshot = r.captureFlypy14Composition()
        assertNotNull(snapshot)
        r.clear()
        assertTrue(r.state.value.candidates.isEmpty())
        assertTrue(r.restoreFlypy14Composition(snapshot!!))
        assertEquals("BU",r.state.value.rawCode)
        assertEquals(order,r.state.value.candidates.map { it.text })
        assertNotEquals(rev,r.flypy14InputRevision)
        assertEquals(-1,bridge.lastSelectedIndex)
        assertTrue(history.exportLines().isEmpty())
        assertFalse(r.restoreFlypy14Composition(snapshot))
    }

    @Test fun privacyAndEmptyInputNeverProduceReusableCaptures() {
        val r = prepare()
        val saved = r.captureFlypy14Composition()!!
        r.clear()
        assertNull(r.captureFlypy14Composition())
        r.setIncognitoMode(true)
        assertFalse(r.restoreFlypy14Composition(saved))
        typeCode(r)
        assertNull(r.captureFlypy14Composition())
    }

    @Test fun differentModelAndNewKeysPreventDestructiveRestore() {
        var version = 1L
        val r = prepare()
        r.neuralModelVersion = {version}
        val old = r.captureFlypy14Composition()!!
        r.clear()
        version++
        assertFalse(r.restoreFlypy14Composition(old))
        assertTrue(r.state.value.rawCode.isEmpty())
        typeCode(r)
        val next = r.captureFlypy14Composition()!!
        r.clear()
        r.onKey(KeyInput.CharKey('G'))
        assertFalse(r.restoreFlypy14Composition(next))
        assertEquals("G", r.state.value.rawCode)
        r.clear()
        assertFalse(r.restoreFlypy14Composition(next))
        val other=prepare()
        other.clear()
        assertFalse(other.restoreFlypy14Composition(next))
    }

    @Test fun browsingBackToMixedPreservesIdentityAndDoesNotLearn() {
        val hist=SelectionHistory()
        val r=prepare(history=hist)
        val base=r.state.value
        val first=r.flypy14InputRevision
        assertTrue(base.t9Syllables.toString(), "ni" in base.t9Syllables)
        r.browseSyllable("ni")
        assertEquals("ni",r.syllableBrowse?.selected)
        assertNotEquals(first,r.flypy14InputRevision)
        val second=r.flypy14InputRevision
        r.browseSyllable("")
        assertNotEquals(second,r.flypy14InputRevision)
        assertEquals(base.rawCode,r.state.value.rawCode)
        assertEquals(base.candidates.map{it.text},r.state.value.candidates.map{it.text})
        assertEquals(base.t9Syllables,r.state.value.t9Syllables)
        assertTrue(r.state.value.lockedSyllables.isEmpty())
        assertTrue(hist.exportLines().isEmpty())
    }

    @Test fun explicitLockConsumesTemporaryReadingExactlyOnceAndCanBeUnlocked() {
        val r=prepare()
        r.browseSyllable("ni")
        assertTrue(r.confirmFlypy14Browse())
        assertNull(r.syllableBrowse)
        assertEquals(listOf("ni"),r.state.value.lockedSyllables)
        r.confirmFlypy14Browse()
        assertEquals(listOf("ni"),r.state.value.lockedSyllables)
        r.unlockFlypy14SyllableAt(0)
        assertEquals("BU",r.state.value.rawCode)
        assertTrue(r.state.value.lockedSyllables.isEmpty())
    }

    @Test fun continuationCommitsReadingOnlyOnceAndTheOriginalTokensRemainRecoverable() {
        val r=prepare()
        r.browseSyllable("ni")
        "GC".forEach{r.onKey(KeyInput.CharKey(it))}
        assertEquals(listOf("ni"),r.state.value.lockedSyllables)
        assertNull(r.syllableBrowse)
        r.unlockFlypy14SyllableAt(0)
        assertEquals("BU'GC",r.state.value.rawCode)
    }

    @Test fun undoRestoresTemporaryReadingAndReturnToOriginalMixedPage() {
        val r=prepare()
        r.browseSyllable("ni")
        val saved=r.captureFlypy14Composition()!!
        r.clear()
        assertTrue(r.restoreFlypy14Composition(saved))
        assertEquals("ni",r.syllableBrowse?.selected)
        r.browseSyllable("")
        assertEquals("BU",r.state.value.rawCode)
        assertEquals(emptyList<String>(),r.state.value.lockedSyllables)
    }

    @Test fun multiLockSurvivesUndoAndUnwindsOneSegmentAtATime() {
        val r=prepare("BUGC")
        r.lockFlypy14Syllable("ni hao")
        assertEquals(listOf("ni","hao"),r.state.value.lockedSyllables)
        val saved=r.captureFlypy14Composition()!!
        r.clear()
        assertTrue(r.restoreFlypy14Composition(saved))
        assertEquals(listOf("ni","hao"),r.state.value.lockedSyllables)
        r.unlockFlypy14SyllableAt(1)
        assertEquals(listOf("ni"),r.state.value.lockedSyllables)
        r.unlockFlypy14SyllableAt(0)
        assertEquals("BU'GC",r.state.value.rawCode)
    }

    @Test fun directionalBoundaryAndGridDensity() {
        val opts=listOf("bu","bi","ni","nu")
        fun adjacent(s:String,x:Float,y:Float=0f)=CandidatePanelPolicy.adjacent(opts,s,x,y,36f)
        assertEquals("bu",adjacent("",-36f))
        assertEquals("",adjacent("bu",36f))
        assertNull(adjacent("bu",35.9f))
        assertNull(adjacent("bi",-36f,26f))
        assertNull(adjacent("",40f))
        assertNull(adjacent("nu",-40f))
        assertNull(adjacent("missing",-90f))
        assertEquals(8,CandidatePanelPolicy.columns(377f,1f))
        assertEquals(5,CandidatePanelPolicy.rows(210f,1f))
    }

    @Test fun downToUpGuardRejectsNewInputEvenWhenVisibleTextAndRawCodeAreIdentical() {
        val base=ImeUiState(inputSessionToken=37, flypyComposingCode="BU",
            flypyCandidates=listOf(FlypyCandidate("不",""),FlypyCandidate("你","")),
            flypy14InputRevision=7L, t9Syllables=listOf("bu","ni"))
        val policy=Flypy14GesturePolicy
        val key=policy.candidateSnapshotKey(base)
        val readings=policy.readingSnapshotKey(base)
        val changed=listOf(base.copy(inputSessionToken=38),base.copy(flypy14InputRevision=9L),
            base.copy(activeSyllable="ni"),base.copy(flypyComposingCode="GU"))
        for (state in changed) {
            assertTrue("candidate guard ${state.flypy14InputRevision}",policy.isGestureStale(key,policy.candidateSnapshotKey(state)))
            assertTrue("reading guard",policy.isReadingGestureStale(readings,policy.readingSnapshotKey(state)))
        }
        assertTrue(policy.isGestureStale(key,policy.candidateSnapshotKey(base.copy(flypyCandidates=base.flypyCandidates.reversed()))))
        assertFalse(policy.isGestureStale(key,policy.candidateSnapshotKey(base)))
    }

    @Test fun flatPlanPreservesEveryLegacyVisibleIndexAndTheEngineOrderMapping() {
        val samples=listOf(
            "不步布部补捕卜怖簿埠哺埔不泥你拟过故顾古".map { it.toString() },
            listOf("你好","布告","补给","拟稿","你","布","补","你","不","保管","你好吗"),
            listOf("近期讲得比较多的一个例子","近期想和你打个招呼","近期讲得比","近期","近","钱","情况"),
            listOf("当然知道呀","当然知道啊","当然知道","当然职大","单","当","当然","当然之道呀","当然之道"),
            List(120) { "组合候选$it" })
        for (w in listOf(320,340,360,375,393,412,480)) for (scale in listOf(0.85f,1f,1.15f,1.35f,1.8f)) {
            val d=2.625f
            fun measure(t:String, size:Float)=t.length*size*scale*d
            for (words in samples) {
                val list=words.map { FlypyCandidate(it,"") }
                val old=Flypy14WidthPolicy.plan(list,(w-24)*d,d,scale,alwaysShowExpandButton=true,
                    measureTextPx={t,_,m -> measure(t,m.textFontSp)})
                val flat=Flypy14WidthPolicy.planFlat(list,(w-12)*d,d,scale,alwaysShowExpandButton=true,
                    measureTextPx={t,_,m -> measure(t,m.textFontSp)})
                fun all(plan:Flypy14StripPlan)=listOfNotNull(plan.primaryChip)+plan.tailChips
                fun full(plan:Flypy14StripPlan)=all(plan).take(plan.firstScreenCount).filterNot{it.isTruncated}.map{it.originalIndex}
                assertTrue("$w/$scale old=${full(old)} new=${full(flat)}",full(flat).containsAll(full(old)))
                assertEquals(0,flat.primaryChip?.originalIndex)
                assertEquals(words.indices.toList(),all(flat).map{it.originalIndex}.sorted())
                all(flat).forEach { assertEquals(words[it.originalIndex],it.fullText) }
                assertTrue(flat.measuredCount<=16)
            }
        }
    }

    @Test fun gestureDirectionRejectsDiagonalMotionAndToleratesVerticalScrolling() {
        val policy=Flypy14GesturePolicy
        assertEquals(Flypy14DragAxis.UNDECIDED,policy.classifyDragAxis(3f,3f,10f))
        assertEquals(Flypy14DragAxis.VERTICAL,policy.classifyDragAxis(8f,38f,10f))
        assertEquals(Flypy14DragAxis.DIAGONAL,policy.classifyDragAxis(38f,31f,10f))
        assertEquals(Flypy14DragAxis.HORIZONTAL,policy.classifyDragAxis(-40f,10f,10f))
    }

    @Test fun releaseUsesDownSnapshotOrCancelsAfterReorder() {
        val state=ImeUiState(inputSessionToken=17,flypyComposingCode="BU",flypy14InputRevision=32,
            flypyCandidates=listOf(FlypyCandidate("不",""),FlypyCandidate("你","")))
        val guard=Flypy14CandidateTouchGuard()
        val actions=mutableListOf<ImeUiAction>()
        guard.beginGesture(state)
        guard.pickCandidate(1,state.copy(flypyCandidates=state.flypyCandidates.reversed())){actions.add(it)}
        assertTrue(actions.isEmpty())
        guard.beginGesture(state)
        guard.pickCandidate(1,state.copy(flypy14InputRevision=33)){actions.add(it)}
        assertTrue(actions.isEmpty())
        guard.beginGesture(state)
        guard.pickCandidate(1,state.copy()){actions.add(it)}
        val pick=actions.single() as ImeUiAction.PickFlypy14Candidate
        assertSame(state,pick.snapshot)
        assertEquals(1,pick.index)
        assertEquals("你",pick.text)
    }

    @Test fun positionFollowsUniqueWordAcrossReorderAndResetsOnAmbiguity() {
        val store=CandidateGridScrollStore()
        val key=CandidateGridScrollKey(7,"BU","ni",CandidateFilter.ALL)
        store.syncInput(7,"BU",true)
        store.save(key,CandidateGridScrollPosition(1,12,"你"))
        fun resolve(vararg words:String)=store.resolve(key,words.size){words[it]}
        assertEquals(2,resolve("泥","拟","你").firstVisibleItemIndex)
        assertEquals(12,resolve("泥","拟","你").firstVisibleItemScrollOffset)
        assertEquals(CandidateGridScrollPosition(),resolve("你","拟","你"))
        assertEquals(CandidateGridScrollPosition(),resolve("泥","拟"))
        assertEquals(CandidateGridScrollPosition(),store.get(key.copy(reading="nu")))
        assertEquals(CandidateGridScrollPosition(),store.get(key.copy(strokePrefix="1")))
        store.syncInput(8,"BU",true)
        assertEquals(CandidateGridScrollPosition(),store.get(key))
    }

    @Test fun onlyEightRecentlyUsedGridPositionsSurviveAndNewInputResetsAll() {
        val store=CandidateGridScrollStore()
        store.syncInput(3,"BU",true)
        fun key(n:Int)=CandidateGridScrollKey(3,"BU","r$n",CandidateFilter.ALL)
        val pos=CandidateGridScrollPosition(3,12,"你")
        repeat(8) {store.save(key(it),pos)}
        assertEquals(pos,store.get(key(0)))
        store.save(key(8),pos)
        assertEquals(pos,store.get(key(0)))
        assertEquals(CandidateGridScrollPosition(),store.get(key(1)))
        store.syncInput(3,"BU",false)
        store.syncInput(3,"BU",true)
        assertEquals(CandidateGridScrollPosition(),store.get(key(0)))
    }

    @Test fun temporaryReadingsShareOriginalGridBaseButNewCharactersAndLocksDoNot() {
        val state=ImeUiState(flypyComposingCode="BU",flypy14BrowseBaseCode="BU",activeInputScheme=InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)
        val ni=state.copy(flypyComposingCode="ni",activeSyllable="ni")
        fun key(s:ImeUiState)=CandidatePanelPolicy.baseCodeKey(s)
        assertEquals(key(state),key(ni))
        assertNotEquals(key(state),key(state.copy(flypyComposingCode="BUC",flypy14BrowseBaseCode="BUC")))
        assertNotEquals(key(state),key(ni.copy(lockedSyllables=listOf("ni"))))
        assertEquals("ni·hao",CandidatePanelPolicy.formatFlypy14ReadingLabel("ni hao"))
    }

    @Test fun longPressOrMultiTouchDoesNotBecomeCandidateTapAtRelease() {
        val policy = Flypy14GesturePolicy
        for (limit in listOf(350L, 500L, 1000L)) {
            assertFalse(policy.shouldCancelCandidateRelease(50L, limit, false))
            assertFalse(policy.shouldCancelCandidateRelease(limit - 1L, limit, false))
            assertTrue(policy.shouldCancelCandidateRelease(limit, limit, false))
            assertTrue(policy.shouldCancelCandidateRelease(limit + 500L, limit, false))
            assertTrue(policy.shouldCancelCandidateRelease(50L, limit, true))
        }
        val state = ImeUiState(flypyComposingCode = "BU",
            flypyCandidates = listOf(FlypyCandidate("不", "")))
        val guard = Flypy14CandidateTouchGuard()
        val actions = mutableListOf<ImeUiAction>()
        guard.beginGesture(state)
        guard.markStale()
        guard.pickCandidate(0, state) { actions.add(it) }
        assertTrue(actions.isEmpty())
        guard.endGesture()
        guard.beginGesture(state)
        guard.pickCandidate(0, state) { actions.add(it) }
        assertEquals("不", (actions.single() as ImeUiAction.PickFlypy14Candidate).text)
        guard.endGesture()
        // Accessibility can activate a candidate without a preceding pointer event.
        guard.pickCandidate(0, state) { actions.add(it) }
        assertEquals(2, actions.size)
    }
}
