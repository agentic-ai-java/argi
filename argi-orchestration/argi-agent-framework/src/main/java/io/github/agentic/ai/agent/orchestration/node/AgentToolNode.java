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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.agentic.ai.agent.durable.DurableSession;
import io.github.agentic.ai.agent.orchestration.durable.DurableCheckpointAdapter;
import io.github.agentic.ai.agent.orchestration.interceptor.ToolInterceptor;
import io.github.agentic.ai.agent.orchestration.tool.ToolStateCollector;
import io.github.agentic.ai.agent.outcome.BusinessOutcomeMapperRegistry;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchPolicy;
import io.github.agentic.ai.api.chat.ChatMessage;
import io.github.agentic.ai.api.chat.ChatRole;
import io.github.agentic.ai.api.chat.ToolCall;
import io.github.agentic.ai.api.tool.Tool;
import io.github.agentic.ai.api.tool.ToolRegistry;
import io.github.agentic.ai.workflow.graph.OverAllState;
import io.github.agentic.ai.workflow.graph.RunnableConfig;
import io.github.agentic.ai.workflow.graph.action.NodeActionWithConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static io.github.agentic.ai.workflow.graph.RunnableConfig.AGENT_TOOL_NAME;
import static io.github.agentic.ai.workflow.graph.checkpoint.BaseCheckpointSaver.THREAD_ID_DEFAULT;

/**
 * Node that executes tool calls from assistant messages.
 *
 * <p>
 * Supports both sequential and parallel tool execution. When parallel execution is
 * enabled, multiple tools can run concurrently up to the configured limit.
 * </p>
 *
 * <p>
 * Async tools implementing {@code Tool} are automatically detected and executed
 * asynchronously with proper timeout handling. Internally, execution responsibilities are
 * decomposed into package-private collaborators: {@link ToolCallBatchExecutor} (batch
 * scheduling, concurrency/timeout cancellation, partial continuation),
 * {@link ToolCallInvocationPipeline} (interceptor chain, durable plan guard, argument
 * validation, bounded isolated execution, lease monitoring, business outcome mapping),
 * {@link ToolStatePatchCoordinator} (strict state isolation, merge-boundary patch
 * admission, conflict enforcement), and {@link ToolCallFailureClassifier} (exception
 * unwrapping, lease loss detection, failure metadata, error propagation).
 * </p>
 *
 * @author disaster
 * @since 1.0.0
 * @see io.github.agentic.ai.api.tool.Tool
 * @see ToolStateCollector
 */
public class AgentToolNode implements NodeActionWithConfig {

	private static final Logger logger = LoggerFactory.getLogger(AgentToolNode.class);

	private final String agentName;

	private final boolean enableActingLog;

	private volatile List<ToolInterceptor> toolInterceptors = new ArrayList<>();

	private final AgentToolBindingStore toolBindings;

	private final ToolRegistry toolRegistry;

	private final ToolCallBatchExecutor batchExecutor;

	public AgentToolNode(Builder builder) {
		this.agentName = builder.agentName;
		this.toolRegistry = builder.toolRegistry;
		this.enableActingLog = builder.enableActingLog;
		this.toolBindings = builder.toolBindingStore;
		ToolStatePatchCoordinator patchCoordinator = new ToolStatePatchCoordinator(builder.toolContextPatchPolicy,
				builder.strictToolState);
		ToolCallInvocationPipeline invocationPipeline = new ToolCallInvocationPipeline(this::activeToolRegistry,
				() -> this.toolInterceptors, builder.toolContext, builder.maxParallelTools,
				builder.toolExecutionTimeout, builder.validateToolArguments, builder.throwOnToolError,
				builder.businessOutcomeMappers);
		this.batchExecutor = new ToolCallBatchExecutor(this.agentName, this.enableActingLog,
				builder.parallelToolExecution, builder.maxParallelTools, builder.toolExecutionTimeout,
				builder.throwOnToolError, this::activeToolRegistry, invocationPipeline, patchCoordinator);
	}

	public void setToolInterceptors(List<ToolInterceptor> toolInterceptors) {
		this.toolInterceptors = toolInterceptors;
	}

