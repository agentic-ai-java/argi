/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.agentic.ai.agent.react;

import io.github.agentic.ai.agent.Agent;
import io.github.agentic.ai.agent.durable.DurableSession;
import io.github.agentic.ai.agent.durable.ToolTaskIdentity;
import io.github.agentic.ai.agent.AgentEvent;
import io.github.agentic.ai.agent.AgentExecutionContext;
import io.github.agentic.ai.agent.AgentOutcome;
import io.github.agentic.ai.agent.AgentRequest;
import io.github.agentic.ai.api.chat.ChatClient;
import io.github.agentic.ai.api.chat.ChatEvent;
import io.github.agentic.ai.api.chat.ChatMessage;
import io.github.agentic.ai.api.chat.ChatRole;
import io.github.agentic.ai.api.chat.ChatRequest;
import io.github.agentic.ai.api.chat.ChatResponse;
import io.github.agentic.ai.api.chat.ToolCall;
import io.github.agentic.ai.api.chat.Usage;
import io.github.agentic.ai.api.tool.Tool;
import io.github.agentic.ai.api.tool.ToolContext;
import io.github.agentic.ai.api.tool.ToolRegistry;
import io.github.agentic.ai.api.tool.ToolResult;
import io.github.agentic.ai.agent.AgentResult;
import io.github.agentic.ai.agent.outcome.BusinessOutcomeMapperRegistry;
import io.github.agentic.ai.agent.interceptor.ModelCallHandler;
import io.github.agentic.ai.agent.interceptor.ModelInterceptor;
import io.github.agentic.ai.agent.interceptor.ModelRequest;
import io.github.agentic.ai.agent.interceptor.ModelResponse;
import io.github.agentic.ai.agent.interceptor.authorization.AuthorizationDecision;
import io.github.agentic.ai.agent.interceptor.authorization.ToolAuthorizationPolicy;
import io.github.agentic.ai.agent.result.StructuredOutputFinalizer;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchPolicy;
import io.github.agentic.ai.agent.tool.patch.strict.StateIsolation;
import io.github.agentic.ai.agent.tool.patch.strict.StrictPatchAdmission;
import io.github.agentic.ai.agent.tool.patch.strict.ToolUpdateUnit;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchValidator;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchViolationException;
import io.github.agentic.ai.agent.validation.ToolArgumentValidator;
import io.github.agentic.ai.runtime.execution.run.RunPayload;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import reactor.adapter.JdkFlowAdapter;

/**
 * A graph-independent ReAct loop. Each turn performs model call, tool authorization
 * and validation, tool execution, context-patch admission, then either terminates or
 * starts another model turn. It does not construct StateGraph, CompiledGraph or
 * RunnableConfig and it has no checkpoint or scheduler dependency.
 */
public final class ReActAgent implements Agent {

	private final ChatClient chatClient;

	private final ToolRegistry tools;

	private final List<ModelInterceptor> interceptors;

	private final ToolAuthorizationPolicy authorizationPolicy;

	private final boolean validateToolArguments;

	private final ToolContextPatchPolicy patchPolicy;

	private final boolean strictToolState;

	private final BusinessOutcomeMapperRegistry outcomeMappers;

	private final HumanInTheLoop humanInTheLoop;

	private final StructuredOutputFinalizer outputFinalizer;

	private final String outputSchema;

	private final int maxTurns;

	private final boolean streamModel;

	private final Function<Map<String, Object>, ToolRegistry> dynamicToolProvider;

	private ReActAgent(Builder builder) {
		this.chatClient = Objects.requireNonNull(builder.chatClient, "chatClient must not be null");
		this.tools = Objects.requireNonNull(builder.tools, "tools must not be null");
		this.interceptors = List.copyOf(builder.interceptors);
		this.authorizationPolicy = Objects.requireNonNull(builder.authorizationPolicy,
				"authorizationPolicy must not be null");
		this.validateToolArguments = builder.validateToolArguments;
		this.patchPolicy = builder.patchPolicy;
		this.strictToolState = builder.strictToolState;
		this.outcomeMappers = Objects.requireNonNull(builder.outcomeMappers, "outcomeMappers must not be null");
		this.humanInTheLoop = builder.humanInTheLoop;
		this.outputFinalizer = builder.outputFinalizer;
		this.outputSchema = builder.outputSchema;
		this.maxTurns = builder.maxTurns;
		this.streamModel = builder.streamModel;
		this.dynamicToolProvider = builder.dynamicToolProvider;
	}

	public static Builder builder(ChatClient chatClient) {
		return new Builder(chatClient);
	}

