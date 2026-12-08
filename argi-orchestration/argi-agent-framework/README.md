# ARGI Agent Framework

`argi-agent-framework` provides the high-level agent and multi-agent orchestration facade, including background sub-agent delegation via `TaskTool`, `TaskOutputTool`, `TaskToolsBuilder`, `TaskToolManager`, `BoundedTaskRepository`, and `DefaultTaskRepository`.

## Background Tasks in Production

`DefaultTaskRepository` uses an unbounded cached thread pool and an in-memory map without result eviction or TTL. It is preserved for local development, tests, and backwards-compatible defaults.

For production workloads, use `BoundedTaskRepository` with explicit bounds on every dimension:

- `maxConcurrentTasks` — positive execution slot cap.
- `queueCapacity` — nonnegative waiting queue cap (`0` disables waiting).
- `maxRetainedResults` — nonnegative cap on retained terminal task results (evicted in completion order).
- `resultRetention` — positive TTL measured from execution exit.
- **Rejection semantics** — once running slots and waiting capacity are full (or the repository is closed, or a `taskId` is already active/retained), `putTask` fails fast with `RejectedExecutionException` without invoking the task supplier.

### Recommended Path 1: Spring Bean Lifecycle (Shared Repository)

Register a shared `BoundedTaskRepository` as a Spring bean with `destroyMethod = "close"` and inject it into `TaskToolsBuilder.taskRepository(...)`. Spring manages singleton sharing across agents and invokes `close()` on graceful shutdown without requiring manual `close()` calls in application code.

```java
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;

import io.github.agentic.ai.agent.orchestration.ReactAgent;
import io.github.agentic.ai.agent.orchestration.tools.task.BoundedTaskRepository;
import io.github.agentic.ai.agent.orchestration.tools.task.TaskRepository;
import io.github.agentic.ai.agent.orchestration.tools.task.TaskToolsBuilder;
import io.github.agentic.ai.api.chat.ChatClient;
import io.github.agentic.ai.api.tool.Tool;
import io.github.agentic.ai.api.tool.ToolRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class BackgroundTaskConfiguration {

	@Bean(destroyMethod = "close")
	TaskRepository backgroundTaskRepository() {
		return BoundedTaskRepository.builder()
			.maxConcurrentTasks(4)
			.queueCapacity(32)
			.maxRetainedResults(200)
			.resultRetention(Duration.ofMinutes(10))
			.build();
	}

	// Optional: share an externally managed ExecutorService without transferring shutdown ownership:
	// @Bean(destroyMethod = "close")
	// TaskRepository backgroundTaskRepository(ExecutorService sharedExecutor) {
	//     return BoundedTaskRepository.builder()
	//         .executor(sharedExecutor)
	//         .maxConcurrentTasks(4)
	//         .queueCapacity(32)
	//         .maxRetainedResults(200)
	//         .resultRetention(Duration.ofMinutes(10))
	//         .build();
	// }

	@Bean
	ReactAgent coordinatorAgent(ChatClient chatClient, TaskRepository backgroundTaskRepository,
			ReactAgent exploreAgent) {
		List<Tool> taskTools = TaskToolsBuilder.builder()
			.taskRepository(backgroundTaskRepository)
			.subAgent("Explore", exploreAgent)
			.build();
		return ReactAgent.builder()
			.name("coordinator")
			.chatClient(chatClient)
			.toolRegistry(new ToolRegistry(taskTools))
			.build();
	}

}
```

### Recommended Path 2: Standalone Java (`TaskToolManager`)

When running outside Spring (or when a dedicated per-agent repository is desired), configure a builder-owned `BoundedTaskRepository` via `boundedTaskRepository(...)` and build with `buildManaged()`. Use `try-with-resources` so `TaskToolManager.close()` releases the builder-owned repository and its internal threads deterministically.

```java
import java.time.Duration;

import io.github.agentic.ai.agent.orchestration.ReactAgent;
import io.github.agentic.ai.agent.orchestration.tools.task.TaskToolManager;
import io.github.agentic.ai.agent.orchestration.tools.task.TaskToolsBuilder;
import io.github.agentic.ai.api.chat.ChatClient;
import io.github.agentic.ai.api.tool.ToolRegistry;

try (TaskToolManager manager = TaskToolsBuilder.builder()
		.boundedTaskRepository(repo -> repo
			.maxConcurrentTasks(4)
			.queueCapacity(32)
			.maxRetainedResults(200)
			.resultRetention(Duration.ofMinutes(10)))
		.subAgent("Explore", exploreAgent)
		.buildManaged()) {
	ReactAgent coordinator = ReactAgent.builder()
		.name("coordinator")
		.chatClient(chatClient)
		.toolRegistry(new ToolRegistry(manager.tools()))
		.build();
	coordinator.call("Investigate the repository structure in the background");
}
```

## Lifecycle Ownership Rules

| Wiring mode | `TaskToolManager.ownsRepository()` | Effect of `TaskToolManager.close()` | Caller-supplied `ExecutorService` |
| :--- | :--- | :--- | :--- |
| `TaskToolsBuilder.taskRepository(repo)` | `false` | No-op; caller/Spring owns `repo.close()` | Never shut down by framework |
| `TaskToolsBuilder.boundedTaskRepository(...)` | `true` | Closes the builder-created `BoundedTaskRepository` | Never shut down if supplied via `.executor(...)` |
| Legacy default (neither configured) | `true` | Closes the lazily created `DefaultTaskRepository` | N/A (owned cached pool is shut down) |

Both `TaskToolsBuilder` and `TaskTool.Builder` defer repository creation until `build()` / `buildManaged()` and validate sub-agents first, so overriding with a custom repository or failing builder validation never leaks a default or bounded repository.

## Default Behavior and Compatibility Strategy

Three integration strategies were evaluated for OPT-03 (#188):

1. **Preserve legacy default + add fluent bounded builder and managed lifecycle handle (adopted)**:
   - Keeps `TaskToolsBuilder.build()` and `TaskTool.builder().build()` backwards-compatible when no repository is supplied (lazily falling back to `DefaultTaskRepository`), while fixing eager allocation leaks and providing explicit production entry points (`BoundedTaskRepository.builder()`, `TaskToolsBuilder.boundedTaskRepository(...)`, `TaskToolsBuilder.buildManaged()` / `TaskToolManager`).
   - Zero breaking impact on existing applications; low migration cost.
2. **Optional Spring Boot auto-configuration**:
   - Deferred because `argi-agent-framework` intentionally has no compile dependency on `spring-boot-autoconfigure` and no dedicated agent starter module exists yet. Applications using Spring can register a `@Bean(destroyMethod = "close")` directly as shown above.
3. **Switching the builder default directly to `BoundedTaskRepository`**:
   - Not adopted in a minor/patch release because introducing fail-fast `RejectedExecutionException` and result TTL eviction by default is a breaking behavioral change for callers currently relying on unbounded submission and indefinite result retention. Any future default switch requires a major-version release with documented default sizing rationale and migration steps.
