/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.agent.config.models.zai

import com.embabel.agent.spi.LlmService
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.Thinking
import com.embabel.common.core.thinking.ThinkingOrigin
import com.embabel.common.core.thinking.ThinkingTagType
import com.embabel.common.util.ObjectProviders
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.beans.factory.support.DefaultListableBeanFactory

class ZaiThinkingControlTest {

    @Test
    fun `enabled thinking sends thinking type enabled in OpenAI extraBody`() {
        val converted = ZaiOptionsConverter.convertOptions(
            LlmOptions().withThinking(Thinking.withTokenBudget(2048)),
            "glm-5.2",
        ) as OpenAiChatOptions

        assertEquals(
            mapOf("thinking" to mapOf("type" to "enabled")),
            converted.extraBody,
        )
    }

    @Test
    fun `disabled thinking sends thinking type disabled even when extraction is stacked on top`() {
        val plainOptOut = ZaiOptionsConverter.convertOptions(
            LlmOptions().withoutThinking(),
            "glm-5.2",
        ) as OpenAiChatOptions
        assertEquals(
            mapOf("thinking" to mapOf("type" to "disabled")),
            plainOptOut.extraBody,
        )

        val optOutWithExtraction = LlmOptions().withoutThinking().let {
            it.withThinking(it.thinking!!.applyExtraction())
        }
        val convertedWithExtraction = ZaiOptionsConverter.convertOptions(
            optOutWithExtraction,
            "glm-5.2",
        ) as OpenAiChatOptions
        assertEquals(
            mapOf("thinking" to mapOf("type" to "disabled")),
            convertedWithExtraction.extraBody,
        )
    }

    @Test
    fun `unspecified or extraction-only thinking omits extraBody thinking field`() {
        val unspecified = ZaiOptionsConverter.convertOptions(
            LlmOptions(),
            "glm-5.2",
        ) as OpenAiChatOptions
        assertTrue(unspecified.extraBody.isNullOrEmpty())

        val extractionOnly = ZaiOptionsConverter.convertOptions(
            LlmOptions().withThinking(Thinking.withExtraction()),
            "glm-5.2",
        ) as OpenAiChatOptions
        assertTrue(extractionOnly.extraBody.isNullOrEmpty())
    }

    @Test
    fun `all registered Zai GLM models advertise thinking support`() {
        val beanFactory = DefaultListableBeanFactory()
        val config = ZaiModelsConfig(
            envBaseUrl = null,
            envApiKey = "test-zai-key",
            observationRegistry = ObjectProviders.empty(),
            properties = ZaiProperties(),
            configurableBeanFactory = beanFactory,
            restClientBuilder = ObjectProviders.empty(),
            webClientBuilder = ObjectProviders.empty(),
        )

        val init = config.zaiModelsInitializer()
        assertTrue(init.registeredLlms.isNotEmpty())

        for (registered in init.registeredLlms) {
            val llm = beanFactory.getBean(registered.beanName, LlmService::class.java)
            assertTrue(
                llm.supportsThinking(),
                "Expected Z.ai model ${registered.beanName} (${registered.modelId}) to report supportsThinking() == true",
            )
        }
    }

    @Test
    fun `registered Zai SpringAiLlmService extracts native thinking blocks from Spring AI reasoningContent metadata`() {
        val beanFactory = DefaultListableBeanFactory()
        val config = ZaiModelsConfig(
            envBaseUrl = null,
            envApiKey = "test-zai-key",
            observationRegistry = ObjectProviders.empty(),
            properties = ZaiProperties(),
            configurableBeanFactory = beanFactory,
            restClientBuilder = ObjectProviders.empty(),
            webClientBuilder = ObjectProviders.empty(),
        )
        val init = config.zaiModelsInitializer()
        val llm = beanFactory.getBean(init.registeredLlms.first().beanName, SpringAiLlmService::class.java)

        val withReasoning = ChatResponse(
            listOf(
                Generation(
                    AssistantMessage.builder()
                        .content("42")
                        .properties(mapOf("reasoningContent" to "Step 1: analyze input. Step 2: compute 6 * 7 = 42."))
                        .build()
                )
            )
        )
        val blocks = llm.nativeThinkingExtractor.extract(withReasoning)
        assertEquals(1, blocks.size, "Expected native ThinkingBlock extracted from reasoningContent metadata")
        assertEquals("Step 1: analyze input. Step 2: compute 6 * 7 = 42.", blocks.single().content)
        assertEquals(ThinkingTagType.NO_PREFIX, blocks.single().tagType)
        assertEquals(ThinkingOrigin.NATIVE, blocks.single().origin)

        val withBlankReasoning = ChatResponse(
            listOf(
                Generation(
                    AssistantMessage.builder()
                        .content("42")
                        .properties(mapOf("reasoningContent" to ""))
                        .build()
                )
            )
        )
        assertTrue(llm.nativeThinkingExtractor.extract(withBlankReasoning).isEmpty())
    }
}