	@Override
	public Flow.Publisher<AgentEvent> stream(AgentRequest request, AgentExecutionContext context) {
		Objects.requireNonNull(request, "request must not be null");
		Objects.requireNonNull(context, "context must not be null");
		return subscriber -> new RunSubscription(request, context, subscriber, null).subscribe();
	}

	/**
	 * Explicit per-invocation journal path. The session restores its own committed
	 * input/state.
	 */
	public Flow.Publisher<AgentEvent> stream(AgentRequest request, AgentExecutionContext context,
			DurableSession session) {
		Objects.requireNonNull(session, "session cannot be null");
		if (!session.runId().equals(context.trusted().runId())) {
			throw new IllegalArgumentException("Session and execution context must identify the same run");
		}
		if (request.resumeToken() != null || humanInTheLoop != null) {
			throw new IllegalArgumentException("Durable HITL requires a separate continuation protocol");
		}
		if (outputFinalizer != null && outputFinalizer.usesModelRepair()) {
			throw new IllegalArgumentException("Model-based output repair is not journaled by this execution path");
		}
		return subscriber -> new RunSubscription(request, context, subscriber, session).subscribe();
	}

	public CompletableFuture<AgentOutcome> invoke(AgentRequest request, AgentExecutionContext context,
			DurableSession session) {
		Agent execution = (input, scope) -> stream(input, scope, session);
		return execution.invoke(request, context);
	}

	public static final class Builder {

		private final ChatClient chatClient;

		private ToolRegistry tools = new ToolRegistry(List.of());

		private List<ModelInterceptor> interceptors = List.of();

		private ToolAuthorizationPolicy authorizationPolicy = ToolAuthorizationPolicy.allowAll();

		private boolean validateToolArguments;

		private ToolContextPatchPolicy patchPolicy;

		private boolean strictToolState;

		private BusinessOutcomeMapperRegistry outcomeMappers = BusinessOutcomeMapperRegistry.empty();

		private HumanInTheLoop humanInTheLoop;

		private StructuredOutputFinalizer outputFinalizer;

		private String outputSchema;

		private int maxTurns = 16;

		private boolean streamModel;

		private Function<Map<String, Object>, ToolRegistry> dynamicToolProvider;

		private Builder(ChatClient chatClient) {
			this.chatClient = Objects.requireNonNull(chatClient, "chatClient must not be null");
		}

		public Builder tools(ToolRegistry tools) {
			this.tools = Objects.requireNonNull(tools, "tools must not be null");
			return this;
		}

		public Builder interceptors(List<? extends ModelInterceptor> interceptors) {
			this.interceptors = List.copyOf(Objects.requireNonNull(interceptors, "interceptors must not be null"));
			return this;
		}

		public Builder authorizationPolicy(ToolAuthorizationPolicy policy) {
			this.authorizationPolicy = Objects.requireNonNull(policy, "policy must not be null");
			return this;
		}

		public Builder validateToolArguments(boolean validate) {
			this.validateToolArguments = validate;
			return this;
		}

		public Builder patchPolicy(ToolContextPatchPolicy patchPolicy) {
			this.patchPolicy = patchPolicy;
			return this;
		}

		/**
		 * Opt-in strict tool-state mode. Tools then receive a read-only view of the
		 * invocation state instead of the live map (writes escape only through the
		 * {@link ToolContextPatchProvider} patch channel), and a failed call's patch is
		 * always discarded regardless of {@code discardPatchOnFailedResult}. Merging
		 * stays sequential last-write-wins, deliberately diverging from the graph path's
		 * KeyStrategy-honoring strict merges: the ReAct state is an invocation-local
		 * output map rather than the shared graph blackboard, and tool execution is
		 * sequential, so the result is already deterministic w.r.t. completion order.
		 * Default {@code false}: legacy behavior.
		 * @param strict true to enable strict tool-state semantics
		 * @return this builder
		 */
		public Builder strictToolState(boolean strict) {
			this.strictToolState = strict;
			return this;
		}

		public Builder outcomeMappers(BusinessOutcomeMapperRegistry outcomeMappers) {
			this.outcomeMappers = Objects.requireNonNull(outcomeMappers, "outcomeMappers must not be null");
			return this;
		}

		public Builder humanInTheLoop(HumanInTheLoop humanInTheLoop) {
			this.humanInTheLoop = humanInTheLoop;
			return this;
		}

		public Builder outputSchema(String outputSchema) {
			this.outputSchema = outputSchema;
			return this;
		}

		public Builder outputFinalizer(StructuredOutputFinalizer outputFinalizer) {
			this.outputFinalizer = outputFinalizer;
			return this;
		}

