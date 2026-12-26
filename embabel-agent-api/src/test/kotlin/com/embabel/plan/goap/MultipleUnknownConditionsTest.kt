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
package com.embabel.plan.goap

import com.embabel.plan.common.condition.ConditionAction
import com.embabel.plan.common.condition.ConditionDetermination
import com.embabel.plan.common.condition.ConditionGoal
import com.embabel.plan.common.condition.ConditionWorldState
import com.embabel.plan.common.condition.WorldStateDeterminer
import com.embabel.plan.goap.astar.AStarGoapPlanner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MultipleUnknownConditionsTest {

    @Test
    fun `multiple irrelevant unknown conditions do not crash or trigger condition evaluation`() {
        val evaluated = mutableListOf<String>()
        val determiner = object : WorldStateDeterminer {
            override fun determineWorldState(): ConditionWorldState =
                ConditionWorldState(
                    mapOf(
                        "start" to ConditionDetermination.TRUE,
                        "goal" to ConditionDetermination.FALSE,
                        "expensiveIrrelevant1" to ConditionDetermination.UNKNOWN,
                        "expensiveIrrelevant2" to ConditionDetermination.UNKNOWN,
                        "expensiveIrrelevant3" to ConditionDetermination.UNKNOWN,
                    )
                )

            override fun determineCondition(condition: String): ConditionDetermination {
                evaluated += condition
                return ConditionDetermination.FALSE
            }
        }

        val step = ConditionAction(
            name = "step",
            preconditions = mapOf("start" to ConditionDetermination.TRUE),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val goal = ConditionGoal(name = "goal", preconditions = mapOf("goal" to ConditionDetermination.TRUE))

        val plan = AStarGoapPlanner(determiner).planToGoal(listOf(step), goal)

        assertNotNull(plan)
        assertEquals(listOf("step"), plan!!.actions.map { it.name })
        assertTrue(evaluated.isEmpty(), "Irrelevant unknowns must never be evaluated, but evaluated: $evaluated")
    }

    @Test
    fun `evaluates only the relevant unknown condition when paired with irrelevant unknowns`() {
        val evaluated = mutableListOf<String>()
        val determiner = object : WorldStateDeterminer {
            override fun determineWorldState(): ConditionWorldState =
                ConditionWorldState(
                    mapOf(
                        "hasFastPass" to ConditionDetermination.UNKNOWN,
                        "unrelatedUnknown" to ConditionDetermination.UNKNOWN,
                        "goal" to ConditionDetermination.FALSE,
                    )
                )

            override fun determineCondition(condition: String): ConditionDetermination {
                evaluated += condition
                return when (condition) {
                    "hasFastPass" -> ConditionDetermination.TRUE
                    else -> ConditionDetermination.FALSE
                }
            }
        }

        val fastRoute = ConditionAction(
            name = "fastRoute",
            preconditions = mapOf("hasFastPass" to ConditionDetermination.TRUE),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val slowRoute = ConditionAction(
            name = "slowRoute",
            preconditions = emptyMap(),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 5.0 },
        )
        val goal = ConditionGoal(name = "goal", preconditions = mapOf("goal" to ConditionDetermination.TRUE))

        val plan = AStarGoapPlanner(determiner).planToGoal(listOf(fastRoute, slowRoute), goal)

        assertNotNull(plan)
        assertEquals(listOf("fastRoute"), plan!!.actions.map { it.name })
        assertEquals(listOf("hasFastPass"), evaluated)
    }

    @Test
    fun `conjunction of two unknown conditions short-circuits when first evaluates to FALSE`() {
        val evaluated = mutableListOf<String>()
        val determiner = object : WorldStateDeterminer {
            override fun determineWorldState(): ConditionWorldState =
                ConditionWorldState(
                    mapOf(
                        "authOk" to ConditionDetermination.UNKNOWN,
                        "quotaOk" to ConditionDetermination.UNKNOWN,
                        "goal" to ConditionDetermination.FALSE,
                    )
                )

            override fun determineCondition(condition: String): ConditionDetermination {
                evaluated += condition
                return when (condition) {
                    "authOk" -> ConditionDetermination.FALSE
                    "quotaOk" -> ConditionDetermination.TRUE
                    else -> ConditionDetermination.UNKNOWN
                }
            }
        }

        val directUse = ConditionAction(
            name = "directUse",
            preconditions = mapOf(
                "authOk" to ConditionDetermination.TRUE,
                "quotaOk" to ConditionDetermination.TRUE,
            ),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val fallback = ConditionAction(
            name = "fallback",
            preconditions = emptyMap(),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 10.0 },
        )
        val goal = ConditionGoal(name = "goal", preconditions = mapOf("goal" to ConditionDetermination.TRUE))

        val plan = AStarGoapPlanner(determiner).planToGoal(listOf(directUse, fallback), goal)

        assertNotNull(plan)
        assertEquals(listOf("fallback"), plan!!.actions.map { it.name })
        assertEquals(
            listOf("authOk"),
            evaluated,
            "Once authOk is FALSE, quotaOk cannot enable directUse so it must not be evaluated",
        )
    }

    @Test
    fun `conjunction of two unknown conditions evaluates both when both are TRUE and unlocks plan`() {
        val evaluated = mutableListOf<String>()
        val determiner = object : WorldStateDeterminer {
            override fun determineWorldState(): ConditionWorldState =
                ConditionWorldState(
                    mapOf(
                        "authOk" to ConditionDetermination.UNKNOWN,
                        "quotaOk" to ConditionDetermination.UNKNOWN,
                        "goal" to ConditionDetermination.FALSE,
                    )
                )

            override fun determineCondition(condition: String): ConditionDetermination {
                evaluated += condition
                return ConditionDetermination.TRUE
            }
        }

        // Notice there is NO fallback here: directPlan is null, and only (TRUE, TRUE) has a valid plan!
        val gatedAction = ConditionAction(
            name = "gatedAction",
            preconditions = mapOf(
                "authOk" to ConditionDetermination.TRUE,
                "quotaOk" to ConditionDetermination.TRUE,
            ),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val goal = ConditionGoal(name = "goal", preconditions = mapOf("goal" to ConditionDetermination.TRUE))

        val plan = AStarGoapPlanner(determiner).planToGoal(listOf(gatedAction), goal)

        assertNotNull(plan, "Should unlock gatedAction when both unknown preconditions evaluate to TRUE")
        assertEquals(listOf("gatedAction"), plan!!.actions.map { it.name })
        assertEquals(setOf("authOk", "quotaOk"), evaluated.toSet())
    }

    @Test
    fun `single unknown condition where only TRUE makes goal reachable still evaluates condition`() {
        val evaluated = mutableListOf<String>()
        val determiner = object : WorldStateDeterminer {
            override fun determineWorldState(): ConditionWorldState =
                ConditionWorldState(
                    mapOf(
                        "ready" to ConditionDetermination.UNKNOWN,
                        "goal" to ConditionDetermination.FALSE,
                    )
                )

            override fun determineCondition(condition: String): ConditionDetermination {
                evaluated += condition
                return ConditionDetermination.TRUE
            }
        }

        val finish = ConditionAction(
            name = "finish",
            preconditions = mapOf("ready" to ConditionDetermination.TRUE),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val goal = ConditionGoal(name = "goal", preconditions = mapOf("goal" to ConditionDetermination.TRUE))

        val plan = AStarGoapPlanner(determiner).planToGoal(listOf(finish), goal)

        assertNotNull(plan, "Should evaluate 'ready' even when FALSE and UNKNOWN both yield null plans")
        assertEquals(listOf("finish"), plan!!.actions.map { it.name })
        assertEquals(listOf("ready"), evaluated)
    }

    @Test
    fun `terminates cleanly when determineCondition still returns UNKNOWN for multiple conditions`() {
        val evaluated = mutableListOf<String>()
        val determiner = object : WorldStateDeterminer {
            override fun determineWorldState(): ConditionWorldState =
                ConditionWorldState(
                    mapOf(
                        "c1" to ConditionDetermination.UNKNOWN,
                        "c2" to ConditionDetermination.UNKNOWN,
                        "goal" to ConditionDetermination.FALSE,
                    )
                )

            override fun determineCondition(condition: String): ConditionDetermination {
                evaluated += condition
                return ConditionDetermination.UNKNOWN
            }
        }

        val gated = ConditionAction(
            name = "gated",
            preconditions = mapOf(
                "c1" to ConditionDetermination.TRUE,
                "c2" to ConditionDetermination.TRUE,
            ),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val goal = ConditionGoal(name = "goal", preconditions = mapOf("goal" to ConditionDetermination.TRUE))

        val plan = AStarGoapPlanner(determiner).planToGoal(listOf(gated), goal)

        assertNull(plan)
        assertTrue(evaluated.size <= 2)
    }

    @Test
    fun `multi-step mixed-polarity chain with more than 6 relevant unknown conditions resolves lazily to valid plan`() {
        val evaluated = mutableListOf<String>()
        val determiner = object : WorldStateDeterminer {
            override fun determineWorldState(): ConditionWorldState =
                ConditionWorldState(
                    mapOf(
                        "c1" to ConditionDetermination.UNKNOWN,
                        "c2" to ConditionDetermination.UNKNOWN,
                        "c3" to ConditionDetermination.UNKNOWN,
                        "c4" to ConditionDetermination.UNKNOWN,
                        "c5" to ConditionDetermination.UNKNOWN,
                        "c6" to ConditionDetermination.UNKNOWN,
                        "c7" to ConditionDetermination.UNKNOWN,
                        "c8" to ConditionDetermination.UNKNOWN,
                        "mid" to ConditionDetermination.FALSE,
                        "goal" to ConditionDetermination.FALSE,
                    )
                )

            override fun determineCondition(condition: String): ConditionDetermination {
                evaluated += condition
                return when (condition) {
                    "c1" -> ConditionDetermination.TRUE
                    "c2" -> ConditionDetermination.FALSE
                    else -> ConditionDetermination.FALSE
                }
            }
        }

        val step1 = ConditionAction(
            name = "step1",
            preconditions = mapOf("c1" to ConditionDetermination.TRUE),
            effects = mapOf("mid" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val alternatives = (3..8).map { i ->
            ConditionAction(
                name = "alt$i",
                preconditions = mapOf("c$i" to ConditionDetermination.TRUE),
                effects = mapOf("mid" to ConditionDetermination.TRUE),
                cost = { 2.0 },
            )
        }
        val step2 = ConditionAction(
            name = "step2",
            preconditions = mapOf(
                "mid" to ConditionDetermination.TRUE,
                "c2" to ConditionDetermination.FALSE,
            ),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val goal = ConditionGoal(name = "goal", preconditions = mapOf("goal" to ConditionDetermination.TRUE))

        val plan = AStarGoapPlanner(determiner).planToGoal(listOf(step1) + alternatives + step2, goal)

        assertNotNull(plan, "Should find 2-step plan across >6 relevant unknowns with mixed TRUE/FALSE polarities")
        assertEquals(listOf("step1", "step2"), plan!!.actions.map { it.name })
        assertEquals(
            setOf("c1", "c2"),
            evaluated.toSet(),
            "Once c1=TRUE and c2=FALSE unlock optimal step1->step2, higher-cost alt3..alt8 unknowns must not be evaluated",
        )
    }
}
