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

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import io.github.agentic.ai.agent.orchestration.interceptor.ToolCallResponse;
import io.github.agentic.ai.agent.orchestration.tool.DefaultCancellationToken;
import io.github.agentic.ai.agent.orchestration.tool.ToolStateCollector;
import io.github.agentic.ai.api.chat.ChatMessage;
import io.github.agentic.ai.api.chat.ChatRole;
import io.github.agentic.ai.api.chat.ToolCall;
import io.github.agentic.ai.api.tool.ToolRegistry;
import io.github.agentic.ai.workflow.graph.OverAllState;
import io.github.agentic.ai.workflow.graph.RunnableConfig;
import io.github.agentic.ai.workflow.graph.checkpoint.lease.LeaseLostException;
import io.github.agentic.ai.workflow.graph.internal.node.ParallelNode;
import io.github.agentic.ai.workflow.graph.state.RemoveByHash;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static io.github.agentic.ai.agent.orchestration.hook.returndirect.ReturnDirectConstants.FINISH_REASON;
import static io.github.agentic.ai.agent.orchestration.hook.returndirect.ReturnDirectConstants.FINISH_REASON_METADATA_KEY;
import static io.github.agentic.ai.workflow.graph.RunnableConfig.AGENT_TOOL_NAME;
import static io.github.agentic.ai.workflow.graph.checkpoint.BaseCheckpointSaver.THREAD_ID_DEFAULT;

/**
 * Coordinates sequential, parallel, and partial-continuation tool call batches for
 * {@link AgentToolNode}.
 * <p>
 * Handles concurrency permits, CAS response ordering under outer timeout cancellation,
 * lease-loss propagation, {@code returnDirect} aggregation, and delegating single-call
 * execution and state patch admission to {@link ToolCallInvocationPipeline} and
 * {@link ToolStatePatchCoordinator}.
 */
final class ToolCallBatchExecutor {

	private static final Logger logger = LoggerFactory.getLogger(ToolCallBatchExecutor.class);

	private final String agentName;

	private final boolean enableActingLog;

	private final boolean parallelToolExecution;

	private final int maxParallelTools;

	private final Duration toolExecutionTimeout;

	private final boolean throwOnToolError;

	private final Function<RunnableConfig, ToolRegistry> activeRegistryResolver;

	private final ToolCallInvocationPipeline invocationPipeline;

	private final ToolStatePatchCoordinator patchCoordinator;

	ToolCallBatchExecutor(String agentName, boolean enableActingLog, boolean parallelToolExecution,
			int maxParallelTools, Duration toolExecutionTimeout, boolean throwOnToolError,
			Function<RunnableConfig, ToolRegistry> activeRegistryResolver,
			ToolCallInvocationPipeline invocationPipeline, ToolStatePatchCoordinator patchCoordinator) {
		this.agentName = agentName;
		this.enableActingLog = enableActingLog;
		this.parallelToolExecution = parallelToolExecution;
		this.maxParallelTools = maxParallelTools;
		this.toolExecutionTimeout = toolExecutionTimeout;
		this.throwOnToolError = throwOnToolError;
		this.activeRegistryResolver = activeRegistryResolver;
		this.invocationPipeline = invocationPipeline;
		this.patchCoordinator = patchCoordinator;
	}

	Map<String, Object> executeBatch(List<ToolCall> toolCalls, OverAllState state, RunnableConfig config) {
		if (parallelToolExecution && toolCalls.size() > 1) {
			return executeParallel(toolCalls, state, config);
		}
		return executeSequential(toolCalls, state, config);
	}

	/**
	 * Handle partial tool responses (TOOL message branch). Supports both parallel and
	 * sequential execution of remaining tools.
	 */
	@SuppressWarnings("unchecked")
	Map<String, Object> executePartialContinuation(List<ChatMessage> messages, OverAllState state,
			RunnableConfig config) {
		config.assertExecutionActive();
		int assistantIndex = messages.size() - 1;
		while (assistantIndex >= 0 && messages.get(assistantIndex).role() == ChatRole.TOOL) {
			assistantIndex--;
		}
		if (assistantIndex < 0 || messages.get(assistantIndex).role() != ChatRole.ASSISTANT) {
			throw new IllegalStateException("Tool results must follow their assistant turn");
		}
		ChatMessage assistant = messages.get(assistantIndex);
		List<ChatMessage> existing = messages.subList(assistantIndex + 1, messages.size());
		Set<String> completed = existing.stream().map(ChatMessage::toolCallId).collect(Collectors.toSet());
		var remaining = assistant.toolCalls().stream().filter(call -> !completed.contains(call.id())).toList();
		if (remaining.isEmpty()) {
			return Map.of();
		}
		Map<String, Object> result = executeBatch(remaining, state, config);
		config.assertExecutionActive();
		List<ChatMessage> all = new ArrayList<>(existing);
		all.addAll((List<ChatMessage>) result.get("messages"));
		Boolean direct = null;
		for (var call : assistant.toolCalls()) {
			direct = shouldReturnDirect(call, direct, config);
		}
		List<Object> updates = new ArrayList<>();
		for (ChatMessage message : all) {
			Map<String, Object> metadata = new HashMap<>(message.metadata());
			metadata.remove(FINISH_REASON_METADATA_KEY);
			if (Boolean.TRUE.equals(direct)) {
				metadata.put(FINISH_REASON_METADATA_KEY, FINISH_REASON);
			}
			updates.add(message.withMetadata(metadata));
		}
		existing.forEach(message -> updates.add(new RemoveByHash<>(message)));
		result.put("messages", updates);
		return result;
	}