		public Builder maxTurns(int maxTurns) {
			if (maxTurns < 1) {
				throw new IllegalArgumentException("maxTurns must be positive");
			}
			this.maxTurns = maxTurns;
			return this;
		}

		public Builder streamModel(boolean streamModel) {
			this.streamModel = streamModel;
			return this;
		}

		/** Resolves invocation-local tools after each completed tool turn. */
		public Builder dynamicTools(Function<Map<String, Object>, ToolRegistry> provider) {
			this.dynamicToolProvider = Objects.requireNonNull(provider, "provider must not be null");
			return this;
		}

		public ReActAgent build() {
			if (outputSchema != null && outputFinalizer == null) {
				outputFinalizer = new StructuredOutputFinalizer();
			}
			return new ReActAgent(this);
		}

	}

	private final class RunSubscription implements Flow.Subscription {

		private final AgentRequest request;

		private final DurableSession durable;

		private final List<AgentEvent> committedEvents = new ArrayList<>();

		private ToolTaskIdentity taskIdentity;

		private final AgentExecutionContext context;

		private final Flow.Subscriber<? super AgentEvent> subscriber;

		private final AtomicBoolean started = new AtomicBoolean();

		private final AtomicBoolean cancelled = new AtomicBoolean();

		private final AtomicReference<Flow.Subscription> modelSubscription = new AtomicReference<>();

		private final AtomicReference<CompletableFuture<?>> toolOperation = new AtomicReference<>();

		private RunSubscription(AgentRequest request, AgentExecutionContext context,
				Flow.Subscriber<? super AgentEvent> subscriber, DurableSession durable) {
			this.durable = durable;
			this.request = request;
			this.context = context;
			this.subscriber = Objects.requireNonNull(subscriber, "subscriber must not be null");
		}

		private void subscribe() {
			try {
				subscriber.onSubscribe(this);
			}
			catch (RuntimeException error) {
				cancel();
			}
		}

		@Override
		public void request(long demand) {
			if (demand <= 0) {
				if (started.compareAndSet(false, true)) {
					subscriber.onError(new IllegalArgumentException("demand must be positive"));
				}
				return;
			}
			if (!started.compareAndSet(false, true) || cancelled.get()) {
				return;
			}
			Thread worker = new Thread(this::runSafely, "argi-react-agent");
			worker.setDaemon(true);
			worker.start();
		}

		private void runSafely() {
			try {
				run();
				if (!cancelled.get()) {
					subscriber.onComplete();
				}
			}
			catch (Throwable error) {
				if (!cancelled.get()) {
					subscriber.onError(error);
				}
			}
		}

		@Override
		public void cancel() {
			if (cancelled.compareAndSet(false, true)) {
				context.control().cancel();
				Flow.Subscription subscription = modelSubscription.getAndSet(null);
				if (subscription != null) {
					subscription.cancel();
				}
				CompletableFuture<?> operation = toolOperation.get();
				if (operation != null) {
					operation.cancel(true);
				}
			}
		}

		private void run() {
			if (durable != null) {
				try (AutoCloseable ignored = durable.guard().onLoss(context.control()::loseOwnership)) {
					runDurable();
				}
				catch (Exception failure) {
					throw rethrow(failure);
				}
				return;
			}
			context.control().assertActive();
			if (request.resumeToken() != null) {
				if (humanInTheLoop == null) {
					throw new IllegalArgumentException("This ReAct agent does not support resume");
				}
				humanInTheLoop.validateResume(request, context);
			}
			List<ChatMessage> messages = new ArrayList<>(request.messages());
			Map<String, Object> state = new LinkedHashMap<>(request.inputs());
			UsageAccumulator usage = new UsageAccumulator();
			for (int turn = 0; turn < maxTurns; turn++) {
				context.control().assertActive();
				ToolRegistry availableTools = resolveTools(state);
				AtomicReference<ToolRegistry> effectiveTools = new AtomicReference<>(availableTools);
				ChatResponse response = modelTurn(messages, state, usage, availableTools, effectiveTools, turn);
				// The turn contract guarantees exactly one assistant message: direct
				// responses are validated by ModelResponse, and interceptor-supplied
				// streams are validated here, so the turn's complete snapshot and its
				// streamed deltas share exactly one invocation-local ID (issue #280).
				if (response.messages().size() != 1 || response.messages().get(0).role() != ChatRole.ASSISTANT) {
					throw new IllegalStateException("Model response must contain exactly one assistant message");
				}
				ChatMessage message = response.messages().get(0);
				String messageId = modelMessageId(turn);
				messages.add(message);
				emit(new AgentEvent.Message(messageId, message));
				if (response.toolCalls().isEmpty()) {
					finish(messages, state, usage.value(), message, messageId);
					return;
				}
				for (ToolCall call : response.toolCalls()) {
					ToolStep step = executeTool(call, messages, state, effectiveTools.get());
					if (step.suspension() != null) {
						AgentOutcome outcome = new AgentOutcome(AgentOutcome.Status.SUSPENDED, messages, state,
								usage.value(), step.suspension());
						emit(new AgentEvent.Finished(outcome));
						return;
					}
					if (step.returnDirect()) {
						finish(messages, state, usage.value(), messages.get(messages.size() - 1),
								toolMessageId(call));
						return;
					}
				}
			}
			throw new IllegalStateException("ReAct agent exceeded the configured turn limit");
		}

