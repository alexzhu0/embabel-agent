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

import com.embabel.common.util.loggerFor
import com.embabel.plan.Action
import com.embabel.plan.Goal
import com.embabel.plan.common.condition.*
import java.util.PriorityQueue

/**
 * Abstract class for a Goap planner with common optimization.
 */
abstract class OptimizingGoapPlanner(
    worldStateDeterminer: WorldStateDeterminer,
) : AbstractConditionPlanner(worldStateDeterminer) {

    companion object {
        /**
         * Maximum number of relevant unknown conditions for exact `2^k` joint-assignment sensitivity
         * probing (`2^6 = 64`). Beyond this bound, optimistic unknown-binding graph search identifies
         * multi-step paths across arbitrary polarities without `2^k` blow-up.
         */
        private const val MAX_EXACT_COMBINATION_UNKNOWNS = 6
        private const val MAX_OPTIMISTIC_SEARCH_EXPANSIONS = 2_000
        private const val COST_EPS = 1e-9
    }

    final override fun planToGoal(
        actions: Collection<Action>,
        goal: Goal,
    ): ConditionPlan? {
        goal as ConditionGoal
        val goapActions = actions.filterIsInstance<ConditionAction>()
        var currentState = worldState()
        var currentPlan = planToGoalFrom(currentState, goapActions, goal)

        val allUnknowns = currentState.unknownConditions()
        if (allUnknowns.isEmpty()) {
            return currentPlan
        }

        val relevantConditionNames = collectRelevantPreconditionNames(goapActions, goal)
        val remainingUnknowns = allUnknowns.filter { it in relevantConditionNames }.toMutableList()

        while (remainingUnknowns.isNotEmpty()) {
            val nextToEvaluate = findNextSensitiveUnknown(
                state = currentState,
                remainingUnknowns = remainingUnknowns,
                actions = goapActions,
                goal = goal,
                baselinePlan = currentPlan,
            ) ?: break

            remainingUnknowns.remove(nextToEvaluate)
            val evaluated = worldStateDeterminer.determineCondition(nextToEvaluate)
            if (evaluated != ConditionDetermination.UNKNOWN) {
                currentState = currentState + (nextToEvaluate to evaluated)
                currentPlan = planToGoalFrom(currentState, goapActions, goal)
            }
        }

        return currentPlan
    }

    /**
     * Collects all condition names that appear in [goal]'s preconditions or in the preconditions
     * of any action that can directly or transitively contribute to [goal]. Unknown conditions
     * outside this set cannot influence planning for [goal] and are never evaluated.
     */
    private fun collectRelevantPreconditionNames(
        actions: List<ConditionAction>,
        goal: ConditionGoal,
    ): Set<String> {
        val relevant = mutableSetOf<String>()
        relevant.addAll(goal.preconditions.keys)
        if (actions.isEmpty()) return relevant

        val actionIndicesByEffect = mutableMapOf<Pair<String, ConditionDetermination>, MutableList<Int>>()
        actions.forEachIndexed { index, action ->
            for ((condition, value) in action.effects) {
                actionIndicesByEffect.getOrPut(condition to value) { mutableListOf() }.add(index)
            }
        }

        val pending = ArrayDeque<Pair<String, ConditionDetermination>>()
        pending.addAll(goal.preconditions.toList())
        val visitedActions = BooleanArray(actions.size)
        while (pending.isNotEmpty()) {
            val needed = pending.removeFirst()
            val matching = actionIndicesByEffect.remove(needed) ?: continue
            for (actionIndex in matching) {
                if (visitedActions[actionIndex]) continue
                visitedActions[actionIndex] = true
                val action = actions[actionIndex]
                relevant.addAll(action.preconditions.keys)
                pending.addAll(action.preconditions.toList())
            }
        }
        return relevant
    }

    /**
     * Identifies the next unknown condition whose determination can alter the resulting plan,
     * returning `null` when no combination of the remaining unknown conditions changes the plan.
     */
    private fun findNextSensitiveUnknown(
        state: ConditionWorldState,
        remainingUnknowns: List<String>,
        actions: List<ConditionAction>,
        goal: ConditionGoal,
        baselinePlan: ConditionPlan?,
    ): String? {
        val baselineSignature = planSignature(baselinePlan)

        // Fast check: single-condition sensitivity
        for (condition in remainingUnknowns) {
            for (variantState in state.variants(condition)) {
                val variantSig = planSignature(planToGoalFrom(variantState, actions, goal))
                if (variantSig != baselineSignature) {
                    return condition
                }
            }
        }

        if (remainingUnknowns.size < 2) {
            return null
        }

        // Joint-condition sensitivity (e.g. conjunctions or multi-step chains across multiple unknowns)
        val differingState = if (remainingUnknowns.size <= MAX_EXACT_COMBINATION_UNKNOWNS) {
            findDifferingCombinationExact(state, remainingUnknowns, actions, goal, baselineSignature)
        } else {
            findDifferingCombinationOptimistic(state, remainingUnknowns, actions, goal, baselinePlan, baselineSignature)
        } ?: return null

        val differingSignature = planSignature(planToGoalFrom(differingState, actions, goal))
        // Pick an unknown condition that was bound in differingState and is essential to the differing plan
        for (condition in remainingUnknowns) {
            if (differingState.state[condition] == ConditionDetermination.UNKNOWN) continue
            val reverted = differingState + (condition to ConditionDetermination.UNKNOWN)
            if (planSignature(planToGoalFrom(reverted, actions, goal)) != differingSignature) {
                return condition
            }
        }
        return remainingUnknowns.firstOrNull { differingState.state[it] != ConditionDetermination.UNKNOWN }
            ?: remainingUnknowns.first()
    }

    private fun findDifferingCombinationExact(
        baseState: ConditionWorldState,
        unknowns: List<String>,
        actions: List<ConditionAction>,
        goal: ConditionGoal,
        baselineSignature: List<String>?,
    ): ConditionWorldState? {
        val total = 1 shl unknowns.size
        for (mask in 0 until total) {
            var candidate = baseState
            for (i in unknowns.indices) {
                val det = if ((mask and (1 shl i)) != 0) {
                    ConditionDetermination.TRUE
                } else {
                    ConditionDetermination.FALSE
                }
                candidate = candidate + (unknowns[i] to det)
            }
            if (planSignature(planToGoalFrom(candidate, actions, goal)) != baselineSignature) {
                return candidate
            }
        }
        return null
    }

    /**
     * Searches forward from [baseState] allowing any still-uncommitted condition in [unknowns]
     * (not yet overwritten by an earlier action on the path) to bind consistently on first use to
     * `TRUE` or `FALSE`. Handles multi-step chains with mixed polarities across arbitrary numbers
     * of unknown conditions without `2^k` subset enumeration.
     */
    private fun findDifferingCombinationOptimistic(
        baseState: ConditionWorldState,
        unknowns: List<String>,
        actions: List<ConditionAction>,
        goal: ConditionGoal,
        baselinePlan: ConditionPlan?,
        baselineSignature: List<String>?,
    ): ConditionWorldState? {
        val sortedActions = actions.sortedByDescending { it.preconditions.size }
        val baselineCost = baselinePlan?.actions
            ?.filterIsInstance<ConditionAction>()
            ?.sumOf { it.cost(baseState) }
            ?: Double.POSITIVE_INFINITY
        val allCostsNonNegative = sortedActions.all { it.cost(baseState) >= 0.0 }

        val pq = PriorityQueue<OptimisticSearchNode>(
            compareBy<OptimisticSearchNode> { it.gScore }.thenBy { it.sequence }
        )
        val bestVisited = HashMap<Pair<ConditionState, Set<String>>, Double>()
        var nextSeq = 0L
        val initialUncommitted = unknowns.toSet()
        bestVisited[baseState.state to initialUncommitted] = 0.0
        pq.add(
            OptimisticSearchNode(
                state = baseState,
                uncommitted = initialUncommitted,
                committed = emptyMap(),
                gScore = 0.0,
                sequence = nextSeq++,
            )
        )

        var expansions = 0
        while (pq.isNotEmpty() && expansions < MAX_OPTIMISTIC_SEARCH_EXPANSIONS) {
            val cur = pq.poll()
            if (allCostsNonNegative && cur.gScore > baselineCost + COST_EPS) {
                break
            }
            val visitKey = cur.state.state to cur.uncommitted
            val knownBest = bestVisited[visitKey]
            if (knownBest != null && cur.gScore > knownBest) {
                continue
            }
            expansions++

            val goalBindings = bindForPreconditions(cur.state, cur.uncommitted, cur.committed, goal.preconditions)
            if (goalBindings != null && goalBindings.committed.isNotEmpty()) {
                var candidate = baseState
                for ((cond, det) in goalBindings.committed) {
                    candidate = candidate + (cond to det)
                }
                if (planSignature(planToGoalFrom(candidate, actions, goal)) != baselineSignature) {
                    return candidate
                }
            }

            for (action in sortedActions) {
                val stepBindings = bindForPreconditions(
                    cur.state,
                    cur.uncommitted,
                    cur.committed,
                    action.preconditions,
                ) ?: continue

                val nextState = stepBindings.state + action
                var nextUncommitted = stepBindings.uncommitted
                for ((effKey, _) in action.effects) {
                    if (effKey in nextUncommitted) {
                        nextUncommitted = nextUncommitted - effKey
                    }
                }
                if (nextState.state == cur.state.state && nextUncommitted == cur.uncommitted) {
                    continue
                }

                val nextG = cur.gScore + action.cost(baseState)
                if (allCostsNonNegative && nextG > baselineCost + COST_EPS) {
                    continue
                }

                val nextKey = nextState.state to nextUncommitted
                val prev = bestVisited[nextKey]
                if (prev == null || nextG < prev) {
                    bestVisited[nextKey] = nextG
                    pq.add(
                        OptimisticSearchNode(
                            state = nextState,
                            uncommitted = nextUncommitted,
                            committed = stepBindings.committed,
                            gScore = nextG,
                            sequence = nextSeq++,
                        )
                    )
                }
            }
        }
        return null
    }

    private fun bindForPreconditions(
        currentState: ConditionWorldState,
        uncommitted: Set<String>,
        committed: Map<String, ConditionDetermination>,
        preconditions: EffectSpec,
    ): BoundStepState? {
        var nextState = currentState
        var nextUncommitted = uncommitted
        var nextCommitted = committed
        for ((cond, required) in preconditions) {
            if (nextState.state[cond] == required) {
                if (cond in nextUncommitted) {
                    // Required UNKNOWN explicitly — lock it so downstream steps cannot rebind it
                    nextUncommitted = nextUncommitted - cond
                }
            } else if (cond in nextUncommitted && required != ConditionDetermination.UNKNOWN) {
                nextState = nextState + (cond to required)
                nextUncommitted = nextUncommitted - cond
                nextCommitted = nextCommitted + (cond to required)
            } else {
                return null
            }
        }
        return BoundStepState(nextState, nextUncommitted, nextCommitted)
    }

    private class OptimisticSearchNode(
        val state: ConditionWorldState,
        val uncommitted: Set<String>,
        val committed: Map<String, ConditionDetermination>,
        val gScore: Double,
        val sequence: Long,
    )

    private class BoundStepState(
        val state: ConditionWorldState,
        val uncommitted: Set<String>,
        val committed: Map<String, ConditionDetermination>,
    )

    private fun planSignature(plan: ConditionPlan?): List<String>? =
        plan?.actions?.map { it.name }

    /**
     * Trace dependencies backward from all goals before planning. Keep alternative routes
     * because conditions are re-evaluated after each action and the chosen route may change.
     * This traversal is independent of the forward and backward optimization of a single plan.
     */
    override fun prune(planningSystem: ConditionPlanningSystem): ConditionPlanningSystem {
        val actions = planningSystem.actions.toList()
        // Map each (condition name, expected value) to the indices of all actions that produce it.
        val actionIndicesByEffect = mutableMapOf<Pair<String, ConditionDetermination>, MutableList<Int>>()
        actions.forEachIndexed { actionIndex, action ->
            for ((condition, value) in action.effects) {
                actionIndicesByEffect.getOrPut(condition to value) { mutableListOf() }.add(actionIndex)
            }
        }

        // Start with all goal preconditions, then work backward through the actions that satisfy them.
        val pendingPreconditions = ArrayDeque<Pair<String, ConditionDetermination>>()
        planningSystem.goals.forEach { goal -> pendingPreconditions.addAll(goal.preconditions.toList()) }
        val isActionRetained = BooleanArray(actions.size)
        while (pendingPreconditions.isNotEmpty()) {
            val precondition = pendingPreconditions.removeFirst()
            // Remove the entry so shared preconditions are processed once. If no action
            // produces this value or we already processed it, continue with the next one.
            val matchingActionIndices = actionIndicesByEffect.remove(precondition) ?: continue
            for (actionIndex in matchingActionIndices) {
                // An action may satisfy several preconditions or belong to a cycle.
                if (isActionRetained[actionIndex]) continue
                isActionRetained[actionIndex] = true

                // An action with no preconditions ends this path. Other queued paths still need tracing.
                val action = actions[actionIndex]
                pendingPreconditions.addAll(action.preconditions.toList())
            }
        }

        // Preserve the original action order regardless of dependency traversal order.
        val retainedActions = actions.filterIndexedTo(mutableSetOf()) { index, _ -> isActionRetained[index] }
        loggerFor<OptimizingGoapPlanner>().info(
            "Pruning retained {} of {} actions relevant to goals",
            retainedActions.size,
            actions.size,
        )
        return planningSystem.copy(actions = retainedActions)
    }

    protected abstract fun planToGoalFrom(
        startState: ConditionWorldState,
        actions: Collection<ConditionAction>,
        goal: ConditionGoal,
    ): ConditionPlan?
}
