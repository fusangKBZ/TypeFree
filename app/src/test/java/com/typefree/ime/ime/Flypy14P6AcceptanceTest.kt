package com.typefree.ime.ime

import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.*
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.*
import org.junit.Assert.*
import org.junit.Test

class Flypy14P6AcceptanceTest {

    companion object {
        private val decoder by lazy {
            java.io.File("src/main/assets/predict/flypy14_lm.tsv").useLines { Flypy14Decoder.load(it) }
        }
    }
    private val scheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
    private val meta = "不部比你步布笔拟泥补尼".mapIndexed { i,c ->
        RimeCandidate(c.toString(), "bu bu bi ni bu bu bi ni ni bu ni".split(" ")[i], isFullCoverage=true)
    }
    private val list: List<FlypyCandidate> = meta.map { FlypyCandidate(it.text,"") }
    private val map: IntArray = IntArray(list.size) { it }
    private val context = "好的，谢谢"
    private var nativePage = meta
    private val fake = FakeRimeClient { RimeContextSnapshot(preedit="BU",rawInput="BU",candidates=nativePage) }
    private val jobs = java.util.concurrent.LinkedBlockingQueue<Runnable>()
    private fun ime(scorer: NeuralSentenceScorer? = null) =
        RimeInputEngine(rimeBridge=fake, initialScheme=scheme, neuralSentenceScorer=scorer,
            neuralBeamDecoder=null, neuralAsyncDispatcher={jobs.add(it)}).apply {
            flypy14Decoder = decoder
            surroundingContextProvider={context}
        }
    private fun type(e:RimeInputEngine):List<String> {
        e.clear()
        "BU".forEach { e.onKey(KeyInput.CharKey(it)) }
        return visible(e)
    }
    private fun visible(e:RimeInputEngine)=e.state.value.candidates.map { it.text }
    private fun drain(){ while(jobs.isNotEmpty()) jobs.remove().run() }
    private val keep = NeuralSentenceScorer { _,texts -> FloatArray(texts.size){-it.toFloat()} }
    @org.junit.After fun cleanup(){
        Flypy14Timing.setEnabled(false)
        Flypy14Timing.resetClock()
    }
    @Test fun instantDoesNotChangePoolAndRespectsMetaAndNativeIndices(){
        val before=list.toList()
        val (ranked,ids)=Flypy14InstantRanker.rank(decoder,"BU",context,list,map,meta)
        assertEquals("你",ranked[0].text)
        assertEquals(3,ids[0])
        assertEquals(before,list)
        assertEquals(list.indices.toList(),map.toList())
        assertEquals(map.toList(),ids.sorted())
        assertEquals(10,ids[10])
        ids.forEachIndexed { n,v -> assertEquals(list[v],ranked[n]) }
        val bad=meta.toMutableList()
        bad[3]=bad[3].copy(isFullCoverage=false)
        val invalid=map.copyOf().also {it[0]=-1;it[2]=99}
        val checked=Flypy14InstantRanker.rank(decoder,"BU",context,list,invalid,bad)
        for(j in listOf(0,2,3,10)) assertEquals(list[j],checked.first[j])
    }
    @Test fun noInstantForUnusableContextOrIneligibleKeys(){
        for (c in listOf(null,"","   ","你好。","Hello","测试A","123"))
            assertSame(list,Flypy14InstantRanker.rank(decoder,"BU",c,list,map,meta).first)
        for(k in listOf("bu","B","BUU",";B","B'","BUbu",""))
            assertSame(list,Flypy14InstantRanker.rank(decoder,k,context,list,map,meta).first)
        assertSame(list,Flypy14InstantRanker.rank(null,"BU",context,list,map,meta).first)
    }
    @Test fun withoutModelSpaceAndTapCommitCorrectNativeCandidates(){
        val e=ime()
        assertEquals("你",type(e).first())
        assertEquals("你",(e.onKey(KeyInput.Space) as EngineResult.Commit).text)
        assertEquals(3,fake.lastSelectedIndex)
        val v=type(e)
        val n=v.indexOf("不")
        assertTrue(n>0)
        assertEquals("不",(e.select(n) as EngineResult.Commit).text)
        assertEquals(0,fake.lastSelectedIndex)
    }
    @Test fun switchFixedOrderIncognitoAndDisabledPersonalizationAreEffective(){
        val e=ime()
        e.flypy14InstantEnabled=false
        val base=type(e)
        assertEquals("不",base.first())
        e.flypy14InstantEnabled=true
        assertNotEquals(base,type(e))
        e.setFixedCandidateOrder(true)
        assertEquals(base,type(e))
        e.setFixedCandidateOrder(false)
        e.setIncognitoMode(true)
        assertEquals(base,type(e))
        e.setIncognitoMode(false)
        e.allowPersonalization={false}
        assertEquals(base,type(e))
    }
    @Test fun pairwiseAndUserSelectionOverrideInstantScores(){
        val h=SelectionHistory()
        val e=ime().apply {selectionHistory=h}
        h.recordPairwise(scheme.name+":BU","部",listOf("步","布"),2,true,context)
        e.flypy14InstantEnabled=false
        val base=type(e)
        e.flypy14InstantEnabled=true
        assertEquals(base,type(e))
        val winner=base.indexOf("部")
        assertEquals("部",(e.select(winner) as EngineResult.Commit).text)
        assertTrue(h.exportLines().isNotEmpty())
        val learned=type(e)
        e.flypy14InstantEnabled=false
        assertEquals(learned,type(e))
        h.clear()
        e.flypy14InstantEnabled=true
        assertEquals("你",type(e).first())
    }
    @Test fun browsingAndLockingKeepsSelectedReading(){
        val e=ime()
        assertEquals("你",type(e).first())
        // Simulate the locked Rime page, whose indices start again at zero.
        nativePage=meta.filter { it.comment=="bu" }
        e.browseSyllable("bu")
        assertEquals("bu",e.state.value.activeSyllable)
        assertTrue(visible(e).isNotEmpty())
        assertFalse(visible(e).contains("你"))
        assertTrue(visible(e).all { s -> meta.any {it.text==s && it.comment=="bu"} })
        val v=visible(e).first()
        assertEquals(v,(e.select(0) as EngineResult.Commit).text)
        assertEquals(nativePage.indexOfFirst{it.text==v},fake.lastSelectedIndex)
    }
    @Test fun finalRankingUsesOriginalOrderEvenWhenNoChange(){
        var seen=listOf<String>()
        val e=ime(NeuralSentenceScorer { _,texts -> seen=texts;FloatArray(texts.size){-it.toFloat()} })
        assertEquals("你",type(e).first())
        drain()
        assertEquals("不",seen.first())
        assertEquals("不",visible(e).first())
        assertEquals("不",(e.onKey(KeyInput.Space) as EngineResult.Commit).text)
        assertEquals(0,fake.lastSelectedIndex)
    }
    @Test fun missingScoreFreezeAndLateResponsePreserveImmediateResult(){
        val no=ime(NeuralSentenceScorer{_,_->FloatArray(0)})
        val early=type(no)
        assertEquals("你",early.first())
        drain()
        assertEquals(early,visible(no))
        val e=ime(keep)
        val first=type(e)
        assertTrue(jobs.isNotEmpty())
        e.freezeCandidates()
        drain()
        assertEquals(first,visible(e))
        Flypy14Timing.setEnabled(true)
        type(e)
        Thread.sleep(210)
        drain()
        assertEquals(first,visible(e))
        checkSummary("超时 1")
    }
    private fun checkSummary(vararg bits:String){
        val text=Flypy14Timing.summary()
        for(s in bits)assertTrue("Missing $s in $text",s in text)
    }
    @Test fun timingIgnoresEmptyLateAndInvalidAndMeasuresTouchVersions(){
        val f=Flypy14Timing
        f.setEnabled(false)
        assertFalse(f.enabled)
        var now=0L
        f.clockNs={now}
        f.begin(0,true,0)
        f.setEnabled(true)
        f.begin(1,false,0); f.immediate(1,list)
        f.begin(2,true,0); f.immediate(2,emptyList()); f.queued(2)
        f.begin(3,true,0); f.published(2,list)
        now=500000L
        f.immediate(3,list); f.queued(3)
        now=10000000L
        f.started(3); f.drawn(list); f.drawn(list)
        now=50000000L
        f.touch(); f.touch()
        val late=list.reversed()
        now=100000000L
        f.scored(3); f.published(3,late); f.timeout(3); f.drawn(late)
        now=180000000L
        f.commit(late,200); f.commit(late,1); f.commit(late,1)
        checkSummary("代次: 2","即时可用 1","旧代取消 1","发布 1","超时 0","1/1/1/1, 0","0/0/1/1, 0",
            "首绘 10.0/10.0","首触 50.0/50.0","提交 180.0/180.0","首触绘/提版本不同 1","同版 1","非首位 1")
        assertFalse(f.summary().contains("拟"))
        f.setEnabled(false); f.setEnabled(true)
        checkSummary("代次: 0","首绘 -/-","提交 -/-")
    }
    @Test fun engineMeasuresCommitAndSuppressesPrivateOrFixedEvents(){
        val e=ime()
        val f=Flypy14Timing
        f.setEnabled(true)
        type(e)
        f.drawn(e.state.value.candidates)
        f.touch()
        e.onKey(KeyInput.Space)
        checkSummary("代次: 2","首位 1","同版 1")
        type(e)
        e.select(1)
        checkSummary("非首位 1")
        e.setIncognitoMode(true)
        type(e)
        f.touch()
        e.onKey(KeyInput.Space)
        e.setIncognitoMode(false)
        e.setFixedCandidateOrder(true)
        type(e)
        e.setFixedCandidateOrder(false)
        e.allowPersonalization={false}
        type(e)
        checkSummary("代次: 4","首位 1","非首位 1")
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
}
