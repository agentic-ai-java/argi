/*
 * Copyright 2025-2026 the original author or authors.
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
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

import io.github.agentic.ai.agent.orchestration.interceptor.ToolCallHandler;
import io.github.agentic.ai.agent.orchestration.interceptor.ToolCallRequest;
import io.github.agentic.ai.agent.orchestration.interceptor.ToolCallResponse;
import io.github.agentic.ai.agent.orchestration.interceptor.ToolInterceptor;
import io.github.agentic.ai.agent.orchestration.interceptor.ToolOutcome;
import io.github.agentic.ai.agent.orchestration.tool.ToolCancelledException;
import io.github.agentic.ai.agent.orchestration.tool.ToolStateCollector;
import io.github.agentic.ai.agent.outcome.BusinessOutcomeMapperRegistry;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchPolicy;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchSpec;
import io.github.agentic.ai.api.chat.ChatMessage;
import io.github.agentic.ai.api.chat.ToolCall;
import io.github.agentic.ai.api.chat.ToolDefinition;
import io.github.agentic.ai.api.tool.Tool;
import io.github.agentic.ai.api.tool.ToolContext;
import io.github.agentic.ai.api.tool.ToolRegistry;
import io.github.agentic.ai.api.tool.ToolResult;
import io.github.agentic.ai.workflow.graph.OverAllState;
import io.github.agentic.ai.workflow.graph.RunnableConfig;
import io.github.agentic.ai.workflow.graph.checkpoint.lease.LeaseLostException;
import io.github.agentic.ai.workflow.graph.state.strategy.AppendStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static io.github.agentic.ai.agent.orchestration.tools.ToolContextConstants.AGENT_STATE_FOR_UPDATE_CONTEXT_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pins the exact execution-stage ordering, failure classification, and patch commit
 * invariants across the internal collaborators of {@link AgentToolNode}.
 */
@Timeout(10)
class AgentToolNodeExecutionContractTest {

	private static final String STRICT_SCHEMA = """
			{
			  "type": "object",
			  "properties": {
			    "amount": { "type": "integer" }
			  },
			  "required": ["amount"],
			  "additionalProperties": false
			}
			""";

	@Test
	void executesStagesInExactOrderFromInterceptorThroughPatchCommit() throws Exception {
		List<String> events = Collections.synchronizedList(new ArrayList<>());
		Tool paymentTool = new Tool() {
			@Override
			public ToolDefinition definition() {
				return new ToolDefinition("pay", "Process payment", STRICT_SCHEMA);
			}

			@Override
			@SuppressWarnings("unchecked")
			public CompletionStage<ToolResult> execute(ToolCall call, ToolContext context) {
				events.add("tool:execute");
				Map<String, Object> updates = (Map<String, Object>) context.attributes()
					.get(AGENT_STATE_FOR_UPDATE_CONTEXT_KEY);
				updates.put("receipt", "rcpt-1");
				return CompletableFuture.completedFuture(ToolResult.text("paid"));
			}
		};

		BusinessOutcomeMapperRegistry mappers = BusinessOutcomeMapperRegistry.builder()
			.declare("pay", (call, result) -> {
				events.add("outcome:map");
				return result;
			})
			.build();

		ToolContextPatchPolicy patchPolicy = ToolContextPatchPolicy.builder()
			.specFor("pay", ToolContextPatchSpec.builder().writableKey("receipt").keyType("receipt", String.class).build())
			.build();

		AgentToolNode node = AgentToolNode.builder()
			.toolRegistry(new ToolRegistry(List.of(paymentTool)))
			.validateToolArguments(true)
			.businessOutcomeMappers(mappers)
			.toolContextPatchPolicy(patchPolicy)
			.toolExecutionTimeout(Duration.ofSeconds(5))
			.build();

		// Dynamically attach interceptor after node construction.
		node.setToolInterceptors(List.of(new ToolInterceptor() {
			@Override
			public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
				events.add("interceptor:before");
				ToolCallResponse response = handler.call(request);
				events.add("interceptor:after");
				return response;
			}

			@Override
			public String getName() {
				return "order-recorder";
			}
		}));

		OverAllState state = assistantState(new ToolCall("c1", "pay", "{\"amount\":42}"));
		Map<String, Object> output = node.apply(state, RunnableConfig.builder().build());

