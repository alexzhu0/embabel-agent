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
package com.embabel.agent.validation

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.embabel.agent.api.common.autonomy.Autonomy
import com.embabel.agent.api.dsl.Frog
import com.embabel.agent.api.dsl.MagicVictim
import com.embabel.agent.api.dsl.agent
import com.embabel.agent.core.AgentScope
import com.embabel.agent.core.ComputedBooleanCondition
import com.embabel.agent.core.Export
import com.embabel.agent.core.Goal
import com.embabel.agent.core.support.DefaultAgentPlatform
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.spi.validation.DefaultAgentStructureValidator
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.RandomRanker
import com.embabel.agent.test.integration.forAutonomyTesting
import com.embabel.agent.tools.agent.CONFIRMATION_TOOL_NAME
import com.embabel.agent.tools.agent.PerGoalToolFactory
import com.embabel.common.core.validation.ValidationErrorCodes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.context.support.GenericApplicationContext

class DuplicateCapabilityNamesTest {

    private fun validator(): DefaultAgentStructureValidator {
        val ctx = GenericApplicationContext()
        ctx.refresh()
        return DefaultAgentStructureValidator(ctx)
    }

    @Test
    fun `structure validator flags duplicate goal names within an agent scope`() {
        val base = agent("GoalDupAgent", description = "Agent with base action") {
            transformation<UserInput, Frog>(name = "makeFrog") { Frog("Kermit") }
            goal(name = "done", description = "first done", satisfiedBy = Frog::class)
        }
        val duplicateGoals = setOf(
            Goal.createInstance("first done", Frog::class.java).copy(name = "done"),
            Goal.createInstance("second done", MagicVictim::class.java).copy(name = "done"),
        )
        val scope = AgentScope(
            name = base.name,
            description = base.description,
            actions = base.actions,
            goals = duplicateGoals,
            conditions = base.conditions,
        )

        val result = validator().validate(scope)

        assertFalse(result.isValid, "Expected validation failure for duplicate goal name 'done'")
        assertTrue(result.errors.any { it.code == ValidationErrorCodes.DUPLICATE_GOAL_NAME && it.location?.name == "done" })
    }

    @Test
    fun `structure validator flags duplicate condition names within an agent scope`() {
        val base = agent("CondDupAgent", description = "Agent with duplicate conditions") {
            transformation<UserInput, Frog>(name = "makeFrog") { Frog("Kermit") }
            goal(name = "done", description = "done", satisfiedBy = Frog::class)
        }
        val cond1 = ComputedBooleanCondition(name = "ready") { _, _ -> true }
        val cond2 = ComputedBooleanCondition(name = "ready") { _, _ -> false }
        val scope = AgentScope(
            name = base.name,
            description = base.description,
            actions = base.actions,
            goals = base.goals,
            conditions = setOf(cond1, cond2),
        )

        val result = validator().validate(scope)

        assertFalse(result.isValid, "Expected validation failure for duplicate condition name 'ready'")
        assertTrue(result.errors.any { it.code == ValidationErrorCodes.DUPLICATE_CONDITION_NAME && it.location?.name == "ready" })
    }

    @Test
    fun `deploying two agents with the same goal or action name logs a warning naming retained and shadowed agents`() {
        val platform = IntegrationTestUtils.dummyAgentPlatform()
        val zeta = agent("ZetaAgent", description = "Deployed first, loses alphabetically") {
            transformation<UserInput, Frog>(name = "sharedAction") { Frog("Zeta") }
            goal(name = "done", description = "what Zeta means", satisfiedBy = Frog::class)
        }
        val alpha = agent("AlphaAgent", description = "Deployed second, wins alphabetically") {
            transformation<UserInput, Frog>(name = "sharedAction") { Frog("Alpha") }
            goal(name = "done", description = "what Alpha means", satisfiedBy = Frog::class)
        }

        val logger = LoggerFactory.getLogger(DefaultAgentPlatform::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            platform.deploy(zeta)
            platform.deploy(alpha)
        } finally {
            logger.detachAppender(appender)
        }

        assertEquals(2, platform.agents().size)
        assertEquals(1, platform.goals.size)
        assertEquals("what Alpha means", platform.goals.single().description)

        val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        assertTrue(
            warnings.any { it.contains("done") && it.contains("AlphaAgent") && it.contains("ZetaAgent") },
            "Expected WARN log naming goal 'done', retained 'AlphaAgent', and shadowed 'ZetaAgent', got: $warnings",
        )
        assertTrue(
            warnings.any { it.contains("sharedAction") && it.contains("AlphaAgent") && it.contains("ZetaAgent") },
            "Expected WARN log naming action 'sharedAction', got: $warnings",
        )
    }