	private Map<String, Object> executeSequential(List<ToolCall> toolCalls, OverAllState state, RunnableConfig config) {
		config.assertExecutionActive();
		Map<String, Object> updatedState = new HashMap<>();
		Map<String, Object> mergedUpdates = new HashMap<>();
		List<ChatMessage> toolResponses = new ArrayList<>();

		OverAllState toolState = patchCoordinator.toolVisibleState(state);
		Boolean returnDirect = null;
		for (int ordinal = 0; ordinal < toolCalls.size(); ordinal++) {
			ToolCall toolCall = toolCalls.get(ordinal);
			config.assertExecutionActive();
			// Each tool gets its own isolated update map so a subsequent timeout clear()
			// only affects that tool's map, never previously merged data.
			Map<String, Object> toolSpecificUpdate = new ConcurrentHashMap<>();
			ToolCallResponse response = invocationPipeline.execute(toolCall, toolState, config, toolSpecificUpdate,
					ordinal);
			config.assertExecutionActive();
			toolResponses.add(response.toMessage());
			returnDirect = shouldReturnDirect(toolCall, returnDirect, config);
			config.assertExecutionActive();
			patchCoordinator.mergeSequentialPatch(toolCall.name(), response, toolSpecificUpdate, mergedUpdates, state);
		}
		config.assertExecutionActive();

		List<ChatMessage> toolResponseMessage = AgentChatProtocol.toolResponse(toolResponses,
				Boolean.TRUE.equals(returnDirect) ? Map.of(FINISH_REASON_METADATA_KEY, FINISH_REASON) : Map.of());

		if (enableActingLog) {
			logger.info("[ThreadId {}] Agent {} acting returned: {}", config.threadId().orElse(THREAD_ID_DEFAULT),
					agentName, toolResponseMessage);
		}

		updatedState.put("messages", toolResponseMessage);
		updatedState.putAll(mergedUpdates);
		return updatedState;
	}

	private Map<String, Object> executeParallel(List<ToolCall> toolCalls, OverAllState state, RunnableConfig config) {
		config.assertExecutionActive();

		Executor executor = getToolExecutor(config);

		// Note: snapShot() is a shallow copy; in strict mode toolVisibleState wraps it in
		// a deep read-only view.
		OverAllState stateSnapshot = patchCoordinator.toolVisibleState(state.snapShot().orElse(state));

		ToolStateCollector stateCollector = new ToolStateCollector(toolCalls.size(), state.keyStrategies());

		// AtomicReferenceArray + CAS prevents races between normal completion and outer
		// timeout/error handlers.
		AtomicReferenceArray<ToolCallResponse> orderedResponses = new AtomicReferenceArray<>(toolCalls.size());
		List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());

		Map<Integer, DefaultCancellationToken> cancellationTokens = new ConcurrentHashMap<>();

		Semaphore semaphore = new Semaphore(maxParallelTools);
		long timeoutNanos = toolExecutionTimeout.toNanos();
		long batchStartedAt = System.nanoTime();