		// Message-ID scheme for the invocation-local AgentEvent contract (issue #280):
		// exactly one ID per logical message, shared by its streamed deltas and its
		// complete snapshot, centralized so the two can never drift apart again.
		private static String modelMessageId(int turn) {
			return "model-" + turn;
		}

		private static String toolMessageId(ToolCall call) {
			return "tool-" + call.id();
		}

		/**
		 * Kept separate to limit changes to the existing in-memory execution path.
		 *
		 * TODO: Consider sharing a cursor-driven loop with run(), while preserving
		 * durable commit-before-dispatch boundaries and the existing non-durable
		 * streaming and HITL behavior.
		 */
		private void runDurable() {
			context.control().assertActive();
			durable.start("react", durableState(request.messages(), request.inputs(), null));
			DurableState restored = DurableSession.decode(durable.checkpoint().engineState(), DurableState.class);
			if (durable.checkpoint().phase() == DurableSession.Phase.FINISHED) {
				AgentOutcome outcome = Objects.requireNonNull(restored.outcome());
				if (restored.structuredOutputJson() != null) {
					Map<String, Object> outputs = new LinkedHashMap<>(outcome.outputs());
					outputs.put("structuredOutput", new JsonMapper().readTree(restored.structuredOutputJson()));
					outcome = AgentOutcome.completed(outcome.messages(), outputs, outcome.usage());
				}
				emit(new AgentEvent.Finished(outcome));
				flushCommittedEvents();
				return;
			}
			List<ChatMessage> messages = new ArrayList<>(restored.messages());
			Map<String, Object> state = new LinkedHashMap<>(restored.state());
			UsageAccumulator usage = new UsageAccumulator();
			usage.restore(durable.checkpoint().usage());
			while (durable.checkpoint().round() < maxTurns) {
				context.control().assertActive();
				durable.guard().assertActive();
				ChatResponse response;
				if (durable.checkpoint().phase() == DurableSession.Phase.MODEL_READY) {
					ToolRegistry available = resolveTools(state);
					response = modelTurn(messages, state, usage, available, new AtomicReference<>(available),
							Math.toIntExact(durable.checkpoint().round()));
					if (response.messages().size() != 1 || response.messages().get(0).role() != ChatRole.ASSISTANT) {
						throw new IllegalStateException("Model response must contain exactly one assistant message");
					}
					durable.prepareResponse(response);
					messages.addAll(response.messages());
					durable.commitCheckpoint(durableState(messages, state, null));
					usage.restore(durable.checkpoint().usage());
				}
				else {
					response = durable.recordedTurn().response();
				}
				for (ChatMessage message : response.messages()) {
					emit(new AgentEvent.Message(durable.turn().turnId(), message));
				}
				emit(new AgentEvent.UsageUpdate(usage.value()));
				flushCommittedEvents();
				if (response.toolCalls().isEmpty()) {
					finish(messages, state, usage.value(), messages.get(messages.size() - 1), durable.turn().turnId());
					return;
				}
				List<ToolCall> calls = durable.plannedCalls();
				ToolRegistry available = durable.selectedTools();
				durable.beginTools();
				String directMessageId = null;
				for (int ordinal = 0; ordinal < calls.size(); ordinal++) {
					taskIdentity = durable.taskIdentity(ordinal);
					ToolStep step = executeTool(calls.get(ordinal), messages, state, available);
					if (step.returnDirect()) {
						directMessageId = toolMessageId(calls.get(ordinal));
						break;
					}
				}
				taskIdentity = null;
				if (directMessageId != null) {
					finish(messages, state, usage.value(), messages.get(messages.size() - 1), directMessageId);
					return;
				}
				durable.commitCheckpoint(durableState(messages, state, null));
				flushCommittedEvents();
			}
			throw new IllegalStateException("ReAct agent exceeded the configured turn limit");
		}

