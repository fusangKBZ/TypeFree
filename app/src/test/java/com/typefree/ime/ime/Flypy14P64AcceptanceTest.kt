package com.typefree.ime.ime

import com.typefree.ime.ime.engine.Flypy14SlotCharIndex
import org.junit.Assert.*
import org.junit.Test

class Flypy14P64AcceptanceTest {
    @Test fun extraCharactersHaveMatchingPriorsAndNeverMoveTheOriginalEighty() {
        val index=Flypy14DecoderTest.index
        for((slot,ch) in mapOf("TJ" to '碳',"TU" to '渔',"GC" to '簋')) {
            val (old,prior)=index.charsAndPriorsForSlot(slot[0],slot[1])
            val (expanded,all)=index.charsAndPriorsForSlot(slot[0],slot[1],100)
            assertEquals(80,old.length)
            assertTrue(expanded.startsWith(old))
            assertTrue(expanded.indexOf(ch) in 80..99)
            assertEquals(expanded.length,all.size)
            assertEquals(expanded.length,expanded.toSet().size)
            assertArrayEquals(prior,all.copyOf(80),0f)
            assertEquals(old,index.charsForSlot(slot[0],slot[1]))
        }
    }
    @Test fun bothSlotCachesInvalidateOnReload(){
        val ix=Flypy14SlotCharIndex()
        for(c in listOf("碳","炭")){
            ix.loadFromLines(sequenceOf("...",c+"\ttan\t10000"))
            for(width in listOf(100,80,100)){
                assertEquals(c,ix.charsForSlot('T','J',width))
            }
        }
    }
    @Test fun expandedSentenceKeepsBridgesSeparateFromPairs(){
        val ix=Flypy14DecoderTest.index
        assertNull(ix.resolveBeamInputsForRawCode("TUTJ",maxCharsPerSlot=100))
        val before=ix.resolveBeamInputsForRawCode("TUTJGC")!!
        val after=ix.resolveBeamInputsForRawCode("TUTJGC",maxCharsPerSlot=100)!!
        assertEquals(before.bridgeWords,after.bridgeWords)
        assertEquals(3,after.slotCharLists.size)
        for(i in 0..2){
            assertTrue(after.slotCharLists[i].startsWith(before.slotCharLists[i]))
            assertEquals(after.slotCharLists[i].length,after.slotPriors[i].size)
        }
    }
}
