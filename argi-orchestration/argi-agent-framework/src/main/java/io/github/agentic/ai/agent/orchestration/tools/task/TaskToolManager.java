/*
 * Copyright 2025-2026 the original author or authors.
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
package io.github.agentic.ai.agent.orchestration.tools.task;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.agentic.ai.api.tool.Tool;
import org.springframework.util.Assert;

/**
 * Managed handle for the paired {@code Task} and {@code TaskOutput} tools and their
 * backing {@link TaskRepository}.
 * <p>
 * Lifecycle ownership is tracked explicitly via {@link #ownsRepository()}:
 * <ul>
 * <li>When the repository was created by {@link TaskToolsBuilder}, {@link #close()}
 * closes that owned repository (which in turn shuts down only its own execution/cleanup
 * threads and never shuts down a caller-supplied {@link java.util.concurrent.ExecutorService}).</li>
 * <li>When the repository was injected by the caller via
 * {@link TaskToolsBuilder#taskRepository(TaskRepository)}, {@link #close()} is a no-op
 * and the caller remains responsible for closing the injected repository.</li>
 * </ul>
 */
public final class TaskToolManager implements AutoCloseable {

	private final List<Tool> tools;

	private final TaskRepository taskRepository;

	private final boolean ownsRepository;

	private final AtomicBoolean closed = new AtomicBoolean(false);

	/**
	 * Create a managed handle for the given task tools and repository.
	 * @param tools the paired Task and TaskOutput tools
	 * @param taskRepository the backing repository shared by the tools
	 * @param ownsRepository {@code true} if {@link #close()} should close
	 * {@code taskRepository}; {@code false} if the caller manages it externally
	 */
	public TaskToolManager(List<Tool> tools, TaskRepository taskRepository, boolean ownsRepository) {
		Assert.notNull(tools, "tools must not be null");
		Assert.notNull(taskRepository, "taskRepository must not be null");
		this.tools = List.copyOf(tools);
		this.taskRepository = taskRepository;
		this.ownsRepository = ownsRepository;
	}

	/**
	 * Return the immutable list of paired task tools ({@code Task} and
	 * {@code TaskOutput}).
	 * @return immutable list of tools
	 */
	public List<Tool> tools() {
		return this.tools;
	}

	/**
	 * Return the backing {@link TaskRepository} shared by the tools.
	 * @return the backing repository
	 */
	public TaskRepository taskRepository() {
		return this.taskRepository;
	}

	/**
	 * Return whether this manager owns the backing repository and will close it on
	 * {@link #close()}.
	 * @return {@code true} if owned by this manager, {@code false} if externally managed
	 */
	public boolean ownsRepository() {
		return this.ownsRepository;
	}

	/**
	 * Close the backing {@link TaskRepository} if and only if this manager owns it.
	 * Repeated invocations are idempotent.
	 */
	@Override
	public void close() {
		if (this.ownsRepository && this.closed.compareAndSet(false, true)) {
			this.taskRepository.close();
		}
	}

}