		List<CompletableFuture<Void>> futures = IntStream.range(0, toolCalls.size()).mapToObj(index -> {
			ToolCall toolCall = toolCalls.get(index);
			Map<String, Object> toolSpecificUpdate = stateCollector.createToolUpdateMap(index);
			long submittedAt = batchStartedAt;

			return CompletableFuture.runAsync(() -> {
				try {
					config.assertExecutionActive();
					// Executor queueing and permit acquisition share the tool's timeout
					// budget.
					long remainingNanos = timeoutNanos - (System.nanoTime() - submittedAt);
					if (remainingNanos <= 0 || !semaphore.tryAcquire(remainingNanos, TimeUnit.NANOSECONDS)) {
						throw new CompletionException(new TimeoutException());
					}
					try {
						config.assertExecutionActive();
						if (orderedResponses.get(index) != null || System.nanoTime() - submittedAt >= timeoutNanos) {
							throw new CompletionException(new TimeoutException());
						}
						config.assertExecutionActive();
						ToolCallResponse response = invocationPipeline.execute(toolCall, stateSnapshot, config,
								toolSpecificUpdate, cancellationTokens, index, submittedAt + timeoutNanos);
						config.assertExecutionActive();
						orderedResponses.compareAndSet(index, null, response);
					}
					finally {
						semaphore.release();
					}
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					failures.add(e);
					orderedResponses.compareAndSet(index, null, ToolCallResponse.error(toolCall.id(), toolCall.name(),
							"Tool execution was interrupted", ToolCallFailureClassifier.failureMetadata(e)));
				}
			}, executor)
				.orTimeout(Math.max(0, timeoutNanos - (System.nanoTime() - submittedAt)), TimeUnit.NANOSECONDS)
				.exceptionally(ex -> {
					Throwable cause = ex instanceof CompletionException ? ex.getCause() : ex;
					LeaseLostException leaseLoss = ToolCallFailureClassifier.leaseLost(cause);
					if (leaseLoss != null) {
						failures.add(leaseLoss);
						throw new CompletionException(leaseLoss);
					}
					ToolCallResponse errorResponse = ToolCallResponse.error(toolCall.id(), toolCall.name(),
							ToolCallFailureClassifier.extractErrorMessage(cause),
							ToolCallFailureClassifier.failureMetadata(cause));
					if (orderedResponses.compareAndSet(index, null, errorResponse)) {
						if (cause instanceof TimeoutException) {
							stateCollector.discardToolUpdateMap(index);
							DefaultCancellationToken token = cancellationTokens.get(index);
							if (token != null) {
								token.cancel();
								logger.debug("Cancelled tool {} at index {} due to outer timeout", toolCall.name(),
										index);
							}
						}
						failures.add(ex);
					}
					return null;
				});
		}).toList();

		try {
			CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
		}
		catch (CompletionException ex) {
			LeaseLostException leaseLoss = ToolCallFailureClassifier.leaseLost(ex);
			if (leaseLoss != null) {
				throw leaseLoss;
			}
			throw ex;
		}

		config.assertExecutionActive();
		if (throwOnToolError && !failures.isEmpty()) {
			Throwable failure = failures.iterator().next();
			while (failure instanceof CompletionException && failure.getCause() != null) {
				failure = failure.getCause();
			}
			ToolCallFailureClassifier.propagateIfConfigured(failure, throwOnToolError, null);
		}
		Map<String, Object> updatedState = new HashMap<>();
		List<ChatMessage> toolResponses = new ArrayList<>();
		Boolean returnDirect = null;
		for (int i = 0; i < orderedResponses.length(); i++) {
			ToolCallResponse response = orderedResponses.get(i);
			if (response == null) {
				ToolCall toolCall = toolCalls.get(i);
				response = ToolCallResponse.error(toolCall.id(), toolCall.name(),
						"Tool execution did not produce a response",
						Map.of(ToolCallResponse.FAILURE_KIND_METADATA_KEY, ToolCallResponse.FAILURE_KIND_EXECUTION));
				logger.warn("Tool {} at index {} has null response, using error fallback", toolCall.name(), i);
			}
			toolResponses.add(response.toMessage());
			returnDirect = shouldReturnDirect(toolCalls.get(i), returnDirect, config);
		}
		config.assertExecutionActive();

		updatedState.put("messages", AgentChatProtocol.toolResponse(toolResponses,
				Boolean.TRUE.equals(returnDirect) ? Map.of(FINISH_REASON_METADATA_KEY, FINISH_REASON) : Map.of()));
		updatedState.putAll(patchCoordinator.finalizeParallelPatches(toolCalls, orderedResponses, stateCollector, state));

		if (enableActingLog) {
			logger.info("[ThreadId {}] Agent {} parallel tool execution completed. {} tools, {} failures.",
					config.threadId().orElse(THREAD_ID_DEFAULT), agentName, toolCalls.size(), failures.size());
		}

		return updatedState;
	}

	private Boolean shouldReturnDirect(ToolCall toolCall, Boolean returnDirect, RunnableConfig config) {
		var neutralTool = activeRegistryResolver.apply(config).find(toolCall.name());
		if (neutralTool.isPresent()) {
			return (returnDirect == null || returnDirect) && neutralTool.get().returnDirect();
		}
		return false;
	}

	private Executor getToolExecutor(RunnableConfig config) {
		return config.metadata(ParallelNode.formatNodeId(AGENT_TOOL_NAME))
			.filter(value -> value instanceof Executor)
			.map(Executor.class::cast)
			.orElseGet(() -> ParallelNode.getExecutor(config, AGENT_TOOL_NAME));
	}

}
