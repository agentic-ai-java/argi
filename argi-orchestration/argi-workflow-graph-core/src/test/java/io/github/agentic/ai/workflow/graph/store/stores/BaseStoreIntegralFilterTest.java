/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.agentic.ai.workflow.graph.store.stores;

import io.github.agentic.ai.workflow.graph.store.Store;
import io.github.agentic.ai.workflow.graph.store.StoreItem;
import io.github.agentic.ai.workflow.graph.store.StoreSearchRequest;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

class BaseStoreIntegralFilterTest {

	@ParameterizedTest(name = "fileBacked={0}")
	@ValueSource(booleans = { false, true })
	void filtersIntegralValuesAcrossStorageBackends(boolean fileBacked, @TempDir Path directory) {
		Store store = fileBacked ? new FileSystemStore(directory) : new MemoryStore();
		store.putItem(StoreItem.of(List.of("test"), "one", Map.of("count", 42L)));

		assertAll(() -> assertThat(matches(store, 42L)).containsExactly("one"),
				() -> assertThat(matches(store, 42)).containsExactly("one"),
				() -> assertThat(matches(store, 43L)).isEmpty(),
				() -> assertThat(matches(store, "42")).isEmpty(),
				() -> assertThat(matches(store, 42.0)).isEmpty(),
				() -> assertThat(matches(store, BigInteger.ONE.shiftLeft(64).add(BigInteger.valueOf(42)))).isEmpty());
	}

	private static List<String> matches(Store store, Object value) {
		StoreSearchRequest request = StoreSearchRequest.builder().namespace("test").filter(Map.of("count", value)).build();
		return store.searchItems(request).getItems().stream().map(StoreItem::getKey).toList();
	}

}
