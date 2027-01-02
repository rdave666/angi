package com.example.angi.ui.chat

import com.example.angi.domain.conversation.GenerationState
import com.example.angi.domain.tools.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the pure logic behind the chat UI audit fixes.
 * No Compose UI harness and no ChatViewModel collector test: the ViewModel
 * is coupled to the AngiApp singleton graph, so exercising its init-job
 * cancellation needs a Robolectric application setup beyond this scope.
 * The cancellation itself is structural (initJob?.cancel() before re-init,
 * collectors are children of that job) and is verified by source inspection.
 */
class ChatUiAuditTest {

    @Test
    fun `last item index comes from message count plus generating indicator`() {
        // Non-empty, no streaming item: last message.
        assertEquals(4, chatLastItemIndex(messageCount = 5, hasGeneratingIndicator = false))
        // Non-empty, streaming item appended after the last message.
        assertEquals(5, chatLastItemIndex(messageCount = 5, hasGeneratingIndicator = true))
        // Single message.
        assertEquals(0, chatLastItemIndex(messageCount = 1, hasGeneratingIndicator = false))
        assertEquals(1, chatLastItemIndex(messageCount = 1, hasGeneratingIndicator = true))
        // Empty state: placeholder occupies index 0, streaming item follows it.
        assertEquals(0, chatLastItemIndex(messageCount = 0, hasGeneratingIndicator = false))
        assertEquals(1, chatLastItemIndex(messageCount = 0, hasGeneratingIndicator = true))
    }

    @Test
    fun `auto-scroll follows latest only while near bottom`() {
        assertTrue(shouldFollowLatest(isNearBottom = true))
        assertFalse(shouldFollowLatest(isNearBottom = false))
    }

    @Test
    fun `failed generation is not busy so unload stays enabled`() {
        assertFalse(isGenerationBusy(GenerationState.Idle))
        assertFalse(isGenerationBusy(GenerationState.Failed("boom")))
        assertTrue(isGenerationBusy(GenerationState.Preparing("working")))
        assertTrue(isGenerationBusy(GenerationState.Generating("partial", tokensCount = 1)))
        assertTrue(isGenerationBusy(GenerationState.ExecutingTool("tool")))
        assertTrue(
            isGenerationBusy(
                GenerationState.AwaitingConfirmation(
                    toolCall = ToolCall(id = "1", name = "tool", arguments = emptyMap()),
                    toolName = "tool"
                )
            )
        )
        assertTrue(isGenerationBusy(GenerationState.Stopping))
    }
}
