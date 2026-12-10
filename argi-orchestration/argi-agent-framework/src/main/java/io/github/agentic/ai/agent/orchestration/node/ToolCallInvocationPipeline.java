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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import io.github.agentic.ai.agent.durable.DurableSession;
import io.github.agentic.ai.agent.durable.ModelTurnCodec;
import io.github.agentic.ai.agent.orchestration.durable.DurableCheckpointAdapter;
import io.github.agentic.ai.agent.orchestration.interceptor.InterceptorChain;
import io.github.agentic.ai.agent.orchestration.interceptor.ToolCallExecutionContext;
import io.github.agentic.ai.agent.orchestration.interceptor.ToolCallHandler;
import io.github.agentic.ai.agent.orchestration.interceptor.ToolCallRequest;
import io.github.agentic.ai.agent.orchestration.interceptor.ToolCallResponse;
import io.github.agentic.ai.agent.orchestration.interceptor.ToolInterceptor;
import io.github.agentic.ai.agent.orchestration.interceptor.ToolOutcome;
import io.github.agentic.ai.agent.orchestration.tool.DefaultCancellationToken;
import io.github.agentic.ai.agent.outcome.BusinessOutcomeMapperRegistry;
import io.github.agentic.ai.agent.validation.ToolArgumentValidator;
import io.github.agentic.ai.api.chat.ToolCall;
import io.github.agentic.ai.api.tool.ToolContext;
import io.github.agentic.ai.api.tool.ToolRegistry;
import io.github.agentic.ai.api.tool.ToolResult;
import io.github.agentic.ai.runtime.execution.ExecutionGuard;
import io.github.agentic.ai.workflow.graph.OverAllState;
import io.github.agentic.ai.workflow.graph.RunnableConfig;
import io.github.agentic.ai.workflow.graph.checkpoint.lease.LeaseLostException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static io.github.agentic.ai.agent.orchestration.DefaultBuilder.POSSIBLE_LLM_TOOL_NAME_CHANGE_WARNING;
import static io.github.agentic.ai.agent.orchestration.tools.ToolContextConstants.AGENT_CONFIG_CONTEXT_KEY;
import static io.github.agentic.ai.agent.orchestration.tools.ToolContextConstants.AGENT_STATE_CONTEXT_KEY;
import static io.github.agentic.ai.agent.orchestration.tools.ToolContextConstants.AGENT_STATE_FOR_UPDATE_CONTEXT_KEY;

/**
 * Single tool-call execution pipeline for {@link AgentToolNode}.
 * <p>
 * Preserves the exact stage order and failure propagation contract:
 * <ol>
 * <li>Assert execution lease/cancellation is active before entering the chain.</li>
 * <li>Run {@link ToolInterceptor} chain (authorization, rewriting, observation).</li>
 * <li>Enforce durable committed-plan immutability when a {@link DurableSession} is active.</li>
 * <li>Resolve tool from the active {@link ToolRegistry}; return
 * {@link ToolCallResponse#FAILURE_KIND_UNRESOLVED} when absent.</li>
 * <li>Optionally validate arguments against the declared JSON input schema.</li>
 * <li>Execute in the isolated bounded invocation pool under a single deadline, linked to
 * {@link DefaultCancellationToken} and {@link ExecutionGuard#onLoss(Runnable)}.</li>
 * <li>Verify execution is still active and not cancelled before state publication.</li>
 * <li>Apply {@link BusinessOutcomeMapperRegistry}; a remapped
 * {@link ToolOutcome#BUSINESS_FAILED} returns without publishing invocation updates.</li>
 * <li>Copy invocation updates into the tool's isolated patch map and verify execution is
 * still active after interceptors unwind.</li>
 * </ol>
 */
final class ToolCallInvocationPipeline {

	private static final Logger logger = LoggerFactory.getLogger(ToolCallInvocationPipeline.class);

	private final Function<RunnableConfig, ToolRegistry> activeRegistryResolver;

	private final Supplier<List<ToolInterceptor>> interceptorsSupplier;

	private final Map<String, Object> toolContext;

	private final Duration toolExecutionTimeout;

	private final boolean validateToolArguments;

	private final boolean throwOnToolError;

	private final BusinessOutcomeMapperRegistry businessOutcomeMappers;

	private final ThreadPoolExecutor neutralInvocationExecutor;

	ToolCallInvocationPipeline(Function<RunnableConfig, ToolRegistry> activeRegistryResolver,
			Supplier<List<ToolInterceptor>> interceptorsSupplier, Map<String, Object> toolContext,
			int maxParallelTools, Duration toolExecutionTimeout, boolean validateToolArguments,
			boolean throwOnToolError, BusinessOutcomeMapperRegistry businessOutcomeMappers) {
		this.activeRegistryResolver = activeRegistryResolver;
		this.interceptorsSupplier = interceptorsSupplier;
		this.toolContext = toolContext;
		this.toolExecutionTimeout = toolExecutionTimeout;
		this.validateToolArguments = validateToolArguments;
		this.throwOnToolError = throwOnToolError;
		this.businessOutcomeMappers = businessOutcomeMappers;
		this.neutralInvocationExecutor = createInvocationExecutor(maxParallelTools);
	}