	/** Exposes immutable neutral bindings, including the built-in tool wrappers. */
	public List<Tool> getTools() {
		var tools = new ArrayList<Tool>();
		toolRegistry.definitions().forEach(definition -> tools.add(toolRegistry.find(definition.name()).orElseThrow()));
		return List.copyOf(tools);
	}

	/** Whether this node has executable tool bindings. */
	public boolean hasTools() {
		return !toolRegistry.definitions().isEmpty();
	}

	@Override
	@SuppressWarnings("unchecked")
	public Map<String, Object> apply(OverAllState state, RunnableConfig config) throws Exception {
		config.assertExecutionActive();
		List<ChatMessage> messages = (List<ChatMessage>) state.value("messages").orElseThrow();
		ChatMessage lastMessage = messages.get(messages.size() - 1);
		var durable = DurableCheckpointAdapter.sessionFrom(config);
		if (durable.isPresent()) {
			DurableSession session = durable.get();
			toolBindings.publish(config, new AgentToolBindings(session.selectedTools()));
			var calls = session.plannedCalls();
			session.beginTools();
			return batchExecutor.executeBatch(calls, state, config);
		}
		// A resumed run must use the exact bindings that advertised this assistant turn.
		for (int index = messages.size() - 1; index >= 0; index--) {
			ChatMessage assistant = messages.get(index);
			if (assistant.role() == ChatRole.ASSISTANT) {
				toolBindings.restore(assistant, config, new AgentToolBindings(toolRegistry));
				break;
			}
		}

		if (lastMessage.role() == ChatRole.ASSISTANT) {
			List<ToolCall> toolCalls = lastMessage.toolCalls();

			if (enableActingLog) {
				logger.info("[ThreadId {}] Agent {} acting with {} tools.", config.threadId().orElse(THREAD_ID_DEFAULT),
						agentName, toolCalls.size());
			}

			return batchExecutor.executeBatch(toolCalls, state, config);
		}
		else if (lastMessage.role() == ChatRole.TOOL) {
			return batchExecutor.executePartialContinuation(messages, state, config);
		}
		else {
			throw new IllegalStateException("Last message must have the ASSISTANT or TOOL role");
		}
	}

	/**
	 * Derives the structured failure metadata for an error response from the throwable
	 * that caused it: a
	 * {@link io.github.agentic.ai.agent.orchestration.interceptor.ToolCallResponse#FAILURE_KIND_METADATA_KEY
	 * failure kind} and, when available, the
	 * {@link io.github.agentic.ai.agent.orchestration.interceptor.ToolCallResponse#EXCEPTION_TYPE_METADATA_KEY
	 * class name} of the underlying exception. Completion and execution wrappers are
	 * unwrapped before classifying the failure.
	 */
	static Map<String, Object> failureMetadata(Throwable error) {
		return ToolCallFailureClassifier.failureMetadata(error);
	}

	private ToolRegistry activeToolRegistry(RunnableConfig config) {
		AgentToolBindings bindings = toolBindings.current(config);
		return bindings == null ? toolRegistry : bindings.registry();
	}

	public String getName() {
		return AGENT_TOOL_NAME;
	}

	public static Builder builder() {
		return new Builder();
	}

	public static class Builder {

		private ToolRegistry toolRegistry = new ToolRegistry(List.of());

		public Builder toolRegistry(ToolRegistry toolRegistry) {
			this.toolRegistry = Objects.requireNonNull(toolRegistry, "toolRegistry must not be null");
			return this;
		}

		private String agentName;

		private boolean enableActingLog;

		private boolean parallelToolExecution = false;

		private int maxParallelTools = 5;

		private Duration toolExecutionTimeout = Duration.ofMinutes(5);

		private boolean validateToolArguments = false;

		private BusinessOutcomeMapperRegistry businessOutcomeMappers = BusinessOutcomeMapperRegistry.empty();

		private Map<String, Object> toolContext = new HashMap<>();

		private AgentToolBindingStore toolBindingStore = new AgentToolBindingStore();

		private boolean throwOnToolError;

		private ToolContextPatchPolicy toolContextPatchPolicy;

		private boolean strictToolState;

