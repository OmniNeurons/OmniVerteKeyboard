package org.futo.voiceinput.shared.gemini

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GeminiTranslateTest {
    @Test
    fun promptNamesTheTargetAndKeepsTheGuards() {
        val p = GeminiTranslate.systemPrompt("English")
        assertTrue(p.startsWith("Render the user's text in English. "))
        assertTrue("already in English, just fix" in p)
        assertTrue("'MasterDrive'" in p)
        assertTrue("never a question" in p)
        assertFalse("glossary" in p)
    }

    @Test
    fun glossaryIsAppendedOnlyWhenThereAreTerms() {
        assertEquals("", GeminiTranslate.glossaryClause(listOf(" ", "")))
        val p = GeminiTranslate.systemPrompt("English", listOf("OmniVerte", " FUTO ", "OmniVerte"))
        assertTrue(p.endsWith("\n- OmniVerte\n- FUTO"))
    }

    @Test
    fun requestCarriesPromptTextAndTemperature() {
        val req = GeminiTranslate.buildRequest("Привет, как дела?", "English")
        val sys = req["systemInstruction"]!!.jsonObject["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertEquals(GeminiTranslate.systemPrompt("English"), sys)
        val user = req["contents"]!!.jsonArray[0].jsonObject
        assertEquals("user", user["role"]!!.jsonPrimitive.content)
        assertEquals("Привет, как дела?", user["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("0.2", req["generationConfig"]!!.jsonObject["temperature"]!!.jsonPrimitive.content)
    }

    @Test
    fun parsesAndJoinsCandidateParts() {
        val body = """{"candidates":[{"content":{"role":"model","parts":[{"text":"Hi, "},{"text":"how are you?\n"}]}}]}"""
        assertEquals("Hi, how are you?", GeminiTranslate.parseResponse(body))
    }

    @Test
    fun emptyOrBrokenResponseIsAResponseError() {
        for (body in listOf("""{"candidates":[]}""", """{"promptFeedback":{"blockReason":"OTHER"}}""", "not json")) {
            try {
                GeminiTranslate.parseResponse(body)
                fail("expected an exception for $body")
            } catch (e: GeminiLiveException) {
                assertEquals(GeminiLiveException.Kind.RESPONSE, e.kind)
            }
        }
    }
}