		private RunPayload durableState(List<ChatMessage> messages, Map<String, Object> state, AgentOutcome outcome) {
			String structuredOutputJson = null;
			if (outcome != null
					&& outcome.outputs().get("structuredOutput") instanceof tools.jackson.databind.JsonNode tree) {
				// Preserve the finalizer's JSON tree explicitly across the engine-neutral
				// checkpoint codec; it must not turn into a bean or an untyped Map on replay.
				structuredOutputJson = tree.toString();
				state = new LinkedHashMap<>(state);
				state.remove("structuredOutput");
				Map<String, Object> outputs = new LinkedHashMap<>(outcome.outputs());
				outputs.remove("structuredOutput");
				outcome = AgentOutcome.completed(outcome.messages(), outputs, outcome.usage());
			}
			return DurableSession.encode("argi.react-state",
					new DurableState(messages, state, outcome, structuredOutputJson));
		}

		private void flushCommittedEvents() {
			List<AgentEvent> events = List.copyOf(committedEvents);
			committedEvents.clear();
			for (AgentEvent event : events) {
				durable.guard().assertActive();
				context.control().assertActive();
				if (!cancelled.get()) {
					subscriber.onNext(event);
				}
			}
		}

		private ToolRegistry resolveTools(Map<String, Object> state) {
			if (dynamicToolProvider == null) {
				return tools;
			}
			ToolRegistry dynamic = Objects.requireNonNull(dynamicToolProvider.apply(Map.copyOf(state)),
					"dynamic tool provider returned no registry");
			// Static bindings shadow same-named dynamic disclosures instead of failing the
			// merge (issue #268: a testable duplicate-name policy, consistent with
			// ModelRequest.getTools()'s distinct order).
			Map<String, Tool> combined = new LinkedHashMap<>();
			for (Tool tool : tools.tools()) {
				combined.put(tool.definition().name(), tool);
			}
			for (Tool tool : dynamic.tools()) {
				combined.putIfAbsent(tool.definition().name(), tool);
			}
			return new ToolRegistry(List.copyOf(combined.values()));
		}

		private ChatResponse modelTurn(List<ChatMessage> messages, Map<String, Object> state,
				UsageAccumulator usage, ToolRegistry availableTools,
				AtomicReference<ToolRegistry> effectiveTools, int turn) {
			context.control().assertActive();
			// Streamed deltas and the turn's complete snapshot share the invocation-local
			// model-<turn> ID (issue #280): a consumer assembles streamed text per
			// message ID and seals it with the same-ID snapshot, never with a fixed
			// stream marker shared by every turn.
			String streamMessageId = modelMessageId(turn);
			ModelRequest request = ModelRequest.builder()
				.messages(messages)
				.toolRegistry(availableTools)
				.trustedExecutionContext(context.trusted())
				.executionGuard(context.control())
				.context(state)
				.attributes(state)
				.build();
			// The effective tool set is only known at the end of the interceptor chain,
			// where selection semantics are resolved; execution in the same turn must use
			// exactly the set the model was shown (issue #268: declared and executed agree).
			ModelCallHandler handler = modelRequest -> invokeModel(modelRequest, usage, effectiveTools, streamMessageId);
			for (int index = interceptors.size() - 1; index >= 0; index--) {
				ModelInterceptor interceptor = interceptors.get(index);
				ModelCallHandler next = handler;
				handler = current -> interceptor.interceptModel(current, next);
			}
			ModelResponse response = Objects.requireNonNull(handler.call(request), "model interceptor returned no response");
			if (response.isStreaming()) {
				return collectModelStream(response.getStream(), usage, streamMessageId);
			}
			return response.getChatResponse();
		}

		/**
		 * Resolves the effective tool set at the end of the interceptor chain: static
		 * bindings and the invocation-local dynamic registry merged (static shadows
		 * dynamic on name conflicts, matching {@link ModelRequest#getTools()}), narrowed
		 * by the explicit selection when one is specified. An explicit empty selection
		 * disables all tool disclosure and execution; an absent selection uses every
		 * binding.
		 */
		private ToolRegistry effectiveToolSet(ModelRequest request) {
			List<String> selection = request.hasToolSelection() ? request.getTools() : null;
			if (selection == null && request.getDynamicToolRegistry().tools().isEmpty()) {
				return request.getToolRegistry();
			}
			Map<String, Tool> effective = new LinkedHashMap<>();
			for (Tool tool : request.getToolRegistry().tools()) {
				effective.put(tool.definition().name(), tool);
			}
			for (Tool tool : request.getDynamicToolRegistry().tools()) {
				effective.putIfAbsent(tool.definition().name(), tool);
			}
			if (selection != null) {
				effective.keySet().retainAll(selection);
			}
			return new ToolRegistry(List.copyOf(effective.values()));
		}

