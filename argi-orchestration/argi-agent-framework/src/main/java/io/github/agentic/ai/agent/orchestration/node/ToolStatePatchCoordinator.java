/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.agentic.ai.agent.orchestration.node;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReferenceArray;

import io.github.agentic.ai.agent.orchestration.interceptor.ToolCallResponse;
import io.github.agentic.ai.agent.orchestration.tool.ToolStateCollector;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchPolicy;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchSpec;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchValidator;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchViolationException;
import io.github.agentic.ai.agent.tool.patch.strict.StateIsolation;
import io.github.agentic.ai.agent.tool.patch.strict.StrictMergeRules;
import io.github.agentic.ai.agent.tool.patch.strict.StrictPatchAdmission;
import io.github.agentic.ai.agent.tool.patch.strict.ToolUpdateUnit;
import io.github.agentic.ai.api.chat.ToolCall;
import io.github.agentic.ai.workflow.graph.KeyStrategy;
import io.github.agentic.ai.workflow.graph.OverAllState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Coordinates tool-visible state isolation, merge-boundary patch admission, strict
 * conflict enforcement, and sequential/parallel patch merging for {@link AgentToolNode}.
 * <p>
 * Reuses {@link StateIsolation}, {@link ToolContextPatchValidator},
 * {@link StrictPatchAdmission}, {@link StrictMergeRules}, and {@link ToolStateCollector}
 * without duplicating patch validation rules.
 */
final class ToolStatePatchCoordinator {

	private static final Logger logger = LoggerFactory.getLogger(ToolStatePatchCoordinator.class);

	private final ToolContextPatchPolicy toolContextPatchPolicy;

	private final boolean strictToolState;

	ToolStatePatchCoordinator(ToolContextPatchPolicy toolContextPatchPolicy, boolean strictToolState) {
		this.toolContextPatchPolicy = toolContextPatchPolicy;
		this.strictToolState = strictToolState;
	}

	/**
	 * The state a tool may read in strict mode: an {@link OverAllState} whose data map and
	 * every reachable {@code List}/{@code Map} — nested to any depth — reject mutation,
	 * so state writes can escape only through the patch channel. Without strict mode the
	 * state passes through untouched.
	 */
	OverAllState toolVisibleState(OverAllState state) {
		if (!strictToolState) {
			return state;
		}
		var view = new OverAllState(StateIsolation.readOnlyView(state.data()), state.getStore());
		view.registerKeyAndStrategy(state.keyStrategies());
		return view;
	}

	/**
	 * Admits and merges one sequential tool call's update map immediately into
	 * {@code mergedUpdates}, honoring {@link KeyStrategy} in strict mode and preserving
	 * last-write-wins {@code putAll} in legacy mode.
	 */
	void mergeSequentialPatch(String toolName, ToolCallResponse response, Map<String, Object> toolSpecificUpdate,
			Map<String, Object> mergedUpdates, OverAllState state) {
		if (!admitsPatch(toolName, response, toolSpecificUpdate)) {
			return;
		}
		if (strictToolState) {
			mergeThroughStrategies(mergedUpdates, toolSpecificUpdate, state);
		}
		else {
			mergedUpdates.putAll(toolSpecificUpdate);
		}
	}

	/**
	 * Applies merge-boundary admission, enforces strict undeclared-strategy conflict rules
	 * when enabled, and merges all surviving parallel patches in tool order.
	 */
	Map<String, Object> finalizeParallelPatches(List<ToolCall> toolCalls,
			AtomicReferenceArray<ToolCallResponse> orderedResponses, ToolStateCollector stateCollector,
			OverAllState state) {
		discardRejectedPatches(toolCalls, orderedResponses, stateCollector);
		if (strictToolState) {
			enforceDeclaredMergeStrategies(toolCalls, stateCollector, state);
		}
		return stateCollector.mergeAll();
	}