		assertThat(events).containsExactly("interceptor:before", "tool:execute", "outcome:map", "interceptor:after");
		assertThat(output).containsEntry("receipt", "rcpt-1");
	}

	@Test
	void interceptorRunsBeforeArgumentValidationAndInvalidArgumentsShortCircuitInvocation() throws Exception {
		List<String> events = Collections.synchronizedList(new ArrayList<>());
		AtomicInteger toolCalls = new AtomicInteger();
		Tool strictTool = new Tool() {
			@Override
			public ToolDefinition definition() {
				return new ToolDefinition("pay", "Process payment", STRICT_SCHEMA);
			}

			@Override
			public CompletionStage<ToolResult> execute(ToolCall call, ToolContext context) {
				toolCalls.incrementAndGet();
				events.add("tool:execute");
				return CompletableFuture.completedFuture(ToolResult.text("should-not-run"));
			}
		};

		AgentToolNode node = AgentToolNode.builder()
			.toolRegistry(new ToolRegistry(List.of(strictTool)))
			.validateToolArguments(true)
			.toolExecutionTimeout(Duration.ofSeconds(5))
			.build();

		node.setToolInterceptors(List.of(new ToolInterceptor() {
			@Override
			public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
				events.add("interceptor:before");
				ToolCallResponse response = handler.call(request);
				events.add("interceptor:after:" + response.isError());
				return response;
			}

			@Override
			public String getName() {
				return "validation-order";
			}
		}));

		OverAllState state = assistantState(new ToolCall("c1", "pay", "{\"amount\":\"not-an-int\"}"));
		Map<String, Object> output = node.apply(state, RunnableConfig.builder().build());

		assertThat(events).containsExactly("interceptor:before", "interceptor:after:true");
		assertThat(toolCalls).hasValue(0);
		@SuppressWarnings("unchecked")
		List<ChatMessage> messages = (List<ChatMessage>) output.get("messages");
		assertThat(messages).hasSize(1);
		assertThat(messages.get(0).text()).contains("Invalid tool arguments");
	}

	@Test
	void businessFailedOutcomeDoesNotPublishInvocationUpdatesEvenWithoutPatchPolicy() throws Exception {
		Tool writingTool = new Tool() {
			@Override
			public ToolDefinition definition() {
				return new ToolDefinition("charge", "Charge card", "{}");
			}

			@Override
			@SuppressWarnings("unchecked")
			public CompletionStage<ToolResult> execute(ToolCall call, ToolContext context) {
				Map<String, Object> updates = (Map<String, Object>) context.attributes()
					.get(AGENT_STATE_FOR_UPDATE_CONTEXT_KEY);
				updates.put("charged", true);
				return CompletableFuture.completedFuture(ToolResult.text("{\"declined\":true}"));
			}
		};

		BusinessOutcomeMapperRegistry mappers = BusinessOutcomeMapperRegistry.builder()
			.declare("charge", (call, result) -> new ToolResult(result.content(), true, Map.of("reason", "declined")))
			.build();

		AgentToolNode node = AgentToolNode.builder()
			.toolRegistry(new ToolRegistry(List.of(writingTool)))
			.businessOutcomeMappers(mappers)
			.toolExecutionTimeout(Duration.ofSeconds(5))
			.build();

		OverAllState state = assistantState(new ToolCall("c1", "charge", "{}"));
		Map<String, Object> output = node.apply(state, RunnableConfig.builder().build());

		assertThat(output).doesNotContainKey("charged");
		@SuppressWarnings("unchecked")
		List<ChatMessage> messages = (List<ChatMessage>) output.get("messages");
		assertThat(messages).hasSize(1);
		assertThat(messages.get(0).metadata()).containsEntry("tool.error", true);
		assertThat(messages.get(0).metadata()).containsEntry("reason", "declined");
	}

	@Test
	void failureClassifierUnwrapsClassifiesAndPropagatesConsistently() {
		TimeoutException timeout = new TimeoutException("slow");
		Throwable nested = new CompletionException(new ExecutionException(timeout));
		assertThat(ToolCallFailureClassifier.unwrap(nested)).isSameAs(timeout);
		assertThat(ToolCallFailureClassifier.failureMetadata(nested))
			.containsEntry(ToolCallResponse.FAILURE_KIND_METADATA_KEY, ToolCallResponse.FAILURE_KIND_TIMEOUT)
			.containsEntry(ToolCallResponse.EXCEPTION_TYPE_METADATA_KEY, TimeoutException.class.getName());
		assertThat(AgentToolNode.failureMetadata(nested)).isEqualTo(ToolCallFailureClassifier.failureMetadata(nested));

		assertThat(ToolCallFailureClassifier.failureMetadata(new CancellationException()))
			.containsEntry(ToolCallResponse.FAILURE_KIND_METADATA_KEY, ToolCallResponse.FAILURE_KIND_CANCELLED);
		assertThat(ToolCallFailureClassifier.failureMetadata(new ToolCancelledException("stop")))
			.containsEntry(ToolCallResponse.FAILURE_KIND_METADATA_KEY, ToolCallResponse.FAILURE_KIND_CANCELLED);
		assertThat(ToolCallFailureClassifier.extractErrorMessage(new ToolCancelledException("stop")))
			.isEqualTo("Tool execution was cancelled");
		assertThat(ToolCallFailureClassifier.extractErrorMessage(null)).isEqualTo("Unknown error");

		LeaseLostException leaseLoss = new LeaseLostException("thread-1", UUID.randomUUID(), 1L, "lease lost");
		assertThat(ToolCallFailureClassifier.leaseLost(new CompletionException(new RuntimeException(leaseLoss))))
			.isSameAs(leaseLoss);
		assertThat(ToolCallFailureClassifier.leaseLost(new RuntimeException("plain"))).isNull();

		ToolCallFailureClassifier.propagateIfConfigured(new Exception("ignored"), false, "toolA");
		IllegalArgumentException runtime = new IllegalArgumentException("bad");
		assertThatThrownBy(() -> ToolCallFailureClassifier.propagateIfConfigured(runtime, true, "toolA"))
			.isSameAs(runtime);
		Exception checked = new Exception("checked");
		assertThatThrownBy(() -> ToolCallFailureClassifier.propagateIfConfigured(checked, true, "toolA"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessage("Tool execution failed: toolA")
			.hasCause(checked);
		assertThatThrownBy(() -> ToolCallFailureClassifier.propagateIfConfigured(checked, true, null))
			.isInstanceOf(IllegalStateException.class)
			.hasMessage("Tool execution failed")
			.hasCause(checked);
	}

	@Test
	void patchCoordinatorIsolatesStrictStateAndMergesSequentialAndParallelPatches() {
		ToolStatePatchCoordinator coordinator = new ToolStatePatchCoordinator(null, true);
		Map<String, Object> raw = new HashMap<>();
		raw.put("items", new ArrayList<>(List.of("seed")));
		OverAllState state = new OverAllState(raw);
		state.registerKeyAndStrategy("items", new AppendStrategy());

		OverAllState visible = coordinator.toolVisibleState(state);
		@SuppressWarnings("unchecked")
		List<String> visibleItems = (List<String>) visible.value("items").orElseThrow();
		assertThatThrownBy(() -> visibleItems.add("mutated")).isInstanceOf(UnsupportedOperationException.class);

		Map<String, Object> merged = new HashMap<>();
		coordinator.mergeSequentialPatch("toolA", ToolCallResponse.success("ok", "toolA", "c1"),
				Map.of("items", List.of("a")), merged, state);
		coordinator.mergeSequentialPatch("toolB", ToolCallResponse.error("c2", "toolB", "err"),
				Map.of("items", List.of("dropped")), merged, state);
		assertThat(merged).containsEntry("items", List.of("a"));

		List<ToolCall> calls = List.of(new ToolCall("c1", "toolA", "{}"), new ToolCall("c2", "toolB", "{}"));
		ToolStateCollector collector = new ToolStateCollector(2, state.keyStrategies());
		collector.createToolUpdateMap(0).put("items", List.of("p1"));
		collector.createToolUpdateMap(1).put("items", List.of("p2-failed"));
		AtomicReferenceArray<ToolCallResponse> responses = new AtomicReferenceArray<>(2);
		responses.set(0, ToolCallResponse.success("ok", "toolA", "c1"));
		responses.set(1, ToolCallResponse.from(calls.get(1), ToolResult.error("failed"), ToolOutcome.BUSINESS_FAILED));

		Map<String, Object> parallelMerged = coordinator.finalizeParallelPatches(calls, responses, collector, state);
		assertThat(parallelMerged).containsEntry("items", List.of("p1"));
	}

	private static OverAllState assistantState(ToolCall... calls) {
		OverAllState state = new OverAllState();
		state.updateState(Map.of("messages", List.of(ChatMessage.assistant("", List.of(calls)))));
		return state;
	}

}