		/**
		 * Composes the outgoing message list for a model call. When an interceptor set a
		 * system message, it becomes the single SYSTEM entry at the head of the request
		 * and replaces any SYSTEM messages already present in the conversation list (two
		 * SYSTEM entries would be transmitted verbatim by the Spring/LangChain4j
		 * adapters and concatenated by the Google ADK adapter); all other messages keep
		 * their order. The composition is a local copy for this call only — the run-level
		 * message list is never written back, so nothing accumulates across turns. With
		 * no interceptor-set system message the incoming list is passed through
		 * unchanged.
		 */
		private List<ChatMessage> composeMessages(ModelRequest request) {
			ChatMessage systemMessage = request.getSystemMessage();
			if (systemMessage == null) {
				return request.getMessages();
			}
			List<ChatMessage> composed = new ArrayList<>(request.getMessages().size() + 1);
			composed.add(systemMessage);
			request.getMessages().stream()
					.filter(message -> message.role() != ChatRole.SYSTEM)
					.forEach(composed::add);
			return List.copyOf(composed);
		}

		private ModelResponse invokeModel(ModelRequest request, UsageAccumulator usage,
				AtomicReference<ToolRegistry> effectiveTools, String streamMessageId) {
			ToolRegistry effective = effectiveToolSet(request);
			effectiveTools.set(effective);
			ChatClient selectedClient = request.getChatClient() != null ? request.getChatClient() : chatClient;
			ChatRequest chatRequest = new ChatRequest(composeMessages(request), effective.definitions(),
					request.getOptions(), request.getAttributes());
			if (durable != null) {
				effectiveTools.set(durable.reserve("model", selectedClient, chatRequest));
			}
			if (streamModel) {
				Flow.Publisher<ChatEvent> publisher = Objects.requireNonNull(selectedClient.stream(chatRequest),
						"chat client returned no stream");
				if (request.getModelAttempt().isEmpty()) {
					return ModelResponse.of(collectModelStream(publisher, usage, streamMessageId));
				}
				// Preserve provider response validation while leaving public stream events
				// visible to model policies before the terminal consumer collects them.
				return ModelResponse.stream(JdkFlowAdapter.publisherToFlowPublisher(
						JdkFlowAdapter.flowPublisherToFlux(publisher).doOnNext(event -> {
							if (event.type() == ChatEvent.Type.RESPONSE) {
								ModelResponse.of(event.response());
							}
						})));
			}
			CompletableFuture<ChatResponse> future = selectedClient.call(chatRequest).toCompletableFuture();
			toolOperation.set(future);
			try (AutoCloseable ignored = context.control().onLoss(() -> future.cancel(true))) {
				ChatResponse response = await(future);
				usage.add(response.usage());
				if (durable == null) {
					emit(new AgentEvent.UsageUpdate(usage.value()));
				}
				return ModelResponse.of(response);
			}
			catch (Exception error) {
				throw rethrow(error);
			}
			finally {
				toolOperation.compareAndSet(future, null);
			}
		}

		private ChatResponse collectModelStream(Flow.Publisher<ChatEvent> publisher, UsageAccumulator usage,
				String messageId) {
			CompletableFuture<ChatResponse> future = new CompletableFuture<>();
			try (AutoCloseable ignored = context.control().onLoss(() -> {
				Flow.Subscription subscription = modelSubscription.getAndSet(null);
				if (subscription != null) {
					subscription.cancel();
				}
				future.cancel(true);
			})) {
				publisher.subscribe(new Flow.Subscriber<>() {
					private ChatResponse response;

					@Override
					public void onSubscribe(Flow.Subscription subscription) {
						if (!modelSubscription.compareAndSet(null, subscription)) {
							subscription.cancel();
							return;
						}
						// A subscription that arrives after the run was cancelled (or after
						// the control was stopped) must never be asked for data: granting
						// demand here would start an upstream model call nobody waits for.
						if (cancelled.get() || future.isCancelled()) {
							if (modelSubscription.compareAndSet(subscription, null)) {
								subscription.cancel();
							}
							return;
						}
						subscription.request(Long.MAX_VALUE);
					}

					@Override
					public void onNext(ChatEvent event) {
						context.control().assertActive();
						if (durable != null) {
							if (event.type() == ChatEvent.Type.RESPONSE) {
								response = event.response();
							}
							return;
						}
						switch (event.type()) {
							case TEXT_DELTA -> emit(new AgentEvent.MessageDelta(messageId, event.text()));
							case USAGE -> emit(new AgentEvent.UsageUpdate(usage.valueIncluding(event.usage())));
							case RESPONSE -> response = event.response();
							case TOOL_CALL -> emit(new AgentEvent.Progress("model.tool-call", Map.of("name",
									event.toolCall().name())));
						}
					}

					@Override
					public void onError(Throwable error) {
						future.completeExceptionally(error);
					}

					@Override
					public void onComplete() {
						if (response == null) {
							future.completeExceptionally(new IllegalStateException(
									"Model stream completed without a response"));
						}
						else {
							future.complete(response);
						}
					}

				});
				ChatResponse response = await(future);
				usage.add(response.usage());
				if (durable == null) {
					emit(new AgentEvent.UsageUpdate(usage.value()));
				}
				return response;
			}
			catch (Exception error) {
				throw rethrow(error);
			}
			finally {
				modelSubscription.set(null);
			}
		}

