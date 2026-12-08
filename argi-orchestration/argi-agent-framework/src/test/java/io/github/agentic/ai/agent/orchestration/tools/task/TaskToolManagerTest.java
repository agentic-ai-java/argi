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

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import io.github.agentic.ai.agent.orchestration.ReactAgent;
import io.github.agentic.ai.api.chat.ChatMessage;
import io.github.agentic.ai.api.chat.ToolCall;
import io.github.agentic.ai.api.tool.Tool;
import io.github.agentic.ai.api.tool.ToolContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(15)
class TaskToolManagerTest {

	private static final ToolContext CONTEXT = new ToolContext(Map.of());

	@Test
	void boundedBuilderRejectsWhenFullWithoutInvokingSupplier() throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger calls = new AtomicInteger();
		ReactAgent agent = mock(ReactAgent.class);
		when(agent.call(anyString())).thenAnswer(invocation -> {
			String prompt = invocation.getArgument(0, String.class);
			calls.incrementAndGet();
			if ("running".equals(prompt)) {
				entered.countDown();
				await(release);
			}
			return ChatMessage.assistant("done-" + prompt);
		});

		try (TaskToolManager manager = TaskToolsBuilder.builder()
			.boundedTaskRepository(repo -> repo.maxConcurrentTasks(1)
				.queueCapacity(1)
				.maxRetainedResults(2)
				.resultRetention(Duration.ofMinutes(1)))
			.subAgent("Explore", agent)
			.buildManaged()) {
			try {
				assertThat(manager.ownsRepository()).isTrue();
				assertThat(manager.taskRepository()).isExactlyInstanceOf(BoundedTaskRepository.class);
				Tool taskTool = manager.tools().get(0);
				Tool outputTool = manager.tools().get(1);

				String runningId = launchBackground(taskTool, "running");
				assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
				String queuedId = launchBackground(taskTool, "queued");
				assertThat(calls).hasValue(1);

				ToolCall overflow = new ToolCall("overflow", "Task",
						"{\"description\":\"overflow\",\"prompt\":\"overflow\",\"subagent_type\":\"Explore\",\"run_in_background\":true}");
				assertThatThrownBy(() -> taskTool.execute(overflow, CONTEXT).toCompletableFuture().join())
					.isInstanceOf(CompletionException.class)
					.hasCauseInstanceOf(RejectedExecutionException.class);
				assertThat(calls).hasValue(1);

				release.countDown();
				assertThat(queryOutput(outputTool, runningId, true)).contains("done-running");
				assertThat(queryOutput(outputTool, queuedId, true)).contains("done-queued");
				assertThat(calls).hasValue(2);
			}
			finally {
				release.countDown();
			}
		}
	}

	@Test
	void boundedBuilderEnforcesDuplicateIdAndResultEviction() throws Exception {
		ReactAgent agent = mock(ReactAgent.class);
		AtomicInteger calls = new AtomicInteger();
		try (TaskToolManager manager = TaskToolsBuilder.builder()
			.boundedTaskRepository(repo -> repo.maxConcurrentTasks(1)
				.queueCapacity(1)
				.maxRetainedResults(1)
				.resultRetention(Duration.ofMillis(80)))
			.subAgent("Explore", agent)
			.buildManaged()) {
			TaskRepository repository = manager.taskRepository();

			BackgroundTask first = repository.putTask("dup", () -> {
				calls.incrementAndGet();
				return "first";
			});
			assertThat(first.waitForCompletion(5000)).isTrue();
			assertThat(first.getResult()).isEqualTo("first");

			assertThatThrownBy(() -> repository.putTask("dup", () -> {
				calls.incrementAndGet();
				return "second";
			})).isInstanceOf(RejectedExecutionException.class);
			assertThat(calls).hasValue(1);

			BackgroundTask newer = repository.putTask("newer", () -> "newer");
			assertThat(newer.waitForCompletion(5000)).isTrue();
			assertThat(repository.getTask("dup")).isNull();
			assertThat(repository.getTask("newer")).isSameAs(newer);

			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
			while (repository.getTask("newer") != null && System.nanoTime() < deadline) {
				Thread.sleep(20);
			}
			assertThat(repository.getTask("newer")).isNull();
		}
	}

	@Test
	void managerCloseShutsDownOwnedBoundedRepositoryAndDrainsWaitingTasks() throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger queuedCalls = new AtomicInteger();
		ExecutorService closer = Executors.newSingleThreadExecutor();
		ReactAgent agent = mock(ReactAgent.class);

		TaskToolManager manager = TaskToolsBuilder.builder()
			.boundedTaskRepository(repo -> repo.maxConcurrentTasks(1)
				.queueCapacity(1)
				.maxRetainedResults(2)
				.resultRetention(Duration.ofMinutes(1)))
			.subAgent("Explore", agent)
			.buildManaged();
		BoundedTaskRepository repository = (BoundedTaskRepository) manager.taskRepository();
		ExecutorService ownedExecutor = executor(repository);
		ExecutorService cleanupExecutor = cleaner(repository);
		try {
			BackgroundTask running = repository.putTask("running", () -> blocked(entered, release));
			assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
			BackgroundTask waiting = repository.putTask("waiting", () -> "bad-" + queuedCalls.incrementAndGet());

			Future<?> closeFuture = closer.submit(manager::close);
			assertThat(waiting.waitForCompletion(5000)).isTrue();
			assertThat(waiting.getError()).isInstanceOf(java.util.concurrent.CancellationException.class);
			assertThatThrownBy(() -> repository.putTask("late", () -> "late"))
				.isInstanceOf(RejectedExecutionException.class);

			release.countDown();
			closeFuture.get(5, TimeUnit.SECONDS);
			assertThat(running.waitForCompletion(5000)).isTrue();
			assertThat(queuedCalls).hasValue(0);
			assertThat(ownedExecutor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
			assertThat(cleanupExecutor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();

			// Repeated close is idempotent.
			manager.close();
		}
		finally {
			release.countDown();
			manager.close();
			closer.shutdownNow();
		}
	}

	@Test
	void managerCloseNeverShutsDownCallerSuppliedExecutor() throws Exception {
		ExecutorService sharedExecutor = Executors.newFixedThreadPool(2);
		ReactAgent agent = mock(ReactAgent.class);
		try {
			TaskToolManager manager = TaskToolsBuilder.builder()
				.boundedTaskRepository(repo -> repo.executor(sharedExecutor)
					.maxConcurrentTasks(1)
					.queueCapacity(1)
					.maxRetainedResults(2)
					.resultRetention(Duration.ofMinutes(1)))
				.subAgent("Explore", agent)
				.buildManaged();
			BoundedTaskRepository repository = (BoundedTaskRepository) manager.taskRepository();
			assertThat(manager.ownsRepository()).isTrue();
			assertThat(repository.putTask("work", () -> "ok").waitForCompletion(5000)).isTrue();

			manager.close();

			assertThat(cleaner(repository).awaitTermination(5, TimeUnit.SECONDS)).isTrue();
			assertThatThrownBy(() -> repository.putTask("after-close", () -> "late"))
				.isInstanceOf(RejectedExecutionException.class);
			assertThat(sharedExecutor.isShutdown()).isFalse();
			assertThat(sharedExecutor.submit(() -> "still-alive").get(5, TimeUnit.SECONDS)).isEqualTo("still-alive");
		}
		finally {
			sharedExecutor.shutdownNow();
		}
	}

	@Test
	void boundedRepositoryBuilderReuseDoesNotLeakExecutorOwnership() throws Exception {
		ExecutorService sharedExecutor = Executors.newSingleThreadExecutor();
		try {
			BoundedTaskRepository.Builder builder = BoundedTaskRepository.builder()
				.maxConcurrentTasks(1)
				.queueCapacity(1)
				.maxRetainedResults(1)
				.resultRetention(Duration.ofMinutes(1));
			BoundedTaskRepository ownedRepo = builder.build();
			BoundedTaskRepository borrowedRepo = builder.executor(sharedExecutor).build();
			ExecutorService ownedExecutor = executor(ownedRepo);

			ownedRepo.close();
			borrowedRepo.close();

			assertThat(ownedExecutor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
			assertThat(sharedExecutor.isShutdown()).isFalse();
			assertThat(sharedExecutor.submit(() -> "usable").get(5, TimeUnit.SECONDS)).isEqualTo("usable");
		}
		finally {
			sharedExecutor.shutdownNow();
		}
	}

	@Test
	void boundedRepositoryBuilderValidatesConfiguration() {
		assertThatThrownBy(() -> BoundedTaskRepository.builder().executor(null))
			.isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> BoundedTaskRepository.builder()
			.maxConcurrentTasks(0)
			.queueCapacity(1)
			.maxRetainedResults(1)
			.resultRetention(Duration.ofMinutes(1))
			.build()).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> BoundedTaskRepository.builder()
			.maxConcurrentTasks(1)
			.queueCapacity(-1)
			.maxRetainedResults(1)
			.resultRetention(Duration.ofMinutes(1))
			.build()).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> BoundedTaskRepository.builder()
			.maxConcurrentTasks(1)
			.queueCapacity(1)
			.maxRetainedResults(-1)
			.resultRetention(Duration.ofMinutes(1))
			.build()).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> BoundedTaskRepository.builder()
			.maxConcurrentTasks(1)
			.queueCapacity(1)
			.maxRetainedResults(1)
			.resultRetention(Duration.ZERO)
			.build()).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void callerInjectedRepositoryIsNotClosedByManager() throws Exception {
		ReactAgent agent = mock(ReactAgent.class);
		try (BoundedTaskRepository external = BoundedTaskRepository.builder()
			.maxConcurrentTasks(1)
			.queueCapacity(1)
			.maxRetainedResults(2)
			.resultRetention(Duration.ofMinutes(1))
			.build()) {
			TaskToolManager manager = TaskToolsBuilder.builder()
				.taskRepository(external)
				.subAgent("Explore", agent)
				.buildManaged();
			assertThat(manager.ownsRepository()).isFalse();
			assertThat(manager.taskRepository()).isSameAs(external);

			manager.close();

			BackgroundTask task = external.putTask("still-open", () -> "ok");
			assertThat(task.waitForCompletion(5000)).isTrue();
			assertThat(task.getResult()).isEqualTo("ok");
		}
	}

	@Test
	void customRepositoryOverridesBoundedConfigurationWithoutInstantiatingIt() {
		ReactAgent agent = mock(ReactAgent.class);
		AtomicBoolean boundedConfigurerCalled = new AtomicBoolean(false);
		AtomicBoolean customClosed = new AtomicBoolean(false);
		TaskRepository customRepo = new TaskRepository() {
			@Override
			public BackgroundTask getTask(String taskId) {
				return null;
			}

			@Override
			public BackgroundTask putTask(String taskId, Supplier<String> taskExecution) {
				return null;
			}

			@Override
			public void removeTask(String taskId) {
			}

			@Override
			public void clear() {
			}

			@Override
			public void close() {
				customClosed.set(true);
			}
		};

		try (TaskToolManager manager = TaskToolsBuilder.builder()
			.boundedTaskRepository(repo -> {
				boundedConfigurerCalled.set(true);
				repo.maxConcurrentTasks(1)
					.queueCapacity(1)
					.maxRetainedResults(1)
					.resultRetention(Duration.ofMinutes(1));
			})
			.taskRepository(customRepo)
			.subAgent("Explore", agent)
			.buildManaged()) {
			assertThat(manager.ownsRepository()).isFalse();
			assertThat(manager.taskRepository()).isSameAs(customRepo);
			assertThat(boundedConfigurerCalled).isFalse();
		}
		assertThat(customClosed).isFalse();
	}

	@Test
	void boundedConfigurationOverridesPreviouslyInjectedRepository() {
		ReactAgent agent = mock(ReactAgent.class);
		AtomicBoolean externalClosed = new AtomicBoolean(false);
		TaskRepository externalRepo = new TaskRepository() {
			@Override
			public BackgroundTask getTask(String taskId) {
				return null;
			}

			@Override
			public BackgroundTask putTask(String taskId, Supplier<String> taskExecution) {
				return null;
			}

			@Override
			public void removeTask(String taskId) {
			}

			@Override
			public void clear() {
			}

			@Override
			public void close() {
				externalClosed.set(true);
			}
		};

		TaskRepository created;
		try (TaskToolManager manager = TaskToolsBuilder.builder()
			.taskRepository(externalRepo)
			.boundedTaskRepository(repo -> repo.maxConcurrentTasks(1)
				.queueCapacity(0)
				.maxRetainedResults(1)
				.resultRetention(Duration.ofMinutes(1)))
			.subAgent("Explore", agent)
			.buildManaged()) {
			assertThat(manager.ownsRepository()).isTrue();
			assertThat(manager.taskRepository()).isExactlyInstanceOf(BoundedTaskRepository.class);
			created = manager.taskRepository();
		}
		assertThat(externalClosed).isFalse();
		assertThatThrownBy(() -> created.putTask("after-close", () -> "late"))
			.isInstanceOf(RejectedExecutionException.class);
	}

	@Test
	void failedSubAgentValidationDoesNotInvokeBoundedConfigurer() {
		AtomicBoolean configurerCalled = new AtomicBoolean(false);
		assertThatThrownBy(() -> TaskToolsBuilder.builder()
			.boundedTaskRepository(repo -> {
				configurerCalled.set(true);
				repo.maxConcurrentTasks(1)
					.queueCapacity(0)
					.maxRetainedResults(1)
					.resultRetention(Duration.ofMinutes(1));
			})
			.buildManaged()).isInstanceOf(IllegalArgumentException.class);
		assertThat(configurerCalled).isFalse();
	}

	@Test
	void legacyDefaultManagerClosesOwnedExecutorAndDefaultClosePreservesBorrowedExecutor() throws Exception {
		ReactAgent agent = mock(ReactAgent.class);
		TaskToolManager manager = TaskToolsBuilder.builder().subAgent("Explore", agent).buildManaged();
		assertThat(manager.ownsRepository()).isTrue();
		assertThat(manager.taskRepository()).isExactlyInstanceOf(DefaultTaskRepository.class);
		ExecutorService owned = (ExecutorService) ReflectionTestUtils.getField(manager.taskRepository(), "executor");
		manager.close();
		assertThat(owned.awaitTermination(5, TimeUnit.SECONDS)).isTrue();

		ExecutorService shared = Executors.newSingleThreadExecutor();
		try (DefaultTaskRepository borrowed = new DefaultTaskRepository(shared)) {
			assertThat(borrowed.putTask("ok", () -> "ok").waitForCompletion(5000)).isTrue();
		}
		finally {
			assertThat(shared.isShutdown()).isFalse();
			assertThat(shared.submit(() -> "alive").get(5, TimeUnit.SECONDS)).isEqualTo("alive");
			shared.shutdownNow();
		}
	}

	@Test
	void springBeanIntegrationClosesSharedBoundedRepositoryWithoutClosingSharedExecutor() throws Exception {
		AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(SpringProductionBeans.class);
		ExecutorService sharedExecutor = context.getBean("sharedExecutor", ExecutorService.class);
		BoundedTaskRepository repository = context.getBean(BoundedTaskRepository.class);
		@SuppressWarnings("unchecked")
		List<Tool> tools = context.getBean("taskTools", List.class);
		try {
			String taskId = launchBackground(tools.get(0), "spring-check");
			assertThat(queryOutput(tools.get(1), taskId, true)).contains("spring-result");
			context.close();

			assertThat(cleaner(repository).awaitTermination(5, TimeUnit.SECONDS)).isTrue();
			assertThatThrownBy(() -> repository.putTask("after-close", () -> "late"))
				.isInstanceOf(RejectedExecutionException.class);
			assertThat(sharedExecutor.isShutdown()).isFalse();
			assertThat(sharedExecutor.submit(() -> "still-usable").get(5, TimeUnit.SECONDS)).isEqualTo("still-usable");
		}
		finally {
			context.close();
			sharedExecutor.shutdownNow();
		}
	}

	private static String launchBackground(Tool taskTool, String prompt) {
		ToolCall call = new ToolCall("launch-" + prompt, "Task",
				"{\"description\":\"test\",\"prompt\":\"" + prompt
						+ "\",\"subagent_type\":\"Explore\",\"run_in_background\":true}");
		String started = taskTool.execute(call, CONTEXT).toCompletableFuture().join().toMessage(call).text();
		return started.substring("task_id: ".length(), started.indexOf(System.lineSeparator()));
	}

	private static String queryOutput(Tool outputTool, String taskId, boolean block) {
		ToolCall query = new ToolCall("query-" + taskId, "TaskOutput",
				"{\"task_id\":\"" + taskId + "\",\"block\":" + block + ",\"timeout\":5000}");
		return outputTool.execute(query, CONTEXT).toCompletableFuture().join().toMessage(query).text();
	}

	private static String blocked(CountDownLatch entered, CountDownLatch release) {
		entered.countDown();
		await(release);
		return "done";
	}

	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(5, TimeUnit.SECONDS)) {
				throw new IllegalStateException("Latch was not released");
			}
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
	}

	private static ExecutorService executor(BoundedTaskRepository repository) {
		return (ExecutorService) ReflectionTestUtils.getField(repository, "executor");
	}

	private static ExecutorService cleaner(BoundedTaskRepository repository) {
		return (ExecutorService) ReflectionTestUtils.getField(repository, "cleanupExecutor");
	}

	@Configuration(proxyBeanMethods = false)
	static class SpringProductionBeans {

		@Bean(destroyMethod = "")
		ExecutorService sharedExecutor() {
			return Executors.newFixedThreadPool(2);
		}

		@Bean(destroyMethod = "close")
		BoundedTaskRepository backgroundTaskRepository(ExecutorService sharedExecutor) {
			return BoundedTaskRepository.builder()
				.executor(sharedExecutor)
				.maxConcurrentTasks(2)
				.queueCapacity(4)
				.maxRetainedResults(16)
				.resultRetention(Duration.ofMinutes(5))
				.build();
		}

		@Bean
		List<Tool> taskTools(TaskRepository backgroundTaskRepository) throws Exception {
			ReactAgent exploreAgent = mock(ReactAgent.class);
			when(exploreAgent.call(anyString())).thenReturn(ChatMessage.assistant("spring-result"));
			return TaskToolsBuilder.builder()
				.taskRepository(backgroundTaskRepository)
				.subAgent("Explore", exploreAgent)
				.build();
		}

	}

}