    @Test
    fun `PerGoalToolFactory warns and deduplicates when distinct goals collapse onto the same published tool name`() {
        val platform = IntegrationTestUtils.dummyAgentPlatform()
        val alphaWizard = agent("AlphaWizard", description = "First wizard") {
            transformation<UserInput, Frog>(name = "stepA") { Frog("A") }
            goal(
                name = "com.embabel.probe.alpha.Wizard.done",
                description = "Alpha wizard goal",
                satisfiedBy = Frog::class,
                export = Export(remote = true, startingInputTypes = setOf(MagicVictim::class.java)),
            )
        }
        val betaWizard = agent("BetaWizard", description = "Second wizard") {
            transformation<UserInput, Frog>(name = "stepB") { Frog("B") }
            goal(
                name = "com.embabel.probe.beta.Wizard.done",
                description = "Beta wizard goal",
                satisfiedBy = Frog::class,
                export = Export(remote = true, startingInputTypes = setOf(MagicVictim::class.java)),
            )
        }
        val confirmCollision = agent("ConfirmCollision", description = "Explicitly collides with _confirm") {
            transformation<UserInput, Frog>(name = "stepC") { Frog("C") }
            goal(
                name = "ConfirmCollision.confirmGoal",
                description = "Collides with platform _confirm",
                satisfiedBy = Frog::class,
                export = Export(
                    name = CONFIRMATION_TOOL_NAME,
                    remote = true,
                    startingInputTypes = setOf(MagicVictim::class.java),
                ),
            )
        }
        platform.deploy(alphaWizard)
        platform.deploy(betaWizard)
        platform.deploy(confirmCollision)

        val autonomy = Autonomy(platform, RandomRanker(), forAutonomyTesting())
        val logger = LoggerFactory.getLogger(PerGoalToolFactory::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val allTools = try {
            PerGoalToolFactory(autonomy, "testApp").allTools(remoteOnly = false, listeners = emptyList())
        } finally {
            logger.detachAppender(appender)
        }

        val names = allTools.map { it.definition.name }
        assertEquals(names.toSet().size, names.size, "Published tool names must be unique: $names")

        val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        assertTrue(
            warnings.any { it.contains("testApp_Wizard_done") },
            "Expected WARN log for colliding goal tool name 'testApp_Wizard_done', got: $warnings",
        )
        assertTrue(
            warnings.any { it.contains(CONFIRMATION_TOOL_NAME) },
            "Expected WARN log for goal tool colliding with '$CONFIRMATION_TOOL_NAME', got: $warnings",
        )
    }

    @Test
    fun `PerGoalToolFactory returns empty tool list when all exported goal tools collide with reserved platform tools`() {
        val platform = IntegrationTestUtils.dummyAgentPlatform()
        val onlyColliding = agent("OnlyConfirmCollision", description = "Only exported goal collides with _confirm") {
            transformation<UserInput, Frog>(name = "stepOnly") { Frog("C") }
            goal(
                name = "OnlyConfirmCollision.confirmGoal",
                description = "Collides with platform _confirm",
                satisfiedBy = Frog::class,
                export = Export(
                    name = CONFIRMATION_TOOL_NAME,
                    remote = true,
                    startingInputTypes = setOf(MagicVictim::class.java),
                ),
            )
        }
        platform.deploy(onlyColliding)

        val autonomy = Autonomy(platform, RandomRanker(), forAutonomyTesting())
        val allTools = PerGoalToolFactory(autonomy, "testApp").allTools(remoteOnly = false, listeners = emptyList())

        assertTrue(
            allTools.isEmpty(),
            "Must not publish orphan HITL continuation tools when zero non-colliding goal tools remain, got: ${allTools.map { it.definition.name }}",
        )
    }
}