		private ToolStep executeTool(ToolCall call, List<ChatMessage> messages, Map<String, Object> state,
				ToolRegistry availableTools) {
			context.control().assertActive();
			AuthorizationDecision decision = authorizationPolicy.authorize(call.name(), context.trusted());
			if (decision.isDenied()) {
				if (humanInTheLoop == null) {
					ToolResult denied = ToolResult.error(decision.reason());
					appendToolResult(call, denied, messages, state, null);
					return new ToolStep(false, null);
				}
				return new ToolStep(false, humanInTheLoop.suspend(new HumanInTheLoop.HumanRequest(
						decision.reason(), call.name(), call.id(), Map.of()), context));
			}
			Tool tool = availableTools.find(call.name()).orElse(null);
			if (tool == null) {
				appendToolResult(call, ToolResult.error("Unknown tool: " + call.name()), messages, state, null);
				return new ToolStep(false, null);
			}
			if (validateToolArguments) {
				var failure = ToolArgumentValidator.validate(tool.definition().inputSchema(), call.arguments());
				if (failure.isPresent()) {
					ToolResult invalid = new ToolResult(List.of(io.github.agentic.ai.api.chat.ContentPart.text(
							"Tool arguments were rejected")), true,
							Map.of("errorCode", failure.get().errorCode(), "fieldPath", failure.get().fieldPath()));
					appendToolResult(call, invalid, messages, state, tool);
					return new ToolStep(false, null);
				}
			}
			Map<String, Object> toolVisibleState = strictToolState ? StateIsolation.readOnlyView(state) : state;
			if (durable != null) {
				durable.guard().assertActive();
				toolVisibleState = new LinkedHashMap<>(toolVisibleState);
				toolVisibleState.put(DurableSession.TASK_IDENTITY_ATTRIBUTE, taskIdentity);
			}
			CompletableFuture<ToolResult> future = availableTools.execute(call, new ToolContext(toolVisibleState))
				.toCompletableFuture();
			toolOperation.set(future);
			try (AutoCloseable ignored = context.control().onLoss(() -> future.cancel(true))) {
				ToolResult result;
				try {
					result = outcomeMappers.mapOutcome(call, await(future));
				}
				catch (Exception error) {
					context.control().assertActive();
					result = ToolResult.error("Tool execution failed");
				}
				appendToolResult(call, result, messages, state, tool);
				return new ToolStep(tool.returnDirect(), null);
			}
			catch (Exception error) {
				throw rethrow(error);
			}
			finally {
				toolOperation.compareAndSet(future, null);
			}
		}

		private void appendToolResult(ToolCall call, ToolResult result, List<ChatMessage> messages,
				Map<String, Object> state, Tool tool) {
				if (tool instanceof ToolContextPatchProvider provider) {
					Map<String, Object> patch = provider.contextPatch(call, result);
					admitPatch(call.name(), result, patch, state);
				}
			ChatMessage message = result.toMessage(call);
			messages.add(message);
			emit(new AgentEvent.Message(toolMessageId(call), message));
		}

		private void admitPatch(String toolName, ToolResult result, Map<String, Object> patch,
				Map<String, Object> state) {
			if (patch == null || patch.isEmpty()) {
				return;
			}
			if (strictToolState) {
				// Hard rule: a failed call's patch is always discarded, independent of
				// discardPatchOnFailedResult; the shared admission also applies the policy
				// validation, so both paths enforce identical rules.
				if (StrictPatchAdmission.admit(patchPolicy,
						new ToolUpdateUnit(toolName, !result.error(), patch))) {
					state.putAll(patch);
				}
				return;
			}
			if (patchPolicy != null && result.error() && patchPolicy.discardPatchOnFailedResult()) {
				return;
			}
			if (patchPolicy != null) {
				var failure = ToolContextPatchValidator.validate(patchPolicy.specFor(toolName), toolName, patch);
				if (failure.isPresent()) {
					if (patchPolicy.violationPolicy() == ToolContextPatchPolicy.ViolationPolicy.ABORT_RUN) {
						throw new ToolContextPatchViolationException(failure.get());
					}
					return;
				}
			}
			state.putAll(patch);
		}

