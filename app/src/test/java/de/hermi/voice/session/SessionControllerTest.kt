package de.hermi.voice.session

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionControllerTest {

    @Test
    fun modelsSurviveTheServerHistory() {
        val local = listOf(
            ChatMessage("user", "Hi", 1),
            ChatMessage("assistant", "Ja", 2, "model-a"),
            ChatMessage("assistant", "Ja", 3, "model-b"),
            ChatMessage("assistant", "Alt", 4)
        )
        val server = listOf(
            ChatMessage("user", "Hi", 10),
            ChatMessage("assistant", "Ja ", 20),
            ChatMessage("assistant", "Ja", 30),
            ChatMessage("assistant", "Alt", 40),
            ChatMessage("assistant", "Neu", 50)
        )
        assertEquals(
            listOf(null, "model-a", "model-b", null, null),
            SessionController.keepModels(server, local).map { it.model }
        )
    }
}
