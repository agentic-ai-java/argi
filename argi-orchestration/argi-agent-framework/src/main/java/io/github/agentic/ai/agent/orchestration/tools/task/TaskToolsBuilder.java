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

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import io.github.agentic.ai.agent.orchestration.ReactAgent;
import io.github.agentic.ai.api.chat.ChatClient;
import io.github.agentic.ai.api.tool.Tool;
import io.github.agentic.ai.workflow.graph.observation.trace.AgentTracer;
import org.springframework.core.io.Resource;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/**
 * Convenience builder for configuring both TaskTool and TaskOutputTool with a shared
 * TaskRepository.
 * <p>
 * Supports two modes:
 * <ol>
 * <li><strong>Programmatic</strong>: Pass {@link ReactAgent} instances via
 * {@link #subAgents(Map)} or {@link #subAgent(String, ReactAgent)}.</li>
 * <li><strong>File-based</strong>: Load agent specs from Markdown files via
 * {@link #addAgentDirectory(String)} or {@link #addAgentResource(Resource)}. Specs are
 * converted to ReactAgents using {@link AgentSpecReactAgentFactory}.</li>
 * </ol>
 *
 * <pre>{@code
 * // Recommended production mode (externally managed / Spring bean BoundedTaskRepository)
 * try (BoundedTaskRepository repo = BoundedTaskRepository.builder()
 *     .maxConcurrentTasks(4)
 *     .queueCapacity(32)
 *     .maxRetainedResults(200)
 *     .resultRetention(Duration.ofMinutes(10))
 *     .build()) {
 *     List<Tool> taskTools = TaskToolsBuilder.builder()
 *         .taskRepository(repo)
 *         .subAgents(Map.of("Explore", exploreAgent))
 *         .build();
 * }
 *
 * // Recommended standalone mode (builder-owned BoundedTaskRepository with explicit close)
 * try (TaskToolManager manager = TaskToolsBuilder.builder()
 *     .boundedTaskRepository(repo -> repo
 *         .maxConcurrentTasks(4)
 *         .queueCapacity(32)
 *         .maxRetainedResults(200)
 *         .resultRetention(Duration.ofMinutes(10)))
 *     .subAgents(Map.of("Explore", exploreAgent))
 *     .buildManaged()) {
 *     List<Tool> taskTools = manager.tools();
 * }
 *
 * // File-based mode
 * List<Tool> taskTools = TaskToolsBuilder.builder()
 *     .taskRepository(repo)
 *     .chatClient(chatClient)
 *     .defaultTools(grepTool, globTool, readTool)
 *     .addAgentDirectory(".claude/agents")
 *     .build();
 * }</pre>
 *
 */
public final class TaskToolsBuilder {

	private TaskRepository taskRepository;

	private Consumer<BoundedTaskRepository.Builder> boundedTaskRepositoryConfigurer;

	private Map<String, ReactAgent> subAgents;

	private final List<String> agentDirectories = new ArrayList<>();

	private final List<Resource> agentResources = new ArrayList<>();

	private AgentSpecReactAgentFactory agentSpecFactory;

	private ChatClient chatClient;

	private final List<Tool> defaultTools = new ArrayList<>();

	private AgentTracer agentTracer;

	private TaskToolsBuilder() {
	}

	/**
	 * Create a new builder.
	 */
	public static TaskToolsBuilder builder() {
		return new TaskToolsBuilder();
	}

	/**
	 * Set the caller-managed task repository (required for background execution). Use
	 * {@link BoundedTaskRepository} to opt into bounded execution and result retention.
	 * The caller owns the supplied repository's lifecycle (for example through a Spring
	 * {@code @Bean(destroyMethod = "close")} or {@code try-with-resources});
	 * {@link TaskToolManager#close()} never closes a caller-supplied repository.
	 * <p>
	 * Calling this method overrides any prior {@link #boundedTaskRepository(Consumer)}
	 * configuration without instantiating that bounded repository.
	 */
	public TaskToolsBuilder taskRepository(TaskRepository taskRepository) {
		Assert.notNull(taskRepository, "taskRepository must not be null");
		this.taskRepository = taskRepository;
		this.boundedTaskRepositoryConfigurer = null;
		return this;
	}

