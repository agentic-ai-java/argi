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

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import io.github.agentic.ai.agent.orchestration.interceptor.ToolCallResponse;
import io.github.agentic.ai.agent.orchestration.tool.ToolCancelledException;
import io.github.agentic.ai.workflow.graph.checkpoint.lease.LeaseLostException;

/**
 * Classifies, unwraps, and propagates failures raised during tool execution.
 * <p>
 * Unwraps {@link ExecutionException} and {@link CompletionException} wrappers before
 * determining {@link ToolCallResponse#FAILURE_KIND_METADATA_KEY failureKind},
 * {@link ToolCallResponse#EXCEPTION_TYPE_METADATA_KEY exceptionType}, lease loss
 * propagation, and user-facing error messages.
 */
final class ToolCallFailureClassifier {

	private ToolCallFailureClassifier() {
	}

	static Throwable unwrap(Throwable error) {
		Throwable source = error;
		while ((source instanceof ExecutionException || source instanceof CompletionException)
				&& source.getCause() != null) {
			source = source.getCause();
		}
		return source;
	}

	static Map<String, Object> failureMetadata(Throwable error) {
		Map<String, Object> metadata = new HashMap<>();
		Throwable source = unwrap(error);
		metadata.put(ToolCallResponse.FAILURE_KIND_METADATA_KEY, failureKindOf(source));
		if (source != null) {
			metadata.put(ToolCallResponse.EXCEPTION_TYPE_METADATA_KEY, source.getClass().getName());
		}
		return metadata;
	}

	private static String failureKindOf(Throwable error) {
		if (error instanceof TimeoutException) {
			return ToolCallResponse.FAILURE_KIND_TIMEOUT;
		}
		if (error instanceof CancellationException || error instanceof ToolCancelledException
				|| error instanceof InterruptedException) {
			return ToolCallResponse.FAILURE_KIND_CANCELLED;
		}
		return ToolCallResponse.FAILURE_KIND_EXECUTION;
	}

	static LeaseLostException leaseLost(Throwable error) {
		Throwable current = error;
		while (current != null) {
			if (current instanceof LeaseLostException leaseLost) {
				return leaseLost;
			}
			current = current.getCause();
		}
		return null;
	}

	static String extractErrorMessage(Throwable error) {
		if (error == null) {
			return "Unknown error";
		}
		if (error instanceof TimeoutException) {
			return "Tool execution timed out";
		}
		if (error instanceof CancellationException) {
			return "Tool execution was cancelled";
		}
		if (error instanceof ToolCancelledException) {
			return "Tool execution was cancelled";
		}
		if (error instanceof InterruptedException) {
			Thread.currentThread().interrupt();
			return "Tool execution was interrupted";
		}
		return error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
	}

	static void propagateIfConfigured(Throwable failure, boolean throwOnToolError, String toolName) {
		if (!throwOnToolError) {
			return;
		}
		if (failure instanceof RuntimeException runtime) {
			throw runtime;
		}
		String message = toolName != null ? "Tool execution failed: " + toolName : "Tool execution failed";
		throw new IllegalStateException(message, failure);
	}

}
