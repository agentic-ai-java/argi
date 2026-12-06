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

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;

import io.github.agentic.ai.agent.orchestration.ReactAgent;
import io.github.agentic.ai.api.tool.ToolContext;
import io.github.agentic.ai.runtime.execution.PrincipalReference;
import io.github.agentic.ai.runtime.execution.TenantReference;
import io.github.agentic.ai.runtime.execution.TrustedExecutionContext;
import io.github.agentic.ai.workflow.graph.RunnableConfig;
import io.github.agentic.ai.workflow.graph.observation.trace.AgentTraceContext;
import io.github.agentic.ai.workflow.graph.observation.trace.AgentTracer;
import org.junit.jupiter.api.Test;

import static io.github.agentic.ai.agent.orchestration.tools.ToolContextConstants.AGENT_CONFIG_CONTEXT_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Issue #370 review gap 2: repository removals release the shared correlations without
 * waiting for another poll or submission, so an idle store cannot retain tasks that the
 * repository no longer serves.
 */
class TaskTraceCorrelationRepositoryLifecycleTest {

	private final TaskTraceCorrelation correlation = TaskTraceCorrelation.empty();

	@Test
	void removingATaskReleasesItsCorrelationWithoutAPoll() {
		DefaultTaskRepository repository = new DefaultTaskRepository();
		new TaskOutputTool(repository, null, correlation);
		repository.putTask("task-1", () -> "done");
		correlation.record("task-1", context("task-1"));

		repository.removeTask("task-1");

		assertThat(correlation.retainedCount()).as("removal must not wait for the next poll").isZero();
		assertThat(correlation.correlation("task-1")).isEmpty();
	}

	@Test
	void clearingTheRepositoryReleasesEveryCorrelationWithoutAPoll() {
		DefaultTaskRepository repository = new DefaultTaskRepository();
		new TaskOutputTool(repository, null, correlation);
		repository.putTask("task-1", () -> "done");
		repository.putTask("task-2", () -> "done");
		correlation.record("task-1", context("task-1"));
		correlation.record("task-2", context("task-2"));

		repository.clear();

		assertThat(correlation.retainedCount()).as("clear must release every cleared task").isZero();
	}

	@Test
	void shuttingDownTheRepositoryReleasesRetainedCorrelations() {
		DefaultTaskRepository repository = new DefaultTaskRepository();
		new TaskOutputTool(repository, null, correlation);
		repository.putTask("task-1", () -> "done");
		correlation.record("task-1", context("task-1"));

		repository.shutdown();

		assertThat(correlation.retainedCount()).as("the repository lifetime ended").isZero();
		assertThat(correlation.correlation("task-1")).isEmpty();
	}

	@Test
	void theDelegationToolRegistersTheSameLifecycleCleanup() {
		DefaultTaskRepository repository = new DefaultTaskRepository();
		new TaskTool(Map.of("child_agent", mock(ReactAgent.class)), repository, null, correlation);
		repository.putTask("task-1", () -> "done");
		correlation.record("task-1", context("task-1"));

		repository.clear();

		assertThat(correlation.retainedCount()).as("TaskTool must wire the cleanup as well").isZero();
	}

	@Test
	void boundedRepositoryRemovalClearAndCloseReleaseCorrelationsWithoutPolls() {
		BoundedTaskRepository repository = new BoundedTaskRepository(4, 4, 10, Duration.ofMinutes(5));
		try {
			new TaskOutputTool(repository, null, correlation);

			repository.putTask("task-1", () -> "done");
			correlation.record("task-1", context("task-1"));
			repository.removeTask("task-1");
			assertThat(correlation.retainedCount()).as("remove releases the correlation").isZero();

			repository.putTask("task-2", () -> "done");
			correlation.record("task-2", context("task-2"));
			repository.clear();
			assertThat(correlation.retainedCount()).as("clear releases the correlation").isZero();

			repository.putTask("task-3", () -> "done");
			correlation.record("task-3", context("task-3"));
			repository.close();
			assertThat(correlation.retainedCount()).as("close releases the correlation").isZero();
		}
		finally {
			repository.close();
		}
	}

	@Test
	void aTenantFilteredMissKeepsTheOwnersCorrelation() {
		DefaultTaskRepository repository = new DefaultTaskRepository();
		TaskOutputTool output = new TaskOutputTool(repository, null, correlation);
		repository.putTask("task-1", () -> "done", "tenant-b");
		correlation.record("task-1", context("task-1"));

		String result = output.apply(new TaskOutputTool.Request("task-1", false, 1L), callerContext("tenant-a"));

		assertThat(result).contains("No background task found");
		assertThat(correlation.correlation("task-1"))
			.as("a tenant-filtered miss must not release another tenant's correlation")
			.isPresent();
	}

	@Test
	void repeatedToolBuildsShareOneLifecycleRegistration() throws Exception {
		DefaultTaskRepository repository = new DefaultTaskRepository();
		TaskTraceCorrelation shared = TaskTraceCorrelation.empty();
		new TaskTool(Map.of("child_agent", mock(ReactAgent.class)), repository, null, shared);
		new TaskOutputTool(repository, null, shared);
		new TaskTool(Map.of("child_agent", mock(ReactAgent.class)), repository, null, shared);
		new TaskOutputTool(repository, null, shared);

		assertThat(listenerCount(DefaultTaskRepository.class, repository))
			.as("one shared store must register exactly one listener")
			.isEqualTo(1);

		BoundedTaskRepository bounded = new BoundedTaskRepository(4, 4, 10, Duration.ofMinutes(5));
		try {
			new TaskOutputTool(bounded, null, shared);
			new TaskTool(Map.of("child_agent", mock(ReactAgent.class)), bounded, null, shared);
			assertThat(listenerCount(BoundedTaskRepository.class, bounded))
				.as("the bounded repository must deduplicate the same store as well")
				.isEqualTo(1);
		}
		finally {
			bounded.close();
		}
	}

	@Test
	void aToolPrivateStoreRegistersNoListener() throws Exception {
		DefaultTaskRepository repository = new DefaultTaskRepository();
		new TaskTool(Map.of("child_agent", mock(ReactAgent.class)), repository, mock(AgentTracer.class), null);

		assertThat(listenerCount(DefaultTaskRepository.class, repository))
			.as("a store created by the tool itself has no receive-site reader")
			.isZero();
	}

	private static int listenerCount(Class<?> repositoryType, Object repository) throws Exception {
		Field field = repositoryType.getDeclaredField("lifecycleListeners");
		field.setAccessible(true);
		return ((Collection<?>) field.get(repository)).size();
	}

	private static ToolContext callerContext(String tenantId) {
		RunnableConfig config = RunnableConfig.builder()
			.trustedExecutionContext(TrustedExecutionContext.builder()
				.tenant(new TenantReference("example-iam", tenantId))
				.principal(new PrincipalReference("example-iam", "principal-a"))
				.runId("run-1")
				.correlationId("correlation-a")
				.build())
			.build();
		return new ToolContext(Map.of(AGENT_CONFIG_CONTEXT_KEY, config));
	}

	private AgentTraceContext context(String taskId) {
		return AgentTraceContext.capture(null, null).withTaskId(taskId);
	}

}
