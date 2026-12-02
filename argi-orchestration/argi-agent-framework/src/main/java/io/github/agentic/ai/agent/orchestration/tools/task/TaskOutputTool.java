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
package io.github.agentic.ai.agent.orchestration.tools.task;

import com.fasterxml.jackson.annotation.JsonClassDescription;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import io.github.agentic.ai.api.tool.ToolContext;
import io.github.agentic.ai.api.tool.Tool;
import io.github.agentic.ai.workflow.graph.RunnableConfig;
import io.github.agentic.ai.agent.orchestration.tool.TypedTool;
import io.github.agentic.ai.agent.orchestration.tools.ToolContextHelper;
import io.github.agentic.ai.runtime.execution.TrustedExecutionContext;
import io.github.agentic.ai.workflow.graph.observation.trace.AgentTraceContext;
import io.github.agentic.ai.workflow.graph.observation.trace.AgentTraceOperation;
import io.github.agentic.ai.workflow.graph.observation.trace.AgentTraceSpan;
import io.github.agentic.ai.workflow.graph.observation.trace.AgentTracer;
import org.springframework.util.Assert;

import java.util.Map;
import java.util.function.BiFunction;

import static io.github.agentic.ai.agent.orchestration.tools.ToolContextConstants.AGENT_CONFIG_CONTEXT_KEY;

/**
 * Tool for retrieving output from running or completed background tasks.
 * <p>
 * Use this tool when TaskTool was invoked with run_in_background=true. Provides the
 * task_id to check status and retrieve results.
 */
public class TaskOutputTool implements BiFunction<TaskOutputTool.Request, ToolContext, String> {

	// @formatter:off
	public static final String DEFAULT_DESCRIPTION = """
		Retrieves output from a running or completed background task (sub-agent).

		Use when:
		- A Task was launched with run_in_background=true
		- You need to check status or get results from a background sub-agent

		Parameters:
		- task_id: The task ID returned by the Task tool when run_in_background was true
		- block: Whether to wait for completion (default: true)
		- timeout: Max wait time in milliseconds (default: 30000, max: 600000)
		""";
	// @formatter:on

	private final TaskRepository taskRepository;

	private final AgentTracer agentTracer;

	private final TaskTraceCorrelation traceCorrelation;

	public TaskOutputTool(TaskRepository taskRepository) {
		this(taskRepository, null, null);
	}

	/**
	 * Create a TaskOutputTool with optional cross-agent trace correlation. The tracer is an
	 * explicit opt-in; with a null tracer the historical behavior is preserved exactly.
	 * @param taskRepository the repository that holds the background tasks
	 * @param agentTracer the cross-agent tracer, may be null
	 * @param traceCorrelation the correlation store shared with the TaskTool, may be null
	 */
	public TaskOutputTool(TaskRepository taskRepository, AgentTracer agentTracer,
			TaskTraceCorrelation traceCorrelation) {
		Assert.notNull(taskRepository, "taskRepository must not be null");
		this.taskRepository = taskRepository;
		this.agentTracer = agentTracer;
		this.traceCorrelation = traceCorrelation;
		if (this.traceCorrelation != null) {
			// Register the store instance itself so repeated tool builds against one
			// repository deduplicate onto a single listener (#370 review).
			this.taskRepository.addLifecycleListener(this.traceCorrelation);
		}
	}