	/**
	 * Applies the configured patch policy to every collected response before the parallel
	 * merge, discarding the update maps of rejected calls. No-op without a policy and
	 * without strict mode; in strict mode the admission runs even without a policy.
	 */
	private void discardRejectedPatches(List<ToolCall> toolCalls,
			AtomicReferenceArray<ToolCallResponse> orderedResponses, ToolStateCollector stateCollector) {
		if (!strictToolState && toolContextPatchPolicy == null) {
			return;
		}
		for (int i = 0; i < orderedResponses.length(); i++) {
			ToolCallResponse response = orderedResponses.get(i);
			if (response == null) {
				continue;
			}
			if (!admitsPatch(toolCalls.get(i).name(), response, stateCollector.toolUpdateMap(i))) {
				stateCollector.discardToolUpdateMap(i);
			}
		}
	}

	private void mergeThroughStrategies(Map<String, Object> merged, Map<String, Object> patch, OverAllState state) {
		Map<String, KeyStrategy> strategies = state.keyStrategies();
		for (Map.Entry<String, Object> entry : patch.entrySet()) {
			ToolStateCollector.mergeEntry(merged, strategies, entry.getKey(), entry.getValue());
		}
	}

	private void enforceDeclaredMergeStrategies(List<ToolCall> toolCalls, ToolStateCollector stateCollector,
			OverAllState state) {
		// Re-check after every discard round: dropping a patch can resolve further
		// conflicts (or expose the next one), and each round discards at least one
		// non-empty patch, so the loop terminates.
		Map<String, KeyStrategy> strategies = state.keyStrategies();
		while (true) {
			var conflict = StrictMergeRules.checkUndeclaredConflicts(admittedPatches(toolCalls, stateCollector),
					strategies.keySet());
			if (conflict.isEmpty()) {
				return;
			}
			StrictMergeRules.ConflictFailure failure = conflict.get();
			if (toolContextPatchPolicy != null
					&& toolContextPatchPolicy.violationPolicy() == ToolContextPatchPolicy.ViolationPolicy.ABORT_RUN) {
				throw new ToolContextPatchViolationException(new ToolContextPatchValidator.PatchValidationFailure(
						failure.errorCode(), failure.key(), failure.message()));
			}
			logger.warn("Discarding context patches writing state key '{}': written by several tools without a "
					+ "declared merge strategy", failure.key());
			for (int i = 0; i < toolCalls.size(); i++) {
				Map<String, Object> patch = stateCollector.toolUpdateMap(i);
				if (patch != null && patch.containsKey(failure.key())) {
					stateCollector.discardToolUpdateMap(i);
				}
			}
		}
	}

	private List<Map<String, Object>> admittedPatches(List<ToolCall> toolCalls, ToolStateCollector stateCollector) {
		List<Map<String, Object>> patches = new ArrayList<>();
		for (int i = 0; i < toolCalls.size(); i++) {
			Map<String, Object> patch = stateCollector.toolUpdateMap(i);
			if (patch != null && !patch.isEmpty()) {
				patches.add(patch);
			}
		}
		return patches;
	}

	boolean admitsPatch(String toolName, ToolCallResponse response, Map<String, Object> patch) {
		if (strictToolState) {
			boolean admitted = StrictPatchAdmission.admit(toolContextPatchPolicy,
					new ToolUpdateUnit(toolName, !response.isError(), patch));
			if (!admitted) {
				logger.warn("Discarding context patch of tool {}: strict admission rejected the tool's update unit",
						toolName);
			}
			return admitted;
		}
		if (toolContextPatchPolicy == null || patch == null || patch.isEmpty()) {
			return true;
		}
		if (toolContextPatchPolicy.discardPatchOnFailedResult() && response.isError()) {
			logger.warn("Discarding context patch of failed tool call {}: the tool reported an error", toolName);
			return false;
		}
		ToolContextPatchSpec spec = toolContextPatchPolicy.specFor(toolName);
		var failure = ToolContextPatchValidator.validate(spec, toolName, patch);
		if (failure.isPresent()) {
			if (toolContextPatchPolicy.violationPolicy() == ToolContextPatchPolicy.ViolationPolicy.ABORT_RUN) {
				throw new ToolContextPatchViolationException(failure.get());
			}
			logger.warn("Discarding context patch of tool {}: {} on key {}", toolName, failure.get().errorCode(),
					failure.get().key());
			return false;
		}
		return true;
	}

}