	/**
	 * Configure a builder-owned {@link BoundedTaskRepository} with explicit concurrency,
	 * queue capacity, retained result limit, and TTL bounds. Full capacity rejects new
	 * background tasks immediately with
	 * {@link java.util.concurrent.RejectedExecutionException} without invoking the task
	 * supplier.
	 * <p>
	 * The repository is created lazily during {@link #buildManaged()} (or
	 * {@link #build()}) after validating sub-agents. Prefer {@link #buildManaged()} so
	 * {@link TaskToolManager#close()} shuts down the builder-owned repository and its
	 * internal threads while never shutting down any caller-supplied
	 * {@link java.util.concurrent.ExecutorService}.
	 * <p>
	 * Calling this method overrides any prior {@link #taskRepository(TaskRepository)}
	 * configuration.
	 * @param configurer customizer for the {@link BoundedTaskRepository.Builder}
	 * @return this builder
	 */
	public TaskToolsBuilder boundedTaskRepository(Consumer<BoundedTaskRepository.Builder> configurer) {
		Assert.notNull(configurer, "configurer must not be null");
		this.boundedTaskRepositoryConfigurer = configurer;
		this.taskRepository = null;
		return this;
	}

	/**
	 * Set the map of sub-agent types to ReactAgent instances (programmatic mode).
	 */
	public TaskToolsBuilder subAgents(Map<String, ReactAgent> subAgents) {
		Assert.notEmpty(subAgents, "subAgents must not be empty");
		this.subAgents = subAgents;
		return this;
	}

	/**
	 * Add a single sub-agent (programmatic mode).
	 */
	public TaskToolsBuilder subAgent(String type, ReactAgent agent) {
		Assert.hasText(type, "type must not be empty");
		Assert.notNull(agent, "agent must not be null");
		if (this.subAgents == null) {
			this.subAgents = new HashMap<>();
		}
		this.subAgents.put(type, agent);
		return this;
	}

	/**
	 * Add a directory to load agent specs from (file-based mode). Scans for .md files
	 * recursively. Requires {@link #chatClient(ChatClient)} and
	 * {@link #defaultTools(Tool...)}.
	 */
	public TaskToolsBuilder addAgentDirectory(String directoryPath) {
		if (StringUtils.hasText(directoryPath)) {
			this.agentDirectories.add(directoryPath);
		}
		return this;
	}

	/**
	 * Add a Spring Resource to load agent specs from (file-based mode). For classpath
	 * resources, use {@code resourceLoader.getResource("classpath:.claude/agents")}.
	 */
	public TaskToolsBuilder addAgentResource(Resource resource) {
		if (resource != null) {
			this.agentResources.add(resource);
		}
		return this;
	}

	/**
	 * Set the factory for converting specs to ReactAgents (file-based mode). If not set,
	 * one is built from chatClient and defaultTools in build().
	 */
	public TaskToolsBuilder agentSpecFactory(AgentSpecReactAgentFactory factory) {
		this.agentSpecFactory = factory;
		return this;
	}

	/**
	 * Set ChatClient for file-based mode (used to build ReactAgents from specs).
	 */
	public TaskToolsBuilder chatClient(ChatClient chatClient) {
		this.chatClient = chatClient;
		return this;
	}

	/**
	 * Set default tools for sub-agents (file-based mode).
	 */
	public TaskToolsBuilder defaultTools(Tool... tools) {
		if (tools != null) {
			this.defaultTools.addAll(List.of(tools));
		}
		return this;
	}

	/**
	 * Enable cross-agent trace correlation for both tools with the given tracer. The tracer
	 * is an explicit opt-in; when omitted, no observation is emitted and the historical
	 * behavior is preserved exactly.
	 */
	public TaskToolsBuilder agentTracer(AgentTracer agentTracer) {
		this.agentTracer = agentTracer;
		return this;
	}

	/**
	 * Build both TaskTool and TaskOutputTool as neutral tools.
	 * <p>
	 * When neither {@link #taskRepository(TaskRepository)} nor
	 * {@link #boundedTaskRepository(Consumer)} is configured, a legacy
	 * {@link DefaultTaskRepository} is created lazily for backwards compatibility. For
	 * production workloads, either inject an externally managed
	 * {@link BoundedTaskRepository} via {@link #taskRepository(TaskRepository)} or use
	 * {@link #boundedTaskRepository(Consumer)} with {@link #buildManaged()}.
	 */
	public List<Tool> build() {
		return buildInternal().tools();
	}