	private static ThreadPoolExecutor createInvocationExecutor(int maxParallelTools) {
		// A separate bounded pool prevents nested waits from starving the graph executor.
		// Daemon workers retire after 30 idle seconds. Saturation rejects immediately;
		// the rejection follows the configured tool-error policy rather than blocking.
		ThreadPoolExecutor executor = new ThreadPoolExecutor(maxParallelTools, maxParallelTools, 30, TimeUnit.SECONDS,
				new ArrayBlockingQueue<>(maxParallelTools), task -> {
					Thread thread = new Thread(task, "argi-tool-invocation");
					thread.setDaemon(true);
					return thread;
				});
		executor.allowCoreThreadTimeOut(true);
		return executor;
	}

	ToolCallResponse execute(ToolCall toolCall, OverAllState state, RunnableConfig config,
			Map<String, Object> extraStateFromToolCall, int ordinal) {
		return execute(toolCall, state, config, extraStateFromToolCall, null, ordinal,
				System.nanoTime() + toolExecutionTimeout.toNanos());
	}

	ToolCallResponse execute(ToolCall toolCall, OverAllState state, RunnableConfig config,
			Map<String, Object> extraStateFromToolCall, Map<Integer, DefaultCancellationToken> cancellationTokens,
			int toolIndex, long deadlineNanos) {

		config.assertExecutionActive();
		Map<String, Object> invocationContext = new HashMap<>(config.metadata().orElse(Map.of()));
		DurableCheckpointAdapter.sessionFrom(config)
			.ifPresent(session -> invocationContext.put(DurableSession.TASK_IDENTITY_ATTRIBUTE,
					session.taskIdentity(toolIndex)));

		ToolCallRequest request = ToolCallRequest.builder()
			.toolCall(new ToolCall(toolCall.id(), toolCall.name(), toolCall.arguments()))
			.context(invocationContext)
			.executionContext(new ToolCallExecutionContext(config, state))
			.build();

		ToolCallHandler baseHandler = req -> {
			config.assertExecutionActive();
			if (DurableCheckpointAdapter.sessionFrom(config).isPresent() && (!toolCall.name().equals(req.getToolName())
					|| !toolCall.arguments().equals(ModelTurnCodec.canonicalArguments(req.getArguments())))) {
				throw new IllegalStateException("Tool interceptor changed a committed plan");
			}
			ToolRegistry activeRegistry = activeRegistryResolver.apply(config);
			if (activeRegistry.find(req.getToolName()).isPresent()) {
				return executeNeutralTool(activeRegistry, req, state, config, extraStateFromToolCall,
						cancellationTokens, toolIndex, deadlineNanos);
			}
			logger.warn(POSSIBLE_LLM_TOOL_NAME_CHANGE_WARNING, req.getToolName());
			return ToolCallResponse.builder()
				.content("Tool not available: " + req.getToolName())
				.toolName(req.getToolName())
				.toolCallId(req.getToolCallId())
				.status("error")
				.metadata(Map.of("error", true, "unresolvedToolName", req.getToolName(),
						ToolCallResponse.FAILURE_KIND_METADATA_KEY, ToolCallResponse.FAILURE_KIND_UNRESOLVED))
				.build();
		};

		ToolCallHandler chainedHandler = InterceptorChain.chainToolInterceptors(interceptorsSupplier.get(), baseHandler);

		ToolCallResponse response = chainedHandler.call(request);
		config.assertExecutionActive();
		return response;
	}