		private void finish(List<ChatMessage> messages, Map<String, Object> state, Usage usage,
				ChatMessage terminal, String terminalMessageId) {
			Map<String, Object> outputs = new LinkedHashMap<>(state);
			Usage deliveredUsage = usage;
			if (outputSchema != null && outputFinalizer != null) {
				AgentResult result = outputFinalizer.finalizeOutput(terminal, outputSchema, usage, context.control());
				if (result.repairUsage() != null) {
					// A repair re-ask happened after the last per-turn update: publish
					// the delivery-inclusive cumulative usage before anything consumes
					// or propagates the result, so UsageUpdate consumers and the result
					// — delivered or thrown — always agree on the same totals.
					emit(new AgentEvent.UsageUpdate(result.usage()));
				}
				if (result.status() != AgentResult.Status.COMPLETED) {
					throw new AgentExecutionException(result);
				}
				// The finalizer's usage is the delivery total: a repair re-ask spent
				// tokens after the last model turn, and the finished snapshot must carry
				// the same total the result reports instead of the pre-repair one.
				deliveredUsage = result.usage();
				// A successful repair replaces the delivered terminal: the message that
				// actually passed validation becomes the final message while the failed
				// original stays in history, and stream consumers see it through the
				// complete-message event before the finished snapshot. The repaired
				// message is emitted under the replaced terminal's ID (issue #280), so
				// an ID-keyed consumer view replaces the failed message and ends the
				// run consistent instead of accumulating a separate repair message.
				ChatMessage delivered = result.message();
				if (delivered != null && !Objects.equals(delivered.text(), terminal.text())) {
					messages.add(delivered);
					emit(new AgentEvent.Message(terminalMessageId, delivered));
				}
				if (result.data() != null) {
					outputs.put("structuredOutput", result.data());
				}
			}
			AgentOutcome outcome = AgentOutcome.completed(messages, outputs, deliveredUsage);
			if (durable != null) {
				durable.finish(durableState(messages, outputs, outcome));
			}
			emit(new AgentEvent.Finished(outcome));
			if (durable != null) {
				flushCommittedEvents();
			}
		}

		private void emit(AgentEvent event) {
			if (durable != null) {
				committedEvents.add(event);
				return;
			}
			if (!cancelled.get()) {
				subscriber.onNext(event);
			}
		}

	}

	private static <T> T await(CompletableFuture<T> future) {
		try {
			return future.get();
		}
		catch (InterruptedException interrupted) {
			future.cancel(true);
			Thread.currentThread().interrupt();
			throw new CancellationException("Agent execution interrupted");
		}
		catch (ExecutionException error) {
			throw rethrow(error.getCause());
		}
	}

	private static RuntimeException rethrow(Throwable error) {
		if (error instanceof RuntimeException runtime) {
			return runtime;
		}
		if (error instanceof Error fatal) {
			throw fatal;
		}
		return new CompletionException(error);
	}

	private record DurableState(List<ChatMessage> messages, Map<String, Object> state, AgentOutcome outcome,
			String structuredOutputJson) {
		private DurableState {
			messages = List.copyOf(messages);
			state = Map.copyOf(state);
		}
	}

	private record ToolStep(boolean returnDirect, AgentOutcome.Suspension suspension) {
	}

	private static final class UsageAccumulator {

		private Long input = 0L;

		private Long output = 0L;

		private Long total = 0L;

		private void restore(Usage usage) {
			input = usage.inputTokens();
			output = usage.outputTokens();
			total = usage.totalTokens();
		}

		private void add(Usage usage) {
			input = add(input, usage.inputTokens());
			output = add(output, usage.outputTokens());
			total = add(total, usage.totalTokens());
		}

		private Usage value() {
			return new Usage(input, output, total);
		}

		private Usage valueIncluding(Usage currentTurn) {
			// Current-turn snapshots replace one another; only the final response is committed.
			return new Usage(add(input, currentTurn.inputTokens()), add(output, currentTurn.outputTokens()),
					add(total, currentTurn.totalTokens()));
		}

		private static Long add(Long left, Long right) {
			return left == null || right == null ? null : left + right;
		}

	}

}