	/**
	 * Build both TaskTool and TaskOutputTool wrapped in a {@link TaskToolManager} with
	 * explicit repository lifecycle ownership.
	 * <p>
	 * If a repository was provided via {@link #taskRepository(TaskRepository)},
	 * {@link TaskToolManager#ownsRepository()} is {@code false} and
	 * {@link TaskToolManager#close()} leaves that repository open. If the repository is
	 * created by this builder (via {@link #boundedTaskRepository(Consumer)} or the legacy
	 * default), {@link TaskToolManager#ownsRepository()} is {@code true} and
	 * {@link TaskToolManager#close()} closes it cleanly.
	 * @return a managed handle containing the paired tools and backing repository
	 */
	public TaskToolManager buildManaged() {
		return buildInternal();
	}

	private TaskToolManager buildInternal() {
		Map<String, ReactAgent> resolved = resolveSubAgents();
		Assert.notEmpty(resolved, "At least one sub-agent must be configured (via subAgents or addAgentDirectory)");

		TaskRepository resolvedRepository;
		boolean ownsRepository;
		if (this.taskRepository != null) {
			resolvedRepository = this.taskRepository;
			ownsRepository = false;
		}
		else if (this.boundedTaskRepositoryConfigurer != null) {
			BoundedTaskRepository.Builder repoBuilder = BoundedTaskRepository.builder();
			this.boundedTaskRepositoryConfigurer.accept(repoBuilder);
			resolvedRepository = repoBuilder.build();
			ownsRepository = true;
		}
		else {
			resolvedRepository = new DefaultTaskRepository();
			ownsRepository = true;
		}

		try {
			TaskTraceCorrelation traceCorrelation = this.agentTracer != null ? new TaskTraceCorrelation() : null;
			List<Tool> tools = new ArrayList<>();
			tools.add(TaskTool.builder()
				.subAgents(resolved)
				.taskRepository(resolvedRepository)
				.agentTracer(this.agentTracer)
				.traceCorrelation(traceCorrelation)
				.build());
			tools.add(TaskOutputTool.builder()
				.taskRepository(resolvedRepository)
				.agentTracer(this.agentTracer)
				.traceCorrelation(traceCorrelation)
				.build());
			return new TaskToolManager(tools, resolvedRepository, ownsRepository);
		}
		catch (RuntimeException | Error ex) {
			if (ownsRepository) {
				resolvedRepository.close();
			}
			throw ex;
		}
	}

	private Map<String, ReactAgent> resolveSubAgents() {
		if (this.subAgents != null && !this.subAgents.isEmpty()) {
			Map<String, ReactAgent> result = new HashMap<>(this.subAgents);
			loadFromFilesAndMerge(result);
			return result;
		}
		Map<String, ReactAgent> fromFiles = loadFromFiles();
		return fromFiles != null ? fromFiles : Map.of();
	}

	private void loadFromFilesAndMerge(Map<String, ReactAgent> into) {
		Map<String, ReactAgent> fromFiles = loadFromFiles();
		if (fromFiles != null) {
			into.putAll(fromFiles);
		}
	}

	private Map<String, ReactAgent> loadFromFiles() {
		if (agentDirectories.isEmpty() && agentResources.isEmpty()) {
			return null;
		}

		AgentSpecReactAgentFactory factory = this.agentSpecFactory;
		if (factory == null) {
			AgentSpecReactAgentFactory.Builder fb = AgentSpecReactAgentFactory.builder();
			if (this.chatClient != null) {
				fb.chatClient(this.chatClient);
			}
			else {
				throw new IllegalStateException("chatClient must be provided for file-based agent loading");
			}
			if (!this.defaultTools.isEmpty()) {
				fb.defaultTools(this.defaultTools);
			}
			factory = fb.build();
		}

		Map<String, ReactAgent> result = new HashMap<>();
		for (String dir : agentDirectories) {
			try {
				List<AgentSpec> specs = AgentSpecLoader.loadFromDirectory(dir);
				for (AgentSpec spec : specs) {
					result.put(spec.name(), factory.create(spec));
				}
			}
			catch (IOException e) {
				throw new RuntimeException("Failed to load agent specs from " + dir, e);
			}
		}
		for (Resource resource : agentResources) {
			try {
				AgentSpec spec = AgentSpecLoader.loadFromResource(resource);
				if (spec != null) {
					result.put(spec.name(), factory.create(spec));
				}
			}
			catch (IOException e) {
				throw new RuntimeException("Failed to load agent spec from " + resource, e);
			}
		}
		return result.isEmpty() ? null : result;
	}

}