		/** Controls failure propagation for provider-neutral tool stages. */
		public Builder throwOnToolError(boolean throwOnToolError) {
			this.throwOnToolError = throwOnToolError;
			return this;
		}

		/**
		 * Opt-in policy gating tool context patches at the merge boundary. Default
		 * {@code null}: every patch is merged, matching the historical behavior.
		 * @param toolContextPatchPolicy the patch policy to enforce, or {@code null} to
		 * disable patch admission
		 * @return this builder
		 */
		public Builder toolContextPatchPolicy(ToolContextPatchPolicy toolContextPatchPolicy) {
			this.toolContextPatchPolicy = toolContextPatchPolicy;
			return this;
		}

		/**
		 * Opt-in strict tool-state mode. Tools then see a read-only view of the state
		 * instead of the live map or a shallow snapshot, a failed call's patch is always
		 * discarded regardless of the patch policy, sequential merges honor the declared
		 * KeyStrategies, and parallel merges refuse keys written by several tools without
		 * a declared strategy. Default {@code false}: legacy behavior.
		 * @param strict true to enable strict tool-state semantics
		 * @return this builder
		 */
		public Builder strictToolState(boolean strict) {
			this.strictToolState = strict;
			return this;
		}

		private Builder() {
		}

		public Builder agentName(String agentName) {
			this.agentName = agentName;
			return this;
		}

		public Builder enableActingLog(boolean enableActingLog) {
			this.enableActingLog = enableActingLog;
			return this;
		}

		/**
		 * Enable parallel execution of multiple tool calls. When enabled, tools will
		 * execute concurrently up to {@link #maxParallelTools} limit.
		 * @param parallel true to enable parallel execution
		 * @return this builder
		 */
		public Builder parallelToolExecution(boolean parallel) {
			this.parallelToolExecution = parallel;
			return this;
		}

		/**
		 * Set the maximum number of tools to execute in parallel. This limits concurrent
		 * tool executions to prevent resource exhaustion.
		 * @param max the maximum parallel tools (default: 5)
		 * @return this builder
		 * @throws IllegalArgumentException if max is less than 1
		 */
		public Builder maxParallelTools(int max) {
			if (max < 1) {
				throw new IllegalArgumentException("maxParallelTools must be at least 1");
			}
			this.maxParallelTools = max;
			return this;
		}

		/**
		 * Set the timeout for each tool execution.
		 * @param timeout the timeout duration (default: 5 minutes)
		 * @return this builder
		 */
		public Builder toolExecutionTimeout(Duration timeout) {
			this.toolExecutionTimeout = timeout;
			return this;
		}

		/**
		 * Set the registry used to reinterpret successful raw tool results as business
		 * failures. Default: {@link BusinessOutcomeMapperRegistry#empty()}.
		 * @param registry the business outcome mapper registry
		 * @return this builder
		 */
		public Builder businessOutcomeMappers(BusinessOutcomeMapperRegistry registry) {
			this.businessOutcomeMappers = Objects.requireNonNull(registry,
					"businessOutcomeMappers must not be null");
			return this;
		}

		/**
		 * Enable opt-in validation of tool-call arguments against the tool's declared
		 * input schema before dispatch. Default: false (legacy pass-through).
		 * @param validate true to validate tool arguments before dispatch
		 * @return this builder
		 */
		public Builder validateToolArguments(boolean validate) {
			this.validateToolArguments = validate;
			return this;
		}

		public Builder toolBindingStore(AgentToolBindingStore toolBindingStore) {
			this.toolBindingStore = Objects.requireNonNull(toolBindingStore, "toolBindingStore must not be null");
			return this;
		}

		public Builder toolContext(Map<String, Object> toolContext) {
			this.toolContext = new HashMap<>(toolContext);
			return this;
		}

		public AgentToolNode build() {
			Objects.requireNonNull(toolExecutionTimeout, "toolExecutionTimeout must not be null");
			if (toolExecutionTimeout.isZero() || toolExecutionTimeout.isNegative()) {
				throw new IllegalArgumentException("toolExecutionTimeout must be positive");
			}
			return new AgentToolNode(this);
		}

	}

}