	/**
	 * Executes tool stages under a single deadline and the graph's state and lease
	 * boundaries.
	 */
	private ToolCallResponse executeNeutralTool(ToolRegistry registry, ToolCallRequest request, OverAllState state,
			RunnableConfig config, Map<String, Object> updates,
			Map<Integer, DefaultCancellationToken> cancellationTokens, int toolIndex, long deadlineNanos) {
		var definition = registry.definitions()
			.stream()
			.filter(tool -> tool.name().equals(request.getToolName()))
			.findFirst()
			.orElseThrow();
		if (validateToolArguments) {
			var failure = ToolArgumentValidator.validate(definition.inputSchema(), request.getArguments());
			if (failure.isPresent()) {
				var invalid = failure.get();
				return ToolCallResponse.error(request.getToolCallId(), request.getToolName(),
						"Invalid tool arguments: " + invalid.errorCode() + " at " + invalid.fieldPath(),
						Map.of("errorCode", invalid.errorCode(), "fieldPath", invalid.fieldPath()));
			}
		}
		Map<String, Object> attributes = new HashMap<>(toolContext);
		attributes.putAll(request.getContext());
		// Framework context keys override metadata and interceptor rewrites. Trusted
		// identity is read only from the actual invocation's RunnableConfig.
		attributes.put(AGENT_STATE_CONTEXT_KEY, state);
		attributes.put(AGENT_CONFIG_CONTEXT_KEY, config);
		Map<String, Object> invocationUpdates = new ConcurrentHashMap<>();
		attributes.put(AGENT_STATE_FOR_UPDATE_CONTEXT_KEY, invocationUpdates);
		ToolCall call = new ToolCall(request.getToolCallId(), request.getToolName(), request.getArguments());
		DefaultCancellationToken token = new DefaultCancellationToken();
		AtomicReference<CompletableFuture<ToolResult>> source = new AtomicReference<>();
		CompletableFuture<ToolResult> awaited = new CompletableFuture<>();
		FutureTask<Void> invocation = new FutureTask<>(() -> {
			try {
				config.assertExecutionActive();
				if (token.isCancelled()) {
					throw new CancellationException("Tool execution was cancelled before invocation");
				}
				if (deadlineNanos - System.nanoTime() <= 0) {
					throw new TimeoutException("Tool deadline expired before invocation");
				}
				CompletableFuture<ToolResult> future = registry.execute(call, new ToolContext(attributes))
					.toCompletableFuture();
				source.set(future);
				if (token.isCancelled()) {
					future.cancel(true);
				}
				future.whenComplete((result, error) -> {
					if (error == null) {
						awaited.complete(result);
					}
					else {
						awaited.completeExceptionally(error);
					}
				});
			}
			catch (Throwable failure) {
				awaited.completeExceptionally(failure);
			}
			return null;
		});
		token.onCancel(() -> {
			awaited.cancel(true);
			invocation.cancel(true);
			neutralInvocationExecutor.remove(invocation);
			CompletableFuture<ToolResult> future = source.get();
			if (future != null) {
				future.cancel(true);
			}
		});
		if (cancellationTokens != null && toolIndex >= 0) {
			cancellationTokens.put(toolIndex, token);
		}
		AutoCloseable lossRegistration = () -> {
		};
		try {
			if (config.executionGuard().isPresent()) {
				ExecutionGuard guard = config.executionGuard().orElseThrow();
				lossRegistration = guard.onLoss(() -> {
					try {
						guard.assertActive();
						awaited.completeExceptionally(new CancellationException("Execution lease was lost"));
					}
					catch (LeaseLostException failure) {
						awaited.completeExceptionally(failure);
					}
					token.cancel();
				});
			}
			config.assertExecutionActive();
			if (token.isCancelled()) {
				throw new CancellationException("Tool execution was cancelled before invocation");
			}
			long remainingNanos = deadlineNanos - System.nanoTime();
			if (remainingNanos <= 0) {
				throw new TimeoutException("Tool deadline expired before invocation");
			}
			neutralInvocationExecutor.execute(invocation);
			ToolResult result = awaited.get(remainingNanos, TimeUnit.NANOSECONDS);
			config.assertExecutionActive();
			if (token.isCancelled()) {
				throw new CancellationException("Tool execution was cancelled before state publication");
			}
			// A registered outcome mapper is the only component allowed to reinterpret a
			// successful raw result as a business failure; unregistered tools are never guessed.
			ToolResult outcome = businessOutcomeMappers.mapOutcome(call, result);
			if (outcome.error() && !result.error() && businessOutcomeMappers.hasMapper(call.name())) {
				return ToolCallResponse.from(call, outcome, ToolOutcome.BUSINESS_FAILED);
			}
			updates.putAll(invocationUpdates);
			return ToolCallResponse.from(call, outcome);
		}
		catch (InterruptedException failure) {
			updates.clear();
			token.cancel();
			Thread.currentThread().interrupt();
			config.assertExecutionActive();
			return ToolCallResponse.error(call.id(), call.name(), "Tool execution was interrupted",
					ToolCallFailureClassifier.failureMetadata(failure));
		}
		catch (Exception failure) {
			Throwable cause = ToolCallFailureClassifier.unwrap(failure);
			LeaseLostException leaseLoss = ToolCallFailureClassifier.leaseLost(cause);
			if (leaseLoss != null) {
				updates.clear();
				token.cancel();
				throw leaseLoss;
			}
			if (cause instanceof TimeoutException || cause instanceof CancellationException) {
				updates.clear();
				token.cancel();
			}
			config.assertExecutionActive();
			ToolCallFailureClassifier.propagateIfConfigured(cause, throwOnToolError, call.name());
			return ToolCallResponse.error(call.id(), call.name(), ToolCallFailureClassifier.extractErrorMessage(cause),
					ToolCallFailureClassifier.failureMetadata(cause));
		}
		finally {
			try {
				lossRegistration.close();
			}
			catch (Exception failure) {
				logger.debug("Failed to close execution guard loss registration", failure);
			}
			if (cancellationTokens != null && toolIndex >= 0) {
				cancellationTokens.remove(toolIndex, token);
			}
		}
	}

}