	@Override
	public String apply(Request request, ToolContext toolContext) {
		// Extract caller tenant for tenant isolation
		String callerTenantId = null;
		Object configObj = toolContext.attributes().get(AGENT_CONFIG_CONTEXT_KEY);
		if (configObj instanceof RunnableConfig config) {
			TrustedExecutionContext trustCtx = config.trustedExecutionContext().orElse(null);
			if (trustCtx != null && trustCtx.tenant() != null) {
				callerTenantId = trustCtx.tenant().id();
			}
		}

		BackgroundTask bgTask = this.taskRepository.getTask(request.taskId(), callerTenantId);

		if (bgTask == null) {
			// The task is gone from the repository (removed, cleared or expired):
			// release the correlation so an idle shared store converges without new
			// submissions (#370 review gap 2). Only a truly absent task proves that: a
			// tenant-filtered miss hides another tenant's task, whose correlation must
			// survive this caller's poll (#370 review).
			if (this.traceCorrelation != null && this.taskRepository.getTask(request.taskId()) == null) {
				this.traceCorrelation.forget(request.taskId());
			}
			return "Error: No background task found with ID: " + request.taskId();
		}

		boolean shouldBlock = request.block() == null || request.block();
		long timeoutMs = request.timeout() != null ? Math.min(request.timeout(), 600000) : 30000;

		boolean tracing = this.agentTracer != null && this.agentTracer.isEnabled();
		AgentTraceContext context = tracing ? receiveContext(request.taskId(), toolContext) : null;

		try (AgentTraceSpan span = tracing
				? startReceiveSpan(request.taskId(), context)
				: AgentTraceSpan.disabled()) {
			String outcome = null;
			if (shouldBlock && !bgTask.isCompleted()) {
				boolean completed = false;
				try {
					completed = bgTask.waitForCompletion(timeoutMs);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					span.outcome("interrupted").success();
					return "Error: Wait for task interrupted";
				}
				outcome = completed ? null : "timeout";
			}

			StringBuilder result = new StringBuilder();
			result.append("Task ID: ").append(request.taskId()).append("\n");
			result.append("Status: ").append(bgTask.getStatus()).append("\n\n");

			if (bgTask.isCompleted() && bgTask.getResult() != null) {
				result.append("Result:\n").append(bgTask.getResult());
			}
			else if (bgTask.getError() != null) {
				result.append("Error:\n").append(bgTask.getError().getMessage());
				if (bgTask.getError().getCause() != null) {
					result.append("\nCause: ").append(bgTask.getError().getCause().getMessage());
				}
				span.error(bgTask.getError()).outcome("failed");
				return result.toString();
			}
			else if (!bgTask.isCompleted()) {
				result.append("Task still running...");
				span.outcome(outcome != null ? outcome : "still-running").success();
				return result.toString();
			}

			span.outcome(outcome != null ? outcome : "completed").success();
			return result.toString();
		}
	}

	/**
	 * Start the receive span as a consumer; when the delegation context is known (fan-in
	 * or long-running waits), the span links back to the delegation id instead of
	 * depending on thread-local propagation.
	 */
	private AgentTraceSpan startReceiveSpan(String taskId, AgentTraceContext context) {
		AgentTraceSpan span = this.agentTracer.start(AgentTraceOperation.TASK_RECEIVE, context).role("consumer");
		if (context != null && context.delegationId() != null) {
			span.linkToDelegation(context.delegationId());
		}
		return span;
	}

	private AgentTraceContext receiveContext(String taskId, ToolContext toolContext) {
		AgentTraceContext recorded = this.traceCorrelation != null ? this.traceCorrelation.correlation(taskId).orElse(null)
				: null;
		if (recorded != null) {
			return recorded;
		}
		Map<String, Object> state = ToolContextHelper.getState(toolContext).map(stateValue -> stateValue.data())
			.orElse(null);
		return AgentTraceContext.capture(ToolContextHelper.getConfig(toolContext).orElse(null), state)
			.withTaskId(taskId);
	}

	/**
	 * Request structure for the TaskOutput tool.
	 */
	@JsonClassDescription("Request to get output from a background task")
	public record Request(
			@JsonProperty(required = true,
					value = "task_id") @JsonPropertyDescription("The task ID to get output from") String taskId,

			@JsonProperty(
					value = "block") @JsonPropertyDescription("Whether to wait for completion (default: true)") Boolean block,

			@JsonProperty(
					value = "timeout") @JsonPropertyDescription("Max wait time in milliseconds (default: 30000)") Long timeout) {
	}

	public static Builder builder() {
		return new Builder();
	}

	public static class Builder {

		private TaskRepository taskRepository;

		private AgentTracer agentTracer;

		private TaskTraceCorrelation traceCorrelation;

		private String name = "TaskOutput";

		private String description = DEFAULT_DESCRIPTION;

		public Builder taskRepository(TaskRepository taskRepository) {
			Assert.notNull(taskRepository, "taskRepository must not be null");
			this.taskRepository = taskRepository;
			return this;
		}

		/**
		 * Enable cross-agent trace correlation with the given tracer.
		 * @param agentTracer the tracer, may be null to keep tracing disabled
		 * @return this builder
		 */
		public Builder agentTracer(AgentTracer agentTracer) {
			this.agentTracer = agentTracer;
			return this;
		}

		/**
		 * Share one correlation store between TaskTool and TaskOutputTool so receive spans
		 * can link to their delegation span.
		 * @param traceCorrelation the shared store, may be null
		 * @return this builder
		 */
		public Builder traceCorrelation(TaskTraceCorrelation traceCorrelation) {
			this.traceCorrelation = traceCorrelation;
			return this;
		}

		public Builder withName(String name) {
			this.name = name != null ? name : "TaskOutput";
			return this;
		}

		public Builder withDescription(String description) {
			this.description = description;
			return this;
		}

		public Tool build() {
			Assert.notNull(this.taskRepository, "taskRepository must be provided");
			return TypedTool
				.builder(this.name, new TaskOutputTool(this.taskRepository, this.agentTracer, this.traceCorrelation))
				.description(this.description)
				.inputType(Request.class)
				.build();
		}

	}

}
